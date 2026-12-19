package com.lakeserl.mini_banking.ledger.api;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigInteger;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.lakeserl.mini_banking.ledger.application.AccountingCalendarService;
import com.lakeserl.mini_banking.ledger.application.AccountingPeriodRepository;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.application.ReversalService;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.DuplicateReversalException;
import com.lakeserl.mini_banking.ledger.projection.LedgerProjector;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.shared.api.ApiExceptionHandler;
import com.lakeserl.mini_banking.shared.idempotency.IdempotencyService;
import com.lakeserl.mini_banking.shared.security.SecurityConfig;

@WebMvcTest(controllers = AdminGlController.class)
@Import({ SecurityConfig.class, ApiExceptionHandler.class, AdminGlControllerWebTest.TestClockConfig.class })
class AdminGlControllerWebTest {

	private static final Instant FIXED_NOW = Instant.parse("2026-12-15T04:00:00Z");

	@TestConfiguration
	static class TestClockConfig {
		@Bean
		Clock clock() {
			return Clock.fixed(FIXED_NOW, ZoneOffset.UTC);
		}
	}

	@Autowired
	MockMvc mockMvc;

	@MockitoBean
	GlAdminQueryRepository glAdminQuery;

	@MockitoBean
	LedgerQueryRepository ledgerQuery;

	@MockitoBean
	AccountingPeriodRepository periodRepository;

	@MockitoBean
	AccountingCalendarService calendarService;

	@MockitoBean
	ReversalService reversalService;

	@MockitoBean
	LedgerProjector ledgerProjector;

	@MockitoBean
	IdempotencyService idempotencyService;

	@MockitoBean
	JwtDecoder jwtDecoder;

	@Test
	void nonAdminUserReceives403AcrossAllAdminGlEndpoints() throws Exception {
		UUID id = UUID.randomUUID();
		var userJwt = jwt().jwt(j -> j.subject(UUID.randomUUID().toString()))
				.authorities(new SimpleGrantedAuthority("ROLE_USER"));

		mockMvc.perform(get("/api/admin/gl/accounts").with(userJwt)).andExpect(status().isForbidden());
		mockMvc.perform(get("/api/admin/gl/trial-balance").with(userJwt)).andExpect(status().isForbidden());
		mockMvc.perform(get("/api/admin/gl/journals").with(userJwt)).andExpect(status().isForbidden());
		mockMvc.perform(get("/api/admin/gl/journals/{id}", id).with(userJwt)).andExpect(status().isForbidden());
		mockMvc.perform(post("/api/admin/gl/journals/{id}/reverse", id).with(userJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"reason\":\"fix\"}"))
				.andExpect(status().isForbidden());
		mockMvc.perform(get("/api/admin/gl/periods").with(userJwt)).andExpect(status().isForbidden());
		mockMvc.perform(post("/api/admin/gl/periods").with(userJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"periodCode\":\"2028-01\"}"))
				.andExpect(status().isForbidden());
		mockMvc.perform(post("/api/admin/gl/periods/2026-01/close").with(userJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"targetStatus\":\"CLOSED\"}"))
				.andExpect(status().isForbidden());
	}

	@Test
	void adminCanQueryAccountsTrialBalanceJournalsReverseAndManagePeriods() throws Exception {
		var adminJwt = jwt().jwt(j -> j.subject("admin-ops-1"))
				.authorities(new SimpleGrantedAuthority("ROLE_ADMIN"));

		when(glAdminQuery.findAllAccounts()).thenReturn(List.of(
				new GlAdminQueryRepository.GlAccountRow("2010", "Customer Wallet Deposits", "LIABILITY",
						"CREDIT", "2000", true, true, null, "ACTIVE", "Control")));
		mockMvc.perform(get("/api/admin/gl/accounts").with(adminJwt))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0].accountCode").value("2010"))
				.andExpect(jsonPath("$[0].controlAccount").value(true));

		when(calendarService.todayInCalendar(anyString(), eq(FIXED_NOW))).thenReturn(LocalDate.of(2026, 12, 15));
		when(ledgerQuery.getTrialBalance(LocalDate.of(2026, 12, 15))).thenReturn(List.of(
				new LedgerQueryRepository.TrialBalanceRow("1010", "Cash", "ASSET", "DEBIT", "VND",
						BigInteger.valueOf(1000L), BigInteger.ZERO, BigInteger.valueOf(1000L))));
		mockMvc.perform(get("/api/admin/gl/trial-balance").with(adminJwt))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$[0].accountCode").value("1010"))
				.andExpect(jsonPath("$[0].netBalance").value(1000));

		UUID jId = UUID.randomUUID();
		UUID revId = UUID.randomUUID();
		when(reversalService.reverseJournal(eq(jId), any(UUID.class), eq("wrong code"), eq("admin-ops-1"), eq(FIXED_NOW)))
				.thenReturn(new JournalPostingService.PostedJournal(revId, 42L,
						LocalDate.of(2026, 12, 15), LocalDate.of(2026, 12, 15), "2026-12"));
		mockMvc.perform(post("/api/admin/gl/journals/{id}/reverse", jId).with(adminJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"reason\":\"wrong code\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.journalId").value(revId.toString()));

		UUID dupId = UUID.randomUUID();
		when(reversalService.reverseJournal(eq(dupId), any(UUID.class), eq("again"), eq("admin-ops-1"), eq(FIXED_NOW)))
				.thenThrow(new DuplicateReversalException(dupId));
		mockMvc.perform(post("/api/admin/gl/journals/{id}/reverse", dupId).with(adminJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"reason\":\"again\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error").value("DUPLICATE_REVERSAL"));

		AccountingPeriod open2028 = new AccountingPeriod("2028-01", LocalDate.of(2028, 1, 1), LocalDate.of(2028, 1, 31),
				AccountingPeriod.Status.OPEN, null, null, "annual rollover");
		when(periodRepository.openPeriod("2028-01", "annual rollover")).thenReturn(open2028);
		mockMvc.perform(post("/api/admin/gl/periods").with(adminJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"periodCode\":\"2028-01\",\"notes\":\"annual rollover\"}"))
				.andExpect(status().isCreated())
				.andExpect(jsonPath("$.periodCode").value("2028-01"));

		// Pre-close blocker rejects CLOSED with 409 unless force=true + non-blank notes
		AccountingPeriod feb = new AccountingPeriod("2026-02", LocalDate.of(2026, 2, 1), LocalDate.of(2026, 2, 28),
				AccountingPeriod.Status.OPEN, null, null, null);
		when(periodRepository.findByCode("2026-02")).thenReturn(Optional.of(feb));
		when(ledgerProjector.consumerGroup()).thenReturn(LedgerProjector.DEFAULT_CONSUMER_GROUP);
		when(glAdminQuery.inspectPeriodCloseBlockers(feb, LedgerProjector.DEFAULT_CONSUMER_GROUP))
				.thenReturn(new GlAdminQueryRepository.PeriodCloseBlockerSummary(2L, 0L, 0L));

		mockMvc.perform(post("/api/admin/gl/periods/2026-02/close").with(adminJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"targetStatus\":\"CLOSED\",\"force\":false}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error").value("PERIOD_CLOSE_BLOCKED"));

		mockMvc.perform(post("/api/admin/gl/periods/2026-02/close").with(adminJwt)
						.contentType(MediaType.APPLICATION_JSON)
						.content("{\"targetStatus\":\"CLOSED\",\"force\":true,\"notes\":\"   \"}"))
				.andExpect(status().isBadRequest());

		when(glAdminQuery.findJournals(isNull(), isNull(), isNull(), anyInt())).thenReturn(List.of());
		mockMvc.perform(get("/api/admin/gl/journals").with(adminJwt))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.hasMore").value(false));
	}
}
