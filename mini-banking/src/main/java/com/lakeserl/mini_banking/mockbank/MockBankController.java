package com.lakeserl.mini_banking.mockbank;

import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;

/**
 * Strictly read-only inspection endpoint for {@code ROLE_ADMIN} reconciliation debugging across all profiles.
 * Any future write or simulation endpoint (e.g. {@code simulate-settle}) MUST be restricted to non-prod
 * profiles ({@code @Profile("!prod")}).
 */
@RestController
@RequestMapping("/api/mock-bank/transactions")
public class MockBankController {

	private static final Logger log = LoggerFactory.getLogger(MockBankController.class);

	private final MockBankGateway mockBankGateway;

	public MockBankController(MockBankGateway mockBankGateway) {
		this.mockBankGateway = Objects.requireNonNull(mockBankGateway, "mockBankGateway must not be null");
	}

	@GetMapping("/{ref}")
	public BankTransaction getTransaction(@PathVariable String ref,
			@AuthenticationPrincipal Jwt jwt,
			Authentication authentication) {
		if (authentication == null || authentication.getAuthorities().stream()
				.noneMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()))) {
			throw new AccessDeniedException("ROLE_ADMIN is required to inspect mock bank transactions");
		}
		String adminId = (jwt != null && jwt.getSubject() != null && !jwt.getSubject().isBlank())
				? jwt.getSubject()
				: authentication.getName();
		String safeRef = ref.replace('\r', '_').replace('\n', '_');
		log.info("Admin audit: action=READ_MOCK_BANK_TRANSACTION adminId={} bankReference={}", adminId, safeRef);
		return mockBankGateway.findTransaction(ref)
				.orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
						"Mock bank transaction not found: " + ref));
	}
}
