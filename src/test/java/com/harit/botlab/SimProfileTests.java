package com.harit.botlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;

@SpringBootTest
@ActiveProfiles({ "dev", "sim" })
class SimProfileTests {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void overrideProperties(DynamicPropertyRegistry registry) {
		registry.add("botlab.outcomes-file", () -> tempDir.resolve("sim-outcomes.jsonl").toString());
	}

	@Autowired
	private WebApplicationContext context;

	@Test
	void simProfileRendersDataAnswerAttributesOnImageTiles() throws Exception {
		MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();
		MvcResult result = mockMvc.perform(get("/check"))
				.andExpect(status().isOk())
				.andReturn();

		String html = result.getResponse().getContentAsString();
		assertThat(html).contains("data-answer=\"true\"");
		assertThat(html).contains("data-answer=\"false\"");
	}

}
