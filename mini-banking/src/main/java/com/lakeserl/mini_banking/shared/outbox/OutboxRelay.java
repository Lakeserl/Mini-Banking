package com.lakeserl.mini_banking.shared.outbox;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

/**
 * Single-leader outbox relay (ADR-004): acquires a transaction-scoped PostgreSQL advisory lock so at most one
 * replica publishes unpublished rows in id order at a time, stopping at the first failure so per-aggregate
 * ordering is never broken across multi-replica deployments. Delivery is at-least-once.
 */
@Component
@ConditionalOnProperty(name = "outbox.relay.enabled", havingValue = "true", matchIfMissing = true)
public class OutboxRelay {

	private static final Logger log = LoggerFactory.getLogger(OutboxRelay.class);

	static final long OUTBOX_RELAY_ADVISORY_LOCK_KEY = 7283910465192837466L;

	private static final String TRY_ADVISORY_LOCK_SQL = "SELECT pg_try_advisory_xact_lock(?)";

	private static final String SELECT_PENDING = """
			SELECT id, event_id, aggregate_id, aggregate_type, event_type, payload::text AS payload, created_at,
			       aggregate_version
			FROM outbox WHERE published_at IS NULL ORDER BY id LIMIT ? FOR UPDATE
			""";

	private static final String DELETE_EXPIRED_PUBLISHED = """
			DELETE FROM outbox
			WHERE id IN (
			    SELECT id FROM outbox
			    WHERE published_at IS NOT NULL
			      AND published_at < now() - make_interval(days => ?)
			    ORDER BY published_at
			    LIMIT ?
			)
			""";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final OutboxPublisher publisher;
	private final int batchSize;
	private final Counter publishedCounter;
	private final Counter publishFailedCounter;

	@Value("${outbox.cleanup.enabled:true}")
	private boolean cleanupEnabled = true;

	@Value("${outbox.cleanup.retention-days:7}")
	private int cleanupRetentionDays = 7;

	@Value("${outbox.cleanup.batch-size:1000}")
	private int cleanupBatchSize = 1000;

	public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, OutboxPublisher publisher, int batchSize) {
		this(jdbc, tx, publisher, batchSize, null);
	}

	@Autowired
	public OutboxRelay(JdbcTemplate jdbc, TransactionTemplate tx, OutboxPublisher publisher,
			@Value("${outbox.relay.batch-size:100}") int batchSize,
			ObjectProvider<MeterRegistry> meterRegistryProvider) {
		if (batchSize <= 0) {
			throw new IllegalArgumentException("outbox.relay.batch-size must be positive");
		}
		this.jdbc = jdbc;
		this.tx = tx;
		this.publisher = publisher;
		this.batchSize = batchSize;
		MeterRegistry meterRegistry = meterRegistryProvider != null
				? meterRegistryProvider.getIfAvailable(SimpleMeterRegistry::new)
				: new SimpleMeterRegistry();
		this.publishedCounter = Counter.builder("mini_banking.outbox.published")
				.description("Count of outbox messages successfully published")
				.register(meterRegistry);
		this.publishFailedCounter = Counter.builder("mini_banking.outbox.publish_failed")
				.description("Count of outbox publish failures")
				.register(meterRegistry);
	}

	@Scheduled(fixedDelayString = "${outbox.relay.poll-interval-ms:200}")
	void poll() {
		try {
			relayOnce();
		} catch (RuntimeException e) {
			log.warn("Outbox relay poll failed; will retry", e);
		}
	}

	/** Publishes one batch; returns the number of rows published and marked. */
	int relayOnce() {
		AtomicInteger published = new AtomicInteger();
		tx.executeWithoutResult(status -> {
			Boolean acquired = jdbc.queryForObject(TRY_ADVISORY_LOCK_SQL, Boolean.class,
					OUTBOX_RELAY_ADVISORY_LOCK_KEY);
			if (!Boolean.TRUE.equals(acquired)) {
				return;
			}
			List<OutboxMessage> pending = jdbc.query(SELECT_PENDING, (rs, i) -> new OutboxMessage(rs.getLong("id"),
					rs.getObject("event_id", UUID.class), rs.getObject("aggregate_id", UUID.class),
					rs.getString("aggregate_type"), rs.getString("event_type"), rs.getString("payload"),
					rs.getObject("created_at", OffsetDateTime.class).toInstant(),
					rs.getObject("aggregate_version", Long.class)), batchSize);
			for (OutboxMessage message : pending) {
				try {
					publisher.publish(message);
				} catch (OutboxPublishException e) {
					publishFailedCounter.increment();
					log.warn("Outbox message {} not published; stopping batch", message.id(), e);
					return;
				}
				jdbc.update("UPDATE outbox SET published_at = now() WHERE id = ?", message.id());
				publishedCounter.increment();
				published.incrementAndGet();
			}
		});
		return published.get();
	}

	@Scheduled(cron = "${outbox.cleanup.cron:0 15 3 * * *}")
	void scheduledCleanup() {
		if (!cleanupEnabled) {
			return;
		}
		try {
			int totalDeleted = 0;
			int deleted;
			do {
				deleted = cleanupPublished(cleanupRetentionDays, cleanupBatchSize);
				totalDeleted += deleted;
			} while (deleted == cleanupBatchSize);
			if (totalDeleted > 0) {
				log.info("Cleaned up {} published outbox rows older than {} days", totalDeleted, cleanupRetentionDays);
			}
		} catch (RuntimeException e) {
			log.warn("Scheduled outbox cleanup failed; will retry next run", e);
		}
	}

	/** Deletes up to {@code maxRows} published outbox rows older than {@code retentionDays}. */
	int cleanupPublished(int retentionDays, int maxRows) {
		if (retentionDays <= 0) {
			throw new IllegalArgumentException("outbox.cleanup.retention-days must be positive");
		}
		if (maxRows <= 0) {
			throw new IllegalArgumentException("outbox.cleanup.batch-size must be positive");
		}
		Integer updated = tx.execute(status -> jdbc.update(DELETE_EXPIRED_PUBLISHED, retentionDays, maxRows));
		return updated != null ? updated : 0;
	}
}
