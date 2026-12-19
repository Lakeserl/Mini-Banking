package com.lakeserl.mini_banking.shared.api;

import java.util.stream.Collectors;

import jakarta.validation.ConstraintViolationException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import com.lakeserl.mini_banking.deposit.domain.exceptions.DuplicateBankReferenceException;
import com.lakeserl.mini_banking.ledger.api.AdminGlController.PeriodCloseBlockedException;
import com.lakeserl.mini_banking.ledger.application.ReversalService.InvalidJournalReversalException;
import com.lakeserl.mini_banking.ledger.domain.AccountingPeriod.AccountingPeriodNotFoundException;
import com.lakeserl.mini_banking.ledger.domain.DuplicateReversalException;
import com.lakeserl.mini_banking.ledger.domain.GlAccountNotFoundException;
import com.lakeserl.mini_banking.ledger.domain.JournalEntryRequest.UnbalancedJournalException;
import com.lakeserl.mini_banking.ledger.domain.JournalNotFoundException;
import com.lakeserl.mini_banking.ledger.domain.PeriodClosedException;
import com.lakeserl.mini_banking.query.rebuild.ProjectionRebuildService.RebuildInProgressException;
import com.lakeserl.mini_banking.reconciliation.ReconciliationIssueRepository.ReconciliationIssueAlreadyResolvedException;
import com.lakeserl.mini_banking.reconciliation.ReconciliationIssueRepository.ReconciliationIssueNotFoundException;
import com.lakeserl.mini_banking.shared.domain.CurrencyMismatchException;
import com.lakeserl.mini_banking.shared.domain.TransactionLimitExceededException;
import com.lakeserl.mini_banking.shared.eventsourcing.OptimisticConcurrencyException;
import com.lakeserl.mini_banking.transfer.domain.exceptions.InvalidTransferStateException;
import com.lakeserl.mini_banking.transfer.domain.exceptions.TransferNotFoundException;
import com.lakeserl.mini_banking.transfer.domain.exceptions.TransferPolicyViolationException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.ConflictingTransactionException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.InsufficientFundsException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.InvalidAmountException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.WalletAlreadyExistsException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.WalletLockedException;
import com.lakeserl.mini_banking.wallet.domain.exceptions.WalletNotFoundException;

@RestControllerAdvice
public class ApiExceptionHandler {

	private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

	public record ErrorResponse(String error, String message) {
	}

	@ExceptionHandler(WalletNotFoundException.class)
	ResponseEntity<ErrorResponse> handleNotFound(WalletNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("WALLET_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(TransferNotFoundException.class)
	ResponseEntity<ErrorResponse> handleTransferNotFound(TransferNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("TRANSFER_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(TransferPolicyViolationException.class)
	ResponseEntity<ErrorResponse> handleTransferPolicyViolation(TransferPolicyViolationException ex) {
		return ResponseEntity.status(422)
				.body(new ErrorResponse("TRANSFER_POLICY_VIOLATION", ex.getMessage()));
	}

	@ExceptionHandler(TransactionLimitExceededException.class)
	ResponseEntity<ErrorResponse> handleTransactionLimitExceeded(TransactionLimitExceededException ex) {
		return ResponseEntity.status(422)
				.body(new ErrorResponse("TRANSACTION_LIMIT_EXCEEDED", ex.getMessage()));
	}

	@ExceptionHandler(InvalidTransferStateException.class)
	ResponseEntity<ErrorResponse> handleInvalidTransferState(InvalidTransferStateException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("INVALID_TRANSFER_STATE", ex.getMessage()));
	}

	@ExceptionHandler(WalletAlreadyExistsException.class)
	ResponseEntity<ErrorResponse> handleAlreadyExists(WalletAlreadyExistsException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("WALLET_ALREADY_EXISTS", ex.getMessage()));
	}

	@ExceptionHandler(WalletLockedException.class)
	ResponseEntity<ErrorResponse> handleLocked(WalletLockedException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("WALLET_LOCKED", ex.getMessage()));
	}

	@ExceptionHandler(DuplicateBankReferenceException.class)
	ResponseEntity<ErrorResponse> handleDuplicateBankReference(DuplicateBankReferenceException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("DUPLICATE_BANK_REFERENCE", ex.getMessage()));
	}

	@ExceptionHandler(OptimisticConcurrencyException.class)
	ResponseEntity<ErrorResponse> handleConcurrency(OptimisticConcurrencyException ex) {
		log.warn("Optimistic concurrency conflict: {}", ex.getMessage());
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("CONCURRENCY_CONFLICT", "Concurrent modification detected; please retry"));
	}

	@ExceptionHandler(RebuildInProgressException.class)
	ResponseEntity<ErrorResponse> handleRebuildInProgress(RebuildInProgressException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("REBUILD_IN_PROGRESS", ex.getMessage()));
	}

	@ExceptionHandler(ReconciliationIssueNotFoundException.class)
	ResponseEntity<ErrorResponse> handleReconNotFound(ReconciliationIssueNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("RECONCILIATION_ISSUE_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(ReconciliationIssueAlreadyResolvedException.class)
	ResponseEntity<ErrorResponse> handleReconAlreadyResolved(ReconciliationIssueAlreadyResolvedException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("RECONCILIATION_ISSUE_ALREADY_RESOLVED", ex.getMessage()));
	}

	@ExceptionHandler(JournalNotFoundException.class)
	ResponseEntity<ErrorResponse> handleJournalNotFound(JournalNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("JOURNAL_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(GlAccountNotFoundException.class)
	ResponseEntity<ErrorResponse> handleGlAccountNotFound(GlAccountNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("GL_ACCOUNT_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(AccountingPeriodNotFoundException.class)
	ResponseEntity<ErrorResponse> handleAccountingPeriodNotFound(AccountingPeriodNotFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("ACCOUNTING_PERIOD_NOT_FOUND", ex.getMessage()));
	}

	@ExceptionHandler(PeriodClosedException.class)
	ResponseEntity<ErrorResponse> handlePeriodClosed(PeriodClosedException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("PERIOD_CLOSED", ex.getMessage()));
	}

	@ExceptionHandler(DuplicateReversalException.class)
	ResponseEntity<ErrorResponse> handleDuplicateReversal(DuplicateReversalException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("DUPLICATE_REVERSAL", ex.getMessage()));
	}

	@ExceptionHandler(InvalidJournalReversalException.class)
	ResponseEntity<ErrorResponse> handleInvalidJournalReversal(InvalidJournalReversalException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("INVALID_JOURNAL_REVERSAL", ex.getMessage()));
	}

	@ExceptionHandler(PeriodCloseBlockedException.class)
	ResponseEntity<ErrorResponse> handlePeriodCloseBlocked(PeriodCloseBlockedException ex) {
		return ResponseEntity.status(HttpStatus.CONFLICT)
				.body(new ErrorResponse("PERIOD_CLOSE_BLOCKED", ex.getMessage()));
	}

	@ExceptionHandler(UnbalancedJournalException.class)
	ResponseEntity<ErrorResponse> handleUnbalancedJournal(UnbalancedJournalException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("UNBALANCED_JOURNAL", ex.getMessage()));
	}

	@ExceptionHandler(InsufficientFundsException.class)
	ResponseEntity<ErrorResponse> handleInsufficientFunds(InsufficientFundsException ex) {
		return ResponseEntity.status(422)
				.body(new ErrorResponse("INSUFFICIENT_FUNDS", ex.getMessage()));
	}

	@ExceptionHandler(ConflictingTransactionException.class)
	ResponseEntity<ErrorResponse> handleConflictingTransaction(ConflictingTransactionException ex) {
		return ResponseEntity.status(422)
				.body(new ErrorResponse("CONFLICTING_TRANSACTION", ex.getMessage()));
	}

	@ExceptionHandler({ InvalidAmountException.class, CurrencyMismatchException.class, IllegalArgumentException.class })
	ResponseEntity<ErrorResponse> handleBadRequest(RuntimeException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST", ex.getMessage()));
	}

	@ExceptionHandler(MethodArgumentNotValidException.class)
	ResponseEntity<ErrorResponse> handleValidation(MethodArgumentNotValidException ex) {
		String details = ex.getBindingResult().getFieldErrors().stream()
				.map(fe -> fe.getField() + ": " + fe.getDefaultMessage())
				.collect(Collectors.joining("; "));
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("VALIDATION_FAILED", details));
	}

	@ExceptionHandler(HandlerMethodValidationException.class)
	ResponseEntity<ErrorResponse> handleMethodValidation(HandlerMethodValidationException ex) {
		String details = ex.getValueResults().stream()
				.flatMap(vr -> vr.getResolvableErrors().stream())
				.map(err -> err.getDefaultMessage() != null ? err.getDefaultMessage() : "Invalid value")
				.collect(Collectors.joining("; "));
		if (details.isBlank()) {
			details = "Validation failed";
		}
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("VALIDATION_FAILED", details));
	}

	@ExceptionHandler(ConstraintViolationException.class)
	ResponseEntity<ErrorResponse> handleConstraintViolation(ConstraintViolationException ex) {
		String details = ex.getConstraintViolations().stream()
				.map(v -> v.getPropertyPath() + ": " + v.getMessage())
				.collect(Collectors.joining("; "));
		if (details.isBlank()) {
			details = "Validation failed";
		}
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("VALIDATION_FAILED", details));
	}

	@ExceptionHandler(ServletRequestBindingException.class)
	ResponseEntity<ErrorResponse> handleServletBinding(ServletRequestBindingException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST", "Invalid request binding"));
	}

	@ExceptionHandler(AccessDeniedException.class)
	ResponseEntity<ErrorResponse> handleAccessDenied(AccessDeniedException ex) {
		return ResponseEntity.status(HttpStatus.FORBIDDEN)
				.body(new ErrorResponse("FORBIDDEN", ex.getMessage()));
	}

	@ExceptionHandler(HttpMessageNotReadableException.class)
	ResponseEntity<ErrorResponse> handleUnreadableBody(HttpMessageNotReadableException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST", "Malformed request body"));
	}

	@ExceptionHandler(MethodArgumentTypeMismatchException.class)
	ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST", "Invalid value for parameter '" + ex.getName() + "'"));
	}

	@ExceptionHandler(MissingServletRequestParameterException.class)
	ResponseEntity<ErrorResponse> handleMissingParam(MissingServletRequestParameterException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST",
						"Missing required parameter '" + ex.getParameterName() + "'"));
	}

	@ExceptionHandler(MissingRequestHeaderException.class)
	ResponseEntity<ErrorResponse> handleMissingHeader(MissingRequestHeaderException ex) {
		return ResponseEntity.status(HttpStatus.BAD_REQUEST)
				.body(new ErrorResponse("INVALID_REQUEST",
						"Missing required header '" + ex.getHeaderName() + "'"));
	}

	@ExceptionHandler(HttpRequestMethodNotSupportedException.class)
	ResponseEntity<ErrorResponse> handleMethodNotSupported(HttpRequestMethodNotSupportedException ex) {
		return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
				.body(new ErrorResponse("METHOD_NOT_ALLOWED", "HTTP method not supported"));
	}

	@ExceptionHandler(HttpMediaTypeNotSupportedException.class)
	ResponseEntity<ErrorResponse> handleMediaTypeNotSupported(HttpMediaTypeNotSupportedException ex) {
		return ResponseEntity.status(HttpStatus.UNSUPPORTED_MEDIA_TYPE)
				.body(new ErrorResponse("UNSUPPORTED_MEDIA_TYPE", "Unsupported media type"));
	}

	@ExceptionHandler(NoResourceFoundException.class)
	ResponseEntity<ErrorResponse> handleNoResource(NoResourceFoundException ex) {
		return ResponseEntity.status(HttpStatus.NOT_FOUND)
				.body(new ErrorResponse("NOT_FOUND", "Resource not found"));
	}

	@ExceptionHandler(ResponseStatusException.class)
	ResponseEntity<ErrorResponse> handleResponseStatus(ResponseStatusException ex) {
		HttpStatusCode statusCode = ex.getStatusCode();
		HttpStatus resolved = HttpStatus.resolve(statusCode.value());
		String code = resolved != null ? resolved.name() : "HTTP_" + statusCode.value();
		String message = ex.getReason() != null ? ex.getReason() : "Request failed";
		return ResponseEntity.status(statusCode)
				.body(new ErrorResponse(code, message));
	}

	@ExceptionHandler(Exception.class)
	ResponseEntity<ErrorResponse> handleUnexpected(Exception ex) {
		log.error("Unhandled API exception", ex);
		return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
				.body(new ErrorResponse("INTERNAL_ERROR", "An unexpected error occurred"));
	}
}
