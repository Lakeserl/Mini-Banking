package com.lakeserl.mini_banking.shared.security;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import com.lakeserl.mini_banking.mockbank.MockBankController;
import com.lakeserl.mini_banking.mockbank.MockBankGateway;
import com.lakeserl.mini_banking.shared.api.ApiExceptionHandler;
import com.lakeserl.mini_banking.shared.idempotency.IdempotencyService;

@WebMvcTest(controllers = { MockBankController.class, DevAuthController.class })
@Import({ SecurityConfig.class, ApiExceptionHandler.class })
@ActiveProfiles("prod")
@TestPropertySource(properties = {
		"security.dev-auth.enabled=true",
		"security.jwt.secret=prod-test-jwt-secret-key-at-least-32-bytes-long",
		"security.cors.allowed-origins=",
		"PROD_JWT_ISSUER_URI=https://issuer.example.test/realms/mini-banking",
		"PROD_JWT_AUDIENCES=mini-banking-api"
})
class SecurityFilterChainWebTest {

	@Autowired
	MockMvc mockMvc;

	@MockitoBean
	MockBankGateway mockBankGateway;

	@MockitoBean
	IdempotencyService idempotencyService;

	@MockitoBean
	JwtDecoder jwtDecoder;

	@Test
	void prodProfileBlocksDevAuthPermitsHealthProbesRestrictsPrometheusToAdminAndDeniesDefaultCors() throws Exception {
		mockMvc.perform(post("/api/dev/auth/token")
						.contentType(MediaType.APPLICATION_JSON)
						.content("{}"))
				.andExpect(status().isUnauthorized());

		mockMvc.perform(get("/actuator/health")).andExpect(status().isNotFound());
		mockMvc.perform(get("/actuator/health/liveness")).andExpect(status().isNotFound());
		mockMvc.perform(get("/actuator/health/readiness")).andExpect(status().isNotFound());

		mockMvc.perform(get("/actuator/prometheus"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
				.andExpect(jsonPath("$.message").value("Authentication required"));

		when(jwtDecoder.decode("invalid-token")).thenThrow(new BadJwtException("bad token"));
		mockMvc.perform(get("/api/mock-bank/transactions/REF-1")
						.header(HttpHeaders.AUTHORIZATION, "Bearer invalid-token"))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error").value("UNAUTHORIZED"))
				.andExpect(jsonPath("$.message").value("Authentication required"));

		mockMvc.perform(get("/actuator/prometheus")
						.with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()))))
				.andExpect(status().isForbidden());

		mockMvc.perform(get("/actuator/prometheus")
						.with(jwt().jwt(j -> j.subject(UUID.randomUUID().toString()))
								.authorities(new SimpleGrantedAuthority("ROLE_ADMIN"))))
				.andExpect(status().isNotFound());

		mockMvc.perform(options("/api/wallets")
						.header(HttpHeaders.ORIGIN, "http://localhost:3000")
						.header(HttpHeaders.ACCESS_CONTROL_REQUEST_METHOD, "GET"))
				.andExpect(status().isForbidden())
				.andExpect(header().doesNotExist(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN));

		org.springframework.web.cors.CorsConfigurationSource configuredCors =
				new SecurityConfig().corsConfigurationSource(java.util.List.of("http://localhost:3000"));
		org.springframework.web.cors.CorsConfiguration cors =
				configuredCors.getCorsConfiguration(new org.springframework.mock.web.MockHttpServletRequest("GET", "/api/wallets"));
		org.assertj.core.api.Assertions.assertThat(cors).isNotNull();
		org.assertj.core.api.Assertions.assertThat(cors.getAllowedHeaders()).contains("X-Correlation-Id");
		org.assertj.core.api.Assertions.assertThat(cors.getExposedHeaders()).contains("X-Correlation-Id");
	}
}
