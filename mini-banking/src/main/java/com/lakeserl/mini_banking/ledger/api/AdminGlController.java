package com.lakeserl.mini_banking.ledger.api;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.lakeserl.mini_banking.ledger.application.AccountingCalendarService;
import com.lakeserl.mini_banking.ledger.application.AccountingPeriodRepository;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository.GlAccountRow;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository.JournalDetail;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository.JournalHeaderRow;
import com.lakeserl.mini_banking.ledger.application.GlAdminQueryRepository.PeriodCloseBlockerSummary;
import com.lakeserl.mini_banking.ledger.application.JournalPostingService;
import com.lakeserl.mini_banking.ledger.application.ReversalService;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod;
import com.lakeserl.mini_banking.ledger.domain.JournalNotFoundException;
import com.lakeserl.mini_banking.ledger.projection.LedgerProjector;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository;
import com.lakeserl.mini_banking.ledger.projection.LedgerQueryRepository.TrialBalanceRow;

/** Administrative General Ledger inspection, reversal, and accounting-period management API. */
@RestController
@RequestMapping("/api/admin/gl")
public class AdminGlController {

	private static final Logger log = LoggerFactory.getLogger(AdminGlController.class);
	private static final int MAX_LIMIT = 100;

	public static class PeriodCloseBlockedException extends RuntimeException {
		private final String periodCode;

		public PeriodCloseBlockedException(String periodCode, String message) {
			super(message);
			this.periodCode = periodCode;
		}

		public String periodCode() {
			return periodCode;
		}
	}

	public record JournalPage(List<JournalHeaderRow> items, String nextCursor, boolean hasMore) {
	}

	public record ReverseJournalRequest(@NotBlank @Size(max = 500) String reason) {
	}

	public record OpenPeriodRequest(@NotBlank @Size(max = 7) String periodCode, @Size(max = 500) String notes) {
	}

	public record ClosePeriodRequest(
			@NotNull AccountingPeriod.Status targetStatus,
			boolean force,
			@Size(max = 500) String notes) {
	}

	private final GlAdminQueryRepository glAdminQuery;
	private final LedgerQueryRepository ledgerQuery;
	private final AccountingPeriodRepository periodRepository;
	private final AccountingCalendarService calendarService;
	private final ReversalService reversalService;
	private final LedgerProjector ledgerProjector;
	private final Clock clock;

	public AdminGlController(
			GlAdminQueryRepository glAdminQuery,
			LedgerQueryRepository ledgerQuery,
			AccountingPeriodRepository periodRepository,
			AccountingCalendarService calendarService,
			ReversalService reversalService,
			LedgerProjector ledgerProjector,
			Clock clock) {
		this.glAdminQuery = Objects.requireNonNull(glAdminQuery, "glAdminQuery");
		this.ledgerQuery = Objects.requireNonNull(ledgerQuery, "ledgerQuery");
		this.periodRepository = Objects.requireNonNull(periodRepository, "periodRepository");
		this.calendarService = Objects.requireNonNull(calendarService, "calendarService");
		this.reversalService = Objects.requireNonNull(reversalService, "reversalService");
		this.ledgerProjector = Objects.requireNonNull(ledgerProjector, "ledgerProjector");
		this.clock = Objects.requireNonNull(clock, "clock");
	}

	@GetMapping("/accounts")
	public List<GlAccountRow> listAccounts(@AuthenticationPrincipal Jwt jwt, Authentication authentication) {
		requireAdminActor(jwt, authentication);
		return glAdminQuery.findAllAccounts();
	}

	@GetMapping("/trial-balance")
	public List<TrialBalanceRow> getTrialBalance(
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate asOfDate,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		requireAdminActor(jwt, authentication);
		LocalDate effectiveDate = asOfDate != null
				? asOfDate
				: calendarService.todayInCalendar(AccountingCalendarService.DEFAULT_CALENDAR_CODE, clock.instant());
		return ledgerQuery.getTrialBalance(effectiveDate);
	}

	@GetMapping("/journals")
	public JournalPage listJournals(
			@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate bookingDate,
			@RequestParam(required = false) UUID transactionId,
			@RequestParam(required = false) String cursor,
			@RequestParam(defaultValue = "20") int limit,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		requireAdminActor(jwt, authentication);
		if (limit < 1 || limit > MAX_LIMIT) {
			throw new IllegalArgumentException("limit must be between 1 and " + MAX_LIMIT);
		}
		GlJournalCursorCodec.Cursor decoded = cursor == null ? null : GlJournalCursorCodec.decode(cursor);
		List<JournalHeaderRow> fetched = glAdminQuery.findJournals(bookingDate, transactionId, decoded, limit + 1);
		boolean hasMore = fetched.size() > limit;
		List<JournalHeaderRow> items = hasMore ? fetched.subList(0, limit) : fetched;
		String nextCursor = hasMore
				? GlJournalCursorCodec.encode(items.getLast().bookingDate(), items.getLast().journalNumber())
				: null;
		return new JournalPage(items, nextCursor, hasMore);
	}

	@GetMapping("/journals/{journalId}")
	public JournalDetail getJournal(
			@PathVariable UUID journalId,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		requireAdminActor(jwt, authentication);
		return glAdminQuery.findJournalDetail(journalId)
				.orElseThrow(() -> new JournalNotFoundException(journalId));
	}

	@PostMapping("/journals/{journalId}/reverse")
	public ResponseEntity<JournalPostingService.PostedJournal> reverseJournal(
			@PathVariable UUID journalId,
			@Valid @RequestBody ReverseJournalRequest request,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		String actor = requireAdminActor(jwt, authentication);
		JournalPostingService.PostedJournal posted = reversalService.reverseJournal(
				journalId, UUID.randomUUID(), request.reason().trim(), actor, clock.instant());
		log.info("ADMIN_GL_AUDIT action=REVERSE_JOURNAL actor={} originalJournalId={} reversalJournalId={} reason={}",
				sanitizeForLog(actor), journalId, posted.journalId(), sanitizeForLog(request.reason()));
		return ResponseEntity.status(HttpStatus.CREATED).body(posted);
	}

	@GetMapping("/periods")
	public List<AccountingPeriod> listPeriods(@AuthenticationPrincipal Jwt jwt, Authentication authentication) {
		requireAdminActor(jwt, authentication);
		return periodRepository.findAll();
	}

	@PostMapping("/periods")
	public ResponseEntity<AccountingPeriod> openPeriod(
			@Valid @RequestBody OpenPeriodRequest request,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		String actor = requireAdminActor(jwt, authentication);
		AccountingPeriod opened = periodRepository.openPeriod(request.periodCode().trim(), request.notes());
		log.info("ADMIN_GL_AUDIT action=OPEN_PERIOD actor={} periodCode={} notes={}",
				sanitizeForLog(actor), sanitizeForLog(opened.periodCode()), sanitizeForLog(request.notes()));
		return ResponseEntity.status(HttpStatus.CREATED).body(opened);
	}

	@PostMapping("/periods/{periodCode}/close")
	public AccountingPeriod closePeriod(
			@PathVariable String periodCode,
			@Valid @RequestBody ClosePeriodRequest request,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		String actor = requireAdminActor(jwt, authentication);
		AccountingPeriod current = periodRepository.findByCode(periodCode)
				.orElseThrow(() -> new AccountingPeriod.AccountingPeriodNotFoundException(periodCode));

		if (request.targetStatus() == AccountingPeriod.Status.CLOSED) {
			PeriodCloseBlockerSummary blockers = glAdminQuery.inspectPeriodCloseBlockers(
					current, ledgerProjector.consumerGroup());
			if (blockers.hasBlockers()) {
				if (!request.force()) {
					throw new PeriodCloseBlockedException(
							periodCode,
							"Cannot close accounting period " + periodCode + ": pendingOutbox="
									+ blockers.pendingOutboxCount()
									+ ", unprojectedWalletEvents=" + blockers.unprojectedWalletEventsCount()
									+ ", nonZeroClearingTx=" + blockers.nonZeroClearingTxCount());
				}
				if (request.notes() == null || request.notes().isBlank()) {
					throw new IllegalArgumentException("Force closing a period with blockers requires non-blank notes");
				}
			}
		}

		AccountingPeriod updated = periodRepository.transitionStatus(
				periodCode, request.targetStatus(), actor, request.notes());
		log.info("ADMIN_GL_AUDIT action=CLOSE_PERIOD actor={} periodCode={} targetStatus={} force={} notes={}",
				sanitizeForLog(actor), sanitizeForLog(periodCode), request.targetStatus(),
				request.force(), sanitizeForLog(request.notes()));
		return updated;
	}

	private static String requireAdminActor(Jwt jwt, Authentication auth) {
		if (auth == null || auth.getAuthorities().stream()
				.noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
			throw new AccessDeniedException("ROLE_ADMIN is required for General Ledger operations");
		}
		String raw = (jwt != null && jwt.getSubject() != null && !jwt.getSubject().isBlank())
				? jwt.getSubject()
				: (auth.getName() != null && !auth.getName().isBlank() ? auth.getName() : "unknown");
		return raw;
	}

	private static String sanitizeForLog(String value) {
		if (value == null) {
			return "";
		}
		return value.replace('\r', '_').replace('\n', '_');
	}
}
