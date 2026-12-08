package com.harit.botlab;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.CookieValue;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

import com.harit.botlab.CursorMotionScorer.PointerSample;
import com.harit.botlab.CursorMotionScorer.ScorerResult;
import com.harit.botlab.FlagService.FlagResolution;
import com.harit.botlab.ImageChallengeService.ImageChallenge;
import com.harit.botlab.ImageChallengeService.Tile;
import com.harit.botlab.VisitorSessionService.VisitorAttempt;

import jakarta.servlet.http.HttpServletResponse;

@Controller
public class PageController {

	private static final Logger log = LoggerFactory.getLogger(PageController.class);
	private static final String VISITOR_COOKIE = "visitor_id";
	private static final List<Integer> GRID_SLOTS = List.of(0, 1, 2, 3, 4, 5, 6, 7, 8);

	private final FlagService flagService;
	private final VisitorSessionService sessionService;
	private final ImageChallengeService imageChallengeService;
	private final CursorMotionScorer cursorMotionScorer;
	private final Environment environment;
	private final boolean devResetEnabled;

	public record ImageVerifyRequest(List<Integer> selectedSlots) {
	}

	public record CursorVerifyRequest(List<PointerSample> samples) {
	}

	public PageController(
			FlagService flagService,
			VisitorSessionService sessionService,
			ImageChallengeService imageChallengeService,
			CursorMotionScorer cursorMotionScorer,
			Environment environment,
			@Value("${botlab.dev-reset-enabled:false}") boolean devResetEnabled) {
		this.flagService = flagService;
		this.sessionService = sessionService;
		this.imageChallengeService = imageChallengeService;
		this.cursorMotionScorer = cursorMotionScorer;
		this.environment = environment;
		this.devResetEnabled = devResetEnabled;
	}

	@GetMapping("/")
	public String home() {
		return "home";
	}

	@GetMapping("/check")
	public String check(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			HttpServletResponse response,
			Model model) {
		if (visitorId == null || visitorId.isBlank()) {
			// Persist a stable anonymous identity so Flagsmith assigns the same split across refreshes
			visitorId = UUID.randomUUID().toString();
			ResponseCookie cookie = buildVisitorCookie(visitorId, Duration.ofDays(365));
			response.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
		}

		// Enforce one attempt per visitor: completed visitors go directly to their outcome page
		VisitorAttempt attempt = sessionService.getAttempt(visitorId);
		if (attempt != null && attempt.isFinalized()) {
			return attempt.isPassed() ? "redirect:/thanks" : "redirect:/blocked";
		}

		if (attempt == null) {
			FlagResolution resolution = flagService.resolveBotCheck(visitorId);
			log.debug("Visitor '{}' resolved bot_check={} (source={})", visitorId, resolution.value(), resolution.source());
			attempt = sessionService.getOrCreatePendingAttempt(visitorId, resolution);
		}

		model.addAttribute("visitorId", visitorId);
		model.addAttribute("checkType", attempt.getCheckType());
		model.addAttribute("source", attempt.getFlagSource());
		boolean simMode = environment != null && environment.acceptsProfiles(Profiles.of("sim"));
		model.addAttribute("simMode", simMode);
		if (FlagService.VARIANT_IMAGE_CLICK.equals(attempt.getCheckType()) && attempt.getImageChallenge() != null) {
			ImageChallenge challenge = attempt.getImageChallenge();
			model.addAttribute("targetPrompt", challenge.targetPrompt());
			model.addAttribute("tileSlots", GRID_SLOTS);
			if (simMode) {
				// Only expose ground-truth data-answer attributes when the 'sim' profile is active
				List<Boolean> tileAnswers = challenge.tiles().stream()
						.map(tile -> challenge.targetCategory().equals(tile.category()))
						.toList();
				model.addAttribute("tileAnswers", tileAnswers);
			}
		}
		return "check";
	}

	@GetMapping("/check/tile/{slot}")
	@ResponseBody
	public ResponseEntity<byte[]> challengeTile(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			@PathVariable int slot) throws IOException {
		VisitorAttempt attempt = sessionService.getAttempt(visitorId);
		if (attempt == null || attempt.getImageChallenge() == null || slot < 0 || slot >= 9) {
			return ResponseEntity.notFound().build();
		}
		ImageChallenge challenge = attempt.getImageChallenge();
		Tile tile = challenge.tiles().get(slot);
		ClassPathResource resource = new ClassPathResource(tile.resourcePath());
		if (!resource.exists()) {
			return ResponseEntity.notFound().build();
		}
		byte[] bytes = resource.getInputStream().readAllBytes();
		return ResponseEntity.ok()
				.contentType(MediaType.valueOf("image/svg+xml"))
				.cacheControl(CacheControl.noStore())
				.body(bytes);
	}

	@PostMapping("/check/image")
	@ResponseBody
	public ResponseEntity<Map<String, Object>> verifyImageCheck(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			@RequestBody(required = false) ImageVerifyRequest request) {
		VisitorAttempt attempt = sessionService.getAttempt(visitorId);
		if (attempt == null) {
			return ResponseEntity.badRequest().body(Map.of("error", "No active check session"));
		}
		if (attempt.isFinalized()) {
			return ResponseEntity.ok(completedResponse(attempt, true));
		}
		if (!FlagService.VARIANT_IMAGE_CLICK.equals(attempt.getCheckType())) {
			return ResponseEntity.badRequest().body(Map.of("error", "Assigned check is not image_click"));
		}

		List<Integer> selected = request != null && request.selectedSlots() != null
				? request.selectedSlots()
				: List.of();
		boolean passed = imageChallengeService.verifySelection(attempt.getImageChallenge(), selected);
		String reason = passed ? "matched_all_targets" : "wrong_image_selection";
		sessionService.completeAttempt(visitorId, passed, reason);
		return ResponseEntity.ok(completedResponse(attempt, false));
	}

	@PostMapping("/check/cursor")
	@ResponseBody
	public ResponseEntity<Map<String, Object>> verifyCursorCheck(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			@RequestBody(required = false) CursorVerifyRequest request) {
		VisitorAttempt attempt = sessionService.getAttempt(visitorId);
		if (attempt == null) {
			return ResponseEntity.badRequest().body(Map.of("error", "No active check session"));
		}
		if (attempt.isFinalized()) {
			return ResponseEntity.ok(completedResponse(attempt, true));
		}
		if (!FlagService.VARIANT_CURSOR_MOTION.equals(attempt.getCheckType())) {
			return ResponseEntity.badRequest().body(Map.of("error", "Assigned check is not cursor_motion"));
		}

		List<PointerSample> samples = request != null && request.samples() != null
				? request.samples()
				: List.of();
		ScorerResult result = cursorMotionScorer.evaluate(samples);
		sessionService.completeAttempt(visitorId, result.human(), result.reason());
		return ResponseEntity.ok(Map.of(
				"passed", attempt.isPassed(),
				"alreadyCompleted", false,
				"redirectUrl", attempt.isPassed() ? "/thanks" : "/blocked",
				"reason", attempt.getReason(),
				"score", result.score()));
	}

	@GetMapping("/thanks")
	public String thanks(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			Model model) {
		sessionService.recordThankYouReached(visitorId);
		populateOutcomeModel(visitorId, model);
		return "thanks";
	}

	@GetMapping("/blocked")
	public String blocked(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			Model model) {
		populateOutcomeModel(visitorId, model);
		return "blocked";
	}

	@PostMapping("/dev/reset")
	public String devReset(
			@CookieValue(name = VISITOR_COOKIE, required = false) String visitorId,
			@RequestParam(name = "scope", defaultValue = "visitor") String scope,
			HttpServletResponse response) {
		if (!devResetEnabled) {
			response.setStatus(HttpStatus.NOT_FOUND.value());
			return "blocked";
		}
		if ("all".equalsIgnoreCase(scope)) {
			sessionService.resetAllAttempts();
		} else {
			sessionService.resetAttempt(visitorId);
		}
		// Expire cookie so the next visit simulates a fresh visitor identity
		response.addHeader(HttpHeaders.SET_COOKIE, buildVisitorCookie("", Duration.ZERO).toString());
		return "redirect:/";
	}

	private void populateOutcomeModel(String visitorId, Model model) {
		model.addAttribute("devResetEnabled", devResetEnabled);
		VisitorAttempt attempt = sessionService.getAttempt(visitorId);
		if (attempt != null && attempt.isFinalized()) {
			model.addAttribute("checkType", attempt.getCheckType());
			model.addAttribute("reason", attempt.getReason());
			model.addAttribute("durationMs", attempt.getDurationMs());
		}
	}

	private Map<String, Object> completedResponse(VisitorAttempt attempt, boolean alreadyCompleted) {
		return Map.of(
				"passed", attempt.isPassed(),
				"alreadyCompleted", alreadyCompleted,
				"redirectUrl", attempt.isPassed() ? "/thanks" : "/blocked",
				"reason", attempt.getReason() != null ? attempt.getReason() : "");
	}

	private ResponseCookie buildVisitorCookie(String value, Duration maxAge) {
		return ResponseCookie.from(VISITOR_COOKIE, value)
				.httpOnly(true)
				.sameSite("Lax")
				.path("/")
				.maxAge(maxAge)
				.build();
	}

}
