package com.lakeserl.mini_banking;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import com.lakeserl.mini_banking.shared.eventsourcing.EventSerializer;
import com.lakeserl.mini_banking.shared.eventsourcing.EventSourcingConfig;
import com.lakeserl.mini_banking.shared.eventsourcing.PostgresEventStore;
import com.lakeserl.mini_banking.shared.eventsourcing.PostgresSnapshotStore;

/**
 * JDBC slice against a real PostgreSQL (Testcontainers) with the event sourcing beans.
 * Not wrapped in a test transaction: tests need real commits, locks and unique-constraint failures.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@ContextConfiguration(initializers = PostgresContainerInitializer.class)
@TestPropertySource(properties = {
		"spring.datasource.hikari.maximum-pool-size=30" })
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({ EventSourcingConfig.class, EventSerializer.class, PostgresEventStore.class,
		PostgresSnapshotStore.class,
		com.lakeserl.mini_banking.wallet.infrastructure.WalletEventTypes.class,
		com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository.class,
		com.lakeserl.mini_banking.wallet.command.WalletCommandHandler.class,
		com.lakeserl.mini_banking.deposit.infrastructure.DepositEventTypes.class,
		com.lakeserl.mini_banking.deposit.infrastructure.DepositRepository.class,
		com.lakeserl.mini_banking.deposit.infrastructure.DepositBankReferenceStore.class,
		com.lakeserl.mini_banking.deposit.command.DepositCommandHandler.class,
		com.lakeserl.mini_banking.withdrawal.infrastructure.WithdrawalEventTypes.class,
		com.lakeserl.mini_banking.withdrawal.infrastructure.WithdrawalRepository.class,
		com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler.class,
		com.lakeserl.mini_banking.transfer.infrastructure.TransferEventTypes.class,
		com.lakeserl.mini_banking.transfer.infrastructure.TransferRepository.class,
		com.lakeserl.mini_banking.transfer.infrastructure.TransferSagaStateStore.class,
		com.lakeserl.mini_banking.transfer.saga.TransferSagaOrchestrator.class,
		com.lakeserl.mini_banking.mockbank.InMemoryMockBankGateway.class,
		com.lakeserl.mini_banking.ledger.application.CurrencyCatalogService.class,
		com.lakeserl.mini_banking.ledger.application.AccountingPeriodRepository.class,
		com.lakeserl.mini_banking.ledger.application.AccountingCalendarService.class,
		com.lakeserl.mini_banking.ledger.application.JournalPostingService.class,
		com.lakeserl.mini_banking.ledger.application.ReversalService.class,
		com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository.class,
		com.lakeserl.mini_banking.ledger.projection.LedgerProjector.class,
		com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.class,
		com.lakeserl.mini_banking.query.projection.BalanceProjector.class,
		com.lakeserl.mini_banking.query.projection.TransactionHistoryProjector.class,
		com.lakeserl.mini_banking.query.api.QueryRepository.class,
		com.lakeserl.mini_banking.query.rebuild.ProjectionRebuildService.class,
		com.lakeserl.mini_banking.reconciliation.ReconciliationIssueRepository.class,
		com.lakeserl.mini_banking.reconciliation.InternalReconciliationService.class,
		com.lakeserl.mini_banking.reconciliation.BankReconciliationService.class })
public @interface PostgresDataTest {
}
