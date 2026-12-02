package com.lakeserl.mini_banking.query.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class QueryRepositoryUnitTest {

	@Test
	@SuppressWarnings("unchecked")
	void findBalancesByOwnerQueriesByOwnerIdOrderedDeterministicallyAndRejectsNull() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		QueryRepository repo = new QueryRepository(jdbc);
		UUID ownerId = UUID.randomUUID();

		when(jdbc.query(anyString(), any(RowMapper.class), eq(ownerId))).thenReturn(List.of());

		assertThat(repo.findBalancesByOwner(ownerId)).isEmpty();
		ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
		verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(ownerId));
		assertThat(sql.getValue())
				.contains("FROM wallet_balances")
				.contains("WHERE owner_id = ?")
				.contains("ORDER BY currency ASC, wallet_id ASC");

		assertThatThrownBy(() -> repo.findBalancesByOwner(null))
				.isInstanceOf(NullPointerException.class);
	}

	@Test
	@SuppressWarnings("unchecked")
	void keysetSweepQueriesUseCompositeTuplePredicateAndValidateArguments() {
		JdbcTemplate jdbc = mock(JdbcTemplate.class);
		QueryRepository repo = new QueryRepository(jdbc);
		Instant cutoff = Instant.parse("2026-12-01T00:00:00Z");
		Instant from = Instant.parse("2026-11-24T00:00:00Z");
		Instant cursorTs = Instant.parse("2026-11-29T12:00:00Z");
		OffsetDateTime cutoffOdt = OffsetDateTime.ofInstant(cutoff, ZoneOffset.UTC);
		OffsetDateTime fromOdt = OffsetDateTime.ofInstant(from, ZoneOffset.UTC);
		OffsetDateTime cursorOdt = OffsetDateTime.ofInstant(cursorTs, ZoneOffset.UTC);

		when(jdbc.query(anyString(), any(RowMapper.class), eq(cutoffOdt), eq(cursorOdt), eq(42L), eq(100)))
				.thenReturn(List.of());
		assertThat(repo.findStalePendingDepositsAfter(cutoff, cursorTs, 42L, 100)).isEmpty();
		ArgumentCaptor<String> depositSql = ArgumentCaptor.forClass(String.class);
		verify(jdbc).query(depositSql.capture(), any(RowMapper.class), eq(cutoffOdt), eq(cursorOdt), eq(42L), eq(100));
		assertThat(depositSql.getValue())
				.contains("tx_type = 'DEPOSIT'")
				.contains("status = 'PENDING'")
				.contains("AND (occurred_at, id) > (?, ?)")
				.contains("ORDER BY occurred_at ASC, id ASC");

		JdbcTemplate jdbc2 = mock(JdbcTemplate.class);
		QueryRepository repo2 = new QueryRepository(jdbc2);
		when(jdbc2.query(anyString(), any(RowMapper.class), eq(cutoffOdt), eq(cursorOdt), eq(43L), eq(100)))
				.thenReturn(List.of());
		assertThat(repo2.findStalePendingWithdrawalsAfter(cutoff, cursorTs, 43L, 100)).isEmpty();
		ArgumentCaptor<String> withdrawalSql = ArgumentCaptor.forClass(String.class);
		verify(jdbc2).query(withdrawalSql.capture(), any(RowMapper.class), eq(cutoffOdt), eq(cursorOdt), eq(43L),
				eq(100));
		assertThat(withdrawalSql.getValue())
				.contains("tx_type = 'WITHDRAWAL'")
				.contains("status = 'PENDING'")
				.contains("AND (occurred_at, id) > (?, ?)")
				.contains("ORDER BY occurred_at ASC, id ASC");

		JdbcTemplate jdbc3 = mock(JdbcTemplate.class);
		QueryRepository repo3 = new QueryRepository(jdbc3);
		when(jdbc3.query(anyString(), any(RowMapper.class), eq(fromOdt), eq(cutoffOdt), eq(cursorOdt), eq(44L),
				eq(100))).thenReturn(List.of());
		assertThat(repo3.findFailedWithdrawalsBetweenAfter(from, cutoff, cursorTs, 44L, 100)).isEmpty();
		ArgumentCaptor<String> failedSql = ArgumentCaptor.forClass(String.class);
		verify(jdbc3).query(failedSql.capture(), any(RowMapper.class), eq(fromOdt), eq(cutoffOdt), eq(cursorOdt),
				eq(44L), eq(100));
		assertThat(failedSql.getValue())
				.contains("tx_type = 'WITHDRAWAL'")
				.contains("status = 'FAILED'")
				.contains("AND (updated_at, id) > (?, ?)")
				.contains("ORDER BY updated_at ASC, id ASC");

		assertThatThrownBy(() -> repo.findStalePendingDepositsAfter(cutoff, cursorTs, 1L, 0))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> repo.findStalePendingWithdrawalsAfter(cutoff, cursorTs, 1L, -5))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> repo.findFailedWithdrawalsBetweenAfter(from, cutoff, cursorTs, 1L, 0))
				.isInstanceOf(IllegalArgumentException.class);
	}
}
