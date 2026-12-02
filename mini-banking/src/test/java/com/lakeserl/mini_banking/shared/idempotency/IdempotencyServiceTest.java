package com.lakeserl.mini_banking.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;
import com.lakeserl.mini_banking.shared.idempotency.IdempotencyService.Decision;

@PostgresDataTest
@Import(IdempotencyService.class)
class IdempotencyServiceTest {

	@Autowired
	IdempotencyService service;

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void beginCompleteReplayAndRejectMismatchedPayload() {
		UUID userId = UUID.randomUUID();
		String key = "idem-" + UUID.randomUUID();
		String hashA = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":100}".getBytes());
		String hashB = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":999}".getBytes());

		Decision first = service.begin(userId, key, hashA);
		assertThat(first).isInstanceOf(Decision.Acquired.class);
		UUID leaseToken = ((Decision.Acquired) first).leaseToken();

		assertThat(service.begin(userId, key, hashA)).isInstanceOf(Decision.InProgress.class);

		service.complete(userId, key, leaseToken, 200, "{\"status\":\"COMPLETED\"}");

		Decision replay = service.begin(userId, key, hashA);
		assertThat(replay).isEqualTo(new Decision.Completed(200, "{\"status\":\"COMPLETED\"}"));

		assertThat(service.begin(userId, key, hashB)).isInstanceOf(Decision.HashMismatch.class);
	}

	@Test
	void keysAreScopedPerUserAndReleaseAllowsRetry() {
		UUID userA = UUID.randomUUID();
		UUID userB = UUID.randomUUID();
		String key = "shared-key-" + UUID.randomUUID();
		String hash = IdempotencyService.sha256("POST", "/api/wallets/1/withdraw", "{}".getBytes());

		Decision acqA = service.begin(userA, key, hash);
		assertThat(acqA).isInstanceOf(Decision.Acquired.class);
		assertThat(service.begin(userB, key, hash)).isInstanceOf(Decision.Acquired.class);

		service.release(userA, key, ((Decision.Acquired) acqA).leaseToken());
		assertThat(service.begin(userA, key, hash)).isInstanceOf(Decision.Acquired.class);
	}

	@Test
	void expiredKeyCanBeReacquired() {
		UUID userId = UUID.randomUUID();
		String key = "expired-" + UUID.randomUUID();
		String hash = IdempotencyService.sha256("POST", "/api/wallets/1/deposit", "{}".getBytes());

		UUID leaseToken = ((Decision.Acquired) service.begin(userId, key, hash)).leaseToken();
		service.complete(userId, key, leaseToken, 200, "{\"ok\":true}");
		jdbc.update("UPDATE idempotency_keys SET expires_at = now() - interval '1 minute' WHERE user_id = ? AND idempotency_key = ?",
				userId, key);

		assertThat(service.begin(userId, key, hash)).isInstanceOf(Decision.Acquired.class);
	}

	@Test
	void pendingLifecycleSupportsRetryRevertOnReleaseStaleRetryingReclaimAndCrossEndpoint422() {
		UUID userId = UUID.randomUUID();
		String key = "dep-pending-" + UUID.randomUUID();
		String depositHash = IdempotencyService.sha256("POST", "/api/wallets/1/deposit", "{\"amount\":500000}".getBytes());
		String transferHash = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":500000}".getBytes());

		UUID token1 = ((Decision.Acquired) service.begin(userId, key, depositHash)).leaseToken();
		service.markPending(userId, key, token1);

		// Different endpoint/payload while PENDING -> 422 HashMismatch
		assertThat(service.begin(userId, key, transferHash)).isInstanceOf(Decision.HashMismatch.class);

		// Same payload transitions PENDING -> RETRYING with new lease token; concurrent caller gets InProgress
		UUID token2 = ((Decision.Acquired) service.begin(userId, key, depositHash)).leaseToken();
		assertThat(token2).isNotEqualTo(token1);
		assertThat(service.begin(userId, key, depositHash)).isInstanceOf(Decision.InProgress.class);

		// Stale token1 cannot complete or release token2's active lease
		service.complete(userId, key, token1, 200, "{\"stale\":true}");
		assertThat(service.begin(userId, key, depositHash)).isInstanceOf(Decision.InProgress.class);

		// Releasing RETRYING reverts back to PENDING preserving request_hash (422 still enforced!)
		service.release(userId, key, token2);
		assertThat(service.begin(userId, key, transferHash)).isInstanceOf(Decision.HashMismatch.class);

		// Re-acquire into RETRYING, simulate crash > 120s -> stale RETRYING reverts to PENDING, NOT deleted!
		UUID token3 = ((Decision.Acquired) service.begin(userId, key, depositHash)).leaseToken();
		jdbc.update("UPDATE idempotency_keys SET created_at = now() - interval '5 minutes' WHERE user_id = ? AND idempotency_key = ?",
				userId, key);
		assertThat(service.begin(userId, key, transferHash)).isInstanceOf(Decision.HashMismatch.class);

		// Same payload now re-acquires and completes cleanly
		UUID token4 = ((Decision.Acquired) service.begin(userId, key, depositHash)).leaseToken();
		assertThat(token4).isNotEqualTo(token3);
		service.complete(userId, key, token4, 200, "{\"status\":\"CONFIRMED\"}");

		assertThat(service.begin(userId, key, depositHash))
				.isEqualTo(new Decision.Completed(200, "{\"status\":\"CONFIRMED\"}"));
	}

	@Test
	void staleInProgressKeyIsReclaimedAfterLeaseExpiryAndCleanupRemovesExpiredRows() {
		UUID userId = UUID.randomUUID();
		String staleKey = "stale-in-progress-" + UUID.randomUUID();
		String expiredKey = "expired-cleanup-" + UUID.randomUUID();
		String hash = IdempotencyService.sha256("POST", "/api/transfers", "{}".getBytes());

		assertThat(service.begin(userId, staleKey, hash)).isInstanceOf(Decision.Acquired.class);
		assertThat(service.begin(userId, staleKey, hash)).isInstanceOf(Decision.InProgress.class);
		jdbc.update("UPDATE idempotency_keys SET created_at = now() - interval '5 minutes' WHERE user_id = ? AND idempotency_key = ?",
				userId, staleKey);

		assertThat(service.begin(userId, staleKey, hash)).isInstanceOf(Decision.Acquired.class);

		UUID expToken = ((Decision.Acquired) service.begin(userId, expiredKey, hash)).leaseToken();
		service.complete(userId, expiredKey, expToken, 200, "{\"ok\":true}");
		jdbc.update("UPDATE idempotency_keys SET expires_at = now() - interval '1 minute' WHERE user_id = ? AND idempotency_key = ?",
				userId, expiredKey);

		assertThat(service.cleanupExpired()).isGreaterThanOrEqualTo(1);
	}

	@Test
	void hashMismatchTakesPrecedenceOverInProgressAndRetrying() {
		UUID userId = UUID.randomUUID();
		String key = "hash-first-" + UUID.randomUUID();
		String hashA = IdempotencyService.sha256("POST", "/api/wallets/1/deposit", "{\"amount\":100}".getBytes());
		String hashB = IdempotencyService.sha256("POST", "/api/wallets/1/deposit", "{\"amount\":999}".getBytes());

		UUID token1 = ((Decision.Acquired) service.begin(userId, key, hashA)).leaseToken();
		assertThat(service.begin(userId, key, hashB)).isInstanceOf(Decision.HashMismatch.class);

		service.markPending(userId, key, token1);
		assertThat(service.begin(userId, key, hashA)).isInstanceOf(Decision.Acquired.class);
		assertThat(service.begin(userId, key, hashB)).isInstanceOf(Decision.HashMismatch.class);
	}

	@Test
	void exhaustingThreeBeginAttemptsThrowsConcurrencyFailureException() {
		JdbcTemplate mockJdbc = mock(JdbcTemplate.class);
		when(mockJdbc.update(anyString(), any(Object[].class))).thenReturn(0);
		when(mockJdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());

		PlatformTransactionManager noopTxManager = new PlatformTransactionManager() {
			@Override
			public TransactionStatus getTransaction(TransactionDefinition definition) {
				return new SimpleTransactionStatus();
			}

			@Override
			public void commit(TransactionStatus status) {
			}

			@Override
			public void rollback(TransactionStatus status) {
			}
		};
		IdempotencyService contendingService = new IdempotencyService(mockJdbc, new TransactionTemplate(noopTxManager));

		assertThatThrownBy(() -> contendingService.begin(UUID.randomUUID(), "contended-key", "hash-1"))
				.isInstanceOf(ConcurrencyFailureException.class);
	}

	@Test
	void concurrentReclaimOfExpiredAndStaleKeysAwardsExactlyOneLease() throws Exception {
		UUID userId = UUID.randomUUID();
		String expiredKey = "race-expired-" + UUID.randomUUID();
		String hash = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":50000}".getBytes());

		UUID initialToken = ((Decision.Acquired) service.begin(userId, expiredKey, hash)).leaseToken();
		service.complete(userId, expiredKey, initialToken, 200, "{\"ok\":true}");
		jdbc.update("UPDATE idempotency_keys SET expires_at = now() - interval '1 minute' WHERE user_id = ? AND idempotency_key = ?",
				userId, expiredKey);

		int threads = 8;
		ExecutorService pool = Executors.newFixedThreadPool(threads);
		try {
			CountDownLatch ready = new CountDownLatch(threads);
			CountDownLatch start = new CountDownLatch(1);
			List<Future<Decision>> futures = new ArrayList<>();
			for (int i = 0; i < threads; i++) {
				Callable<Decision> task = () -> {
					ready.countDown();
					start.await(5, TimeUnit.SECONDS);
					return service.begin(userId, expiredKey, hash);
				};
				futures.add(pool.submit(task));
			}
			assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
			start.countDown();

			long acquired = 0;
			long inProgress = 0;
			for (Future<Decision> future : futures) {
				Decision d = future.get(10, TimeUnit.SECONDS);
				if (d instanceof Decision.Acquired) {
					acquired++;
				} else if (d instanceof Decision.InProgress) {
					inProgress++;
				}
			}
			assertThat(acquired).isEqualTo(1);
			assertThat(inProgress).isEqualTo(threads - 1);
		} finally {
			pool.shutdownNow();
		}
	}

	@Test
	void staleInProgressLeaseRejectsDifferentRequestHashAndAllowsSameHashReclaim() {
		UUID userId = UUID.randomUUID();
		String key = "stale-hash-guard-" + UUID.randomUUID();
		String hashA = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":100000}".getBytes());
		String hashB = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":999000}".getBytes());

		UUID token1 = ((Decision.Acquired) service.begin(userId, key, hashA)).leaseToken();
		jdbc.update(
				"UPDATE idempotency_keys SET created_at = now() - interval '5 minutes' WHERE user_id = ? AND idempotency_key = ?",
				userId, key);

		assertThat(service.begin(userId, key, hashB)).isInstanceOf(Decision.HashMismatch.class);

		String storedHash = jdbc.queryForObject(
				"SELECT request_hash FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
				String.class, userId, key);
		assertThat(storedHash).isEqualTo(hashA);

		Decision reclaimed = service.begin(userId, key, hashA);
		assertThat(reclaimed).isInstanceOf(Decision.Acquired.class);
		assertThat(((Decision.Acquired) reclaimed).leaseToken()).isNotEqualTo(token1);
	}

	@Test
	void activeNonStaleLeaseIsProtectedFromCleanupAndExpiryOverwriteAndReclaimExtendsExpiry() {
		UUID userId = UUID.randomUUID();
		String key = "expiry-race-" + UUID.randomUUID();
		String hashA = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":100000}".getBytes());
		String hashB = IdempotencyService.sha256("POST", "/api/transfers", "{\"amount\":200000}".getBytes());

		service.begin(userId, key, hashA);
		jdbc.update(
				"UPDATE idempotency_keys SET created_at = now() - interval '10 seconds', expires_at = now() - interval '5 seconds' WHERE user_id = ? AND idempotency_key = ?",
				userId, key);

		assertThat(service.cleanupExpired()).isZero();
		assertThat(service.begin(userId, key, hashA)).isInstanceOf(Decision.InProgress.class);
		assertThat(service.begin(userId, key, hashB)).isInstanceOf(Decision.HashMismatch.class);

		jdbc.update(
				"UPDATE idempotency_keys SET created_at = now() - interval '5 minutes', expires_at = now() + interval '1 minute' WHERE user_id = ? AND idempotency_key = ?",
				userId, key);
		assertThat(service.begin(userId, key, hashA)).isInstanceOf(Decision.Acquired.class);
		Boolean extended = jdbc.queryForObject(
				"SELECT (expires_at > now() + interval '23 hours') FROM idempotency_keys WHERE user_id = ? AND idempotency_key = ?",
				Boolean.class, userId, key);
		assertThat(extended).isTrue();
	}
}
