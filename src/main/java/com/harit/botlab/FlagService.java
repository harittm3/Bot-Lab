package com.harit.botlab;

import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.JsonNode;
import com.flagsmith.FlagsmithClient;
import com.flagsmith.models.BaseFlag;

@Service
public class FlagService {

	private static final Logger log = LoggerFactory.getLogger(FlagService.class);

	public static final String BOT_CHECK_FLAG = "bot_check";
	public static final String VARIANT_IMAGE_CLICK = "image_click";
	public static final String VARIANT_CURSOR_MOTION = "cursor_motion";
	public static final String DEFAULT_CHECK = VARIANT_IMAGE_CLICK;
	public static final String SOURCE_FLAGSMITH = "flagsmith";
	public static final String SOURCE_FALLBACK = "fallback";

	private final FlagsmithClient flagsmithClient;
	private final String serverKey;
	private final AtomicBoolean loggedRawValueClass = new AtomicBoolean(false);

	public FlagService(FlagsmithClient flagsmithClient, @Value("${flagsmith.server-key:}") String serverKey) {
		this.flagsmithClient = flagsmithClient;
		this.serverKey = serverKey;
	}

	/**
	 * Resolved flag variant paired with its origin so fallback visitors can be
	 * excluded from experiment metrics later.
	 */
	public record FlagResolution(String value, String source) {
		public boolean isFromFlagsmith() {
			return SOURCE_FLAGSMITH.equals(source);
		}
	}

	public FlagResolution resolveBotCheck(String visitorId) {
		if (serverKey.isBlank()) {
			// Avoid an unnecessary failing HTTP call when FLAGSMITH_SERVER_KEY is unset
			log.warn("FLAGSMITH_SERVER_KEY is not set; falling back to '{}'", DEFAULT_CHECK);
			return new FlagResolution(DEFAULT_CHECK, SOURCE_FALLBACK);
		}
		try {
			BaseFlag flag = flagsmithClient.getExperimentFlag(BOT_CHECK_FLAG, visitorId);
			if (flag == null || !Boolean.TRUE.equals(flag.getEnabled())) {
				log.warn("Flagsmith feature '{}' is disabled; falling back to '{}'", BOT_CHECK_FLAG, DEFAULT_CHECK);
				return new FlagResolution(DEFAULT_CHECK, SOURCE_FALLBACK);
			}
			String mapped = mapToCheckVariant(extractStringValue(flag.getValue()));
			if (mapped != null) {
				return new FlagResolution(mapped, SOURCE_FLAGSMITH);
			}
			log.warn("Unexpected '{}' value '{}'; falling back to '{}'", BOT_CHECK_FLAG, flag.getValue(), DEFAULT_CHECK);
			return new FlagResolution(DEFAULT_CHECK, SOURCE_FALLBACK);
		} catch (Exception e) {
			// Catch network, SDK, and missing-flag errors so visitors are never blocked by Flagsmith outages
			log.warn("Flagsmith lookup failed for visitor '{}'; falling back to '{}'", visitorId, DEFAULT_CHECK, e);
			return new FlagResolution(DEFAULT_CHECK, SOURCE_FALLBACK);
		}
	}

	private String mapToCheckVariant(String value) {
		if (VARIANT_IMAGE_CLICK.equals(value)) {
			return VARIANT_IMAGE_CLICK;
		}
		if (VARIANT_CURSOR_MOTION.equals(value)) {
			return VARIANT_CURSOR_MOTION;
		}
		return null;
	}

	private String extractStringValue(Object rawValue) {
		if (rawValue == null) {
			return "";
		}
		if (loggedRawValueClass.compareAndSet(false, true)) {
			// Log once so we can verify whether the SDK returns a Jackson JsonNode or plain String at runtime
			log.info("Flagsmith '{}' rawValue class: {}", BOT_CHECK_FLAG, rawValue.getClass().getName());
		}
		// Jackson NullNode returns the default "" from asText(""), while TextNode strips JSON quotes
		if (rawValue instanceof JsonNode node) {
			return node.asText("").trim();
		}
		return rawValue.toString().trim();
	}

}
