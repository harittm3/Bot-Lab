package com.harit.botlab;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.ui.ConcurrentModel;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.view.InternalResourceViewResolver;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.flagsmith.FlagsmithClient;
import com.flagsmith.models.BaseFlag;
import com.flagsmith.models.Flags;
import com.harit.botlab.CursorMotionScorer.PointerSample;
import com.harit.botlab.CursorMotionScorer.ScorerResult;
import com.harit.botlab.FlagService.FlagResolution;
import com.harit.botlab.ImageChallengeService.ImageChallenge;
import com.harit.botlab.ImageChallengeService.Tile;

import jakarta.servlet.http.Cookie;

@SpringBootTest
class BotlabApplicationTests {

	@TempDir
	static Path tempDir;

	@DynamicPropertySource
	static void overrideProperties(DynamicPropertyRegistry registry) {
		registry.add("botlab.outcomes-file", () -> tempDir.resolve("outcomes.jsonl").toString());
	}

	@Autowired
	private WebApplicationContext context;

	@Autowired
	private FlagsmithClient flagsmithClient;

	@Autowired
	private VisitorSessionService sessionService;

	@Autowired
	private ImageChallengeService imageChallengeService;

	@Autowired
	private CursorMotionScorer cursorMotionScorer;

	@Test
	void contextLoadsAndRoutesWorkWithFallback() throws Exception {
		assertThat(flagsmithClient).isNotNull();
		MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

		mockMvc.perform(get("/"))
				.andExpect(status().isOk())
				.andExpect(content().string(Matchers.containsString("Bot-Defense Lab")))
				.andExpect(content().string(Matchers.containsString("/check")));

		MvcResult checkResult = mockMvc.perform(get("/check"))
				.andExpect(status().isOk())
				.andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.allOf(
						Matchers.containsString("visitor_id="),
						Matchers.containsString("Path=/"),
						Matchers.containsString("Max-Age=31536000"),
						Matchers.containsString("HttpOnly"),
						Matchers.containsString("SameSite=Lax")
				)))
				.andExpect(content().string(Matchers.containsString("Check type: <strong>image_click</strong>")))
				.andExpect(content().string(Matchers.containsString("Source: <strong>fallback</strong>")))
				.andReturn();

		String setCookie = checkResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
		String visitorId = setCookie.substring("visitor_id=".length(), setCookie.indexOf(';'));
		// Non-sim profile must never render data-answer in the image check HTML
		assertThat(checkResult.getResponse().getContentAsString()).doesNotContain("data-answer");

		mockMvc.perform(get("/check").cookie(new Cookie("visitor_id", visitorId)))
				.andExpect(status().isOk())
				.andExpect(header().doesNotExist(HttpHeaders.SET_COOKIE))
				.andExpect(content().string(Matchers.containsString(visitorId)));

		mockMvc.perform(get("/thanks")).andExpect(status().isOk());
		mockMvc.perform(get("/blocked")).andExpect(status().isOk());
	}

	@Test
	void flagServiceResolvesFlagsmithVariantAndSource() throws Exception {
		String apiJson = """
				[
				  {
				    "feature": { "id": 1, "name": "bot_check", "type": "MULTIVARIATE" },
				    "enabled": true,
				    "feature_state_value": "cursor_motion"
				  }
				]
				""";
		JsonNode node = new ObjectMapper().readTree(apiJson);
		BaseFlag flag = Flags.fromApiFlags(node, null, null).getFlag(FlagService.BOT_CHECK_FLAG);

		FlagsmithClient mockClient = mock(FlagsmithClient.class);
		when(mockClient.getExperimentFlag(FlagService.BOT_CHECK_FLAG, "abc-123")).thenReturn(flag);

		FlagService flagService = new FlagService(mockClient, "ser.dummy-for-test");
		PageController controller = new PageController(
				flagService,
				sessionService,
				imageChallengeService,
				cursorMotionScorer,
				new MockEnvironment(),
				false);
		ConcurrentModel model = new ConcurrentModel();
		MockHttpServletResponse response = new MockHttpServletResponse();

		String view = controller.check("abc-123", response, model);
		assertThat(view).isEqualTo("check");
		assertThat(model.getAttribute("visitorId")).isEqualTo("abc-123");
		assertThat(model.getAttribute("checkType")).isEqualTo("cursor_motion");
		assertThat(model.getAttribute("source")).isEqualTo(FlagService.SOURCE_FLAGSMITH);

		// Refreshing /check for the same visitorId must reuse the assigned attempt without re-evaluating Flagsmith
		ConcurrentModel refreshModel = new ConcurrentModel();
		String refreshView = controller.check("abc-123", new MockHttpServletResponse(), refreshModel);
		assertThat(refreshView).isEqualTo("check");
		assertThat(refreshModel.getAttribute("checkType")).isEqualTo("cursor_motion");
		verify(mockClient, times(1)).getExperimentFlag(FlagService.BOT_CHECK_FLAG, "abc-123");
	}

	@Test
	void flagServiceFallsBackGracefullyOnFailureOrNullValue() throws Exception {
		FlagsmithClient mockClient = mock(FlagsmithClient.class);
		when(mockClient.getExperimentFlag(FlagService.BOT_CHECK_FLAG, "err-1"))
				.thenThrow(new RuntimeException("network down"));

		FlagService errorService = new FlagService(mockClient, "ser.dummy-for-test");
		FlagResolution errorResolution = errorService.resolveBotCheck("err-1");
		assertThat(errorResolution).isEqualTo(new FlagResolution("image_click", FlagService.SOURCE_FALLBACK));
		assertThat(errorResolution.isFromFlagsmith()).isFalse();

		String nullValueJson = """
				[
				  {
				    "feature": { "id": 1, "name": "bot_check", "type": "MULTIVARIATE" },
				    "enabled": true,
				    "feature_state_value": null
				  }
				]
				""";
		JsonNode node = new ObjectMapper().readTree(nullValueJson);
		BaseFlag nullFlag = Flags.fromApiFlags(node, null, null).getFlag(FlagService.BOT_CHECK_FLAG);
		when(mockClient.getExperimentFlag(FlagService.BOT_CHECK_FLAG, "null-1")).thenReturn(nullFlag);

		FlagResolution nullResolution = errorService.resolveBotCheck("null-1");
		assertThat(nullResolution).isEqualTo(new FlagResolution("image_click", FlagService.SOURCE_FALLBACK));
	}

	@Test
	void flagServiceSameVisitorGetsSameValueAndBlankKeyFallsBack() throws Exception {
		String cursorJson = """
				[
				  {
				    "feature": { "id": 1, "name": "bot_check", "type": "MULTIVARIATE" },
				    "enabled": true,
				    "feature_state_value": "cursor_motion",
				    "variant": "cursor_motion"
				  }
				]
				""";
		BaseFlag cursorFlag = Flags.fromApiFlags(new ObjectMapper().readTree(cursorJson), null, null)
				.getFlag(FlagService.BOT_CHECK_FLAG);

		FlagsmithClient mockClient = mock(FlagsmithClient.class);
		when(mockClient.getExperimentFlag(FlagService.BOT_CHECK_FLAG, "sticky-visitor")).thenReturn(cursorFlag);

		FlagService configuredService = new FlagService(mockClient, "ser.dummy-for-test");
		FlagResolution first = configuredService.resolveBotCheck("sticky-visitor");
		FlagResolution second = configuredService.resolveBotCheck("sticky-visitor");
		assertThat(first).isEqualTo(new FlagResolution(FlagService.VARIANT_CURSOR_MOTION, FlagService.SOURCE_FLAGSMITH));
		assertThat(second).isEqualTo(first);

		FlagService blankKeyService = new FlagService(mockClient, "   ");
		FlagResolution blankFallback = blankKeyService.resolveBotCheck("sticky-visitor");
		assertThat(blankFallback).isEqualTo(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FALLBACK));
		verify(mockClient, times(2)).getExperimentFlag(FlagService.BOT_CHECK_FLAG, "sticky-visitor");

		FlagsmithClient untouchedClient = mock(FlagsmithClient.class);
		assertThat(new FlagService(untouchedClient, "").resolveBotCheck("any-visitor"))
				.isEqualTo(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FALLBACK));
		verifyNoInteractions(untouchedClient);
	}

	@Test
	void imageChallengeGeneratesAndVerifiesExactTargets() {
		ImageChallenge challenge = imageChallengeService.createChallenge();
		assertThat(challenge.tiles()).hasSize(9);

		List<Integer> expectedSlots = challenge.tiles().stream()
				.filter(tile -> challenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.toList();
		assertThat(expectedSlots).hasSize(3);
		assertThat(imageChallengeService.verifySelection(challenge, expectedSlots)).isTrue();
		assertThat(imageChallengeService.verifySelection(challenge, expectedSlots.subList(0, 2))).isFalse();

		int wrongSlot = challenge.tiles().stream()
				.filter(tile -> !challenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.findFirst()
				.orElseThrow();
		List<Integer> withExtra = new ArrayList<>(expectedSlots);
		withExtra.add(wrongSlot);
		assertThat(imageChallengeService.verifySelection(challenge, withExtra)).isFalse();
	}

	@Test
	void cursorMotionScorerSeparatesStraightConstantBotFromHumanCurve() {
		List<PointerSample> straightBot = new ArrayList<>();
		for (int i = 0; i <= 25; i++) {
			straightBot.add(new PointerSample(100 + i * 12.0, 200.0, i * 20L, "pointermove"));
		}
		ScorerResult botResult = cursorMotionScorer.evaluate(straightBot);
		assertThat(botResult.human()).isFalse();
		assertThat(botResult.reason()).isEqualTo("straight_line_motion");

		List<PointerSample> humanCurve = new ArrayList<>();
		long t = 0;
		double[] dts = {14, 18, 25, 16, 62, 22, 15, 19, 85, 24, 17, 15, 52, 28, 36, 48};
		for (int i = 0; i < dts.length; i++) {
			t += (long) dts[i];
			double progress = (double) i / (dts.length - 1);
			double x = 80 + 280 * progress + Math.sin(progress * Math.PI * 2) * 24;
			double y = 180 + Math.sin(progress * Math.PI) * 55 + (i % 3) * 4;
			humanCurve.add(new PointerSample(x, y, t, "pointermove"));
		}
		ScorerResult humanResult = cursorMotionScorer.evaluate(humanCurve);
		assertThat(humanResult.human()).isTrue();
		assertThat(humanResult.score()).isGreaterThanOrEqualTo(CursorMotionScorer.PASS_SCORE_THRESHOLD);
	}

	@Test
	void imageCheckEnforcesOneAttemptLogsOutcomeAndDevResetIsDisabledByDefault() throws Exception {
		MockMvc mockMvc = MockMvcBuilders.webAppContextSetup(context).build();

		MvcResult checkResult = mockMvc.perform(get("/check"))
				.andExpect(status().isOk())
				.andReturn();
		String setCookie = checkResult.getResponse().getHeader(HttpHeaders.SET_COOKIE);
		String visitorId = setCookie.substring("visitor_id=".length(), setCookie.indexOf(';'));
		Cookie cookie = new Cookie("visitor_id", visitorId);

		mockMvc.perform(get("/check/tile/0").cookie(cookie))
				.andExpect(status().isOk())
				.andExpect(content().contentType("image/svg+xml"));

		ImageChallenge challenge = sessionService.getAttempt(visitorId).getImageChallenge();
		List<Integer> wrongSlots = challenge.tiles().stream()
				.filter(tile -> !challenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.limit(2)
				.toList();

		String payload = new ObjectMapper().writeValueAsString(new PageController.ImageVerifyRequest(wrongSlots));
		mockMvc.perform(post("/check/image")
						.cookie(cookie)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isOk())
				.andExpect(content().string(Matchers.containsString("\"passed\":false")))
				.andExpect(content().string(Matchers.containsString("\"redirectUrl\":\"/blocked\"")));

		// Revisiting /check redirects straight to /blocked and second POST cannot retry
		mockMvc.perform(get("/check").cookie(cookie))
				.andExpect(status().is3xxRedirection())
				.andExpect(redirectedUrl("/blocked"));

		mockMvc.perform(post("/check/image")
						.cookie(cookie)
						.contentType(MediaType.APPLICATION_JSON)
						.content(payload))
				.andExpect(status().isOk())
				.andExpect(content().string(Matchers.containsString("\"alreadyCompleted\":true")))
				.andExpect(content().string(Matchers.containsString("\"passed\":false")));

		Path logFile = tempDir.resolve("outcomes.jsonl");
		assertThat(Files.exists(logFile)).isTrue();
		String logContent = Files.readString(logFile);
		assertThat(logContent).contains(visitorId).contains("\"outcome\":\"failed\"");

		// Verify all required Layer 3 outcome schema fields exist on the logged JSON line
		String matchingLine = Files.readAllLines(logFile).stream()
				.filter(line -> line.contains(visitorId))
				.findFirst()
				.orElseThrow();
		JsonNode logJson = new ObjectMapper().readTree(matchingLine);
		assertThat(logJson.has("visitorId")).isTrue();
		assertThat(logJson.get("flagValue").asText()).isEqualTo("image_click");
		assertThat(logJson.get("outcome").asText()).isEqualTo("failed");
		assertThat(logJson.get("failReason").asText()).isEqualTo("wrong_image_selection");
		assertThat(logJson.get("durationMs").asLong()).isGreaterThanOrEqualTo(0L);
		assertThat(logJson.get("actor").isNull()).isTrue();
		assertThat(logJson.get("correctDecision").isNull()).isTrue();
		assertThat(logJson.get("timestamp").asText()).isNotBlank();

		// Dev reset endpoint is disabled by default
		mockMvc.perform(post("/dev/reset").cookie(cookie))
				.andExpect(status().isNotFound());
	}

	@Test
	void devResetClearsAttemptAndCookieWhenEnabled() throws Exception {
		FlagService mockFlags = mock(FlagService.class);
		when(mockFlags.resolveBotCheck("dev-user-1"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_CURSOR_MOTION, FlagService.SOURCE_FLAGSMITH));

		PageController devController = new PageController(
				mockFlags,
				sessionService,
				imageChallengeService,
				cursorMotionScorer,
				new MockEnvironment(),
				true);

		MockMvc mockMvc = MockMvcBuilders.standaloneSetup(devController)
				.setViewResolvers(new InternalResourceViewResolver("/templates/", ".html"))
				.build();
		Cookie cookie = new Cookie("visitor_id", "dev-user-1");

		mockMvc.perform(get("/check").cookie(cookie)).andExpect(status().isOk());
		assertThat(sessionService.getAttempt("dev-user-1")).isNotNull();

		// Submit a human-like pointer trace to verify /check/cursor end-to-end
		List<PointerSample> humanSamples = new ArrayList<>();
		long t = 0;
		double[] dts = {15, 20, 24, 16, 60, 21, 16, 18, 75, 25, 19, 17, 50, 29, 34, 46};
		for (int i = 0; i < dts.length; i++) {
			t += (long) dts[i];
			double progress = (double) i / (dts.length - 1);
			humanSamples.add(new PointerSample(
					90 + 260 * progress + Math.sin(progress * Math.PI * 2) * 20,
					170 + Math.sin(progress * Math.PI) * 50,
					t,
					"pointermove"));
		}
		String cursorPayload = new ObjectMapper().writeValueAsString(new PageController.CursorVerifyRequest(humanSamples));
		mockMvc.perform(post("/check/cursor")
						.cookie(cookie)
						.contentType(MediaType.APPLICATION_JSON)
						.content(cursorPayload))
				.andExpect(status().isOk())
				.andExpect(content().string(Matchers.containsString("\"passed\":true")))
				.andExpect(content().string(Matchers.containsString("\"redirectUrl\":\"/thanks\"")));

		// Revisiting /check after passing redirects to /thanks
		mockMvc.perform(get("/check").cookie(cookie))
				.andExpect(status().is3xxRedirection())
				.andExpect(redirectedUrl("/thanks"));

		mockMvc.perform(post("/dev/reset").cookie(cookie))
				.andExpect(status().is3xxRedirection())
				.andExpect(redirectedUrl("/"))
				.andExpect(header().string(HttpHeaders.SET_COOKIE, Matchers.containsString("Max-Age=0")));

		assertThat(sessionService.getAttempt("dev-user-1")).isNull();
	}

	@Test
	void simActorCookieOnlyLogsGroundTruthAndNeverChangesPassFailDecision() throws Exception {
		FlagService mockFlags = mock(FlagService.class);
		when(mockFlags.resolveBotCheck("same-input-human"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_CURSOR_MOTION, FlagService.SOURCE_FLAGSMITH));
		when(mockFlags.resolveBotCheck("same-input-bot"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_CURSOR_MOTION, FlagService.SOURCE_FLAGSMITH));

		PageController controller = new PageController(
				mockFlags,
				sessionService,
				imageChallengeService,
				cursorMotionScorer,
				new MockEnvironment(),
				false);
		MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
				.setViewResolvers(new org.springframework.web.servlet.view.InternalResourceViewResolver("/templates/", ".html"))
				.build();

		// Identical straight-line bot input submitted twice: once with sim_actor=human, once with sim_actor=bot
		List<PointerSample> identicalStraightTrace = new ArrayList<>();
		for (int i = 0; i <= 20; i++) {
			identicalStraightTrace.add(new PointerSample(100 + i * 12.0, 200.0, i * 20L, "pointermove"));
		}
		String identicalPayload = new ObjectMapper()
				.writeValueAsString(new PageController.CursorVerifyRequest(identicalStraightTrace));

		mockMvc.perform(get("/check").cookie(new Cookie("visitor_id", "same-input-human"), new Cookie("sim_actor", "human")))
				.andExpect(status().isOk());
		MvcResult humanResult = mockMvc.perform(post("/check/cursor")
						.cookie(new Cookie("visitor_id", "same-input-human"), new Cookie("sim_actor", "human"))
						.contentType(MediaType.APPLICATION_JSON)
						.content(identicalPayload))
				.andExpect(status().isOk())
				.andReturn();

		mockMvc.perform(get("/check").cookie(new Cookie("visitor_id", "same-input-bot"), new Cookie("sim_actor", "bot")))
				.andExpect(status().isOk());
		MvcResult botResult = mockMvc.perform(post("/check/cursor")
						.cookie(new Cookie("visitor_id", "same-input-bot"), new Cookie("sim_actor", "bot"))
						.contentType(MediaType.APPLICATION_JSON)
						.content(identicalPayload))
				.andExpect(status().isOk())
				.andReturn();

		ObjectMapper mapper = new ObjectMapper();
		JsonNode humanResp = mapper.readTree(humanResult.getResponse().getContentAsString());
		JsonNode botResp = mapper.readTree(botResult.getResponse().getContentAsString());
		assertThat(humanResp.get("passed").asBoolean()).isFalse();
		assertThat(botResp.get("passed").asBoolean()).isEqualTo(humanResp.get("passed").asBoolean());
		assertThat(botResp.get("reason").asText()).isEqualTo(humanResp.get("reason").asText());
		assertThat(botResp.get("score").asInt()).isEqualTo(humanResp.get("score").asInt());

		Path logFile = tempDir.resolve("outcomes.jsonl");
		List<JsonNode> records = Files.readAllLines(logFile).stream()
				.map(line -> {
					try {
						return mapper.readTree(line);
					} catch (Exception e) {
						throw new RuntimeException(e);
					}
				})
				.toList();

		JsonNode humanLog = records.stream()
				.filter(node -> "same-input-human".equals(node.get("visitorId").asText()))
				.findFirst()
				.orElseThrow();
		assertThat(humanLog.get("outcome").asText()).isEqualTo("failed");
		assertThat(humanLog.get("actor").asText()).isEqualTo("human");
		assertThat(humanLog.get("correctDecision").asBoolean()).isFalse();

		JsonNode botLog = records.stream()
				.filter(node -> "same-input-bot".equals(node.get("visitorId").asText()))
				.findFirst()
				.orElseThrow();
		assertThat(botLog.get("outcome").asText()).isEqualTo("failed");
		assertThat(botLog.get("actor").asText()).isEqualTo("bot");
		assertThat(botLog.get("correctDecision").asBoolean()).isTrue();
	}

	@Test
	void experimentEventsSentOnceWithRightNameAndVisitorIdForCorrectDecisions() throws Exception {
		FlagsmithClient mockClient = mock(FlagsmithClient.class);
		FlagService mockFlags = mock(FlagService.class);
		when(mockFlags.resolveBotCheck("exp-human-pass"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FLAGSMITH));
		when(mockFlags.resolveBotCheck("exp-bot-fail"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_CURSOR_MOTION, FlagService.SOURCE_FLAGSMITH));

		VisitorSessionService isolatedSessions = new VisitorSessionService(
				imageChallengeService,
				new ExperimentEvents(mockClient),
				tempDir.resolve("exp-events-outcomes.jsonl").toString());
		PageController controller = new PageController(
				mockFlags,
				isolatedSessions,
				imageChallengeService,
				cursorMotionScorer,
				new MockEnvironment(),
				false);
		MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
				.setViewResolvers(new InternalResourceViewResolver("/templates/", ".html"))
				.build();

		// 1. Human passes image_click -> check_started, check_passed, correct_decision, thank_you_reached (each once)
		Cookie humanVisitor = new Cookie("visitor_id", "exp-human-pass");
		Cookie humanActor = new Cookie("sim_actor", "human");
		mockMvc.perform(get("/check").cookie(humanVisitor, humanActor)).andExpect(status().isOk());
		mockMvc.perform(get("/check").cookie(humanVisitor, humanActor)).andExpect(status().isOk());

		ImageChallenge challenge = isolatedSessions.getAttempt("exp-human-pass").getImageChallenge();
		List<Integer> targetSlots = challenge.tiles().stream()
				.filter(tile -> challenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.toList();
		String passPayload = new ObjectMapper().writeValueAsString(new PageController.ImageVerifyRequest(targetSlots));
		mockMvc.perform(post("/check/image")
						.cookie(humanVisitor, humanActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(passPayload))
				.andExpect(status().isOk());
		mockMvc.perform(post("/check/image")
						.cookie(humanVisitor, humanActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(passPayload))
				.andExpect(status().isOk());

		mockMvc.perform(get("/thanks").cookie(humanVisitor, humanActor)).andExpect(status().isOk());
		mockMvc.perform(get("/thanks").cookie(humanVisitor, humanActor)).andExpect(status().isOk());

		verify(mockClient, times(1)).trackEvent("check_started", "exp-human-pass");
		verify(mockClient, times(1)).trackEvent("check_passed", "exp-human-pass");
		verify(mockClient, times(1)).trackEvent("correct_decision", "exp-human-pass");
		verify(mockClient, times(1)).trackEvent("thank_you_reached", "exp-human-pass");
		verify(mockClient, never()).trackEvent("check_failed", "exp-human-pass");

		// 2. Bot blocked on cursor_motion -> check_started, check_failed, correct_decision (no check_passed / thank_you_reached)
		Cookie botVisitor = new Cookie("visitor_id", "exp-bot-fail");
		Cookie botActor = new Cookie("sim_actor", "bot");
		mockMvc.perform(get("/check").cookie(botVisitor, botActor)).andExpect(status().isOk());

		List<PointerSample> straightTrace = new ArrayList<>();
		for (int i = 0; i <= 20; i++) {
			straightTrace.add(new PointerSample(100 + i * 12.0, 200.0, i * 20L, "pointermove"));
		}
		String botPayload = new ObjectMapper().writeValueAsString(new PageController.CursorVerifyRequest(straightTrace));
		mockMvc.perform(post("/check/cursor")
						.cookie(botVisitor, botActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(botPayload))
				.andExpect(status().isOk());
		mockMvc.perform(get("/thanks").cookie(botVisitor, botActor)).andExpect(status().isOk());

		verify(mockClient, times(1)).trackEvent("check_started", "exp-bot-fail");
		verify(mockClient, times(1)).trackEvent("check_failed", "exp-bot-fail");
		verify(mockClient, times(1)).trackEvent("correct_decision", "exp-bot-fail");
		verify(mockClient, never()).trackEvent("check_passed", "exp-bot-fail");
		verify(mockClient, never()).trackEvent("thank_you_reached", "exp-bot-fail");
		verifyNoMoreInteractions(mockClient);
	}

	@Test
	void experimentEventsOmitCorrectDecisionWhenWrongAndSendNothingForFallbackOrFailure() throws Exception {
		FlagsmithClient mockClient = mock(FlagsmithClient.class);
		FlagService mockFlags = mock(FlagService.class);
		when(mockFlags.resolveBotCheck("exp-bot-pass"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FLAGSMITH));
		when(mockFlags.resolveBotCheck("exp-human-fail"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FLAGSMITH));
		when(mockFlags.resolveBotCheck("exp-fallback"))
				.thenReturn(new FlagResolution(FlagService.VARIANT_IMAGE_CLICK, FlagService.SOURCE_FALLBACK));

		VisitorSessionService isolatedSessions = new VisitorSessionService(
				imageChallengeService,
				new ExperimentEvents(mockClient),
				tempDir.resolve("exp-events-wrong-fallback.jsonl").toString());
		PageController controller = new PageController(
				mockFlags,
				isolatedSessions,
				imageChallengeService,
				cursorMotionScorer,
				new MockEnvironment(),
				false);
		MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
				.setViewResolvers(new InternalResourceViewResolver("/templates/", ".html"))
				.build();

		ObjectMapper mapper = new ObjectMapper();

		// Bot passes image_click -> wrong decision: check_started, check_passed, thank_you_reached sent; correct_decision NOT sent
		Cookie botVisitor = new Cookie("visitor_id", "exp-bot-pass");
		Cookie botActor = new Cookie("sim_actor", "bot");
		mockMvc.perform(get("/check").cookie(botVisitor, botActor)).andExpect(status().isOk());
		ImageChallenge botChallenge = isolatedSessions.getAttempt("exp-bot-pass").getImageChallenge();
		List<Integer> botTargetSlots = botChallenge.tiles().stream()
				.filter(tile -> botChallenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.toList();
		mockMvc.perform(post("/check/image")
						.cookie(botVisitor, botActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(mapper.writeValueAsString(new PageController.ImageVerifyRequest(botTargetSlots))))
				.andExpect(status().isOk());
		mockMvc.perform(get("/thanks").cookie(botVisitor, botActor)).andExpect(status().isOk());

		verify(mockClient, times(1)).trackEvent("check_started", "exp-bot-pass");
		verify(mockClient, times(1)).trackEvent("check_passed", "exp-bot-pass");
		verify(mockClient, times(1)).trackEvent("thank_you_reached", "exp-bot-pass");
		verify(mockClient, never()).trackEvent("correct_decision", "exp-bot-pass");

		// Human fails image_click -> wrong decision: check_started, check_failed sent; correct_decision NOT sent
		Cookie humanVisitor = new Cookie("visitor_id", "exp-human-fail");
		Cookie humanActor = new Cookie("sim_actor", "human");
		mockMvc.perform(get("/check").cookie(humanVisitor, humanActor)).andExpect(status().isOk());
		mockMvc.perform(post("/check/image")
						.cookie(humanVisitor, humanActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(mapper.writeValueAsString(new PageController.ImageVerifyRequest(List.of()))))
				.andExpect(status().isOk());

		verify(mockClient, times(1)).trackEvent("check_started", "exp-human-fail");
		verify(mockClient, times(1)).trackEvent("check_failed", "exp-human-fail");
		verify(mockClient, never()).trackEvent("correct_decision", "exp-human-fail");

		// Fallback visitor -> nothing sent to Flagsmith
		Cookie fallbackVisitor = new Cookie("visitor_id", "exp-fallback");
		mockMvc.perform(get("/check").cookie(fallbackVisitor, humanActor)).andExpect(status().isOk());
		ImageChallenge fallbackChallenge = isolatedSessions.getAttempt("exp-fallback").getImageChallenge();
		List<Integer> fallbackTargets = fallbackChallenge.tiles().stream()
				.filter(tile -> fallbackChallenge.targetCategory().equals(tile.category()))
				.map(Tile::slot)
				.toList();
		mockMvc.perform(post("/check/image")
						.cookie(fallbackVisitor, humanActor)
						.contentType(MediaType.APPLICATION_JSON)
						.content(mapper.writeValueAsString(new PageController.ImageVerifyRequest(fallbackTargets))))
				.andExpect(status().isOk());
		mockMvc.perform(get("/thanks").cookie(fallbackVisitor, humanActor)).andExpect(status().isOk());

		verify(mockClient, never()).trackEvent(anyString(), org.mockito.ArgumentMatchers.eq("exp-fallback"));
		verifyNoMoreInteractions(mockClient);

		// Failure inside trackEvent must never break visitor requests
		FlagsmithClient failingClient = mock(FlagsmithClient.class);
		doThrow(new RuntimeException("events endpoint down"))
				.when(failingClient).trackEvent(anyString(), anyString());
		ExperimentEvents resilientEvents = new ExperimentEvents(failingClient);
		resilientEvents.recordCheckStarted("err-visitor", FlagService.SOURCE_FLAGSMITH);
		resilientEvents.recordCheckSubmitted("err-visitor", FlagService.SOURCE_FLAGSMITH, true, true);
		resilientEvents.recordThankYouReached("err-visitor", FlagService.SOURCE_FLAGSMITH);
		verify(failingClient, times(1)).trackEvent("check_started", "err-visitor");
		verify(failingClient, times(1)).trackEvent("check_passed", "err-visitor");
		verify(failingClient, times(1)).trackEvent("correct_decision", "err-visitor");
		verify(failingClient, times(1)).trackEvent("thank_you_reached", "err-visitor");
	}

}
