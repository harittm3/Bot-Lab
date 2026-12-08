package com.harit.botlab;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.harit.botlab.FlagService.FlagResolution;
import com.harit.botlab.ImageChallengeService.ImageChallenge;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

/**
 * Tracks one-attempt-per-visitor state in memory and appends finalized check
 * outcomes to a local JSONL file so experiment results survive restarts.
 */
@Service
public class VisitorSessionService {

	private static final Logger log = LoggerFactory.getLogger(VisitorSessionService.class);

	public enum AttemptStatus {
		PENDING,
		PASSED,
		FAILED
	}

	public static final class VisitorAttempt {
		private final String visitorId;
		private final String checkType;
		private final String flagSource;
		private final long startedAtMs;
		private final ImageChallenge imageChallenge;
		private final AtomicBoolean thankYouReached = new AtomicBoolean(false);
		private AttemptStatus status = AttemptStatus.PENDING;
		private Long completedAtMs;
		private Long durationMs;
		private String reason;

		VisitorAttempt(
				String visitorId,
				String checkType,
				String flagSource,
				long startedAtMs,
				ImageChallenge imageChallenge) {
			this.visitorId = visitorId;
			this.checkType = checkType;
			this.flagSource = flagSource;
			this.startedAtMs = startedAtMs;
			this.imageChallenge = imageChallenge;
		}

		public String getVisitorId() {
			return visitorId;
		}

		public String getCheckType() {
			return checkType;
		}

		public String getFlagSource() {
			return flagSource;
		}

		public long getStartedAtMs() {
			return startedAtMs;
		}

		public ImageChallenge getImageChallenge() {
			return imageChallenge;
		}

		public synchronized AttemptStatus getStatus() {
			return status;
		}

		public synchronized boolean isFinalized() {
			return status != AttemptStatus.PENDING;
		}

		public synchronized boolean isPassed() {
			return status == AttemptStatus.PASSED;
		}

		public synchronized Long getCompletedAtMs() {
			return completedAtMs;
		}

		public synchronized Long getDurationMs() {
			return durationMs;
		}

		public synchronized String getReason() {
			return reason;
		}

		synchronized boolean tryFinalize(boolean passed, String reason, long completedAtMs) {
			if (this.status != AttemptStatus.PENDING) {
				return false;
			}
			this.status = passed ? AttemptStatus.PASSED : AttemptStatus.FAILED;
			this.completedAtMs = completedAtMs;
			this.durationMs = Math.max(0L, completedAtMs - this.startedAtMs);
			this.reason = reason;
			return true;
		}

		boolean markThankYouReached() {
			return thankYouReached.compareAndSet(false, true);
		}
	}

	public record OutcomeRecord(
			String visitorId,
			String flagValue,
			String flagSource,
			String outcome,
			String failReason,
			long durationMs,
			String actor,
			Boolean correctDecision,
			String timestamp) {
	}

	private final ConcurrentHashMap<String, VisitorAttempt> attempts = new ConcurrentHashMap<>();
	private final ImageChallengeService imageChallengeService;
	private final ExperimentEvents experimentEvents;
	private final ObjectMapper objectMapper = new ObjectMapper();
	private final Path outcomesFile;
	private final Object fileLock = new Object();

	public VisitorSessionService(
			ImageChallengeService imageChallengeService,
			ExperimentEvents experimentEvents,
			@Value("${botlab.outcomes-file:data/outcomes.jsonl}") String outcomesFile) {
		this.imageChallengeService = imageChallengeService;
		this.experimentEvents = experimentEvents;
		this.outcomesFile = Path.of(outcomesFile);
	}

	public VisitorAttempt getAttempt(String visitorId) {
		if (visitorId == null || visitorId.isBlank()) {
			return null;
		}
		return attempts.get(visitorId);
	}

	public VisitorAttempt getOrCreatePendingAttempt(String visitorId, FlagResolution resolution) {
		AtomicBoolean created = new AtomicBoolean(false);
		VisitorAttempt attempt = attempts.computeIfAbsent(visitorId, id -> {
			created.set(true);
			ImageChallenge challenge = FlagService.VARIANT_IMAGE_CLICK.equals(resolution.value())
					? imageChallengeService.createChallenge()
					: null;
			return new VisitorAttempt(
					id,
					resolution.value(),
					resolution.source(),
					System.currentTimeMillis(),
					challenge);
		});
		if (created.get()) {
			experimentEvents.recordCheckStarted(visitorId, attempt.getFlagSource());
		}
		return attempt;
	}

	public VisitorAttempt completeAttempt(String visitorId, boolean passed, String reason) {
		VisitorAttempt attempt = attempts.get(visitorId);
		if (attempt == null) {
			return null;
		}
		long now = System.currentTimeMillis();
		if (attempt.tryFinalize(passed, reason, now)) {
			appendOutcome(attempt);
		}
		return attempt;
	}

	public void recordThankYouReached(String visitorId) {
		VisitorAttempt attempt = getAttempt(visitorId);
		if (attempt != null && attempt.isFinalized() && attempt.isPassed() && attempt.markThankYouReached()) {
			experimentEvents.recordThankYouReached(visitorId, attempt.getFlagSource());
		}
	}

	public void resetAttempt(String visitorId) {
		if (visitorId != null && !visitorId.isBlank()) {
			attempts.remove(visitorId);
		}
	}

	public void resetAllAttempts() {
		attempts.clear();
	}

	private void appendOutcome(VisitorAttempt attempt) {
		// Ground truth sim_actor is read ONLY here for outcome logging and never influences pass/fail logic.
		String actor = readSimActorCookie();
		boolean passed = attempt.isPassed();
		Boolean correctDecision = computeCorrectDecision(actor, passed);
		experimentEvents.recordCheckSubmitted(attempt.getVisitorId(), attempt.getFlagSource(), passed, correctDecision);

		OutcomeRecord record = new OutcomeRecord(
				attempt.getVisitorId(),
				attempt.getCheckType(),
				attempt.getFlagSource(),
				passed ? "passed" : "failed",
				passed ? null : attempt.getReason(),
				attempt.getDurationMs(),
				actor,
				correctDecision,
				Instant.ofEpochMilli(attempt.getCompletedAtMs()).toString());
		synchronized (fileLock) {
			try {
				Path parent = outcomesFile.getParent();
				if (parent != null) {
					Files.createDirectories(parent);
				}
				String line = objectMapper.writeValueAsString(record) + System.lineSeparator();
				Files.writeString(outcomesFile, line, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
			} catch (IOException e) {
				log.warn("Failed to append outcome for visitor '{}' to {}", attempt.getVisitorId(), outcomesFile, e);
			}
		}
	}

	private String readSimActorCookie() {
		RequestAttributes attrs = RequestContextHolder.getRequestAttributes();
		if (!(attrs instanceof ServletRequestAttributes servletAttrs)) {
			return null;
		}
		HttpServletRequest request = servletAttrs.getRequest();
		Cookie[] cookies = request.getCookies();
		if (cookies == null) {
			return null;
		}
		for (Cookie cookie : cookies) {
			if ("sim_actor".equals(cookie.getName())) {
				String value = cookie.getValue();
				if ("human".equals(value) || "bot".equals(value)) {
					return value;
				}
				return null;
			}
		}
		return null;
	}

	private Boolean computeCorrectDecision(String actor, boolean passed) {
		if ("human".equals(actor)) {
			return passed;
		}
		if ("bot".equals(actor)) {
			return !passed;
		}
		return null;
	}

}
