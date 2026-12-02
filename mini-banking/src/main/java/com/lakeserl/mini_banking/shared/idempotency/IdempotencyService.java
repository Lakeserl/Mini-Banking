package com.lakeserl.mini_banking.shared.idempotency;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import tools.jackson.databind.json.JsonMapper;

/**
 * HTTP-layer idempotency backing store (ADR-010).
 * Scoped by {@code (user_id, idempotency_key)} with SHA-256 request hashing, 24-hour TTL,
 * 4-state lifecycle ({@code IN_PROGRESS}, {@code PENDING}, {@code RETRYING}, {@code COMPLETED}),
 * mandatory UUID lease fencing, stale lease reclaim, and periodic expired-key cleanup.
 */
@Service
public class IdempotencyService {

	public static final long DEFAULT_IN_PROGRESS_LEASE_SECONDS = 120L;
	public static final int MAX_BEGIN_ATTEMPTS = 3;
	private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

	public sealed interface Decision {
		record Acquired(UUID leaseToken) implements Decision {
			public Acquired {
				Objects.requireNonNull(leaseToken, "leaseToken must not be null");
			}
		}

		record InProgress() implements Decision {
		}

		record HashMismatch() implements Decision {
		}

		record Completed(int status, String body) implements Decision {
		}
	}

	private record StoredResponse(int status, String body) {
	}

	private record ExistingKeyRow(String requestHash, String status, String responsePayload,
			boolean expired, boolean leaseStale) {
	}

	private static final RowMapper<ExistingKeyRow> EXISTING_ROW_MAPPER = (rs, rowNum) -> new ExistingKeyRow(
			rs.getString("request_hash"),
			rs.getString("status"),
			rs.getString("response_payload"),
			rs.getBoolean("expired"),
			rs.getBoolean("lease_stale"));

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final long inProgressLeaseSeconds;
	private final boolean cleanupEnabled;
	private final JsonMapper mapper = JsonMapper.builder().build();

	@Autowired
	public IdempotencyService(JdbcTemplate jdbc, TransactionTemplate tx,
			@Value("${idempotency.in-progress-lease-seconds:" + DEFAULT_IN_PROGRESS_LEASE_SECONDS + "}") long inProgressLeaseSeconds,
			@Value("${idempotency.cleanup.enabled:true}") boolean cleanupEnabled) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		this.tx = Objects.requireNonNull(tx, "tx must not be null");
		if (inProgressLeaseSeconds <= 0) {
			throw new IllegalArgumentException(
					"idempotency.in-progress-lease-seconds must be positive, got " + inProgressLeaseSeconds);
		}
		this.inProgressLeaseSeconds = inProgressLeaseSeconds;
		this.cleanupEnabled = cleanupEnabled;
	}

	public IdempotencyService(JdbcTemplate jdbc, TransactionTemplate tx) {
		this(jdbc, tx, DEFAULT_IN_PROGRESS_LEASE_SECONDS, false);
	}

	public Decision begin(UUID userId, String idempotencyKey, String requestHash) {
		Objects.requireNonNull(userId, "userId must not be null");
		Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
		Objects.requireNonNull(requestHash, "requestHash must not be null");

		return tx.execute(status -> {
			for (int attempt = 0; attempt < MAX_BEGIN_ATTEMPTS; attempt++) {
				UUID leaseToken = UUID.randomUUID();
				int inserted = jdbc.update("""
						INSERT INTO idempotency_keys (user_id, idempotency_key, request_hash, status, lease_token, created_at, expires_at)
						VALUES (?, ?, ?, 'IN_PROGRESS', ?, now(), now() + interval '24 hours')
						ON CONFLICT (user_id, idempotency_key) DO NOTHING
						""", userId, idempotencyKey, requestHash, leaseToken);
				if (inserted == 1) {
					return new Decision.Acquired(leaseToken);
				}

				List<ExistingKeyRow> rows = jdbc.query("""
						SELECT request_hash,
						       status,
						       response_payload::text AS response_payload,
						       (expires_at <= now()) AS expired,
						       (created_at <= now() - make_interval(secs => ?)) AS lease_stale
						FROM idempotency_keys
						WHERE user_id = ? AND idempotency_key = ?
						FOR UPDATE
						""", EXISTING_ROW_MAPPER, (double) inProgressLeaseSeconds, userId, idempotencyKey);

				if (rows.isEmpty()) {
					continue;
				}

				ExistingKeyRow existing = rows.getFirst();
				boolean activeLease = ("IN_PROGRESS".equals(existing.status()) || "RETRYING".equals(existing.status()))
						&& !existing.leaseStale();
				if (activeLease) {
					if (!requestHash.equals(existing.requestHash())) {
						return new Decision.HashMismatch();
					}
					return new Decision.InProgress();
				}

				if (existing.expired()) {
					jdbc.update("""
							UPDATE idempotency_keys
							SET request_hash = ?, status = 'IN_PROGRESS', response_payload = NULL,
							    lease_token = ?, created_at = now(), expires_at = now() + interval '24 hours'
							WHERE user_id = ? AND idempotency_key = ?
							""", requestHash, leaseToken, userId, idempotencyKey);
					return new Decision.Acquired(leaseToken);
				}

				if (!requestHash.equals(existing.requestHash())) {
					return new Decision.HashMismatch();
				}

				if ("COMPLETED".equals(existing.status()) && existing.responsePayload() != null) {
					StoredResponse stored = mapper.readValue(existing.responsePayload(), StoredResponse.class);
					return new Decision.Completed(stored.status(), stored.body());
				}

				if ("IN_PROGRESS".equals(existing.status()) && existing.leaseStale()) {
					jdbc.update("""
							UPDATE idempotency_keys
							SET lease_token = ?, created_at = now(),
							    expires_at = GREATEST(expires_at, now() + interval '24 hours')
							WHERE user_id = ? AND idempotency_key = ?
							""", leaseToken, userId, idempotencyKey);
					return new Decision.Acquired(leaseToken);
				}

				if ("PENDING".equals(existing.status()) || ("RETRYING".equals(existing.status()) && existing.leaseStale())) {
					jdbc.update("""
							UPDATE idempotency_keys
							SET status = 'RETRYING', lease_token = ?, created_at = now(),
							    expires_at = GREATEST(expires_at, now() + interval '24 hours')
							WHERE user_id = ? AND idempotency_key = ?
							""", leaseToken, userId, idempotencyKey);
					return new Decision.Acquired(leaseToken);
				}

				return new Decision.InProgress();
			}
			throw new ConcurrencyFailureException(
					"Failed to acquire idempotency key after " + MAX_BEGIN_ATTEMPTS + " attempts");
		});
	}

	public void markPending(UUID userId, String idempotencyKey, UUID leaseToken) {
		Objects.requireNonNull(userId, "userId must not be null");
		Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
		Objects.requireNonNull(leaseToken, "leaseToken must not be null");
		tx.executeWithoutResult(status -> jdbc.update("""
				UPDATE idempotency_keys
				SET status = 'PENDING', lease_token = NULL
				WHERE user_id = ? AND idempotency_key = ?
				  AND status IN ('IN_PROGRESS', 'RETRYING')
				  AND lease_token = ?
				""", userId, idempotencyKey, leaseToken));
	}

	public void complete(UUID userId, String idempotencyKey, UUID leaseToken, int httpStatus, String responseBody) {
		Objects.requireNonNull(userId, "userId must not be null");
		Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
		Objects.requireNonNull(leaseToken, "leaseToken must not be null");
		String json = mapper.writeValueAsString(new StoredResponse(httpStatus, responseBody == null ? "" : responseBody));
		tx.executeWithoutResult(status -> jdbc.update("""
				UPDATE idempotency_keys
				SET status = 'COMPLETED', response_payload = ?::jsonb, lease_token = NULL
				WHERE user_id = ? AND idempotency_key = ?
				  AND status IN ('IN_PROGRESS', 'RETRYING')
				  AND lease_token = ?
				""", json, userId, idempotencyKey, leaseToken));
	}

	public void release(UUID userId, String idempotencyKey, UUID leaseToken) {
		Objects.requireNonNull(userId, "userId must not be null");
		Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
		Objects.requireNonNull(leaseToken, "leaseToken must not be null");
		tx.executeWithoutResult(status -> {
			jdbc.update("""
					DELETE FROM idempotency_keys
					WHERE user_id = ? AND idempotency_key = ?
					  AND status = 'IN_PROGRESS' AND lease_token = ?
					""", userId, idempotencyKey, leaseToken);
			jdbc.update("""
					UPDATE idempotency_keys
					SET status = 'PENDING', lease_token = NULL
					WHERE user_id = ? AND idempotency_key = ?
					  AND status = 'RETRYING' AND lease_token = ?
					""", userId, idempotencyKey, leaseToken);
		});
	}

	@Scheduled(fixedDelayString = "${idempotency.cleanup.interval-ms:3600000}")
	void scheduledCleanup() {
		if (!cleanupEnabled) {
			return;
		}
		try {
			int removed = cleanupExpired();
			if (removed > 0) {
				log.info("Idempotency cleanup removed {} expired keys", removed);
			}
		} catch (RuntimeException ex) {
			log.warn("Scheduled idempotency cleanup failed", ex);
		}
	}

	public int cleanupExpired() {
		return jdbc.update("""
				DELETE FROM idempotency_keys
				WHERE expires_at <= now()
				  AND (status IN ('COMPLETED', 'PENDING') OR created_at <= now() - make_interval(secs => ?))
				""", (double) inProgressLeaseSeconds);
	}

	public static String sha256(String method, String path, byte[] body) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(method.getBytes(StandardCharsets.UTF_8));
			digest.update((byte) '|');
			digest.update(path.getBytes(StandardCharsets.UTF_8));
			digest.update((byte) '|');
			if (body != null) {
				digest.update(body);
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("SHA-256 not available", e);
		}
	}
}
