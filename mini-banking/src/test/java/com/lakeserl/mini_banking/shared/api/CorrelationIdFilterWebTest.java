package com.lakeserl.mini_banking.shared.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

class CorrelationIdFilterWebTest {

	private MockMvc mockMvc;
	private PingController controller;

	@BeforeEach
	void setUp() {
		MDC.clear();
		controller = new PingController();
		mockMvc = MockMvcBuilders.standaloneSetup(controller)
				.addFilters(new CorrelationIdFilter())
				.build();
	}

	@AfterEach
	void tearDown() {
		MDC.clear();
	}

	@Test
	void echoesValidIncomingCorrelationIdAndCleansMdc() throws Exception {
		mockMvc.perform(get("/test/ping").header(CorrelationIdFilter.HEADER, "req-abc_123.xyz"))
				.andExpect(status().isOk())
				.andExpect(header().string(CorrelationIdFilter.HEADER, "req-abc_123.xyz"));

		assertThat(controller.seenCorrelationId).isEqualTo("req-abc_123.xyz");
		assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
	}

	@Test
	void generatesUuidWhenCorrelationIdMissingOrInvalidAndCleansMdc() throws Exception {
		MvcResult missingResult = mockMvc.perform(get("/test/ping"))
				.andExpect(status().isOk())
				.andReturn();
		String generatedFromMissing = missingResult.getResponse().getHeader(CorrelationIdFilter.HEADER);
		assertThat(generatedFromMissing).isNotBlank();
		assertThat(UUID.fromString(generatedFromMissing)).isNotNull();
		assertThat(controller.seenCorrelationId).isEqualTo(generatedFromMissing);
		assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();

		MvcResult invalidResult = mockMvc.perform(get("/test/ping")
				.header(CorrelationIdFilter.HEADER, "bad\nlog-injection"))
				.andExpect(status().isOk())
				.andReturn();
		String generatedFromInvalid = invalidResult.getResponse().getHeader(CorrelationIdFilter.HEADER);
		assertThat(generatedFromInvalid).isNotEqualTo("bad\nlog-injection");
		assertThat(UUID.fromString(generatedFromInvalid)).isNotNull();
		assertThat(MDC.get(CorrelationIdFilter.MDC_KEY)).isNull();
	}

	@RestController
	static class PingController {
		String seenCorrelationId;

		@GetMapping("/test/ping")
		String ping() {
			this.seenCorrelationId = MDC.get(CorrelationIdFilter.MDC_KEY);
			return "ok";
		}
	}
}
