package com.lakeserl.mini_banking.ledger.projection;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.DomainEvent;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.wallet.domain.events.WalletCredited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletDebited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletLocked;
import com.lakeserl.mini_banking.wallet.domain.events.WalletOpened;

class LedgerProjectorUnitTest {

	private static final Instant OCCURRED_AT = Instant.parse("2026-11-19T10:30:00Z");

	private JdbcTemplate jdbc;
	private JournalPostingService postingService;
	private RecordingTransactionManager txManager;
	private TransactionTemplate tx;
	private LedgerProjector projector;
	private LedgerQueryRepository query;

	@BeforeEach
	void setUp() {
		jdbc = mock(JdbcTemplate.class);
		postingService = mock(JournalPostingService.class);
		txManager = new RecordingTransactionManager();
		tx = new TransactionTemplate(txManager);
		projector = new LedgerProjector(jdbc, tx, postingService);
		query = new LedgerQueryRepository(jdbc);
		when(postingService.postEventJournal(any())).thenAnswer(inv -> {
			JournalEntryRequest req = inv.getArgument(0);
			return Optional.of(new JournalPostingService.PostedJournal(
					req.journalId(), 1L, LocalDate.of(2026, 11, 19), LocalDate.of(2026, 11, 19), "2026-11"));
		});
	}

	@Test
	void constructorValidatesArgumentsAndDefaultsConsumerGroup() {
		assertThat(LedgerProjector.DEFAULT_CONSUMER_GROUP).isEqualTo("ledger-projector");
		assertThat(new LedgerProjector(jdbc, tx, postingService, "a".repeat(50))).isNotNull();
		assertThatThrownBy(() -> new LedgerProjector(null, tx, postingService)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new LedgerProjector(jdbc, null, postingService)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new LedgerProjector(jdbc, tx, null)).isInstanceOf(NullPointerException.class);
		assertThatThrownBy(() -> new LedgerProjector(jdbc, tx, postingService, "   ")).isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> new LedgerProjector(jdbc, tx, postingService, "a".repeat(51)))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessageContaining("50");
		assertThatThrownBy(() -> new LedgerQueryRepository(null)).isInstanceOf(NullPointerException.class);
	}

	@Test
	void projectDepositPostsBalancedJournalWith1010DebitAnd2010Credit() {
		UUID eventId = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		UUID txId = UUID.randomUUID();
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), eq(eventId))).thenReturn(1);

		boolean applied = projector.project(
				eventId,
				new WalletCredited(walletId, Money.vnd(500_000L), txId, "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT);

		assertThat(applied).isTrue();
		assertThat(txManager.commitCount).isEqualTo(1);

		ArgumentCaptor<JournalEntryRequest> reqCaptor = ArgumentCaptor.forClass(JournalEntryRequest.class);
		InOrder order = inOrder(jdbc, postingService);
		order.verify(postingService).acquireSharedRebuildLock();
		order.verify(jdbc).update(contains("ON CONFLICT (consumer_group, event_id) DO NOTHING"), eq("ledger-projector"), eq(eventId));
		order.verify(postingService).postEventJournal(reqCaptor.capture());

		JournalEntryRequest req = reqCaptor.getValue();
		assertThat(req.journalId()).isEqualTo(eventId);
		assertThat(req.sourceEventId()).isEqualTo(eventId);
		assertThat(req.transactionId()).isEqualTo(txId);
		assertThat(req.entryCategory()).isEqualTo(EntryCategory.DEPOSIT);
		assertThat(req.currency()).isEqualTo(Currency.VND);
		assertThat(req.lines()).containsExactly(
				new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.DEBIT, 500_000L),
				new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId.toString(), EntryType.CREDIT, 500_000L));
	}

	@Test
	void projectClassifiesCompensationWithdrawalTransferAndSupportsMultiCurrency() {
		UUID walletId = UUID.randomUUID();
		UUID txId = UUID.randomUUID();
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), any(UUID.class))).thenReturn(1);

		// Compensation credit (KWD 3-decimal minor units)
		projector.project(
				UUID.randomUUID(),
				new WalletCredited(walletId, Money.ofMinor(12_345L, Currency.KWD), txId,
						"BANK_SETTLEMENT", AccountType.SETTLEMENT, Boolean.TRUE),
				OCCURRED_AT);
		// Withdrawal debit (USD)
		projector.project(
				UUID.randomUUID(),
				new WalletDebited(walletId, Money.ofMinor(2500L, Currency.USD), txId,
						"BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT);
		// Transfer credit
		projector.project(
				UUID.randomUUID(),
				new WalletCredited(walletId, Money.vnd(75_000L), txId,
						"TRANSFER_CLEARING", AccountType.CLEARING),
				OCCURRED_AT);

		ArgumentCaptor<JournalEntryRequest> captor = ArgumentCaptor.forClass(JournalEntryRequest.class);
		verify(postingService, org.mockito.Mockito.times(3)).postEventJournal(captor.capture());
		List<JournalEntryRequest> posted = captor.getAllValues();

		assertThat(posted.get(0).entryCategory()).isEqualTo(EntryCategory.COMPENSATION);
		assertThat(posted.get(0).currency()).isEqualTo(Currency.KWD);

		assertThat(posted.get(1).entryCategory()).isEqualTo(EntryCategory.WITHDRAWAL);
		assertThat(posted.get(1).currency()).isEqualTo(Currency.USD);
		assertThat(posted.get(1).lines()).containsExactly(
				new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId.toString(), EntryType.DEBIT, 2500L),
				new JournalLineSpec(ChartOfAccounts.CASH_SETTLEMENT, AccountType.SETTLEMENT, "BANK_SETTLEMENT", EntryType.CREDIT, 2500L));

		assertThat(posted.get(2).entryCategory()).isEqualTo(EntryCategory.TRANSFER);
		assertThat(posted.get(2).lines()).containsExactly(
				new JournalLineSpec(ChartOfAccounts.TRANSFER_CLEARING, AccountType.CLEARING, "TRANSFER_CLEARING", EntryType.DEBIT, 75_000L),
				new JournalLineSpec(ChartOfAccounts.CUSTOMER_WALLETS, AccountType.USER_WALLET, walletId.toString(), EntryType.CREDIT, 75_000L));
	}

	@Test
	void projectDuplicateEventAndLifecycleEventsSkipJournalPosting() {
		UUID dupId = UUID.randomUUID();
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), eq(dupId))).thenReturn(0);
		assertThat(projector.project(
				dupId,
				new WalletCredited(UUID.randomUUID(), Money.vnd(10_000L), UUID.randomUUID(),
						"BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isFalse();

		UUID openId = UUID.randomUUID();
		UUID lockId = UUID.randomUUID();
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), eq(openId))).thenReturn(1);
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), eq(lockId))).thenReturn(1);

		assertThat(projector.project(openId, new WalletOpened(UUID.randomUUID(), UUID.randomUUID(), Currency.VND), OCCURRED_AT)).isTrue();
		assertThat(projector.project(lockId, new WalletLocked(UUID.randomUUID(), "review"), OCCURRED_AT)).isTrue();
		verify(postingService, never()).postEventJournal(any());
	}

	@Test
	void projectRejectsInvalidEventsBeforeOpeningTransactionAndRollsBackOnPostingFailure() {
		record UnsupportedEvent(UUID id) implements DomainEvent {
		}
		assertThatThrownBy(() -> projector.project(UUID.randomUUID(), new UnsupportedEvent(UUID.randomUUID()), OCCURRED_AT))
				.isInstanceOf(IllegalArgumentException.class);
		assertThatThrownBy(() -> projector.project(
				UUID.randomUUID(),
				new WalletCredited(UUID.randomUUID(), Money.vnd(0L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isInstanceOf(IllegalArgumentException.class);
		assertThat(txManager.commitCount).isZero();
		verifyNoInteractions(jdbc, postingService);

		UUID eventId = UUID.randomUUID();
		when(jdbc.update(contains("processed_events"), eq("ledger-projector"), eq(eventId))).thenReturn(1);
		org.mockito.Mockito.doThrow(new IllegalStateException("db down"))
				.when(postingService).postEventJournal(any());

		assertThatThrownBy(() -> projector.project(
				eventId,
				new WalletCredited(UUID.randomUUID(), Money.vnd(50_000L), UUID.randomUUID(), "BANK_SETTLEMENT", AccountType.SETTLEMENT),
				OCCURRED_AT)).isInstanceOf(IllegalStateException.class);
		assertThat(txManager.rollbackCount).isEqualTo(1);
	}

	@SuppressWarnings("unchecked")
	@Test
	void queryRepositoryQueriesJournalLinesWithCoalesceAndBigDecimal() throws Exception {
		ArgumentCaptor<String> totalSql = ArgumentCaptor.forClass(String.class);
		when(jdbc.queryForObject(totalSql.capture(), eq(BigDecimal.class)))
				.thenReturn(null)
				.thenReturn(BigDecimal.valueOf(12_345L));
		assertThat(query.totalDebitMinusCredit()).isZero();
		assertThat(query.totalDebitMinusCredit()).isEqualTo(12_345L);
		assertThat(totalSql.getValue()).contains("FROM journal_lines");

		UUID txId = UUID.randomUUID();
		ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
		ArgumentCaptor<RowMapper<UUID>> mapperCaptor = ArgumentCaptor.forClass(RowMapper.class);
		when(jdbc.query(sqlCaptor.capture(), mapperCaptor.capture())).thenReturn(List.of(txId));
		assertThat(query.unbalancedTransactions()).containsExactly(txId);
		assertThat(sqlCaptor.getValue()).contains("FROM journal_lines");

		ResultSet rs = mock(ResultSet.class);
		when(rs.getObject("transaction_id", UUID.class)).thenReturn(txId);
		assertThat(mapperCaptor.getValue().mapRow(rs, 0)).isEqualTo(txId);
	}

	@Test
	void springContextWiresLedgerProjectorWithConfiguredConsumerGroup() {
		JdbcTemplate customJdbc = mock(JdbcTemplate.class);
		JournalPostingService mockPosting = mock(JournalPostingService.class);
		UUID customEventId = UUID.randomUUID();
		when(customJdbc.update(contains("processed_events"), eq("ledger-custom-group"), eq(customEventId))).thenReturn(1);

		new ApplicationContextRunner()
				.withPropertyValues("ledger.consumer.group-id=ledger-custom-group")
				.withBean(JdbcTemplate.class, () -> customJdbc)
				.withBean(TransactionTemplate.class, () -> new TransactionTemplate(new RecordingTransactionManager()))
				.withBean(JournalPostingService.class, () -> mockPosting)
				.withUserConfiguration(LedgerProjector.class, LedgerQueryRepository.class)
				.run(context -> {
					assertThat(context).hasSingleBean(LedgerProjector.class);
					assertThat(context.getBean(LedgerProjector.class).consumerGroup()).isEqualTo("ledger-custom-group");
					assertThat(context.getBean(LedgerProjector.class).project(
							customEventId,
							new WalletOpened(UUID.randomUUID(), UUID.randomUUID(), Currency.VND),
							OCCURRED_AT)).isTrue();
				});
	}

	private static final class RecordingTransactionManager implements PlatformTransactionManager {
		int commitCount = 0;
		int rollbackCount = 0;

		@Override
		public TransactionStatus getTransaction(TransactionDefinition definition) {
			return new SimpleTransactionStatus();
		}

		@Override
		public void commit(TransactionStatus status) {
			commitCount++;
		}

		@Override
		public void rollback(TransactionStatus status) {
			rollbackCount++;
		}
	}
}
