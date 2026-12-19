package com.lakeserl.mini_banking.ledger.projection;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.lakeserl.mini_banking.ledger.application.ChartOfAccounts;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.domain.EntryCategory;
import com.lakeserl.mini_banking.ledger.domain.EntryType;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest;
import com.lakeserl.mini_banking.ledger.domain.JournalLineSpec;
import com.lakeserl.mini_banking.shared.domain.AccountType;
import com.lakeserl.mini_banking.shared.domain.DomainEvent;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.wallet.domain.events.WalletCredited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletDebited;
import com.lakeserl.mini_banking.wallet.domain.events.WalletLocked;
import com.lakeserl.mini_banking.wallet.domain.events.WalletOpened;

/**
 * Idempotent double-entry projector transforming wallet domain events into immutable
 * General Ledger journals via {@link JournalPostingService} atomically with {@code processed_events}.
 */
@Service
public class LedgerProjector {

	public static final String DEFAULT_CONSUMER_GROUP = "ledger-projector";
	public static final int MAX_CONSUMER_GROUP_LENGTH = 50;

	private static final String INSERT_PROCESSED_EVENT_SQL = """
			INSERT INTO processed_events (consumer_group, event_id, processed_at)
			VALUES (?, ?, now())
			ON CONFLICT (consumer_group, event_id) DO NOTHING
			""";

	private final JdbcTemplate jdbc;
	private final TransactionTemplate tx;
	private final JournalPostingService journalPostingService;
	private final String consumerGroup;

	@Autowired
	public LedgerProjector(
			JdbcTemplate jdbc,
			TransactionTemplate tx,
			JournalPostingService journalPostingService,
			@Value("${ledger.consumer.group-id:" + DEFAULT_CONSUMER_GROUP + "}") String consumerGroup) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
		this.tx = Objects.requireNonNull(tx, "tx");
		this.journalPostingService = Objects.requireNonNull(journalPostingService, "journalPostingService");
		Objects.requireNonNull(consumerGroup, "consumerGroup");
		if (consumerGroup.isBlank()) {
			throw new IllegalArgumentException("consumerGroup must not be blank");
		}
		if (consumerGroup.length() > MAX_CONSUMER_GROUP_LENGTH) {
			throw new IllegalArgumentException(
					"consumerGroup length must be <= " + MAX_CONSUMER_GROUP_LENGTH + ", got " + consumerGroup.length());
		}
		this.consumerGroup = consumerGroup;
	}

	public LedgerProjector(JdbcTemplate jdbc, TransactionTemplate tx, JournalPostingService journalPostingService) {
		this(jdbc, tx, journalPostingService, DEFAULT_CONSUMER_GROUP);
	}

	public String consumerGroup() {
		return consumerGroup;
	}

	/**
	 * Applies a single domain event to the General Ledger atomically with {@code processed_events}.
	 *
	 * @return {@code true} if newly applied; {@code false} if already processed for this consumer group.
	 */
	public boolean project(UUID eventId, DomainEvent event, Instant occurredAt) {
		Objects.requireNonNull(eventId, "eventId");
		Objects.requireNonNull(event, "event");
		Objects.requireNonNull(occurredAt, "occurredAt");
		validateEvent(event);

		Boolean applied = tx.execute(status -> {
			journalPostingService.acquireSharedRebuildLock();
			int inserted = jdbc.update(INSERT_PROCESSED_EVENT_SQL, consumerGroup, eventId);
			if (inserted == 0) {
				return false;
			}

			switch (event) {
				case WalletCredited e -> {
					var counterpart = ChartOfAccounts.resolveLineAccount(
							e.counterpartAccountType(), e.counterpartAccountId());
					var walletAccount = ChartOfAccounts.resolveLineAccount(
							AccountType.USER_WALLET, e.walletId().toString());
					EntryCategory category = classifyCreditCategory(e);

					JournalEntryRequest request = new JournalEntryRequest(
							eventId,
							e.transactionId(),
							eventId,
							WalletCredited.class.getSimpleName(),
							category,
							e.amount().currency(),
							occurredAt,
							null,
							category.name() + " wallet credit",
							"SYSTEM",
							null,
							null,
							List.of(
									new JournalLineSpec(
											counterpart.glAccountCode(),
											counterpart.subledgerAccountType(),
											counterpart.subledgerAccountId(),
											EntryType.DEBIT,
											e.amount().amount()),
									new JournalLineSpec(
											walletAccount.glAccountCode(),
											walletAccount.subledgerAccountType(),
											walletAccount.subledgerAccountId(),
											EntryType.CREDIT,
											e.amount().amount())));
					journalPostingService.postEventJournal(request);
				}
				case WalletDebited e -> {
					var walletAccount = ChartOfAccounts.resolveLineAccount(
							AccountType.USER_WALLET, e.walletId().toString());
					var counterpart = ChartOfAccounts.resolveLineAccount(
							e.counterpartAccountType(), e.counterpartAccountId());
					EntryCategory category = classifyDebitCategory(e);

					JournalEntryRequest request = new JournalEntryRequest(
							eventId,
							e.transactionId(),
							eventId,
							WalletDebited.class.getSimpleName(),
							category,
							e.amount().currency(),
							occurredAt,
							null,
							category.name() + " wallet debit",
							"SYSTEM",
							null,
							null,
							List.of(
									new JournalLineSpec(
											walletAccount.glAccountCode(),
											walletAccount.subledgerAccountType(),
											walletAccount.subledgerAccountId(),
											EntryType.DEBIT,
											e.amount().amount()),
									new JournalLineSpec(
											counterpart.glAccountCode(),
											counterpart.subledgerAccountType(),
											counterpart.subledgerAccountId(),
											EntryType.CREDIT,
											e.amount().amount())));
					journalPostingService.postEventJournal(request);
				}
				case WalletOpened ignored -> {
				}
				case WalletLocked ignored -> {
				}
				default -> throw new IllegalArgumentException(
						"Unsupported ledger event: " + event.getClass().getName());
			}
			return true;
		});
		return Boolean.TRUE.equals(applied);
	}

	private static EntryCategory classifyCreditCategory(WalletCredited e) {
		if (Boolean.TRUE.equals(e.compensation())) {
			return EntryCategory.COMPENSATION;
		}
		return switch (e.counterpartAccountType()) {
			case CLEARING -> EntryCategory.TRANSFER;
			case SETTLEMENT -> EntryCategory.DEPOSIT;
			case INTEREST_EXPENSE -> EntryCategory.INTEREST;
			default -> EntryCategory.ADJUSTMENT;
		};
	}

	private static EntryCategory classifyDebitCategory(WalletDebited e) {
		return switch (e.counterpartAccountType()) {
			case CLEARING -> EntryCategory.TRANSFER;
			case SETTLEMENT -> EntryCategory.WITHDRAWAL;
			case FEE_INCOME -> EntryCategory.FEE;
			default -> EntryCategory.ADJUSTMENT;
		};
	}

	private static void validateEvent(DomainEvent event) {
		switch (event) {
			case WalletCredited e -> validateMovement(e.walletId(), e.amount(), e.transactionId(),
					e.counterpartAccountId(), e.counterpartAccountType());
			case WalletDebited e -> validateMovement(e.walletId(), e.amount(), e.transactionId(),
					e.counterpartAccountId(), e.counterpartAccountType());
			case WalletOpened ignored -> {
			}
			case WalletLocked ignored -> {
			}
			default -> throw new IllegalArgumentException(
					"Unsupported ledger event: " + event.getClass().getName());
		}
	}

	private static void validateMovement(UUID walletId, Money amount, UUID transactionId,
			String counterpartAccountId, AccountType counterpartAccountType) {
		if (walletId == null) {
			throw new IllegalArgumentException("walletId must not be null");
		}
		if (transactionId == null) {
			throw new IllegalArgumentException("transactionId must not be null");
		}
		if (amount == null) {
			throw new IllegalArgumentException("amount must not be null");
		}
		if (!amount.isPositive()) {
			throw new IllegalArgumentException("Ledger amount must be strictly positive, got: " + amount.amount());
		}
		if (counterpartAccountId == null || counterpartAccountId.isBlank()) {
			throw new IllegalArgumentException("counterpartAccountId must not be blank");
		}
		if (counterpartAccountType == null) {
			throw new IllegalArgumentException("counterpartAccountType must not be null");
		}
	}
}
