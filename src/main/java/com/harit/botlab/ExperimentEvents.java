package com.harit.botlab;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.flagsmith.FlagsmithClient;

/**
 * Centralises all Flagsmith experiment conversion event tracking so events are
 * sent at most once per visitor, only for Flagsmith-bucketed visitors, and
 * failures never disrupt visitor requests.
 */
@Service
public class ExperimentEvents {

	private static final Logger log = LoggerFactory.getLogger(ExperimentEvents.class);

	public static final String EVENT_CHECK_STARTED = "check_started";
	public static final String EVENT_CHECK_PASSED = "check_passed";
	public static final String EVENT_CHECK_FAILED = "check_failed";
	public static final String EVENT_THANK_YOU_REACHED = "thank_you_reached";
	public static final String EVENT_CORRECT_DECISION = "correct_decision";

	private final FlagsmithClient flagsmithClient;
	private final ConcurrentHashMap<String, Set<String>> sentEventsByVisitor = new ConcurrentHashMap<>();

	public ExperimentEvents(FlagsmithClient flagsmithClient) {
		this.flagsmithClient = flagsmithClient;
	}

	public void recordCheckStarted(String visitorId, String flagSource) {
		sendOnce(EVENT_CHECK_STARTED, visitorId, flagSource);
	}

	public void recordCheckSubmitted(String visitorId, String flagSource, boolean passed, Boolean correctDecision) {
		sendOnce(passed ? EVENT_CHECK_PASSED : EVENT_CHECK_FAILED, visitorId, flagSource);
		if (Boolean.TRUE.equals(correctDecision)) {
			sendOnce(EVENT_CORRECT_DECISION, visitorId, flagSource);
		}
	}

	public void recordThankYouReached(String visitorId, String flagSource) {
		sendOnce(EVENT_THANK_YOU_REACHED, visitorId, flagSource);
	}

	private void sendOnce(String eventName, String visitorId, String flagSource) {
		if (!FlagService.SOURCE_FLAGSMITH.equals(flagSource)
				|| visitorId == null
				|| visitorId.isBlank()) {
			return;
		}
		Set<String> sent = sentEventsByVisitor.computeIfAbsent(visitorId, ignored -> ConcurrentHashMap.newKeySet());
		if (!sent.add(eventName)) {
			return;
		}
		try {
			flagsmithClient.trackEvent(eventName, visitorId);
		} catch (Exception e) {
			log.warn("Failed to send Flagsmith event '{}' for visitor '{}'", eventName, visitorId, e);
		}
	}

}
