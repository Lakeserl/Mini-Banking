package com.lakeserl.mini_banking.shared.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import jakarta.validation.ConstraintViolation;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Min;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.lakeserl.mini_banking.deposit.command.DepositCommandHandler;
import com.lakeserl.mini_banking.shared.domain.Currency;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.shared.eventsourcing.OptimisticConcurrencyException;
import com.lakeserl.mini_banking.transfer.api.TransferController;
import com.lakeserl.mini_banking.transfer.domain.Transfer;
import com.lakeserl.mini_banking.transfer.domain.TransferType;
import com.lakeserl.mini_banking.transfer.saga.TransferSagaOrchestrator;
import com.lakeserl.mini_banking.wallet.api.WalletController;
import com.lakeserl.mini_banking.wallet.command.WalletCommandHandler;
import com.lakeserl.mini_banking.wallet.domain.Wallet;
import com.lakeserl.mini_banking.wallet.infrastructure.WalletRepository;
import com.lakeserl.mini_banking.withdrawal.command.WithdrawalCommandHandler;

@ExtendWith(OutputCaptureExtension.class)
class ApiExceptionHandlerWebTest {

	@RestController
	static class ProbeController {
		record Payload(String name) {
		}

		@PostMapping("/probe/body")
		String body(@RequestBody Payload payload) {
			return payload.name();
		}

		@GetMapping("/probe/uuid/{id}")
		String uuid(@PathVariable UUID id) {
			return id.toString();
		}

		@GetMapping("/probe/param")
		String param(@RequestParam String requiredParam) {
			return requiredParam;
		}

		@GetMapping("/probe/header")
		String header(@RequestHeader("X-Required") String h) {
			return h;
		}

		@GetMapping("/probe/unauth")
		String unauth() {
			throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Missing JWT subject");
		}

		@GetMapping("/probe/boom")
		String boom() {
			throw new RuntimeException("internal-db-secret-details");
		}

		@GetMapping("/probe/concurrency")
		String concurrency() {
			throw new OptimisticConcurrencyException("Version 7 of aggregate 1234 already exists");
		}

		@GetMapping("/probe/method-validation")
		String methodValidation(@RequestParam @Min(1) int count) {
			return String.valueOf(count);
		}

		@GetMapping("/probe/constraint-violation")
		String constraintViolation() {
			throw new ConstraintViolationException("invalid field", Set.of());
		}

		@GetMapping("/probe/binding")
		String binding() throws ServletRequestBindingException {
			throw new ServletRequestBindingException("missing binding");
		}
	}

	private MockMvc mockMvc;
	private Validator validator;

	@BeforeEach
	void setUp() {
		mockMvc = MockMvcBuilders.standaloneSetup(new ProbeController())
				.setControllerAdvice(new ApiExceptionHandler())
				.build();
		validator = Validation.buildDefaultValidatorFactory().getValidator();
	}

	@Test
	void malformedJsonReturns400ErrorResponse() throws Exception {
		mockMvc.perform(post("/probe/body")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{not-valid-json"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
				.andExpect(jsonPath("$.message").value("Malformed request body"));
	}

	@Test
	void typeMismatchReturns400ErrorResponse() throws Exception {
		mockMvc.perform(get("/probe/uuid/not-a-uuid"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
				.andExpect(jsonPath("$.message").value("Invalid value for parameter 'id'"));
	}

	@Test
	void missingParamAndHeaderReturn400ErrorResponse() throws Exception {
		mockMvc.perform(get("/probe/param"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
				.andExpect(jsonPath("$.message").value("Missing required parameter 'requiredParam'"));

		mockMvc.perform(get("/probe/header"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("INVALID_REQUEST"))
				.andExpect(jsonPath("$.message").value("Missing required header 'X-Required'"));
	}

	@Test
	void methodNotAllowedReturns405ErrorResponse() throws Exception {
		mockMvc.perform(delete("/probe/param"))
				.andExpect(status().isMethodNotAllowed())
				.andExpect(jsonPath("$.error").value("METHOD_NOT_ALLOWED"));
	}

	@Test
	void responseStatusAndUnexpectedExceptionReturnConsistentErrorResponseWithoutLeakingInternals() throws Exception {
		mockMvc.perform(get("/probe/unauth"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
				.andExpect(jsonPath("$.message").value("Missing JWT subject"));

		mockMvc.perform(get("/probe/boom"))
				.andExpect(status().isInternalServerError())
				.andExpect(jsonPath("$.error").value("INTERNAL_ERROR"))
				.andExpect(jsonPath("$.message").value("An unexpected error occurred"));

		mockMvc.perform(get("/probe/concurrency"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error").value("CONCURRENCY_CONFLICT"))
				.andExpect(jsonPath("$.message").value("Concurrent modification detected; please retry"));

		mockMvc.perform(get("/probe/method-validation").param("count", "0"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

		mockMvc.perform(get("/probe/constraint-violation"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("VALIDATION_FAILED"));

		mockMvc.perform(get("/probe/binding"))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error").value("INVALID_REQUEST"));
	}

	@Test
	void withdrawAndLockRequestsEnforceLengthAndPatternBounds() {
		Set<ConstraintViolation<WalletController.WithdrawRequest>> valid = validator.validate(
				new WalletController.WithdrawRequest(100_000, Currency.VND, "VCB-0011223344"));
		assertThat(valid).isEmpty();

		assertThat(validator.validate(new WalletController.WithdrawRequest(100_000, Currency.VND, "123")))
				.isNotEmpty();
		assertThat(validator.validate(new WalletController.WithdrawRequest(100_000, Currency.VND, "a".repeat(65))))
				.isNotEmpty();
		assertThat(validator.validate(new WalletController.WithdrawRequest(100_000, Currency.VND, "ACC<script>")))
				.isNotEmpty();

		assertThat(validator.validate(new WalletController.LockWalletRequest("fraud suspected"))).isEmpty();
		assertThat(validator.validate(new WalletController.LockWalletRequest("r".repeat(501)))).isNotEmpty();
	}

	@Test
	void adminLockRefundAndReadTransferEmitStructuredAuditLogs(CapturedOutput output) {
		UUID adminId = UUID.randomUUID();
		UUID ownerId = UUID.randomUUID();
		UUID walletId = UUID.randomUUID();
		UUID destWalletId = UUID.randomUUID();
		UUID transferId = UUID.randomUUID();

		Jwt adminJwt = Jwt.withTokenValue("tok")
				.header("alg", "none")
				.subject(adminId.toString())
				.issuedAt(Instant.now())
				.expiresAt(Instant.now().plusSeconds(60))
				.build();
		Authentication adminAuth = new UsernamePasswordAuthenticationToken(
				adminJwt, null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

		WalletCommandHandler walletCmd = mock(WalletCommandHandler.class);
		WalletRepository walletRepo = mock(WalletRepository.class);
		Wallet targetWallet = Wallet.open(walletId, ownerId, Currency.VND);
		when(walletRepo.load(walletId)).thenReturn(Optional.of(targetWallet));

		WalletController walletController = new WalletController(
				walletCmd, walletRepo, mock(DepositCommandHandler.class), mock(WithdrawalCommandHandler.class));
		walletController.lockWallet(walletId, new WalletController.LockWalletRequest("risk"), adminJwt, adminAuth);

		assertThat(output.getOut())
				.contains("ADMIN_AUDIT action=LOCK_WALLET adminId=" + adminId
						+ " walletId=" + walletId + " ownerId=" + ownerId);

		TransferSagaOrchestrator orchestrator = mock(TransferSagaOrchestrator.class);
		Transfer original = Transfer.initiate(transferId, walletId, destWalletId, Money.vnd(50_000),
				TransferType.STANDARD, null);
		when(orchestrator.findTransfer(transferId)).thenReturn(Optional.of(original));
		when(orchestrator.refund(any(UUID.class), eq(transferId))).thenAnswer(inv -> {
			UUID refundId = inv.getArgument(0);
			return Transfer.initiate(refundId, destWalletId, walletId, Money.vnd(50_000),
					TransferType.REFUND, transferId);
		});

		TransferController transferController = new TransferController(orchestrator, walletRepo);
		transferController.getTransfer(transferId, adminJwt, adminAuth);
		transferController.refund(transferId, "admin-refund-key-1", adminJwt, adminAuth);

		assertThat(output.getOut())
				.contains("ADMIN_AUDIT action=READ_TRANSFER adminId=" + adminId + " transferId=" + transferId)
				.contains("ADMIN_AUDIT action=REFUND_TRANSFER adminId=" + adminId + " transferId=" + transferId);
	}
}
