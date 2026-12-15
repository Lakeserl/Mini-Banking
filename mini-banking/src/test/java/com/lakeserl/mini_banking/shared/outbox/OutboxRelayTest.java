package com.lakeserl.mini_banking.shared.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.PostgresDataTest;

@PostgresDataTest
class OutboxRelayTest {

	@Autowired
	JdbcTemplate jdbc;

	@Autowired
	TransactionTemplate tx;

	@BeforeEach
	void clean() {
		jdbc.update("DELETE FROM outbox");
	}

	/** Records published messages and ids; fails the first attempt for {@code failOnId} when set. */
	static class FakePublisher implements OutboxPublisher {
		final List<Long> published = new ArrayList<>();
		final List<OutboxMessage> messages = new ArrayList<>();
		Long failOnceOnId;

		@Override
		public void publish(OutboxMessage message) {
			if (failOnceOnId != null && failOnceOnId == message.id()) {
				failOnceOnId = null;
				throw new OutboxPublishException("boom", null);
			}
			published.add(message.id());
			messages.add(message);
		}
	}

	private List<Long> insertRows(int count) {
		UUID aggregateId = UUID.randomUUID();
		List<Long> ids = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			ids.add(jdbc.queryForObject("""
					INSERT INTO outbox (event_id, aggregate_id, aggregate_type, event_type, payload, created_at, aggregate_version)
					VALUES (?, ?, 'Wallet', 'WalletCredited', '{}'::jsonb, now(), ?) RETURNING id
					""", Long.class, UUID.randomUUID(), aggregateId, (long) (i + 1)));
		}
		return ids;
	}

	private int unpublishedCount() {
		return jdbc.queryForObject("SELECT count(*) FROM outbox WHERE published_at IS NULL", Integer.class);
	}

	private List<Instant> persistedCreatedAtInOrder() {
		return jdbc.query("SELECT created_at FROM outbox ORDER BY id",
				(rs, i) -> rs.getObject("created_at", OffsetDateTime.class).toInstant());
	}

	@Test
	void relayOnce_publishesInIdOrderAndMarksPublished() {
		List<Long> ids = insertRows(3);
		List<Instant> expectedOccurredAt = persistedCreatedAtInOrder();
		FakePublisher publisher = new FakePublisher();
		OutboxRelay relay = new OutboxRelay(jdbc, tx, publisher, 100);

		assertThat(relay.relayOnce()).isEqualTo(3);

		assertThat(publisher.published).containsExactlyElementsOf(ids);
		assertThat(publisher.messages)
				.extracting(OutboxMessage::occurredAt)
				.doesNotContainNull()
				.containsExactlyElementsOf(expectedOccurredAt);
		assertThat(unpublishedCount()).isZero();
	}

	@Test
	void relayOnce_stopsAtFirstFailureAndRetriesSameRowNext() {
		List<Long> ids = insertRows(3);
		List<Instant> expectedOccurredAt = persistedCreatedAtInOrder();
		FakePublisher publisher = new FakePublisher();
		publisher.failOnceOnId = ids.get(1);
		OutboxRelay relay = new OutboxRelay(jdbc, tx, publisher, 100);

		assertThat(relay.relayOnce()).isEqualTo(1);
		assertThat(publisher.published).containsExactly(ids.get(0));
		assertThat(unpublishedCount()).isEqualTo(2);

		assertThat(relay.relayOnce()).isEqualTo(2);
		assertThat(publisher.published).containsExactlyElementsOf(ids);
		assertThat(publisher.messages)
				.extracting(OutboxMessage::occurredAt)
				.doesNotContainNull()
				.containsExactlyElementsOf(expectedOccurredAt);
		assertThat(unpublishedCount()).isZero();
	}

	@Test
	void relayOnce_respectsBatchSize() {
		insertRows(5);
		OutboxRelay relay = new OutboxRelay(jdbc, tx, new FakePublisher(), 2);

		assertThat(relay.relayOnce()).isEqualTo(2);
		assertThat(unpublishedCount()).isEqualTo(3);
	}

	@Test
	void relayOnce_returnsZeroWhenNothingPending() {
		OutboxRelay relay = new OutboxRelay(jdbc, tx, new FakePublisher(), 100);

		assertThat(relay.relayOnce()).isZero();
	}

	@Test
	@SuppressWarnings("unchecked")
	void relayCommitsEarlierRowsWhenLaterRowThrowsSynchronousKafkaException() {
		List<Long> ids = insertRows(2);
		KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
		when(kafkaTemplate.send(any(ProducerRecord.class)))
				.thenReturn(CompletableFuture.completedFuture(mock(SendResult.class)))
				.thenThrow(new KafkaException("metadata timeout"));
		OutboxRelay relay = new OutboxRelay(jdbc, tx, new KafkaOutboxPublisher(kafkaTemplate), 100);

		assertThat(relay.relayOnce()).isEqualTo(1);
		OffsetDateTime firstPublishedAt = jdbc.queryForObject(
				"SELECT published_at FROM outbox WHERE id = ?", OffsetDateTime.class, ids.get(0));
		OffsetDateTime secondPublishedAt = jdbc.queryForObject(
				"SELECT published_at FROM outbox WHERE id = ?", OffsetDateTime.class, ids.get(1));
		assertThat(firstPublishedAt).isNotNull();
		assertThat(secondPublishedAt).isNull();
	}

	@Test
	@SuppressWarnings("unchecked")
	void recordsPublishedAndFailedCountersInMeterRegistry() {
		List<Long> ids = insertRows(2);
		FakePublisher publisher = new FakePublisher();
		publisher.failOnceOnId = ids.get(1);

		io.micrometer.core.instrument.simple.SimpleMeterRegistry registry =
				new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
		org.springframework.beans.factory.ObjectProvider<io.micrometer.core.instrument.MeterRegistry> provider =
				mock(org.springframework.beans.factory.ObjectProvider.class);
		when(provider.getIfAvailable(any())).thenReturn(registry);

		OutboxRelay relay = new OutboxRelay(jdbc, tx, publisher, 100, provider);
		assertThat(relay.relayOnce()).isEqualTo(1);
		assertThat(registry.get("mini_banking.outbox.published").counter().count()).isEqualTo(1.0);
		assertThat(registry.get("mini_banking.outbox.publish_failed").counter().count()).isEqualTo(1.0);
	}

	@Test
	void cleanupPublishedDeletesOnlyExpiredPublishedRowsUpToBatchSize() {
		List<Long> ids = insertRows(4);
		jdbc.update("UPDATE outbox SET published_at = now() - interval '10 days' WHERE id IN (?, ?)",
				ids.get(0), ids.get(1));
		jdbc.update("UPDATE outbox SET published_at = now() - interval '2 days' WHERE id = ?", ids.get(2));
		// ids.get(3) remains unpublished (published_at IS NULL)

		OutboxRelay relay = new OutboxRelay(jdbc, tx, new FakePublisher(), 100);
		int deletedBatch1 = relay.cleanupPublished(7, 1);
		assertThat(deletedBatch1).isEqualTo(1);

		int deletedBatch2 = relay.cleanupPublished(7, 10);
		assertThat(deletedBatch2).isEqualTo(1);

		List<Long> remainingIds = jdbc.queryForList("SELECT id FROM outbox ORDER BY id", Long.class);
		assertThat(remainingIds).containsExactly(ids.get(2), ids.get(3));
	}

	@Test
	void concurrentRelayInstancesSerializeViaAdvisoryLockPreservingOrder() throws Exception {
		List<Long> ids = insertRows(2);
		List<Long> publishedOrder = Collections.synchronizedList(new ArrayList<>());
		CountDownLatch firstRowPublishing = new CountDownLatch(1);
		CountDownLatch releaseFirstRow = new CountDownLatch(1);

		OutboxPublisher blockingPublisher = message -> {
			if (message.id() == ids.get(0)) {
				firstRowPublishing.countDown();
				try {
					if (!releaseFirstRow.await(10, TimeUnit.SECONDS)) {
						throw new AssertionError("Timed out waiting to release first outbox row");
					}
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new AssertionError(e);
				}
			}
			publishedOrder.add(message.id());
		};

		// Batch size 1 leaves row 2 unlocked at row level; only the advisory lock prevents replica 2 from
		// publishing row 2 ahead of row 1.
		OutboxRelay replica1 = new OutboxRelay(jdbc, tx, blockingPublisher, 1);
		OutboxRelay replica2 = new OutboxRelay(jdbc, tx, message -> publishedOrder.add(message.id()), 10);

		ExecutorService pool = Executors.newFixedThreadPool(2);
		try {
			Future<Integer> replica1Future = pool.submit(replica1::relayOnce);
			assertThat(firstRowPublishing.await(10, TimeUnit.SECONDS)).isTrue();

			Future<Integer> replica2WhileLocked = pool.submit(replica2::relayOnce);
			assertThat(replica2WhileLocked.get(10, TimeUnit.SECONDS)).isZero();

			releaseFirstRow.countDown();
			assertThat(replica1Future.get(10, TimeUnit.SECONDS)).isEqualTo(1);
			assertThat(replica2.relayOnce()).isEqualTo(1);
		} finally {
			releaseFirstRow.countDown();
			pool.shutdownNow();
		}

		assertThat(publishedOrder).containsExactlyElementsOf(ids);
		assertThat(unpublishedCount()).isZero();
	}
}
