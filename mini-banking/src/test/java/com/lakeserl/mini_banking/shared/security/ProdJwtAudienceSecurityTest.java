package com.lakeserl.mini_banking.shared.security;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.lakeserl.mini_banking.mockbank.MockBankController;
import com.lakeserl.mini_banking.mockbank.MockBankGateway;
import com.lakeserl.mini_banking.mockbank.MockBankGateway.BankTransaction;
import com.lakeserl.mini_banking.shared.api.ApiExceptionHandler;
import com.lakeserl.mini_banking.shared.domain.Money;
import com.lakeserl.mini_banking.shared.idempotency.IdempotencyService;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/**
 * Verifies real Spring Boot {@code JwtDecoder} auto-configuration under the {@code prod} profile
 * (no custom {@code JwtDecoder} override) against an ephemeral local JWKS HTTP server.
 */
@WebMvcTest(controllers = MockBankController.class)
@Import({ SecurityConfig.class, ApiExceptionHandler.class })
@ActiveProfiles("prod")
class ProdJwtAudienceSecurityTest {

	private static final String EXPECTED_ISSUER = "https://issuer.example.test/realms/mini-banking";
	private static final String EXPECTED_AUD = "mini-banking-api";
	private static HttpServer jwksServer;
	private static RSAKey rsaKey;

	@BeforeAll
	static void startJwksServer() throws Exception {
		rsaKey = new RSAKeyGenerator(2048).keyID("prod-test-kid").generate();
		byte[] jwksBytes = new JWKSet(rsaKey.toPublicJWK()).toString().getBytes(StandardCharsets.UTF_8);

		jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		jwksServer.createContext("/jwks", exchange -> {
			exchange.getResponseHeaders().set("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, jwksBytes.length);
			exchange.getResponseBody().write(jwksBytes);
			exchange.close();
		});
		jwksServer.start();
	}

	@AfterAll
	static void stopJwksServer() {
		if (jwksServer != null) {
			jwksServer.stop(0);
		}
	}

	@DynamicPropertySource
	static void registerProperties(DynamicPropertyRegistry registry) {
		registry.add("spring.security.oauth2.resourceserver.jwt.jwk-set-uri",
				() -> "http://127.0.0.1:" + jwksServer.getAddress().getPort() + "/jwks");
		registry.add("PROD_JWT_ISSUER_URI", () -> EXPECTED_ISSUER);
		registry.add("PROD_JWT_AUDIENCES", () -> EXPECTED_AUD);
		registry.add("security.cors.allowed-origins", () -> "");
	}

	@Autowired
	MockMvc mockMvc;

	@MockitoBean
	MockBankGateway mockBankGateway;

	@MockitoBean
	IdempotencyService idempotencyService;

	@Test
	void wrongAudienceReturns401MatchingAudienceAdminReturns200AndNonAdminReturns403Json() throws Exception {
		String ref = "AUD-TEST-REF-1";
		when(mockBankGateway.findTransaction(ref)).thenReturn(Optional.of(
				new BankTransaction(ref, "DEPOSIT", UUID.randomUUID(), Money.vnd(100_000), "SUCCESS", null,
						Instant.parse("2026-11-30T00:00:00Z"))));

		String wrongAudToken = signJwt(List.of("other-client"), List.of("ADMIN"));
		mockMvc.perform(get("/api/mock-bank/transactions/{ref}", ref)
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + wrongAudToken))
				.andExpect(status().isUnauthorized());

		String matchingAudNonAdminToken = signJwt(List.of(EXPECTED_AUD), List.of("USER"));
		mockMvc.perform(get("/api/mock-bank/transactions/{ref}", ref)
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + matchingAudNonAdminToken))
				.andExpect(status().isForbidden())
				.andExpect(content().json("{\"error\":\"FORBIDDEN\",\"message\":\"Access denied\"}", true));

		String matchingAudAdminToken = signJwt(List.of(EXPECTED_AUD), List.of("ADMIN"));
		mockMvc.perform(get("/api/mock-bank/transactions/{ref}", ref)
						.header(HttpHeaders.AUTHORIZATION, "Bearer " + matchingAudAdminToken))
				.andExpect(status().isOk());
	}

	private static String signJwt(List<String> audiences, List<String> roles) throws Exception {
		SignedJWT jwt = new SignedJWT(
				new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(rsaKey.getKeyID()).build(),
				new JWTClaimsSet.Builder()
						.issuer(EXPECTED_ISSUER)
						.subject(UUID.randomUUID().toString())
						.audience(audiences)
						.claim("roles", roles)
						.issueTime(Date.from(Instant.now()))
						.expirationTime(Date.from(Instant.now().plusSeconds(300)))
						.build());
		jwt.sign(new RSASSASigner(rsaKey));
		return jwt.serialize();
	}
}
