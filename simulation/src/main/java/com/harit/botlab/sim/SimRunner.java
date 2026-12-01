package com.harit.botlab.sim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.Cookie;

/**
 * Sequential headless Playwright runner that simulates human, dumb_bot, and smart_bot
 * visitors against Bot-Defense Lab and prints per-visit and per-variant metrics.
 */
public class SimRunner {

	enum ActorType {
		HUMAN("human", "human"),
		DUMB_BOT("dumb_bot", "bot"),
		SMART_BOT("smart_bot", "bot");

		private final String label;
		private final String cookieValue;

		ActorType(String label, String cookieValue) {
			this.label = label;
			this.cookieValue = cookieValue;
		}

		String label() {
			return label;
		}

		String cookieValue() {
			return cookieValue;
		}

		boolean isHuman() {
			return this == HUMAN;
		}
	}

	record Config(int visits, String baseUrl, long seed) {
	}

	record VisitOutcome(ActorType actor, String flagValue, boolean passed, long durationMs) {
		boolean isCorrectDecision() {
			return actor.isHuman() ? passed : !passed;
		}
	}

	public static void main(String[] args) {
		Config config = parseArgs(args);
		Random rng = new Random(config.seed());
		List<ActorType> schedule = buildShuffledSchedule(config.visits(), rng);

		System.out.printf("Starting simulation: visits=%d baseUrl=%s seed=%d%n",
				config.visits(), config.baseUrl(), config.seed());

		List<VisitOutcome> outcomes = new ArrayList<>(config.visits());

		try (Playwright playwright = Playwright.create();
				Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true))) {
			for (int i = 0; i < schedule.size(); i++) {
				ActorType actor = schedule.get(i);
				VisitOutcome outcome = runSingleVisit(browser, config.baseUrl(), actor, rng);
				outcomes.add(outcome);
				System.out.printf("[%03d/%03d] actor=%-9s flag=%-13s outcome=%-6s durationMs=%d%n",
						i + 1,
						config.visits(),
						actor.label(),
						outcome.flagValue(),
						outcome.passed() ? "passed" : "failed",
						outcome.durationMs());
			}
		}

		printSummary(outcomes);
	}

	private static VisitOutcome runSingleVisit(Browser browser, String baseUrl, ActorType actor, Random rng) {
		// Fresh BrowserContext guarantees fresh cookies and a new visitor_id per simulated visitor
		try (BrowserContext context = browser.newContext(new Browser.NewContextOptions().setViewportSize(1280, 800))) {
			context.addCookies(List.of(new Cookie("sim_actor", actor.cookieValue()).setUrl(baseUrl)));
			Page page = context.newPage();

			page.navigate(baseUrl + "/");
			page.locator("a.btn").click();
			page.waitForURL("**/check");
			page.locator("#check-app").waitFor();

			String flagValue = page.locator("#check-app").getAttribute("data-check-type");
			long checkLoadNs = System.nanoTime();

			if ("image_click".equals(flagValue)) {
				performImageCheck(page, actor, rng);
			} else if ("cursor_motion".equals(flagValue)) {
				performCursorCheck(page, actor, rng);
			} else {
				throw new IllegalStateException("Unexpected check type: " + flagValue);
			}

			long submitNs = System.nanoTime();
			page.waitForURL(url -> url.endsWith("/thanks") || url.endsWith("/blocked"));
			boolean passed = page.url().endsWith("/thanks");
			long durationMs = Math.max(1L, (submitNs - checkLoadNs) / 1_000_000L);
			return new VisitOutcome(actor, flagValue, passed, durationMs);
		}
	}

	private static void performImageCheck(Page page, ActorType actor, Random rng) {
		Locator tiles = page.locator(".tile-btn");
		int count = tiles.count();
		if (count != 9) {
			throw new IllegalStateException("Expected 9 image tiles, found " + count);
		}

		switch (actor) {
			case DUMB_BOT -> {
				List<Integer> slots = new ArrayList<>();
				for (int i = 0; i < count; i++) {
					slots.add(i);
				}
				Collections.shuffle(slots, rng);
				for (int i = 0; i < 3; i++) {
					sleepMs(40);
					tiles.nth(slots.get(i)).click();
				}
				sleepMs(40);
			}
			case SMART_BOT -> {
				for (int i = 0; i < count; i++) {
					if ("true".equals(tiles.nth(i).getAttribute("data-answer"))) {
						sleepMs(35);
						tiles.nth(i).click();
					}
				}
				sleepMs(35);
			}
			case HUMAN -> {
				// Short scaled think time before starting clicks
				sleepMs(200 + rng.nextInt(300));
				List<Integer> targetSlots = new ArrayList<>();
				List<Integer> otherSlots = new ArrayList<>();
				for (int i = 0; i < count; i++) {
					if ("true".equals(tiles.nth(i).getAttribute("data-answer"))) {
						targetSlots.add(i);
					} else {
						otherSlots.add(i);
					}
				}
				Collections.shuffle(targetSlots, rng);
				Collections.shuffle(otherSlots, rng);

				List<Integer> toClick = new ArrayList<>(3);
				// 8% human slip rate (within 5-10%): replace one target tile with a wrong tile
				boolean makeSlip = rng.nextDouble() < 0.08 && targetSlots.size() >= 2 && !otherSlots.isEmpty();
				if (makeSlip) {
					toClick.add(targetSlots.get(0));
					toClick.add(targetSlots.get(1));
					toClick.add(otherSlots.get(0));
				} else {
					toClick.addAll(targetSlots);
				}
				Collections.shuffle(toClick, rng);

				for (int slot : toClick) {
					tiles.nth(slot).click();
					sleepMs(70 + rng.nextInt(110));
				}
				sleepMs(80 + rng.nextInt(100));
			}
		}

		page.locator("#verify-image-btn").click();
	}

	private static void performCursorCheck(Page page, ActorType actor, Random rng) {
		Locator continueBtn = page.locator("#continue-cursor-btn");
		BoundingBox box = continueBtn.boundingBox();
		if (box == null) {
			throw new IllegalStateException("Continue button bounding box is unavailable");
		}

		double startX = 90.0 + rng.nextDouble() * 140.0;
		double startY = 90.0 + rng.nextDouble() * 140.0;
		double endX = box.x + box.width / 2.0;
		double endY = box.y + box.height / 2.0;

		if (actor == ActorType.HUMAN) {
			endX = box.x + box.width * (0.30 + 0.40 * rng.nextDouble());
			endY = box.y + box.height * (0.30 + 0.40 * rng.nextDouble());
		}

		// Position cursor at start before sweeping across the page toward Continue
		page.mouse().move(startX, startY);
		sleepMs(30);

		switch (actor) {
			case DUMB_BOT -> {
				int steps = 14;
				for (int k = 1; k <= steps; k++) {
					double t = (double) k / steps;
					sleepMs(20);
					double x = startX + t * (endX - startX);
					double y = startY + t * (endY - startY);
					page.mouse().move(x, y);
				}
				page.mouse().down();
				sleepMs(20);
				page.mouse().up();
			}
			case SMART_BOT -> {
				int steps = 28;
				double dx = endX - startX;
				double dy = endY - startY;
				double len = Math.max(1.0, Math.hypot(dx, dy));
				double nx = -dy / len;
				double ny = dx / len;
				double ctrlX = (startX + endX) / 2.0 + nx * 45.0;
				double ctrlY = (startY + endY) / 2.0 + ny * 45.0;

				for (int k = 1; k <= steps; k++) {
					double t = (double) k / steps;
					sleepMs(k == steps / 2 ? 65 : 16);
					double omt = 1.0 - t;
					double x = omt * omt * startX + 2 * omt * t * ctrlX + t * t * endX;
					double y = omt * omt * startY + 2 * omt * t * ctrlY + t * t * endY;
					if (k < steps) {
						double wobble = 2.2 * Math.sin(k * 0.9);
						x += nx * wobble;
						y += ny * wobble;
					}
					page.mouse().move(x, y);
				}
				page.mouse().down();
				sleepMs(16);
				page.mouse().up();
			}
			case HUMAN -> {
				double speedFactor = 0.75 + rng.nextDouble() * 0.65;
				double dx = endX - startX;
				double dy = endY - startY;
				double len = Math.max(1.0, Math.hypot(dx, dy));
				double nx = -dy / len;
				double ny = dx / len;
				double side = rng.nextBoolean() ? 1.0 : -1.0;

				double c1Offset = side * (35.0 + rng.nextDouble() * 55.0);
				double c2Offset = side * (15.0 + rng.nextDouble() * 45.0) + rng.nextGaussian() * 14.0;
				double c1X = startX + dx * 0.30 + nx * c1Offset;
				double c1Y = startY + dy * 0.30 + ny * c1Offset;
				double c2X = startX + dx * 0.72 + nx * c2Offset;
				double c2Y = startY + dy * 0.72 + ny * c2Offset;

				int steps = 26 + rng.nextInt(14);
				int midPauseStep = (int) (steps * (0.45 + rng.nextDouble() * 0.25));
				boolean secondSettlePause = rng.nextBoolean();

				for (int k = 1; k <= steps; k++) {
					double p = (double) k / steps;
					// Cosine ease-in-out produces natural slow-fast-slow spatial velocity
					double u = 0.5 - 0.5 * Math.cos(Math.PI * p);
					long stepDelay = Math.round((9.0 + 14.0 * (1.0 - Math.sin(Math.PI * p))) * speedFactor)
							+ rng.nextInt(7);
					if (k == midPauseStep) {
						stepDelay += 60 + rng.nextInt(60);
					}
					sleepMs(stepDelay);

					double omt = 1.0 - u;
					double x = omt * omt * omt * startX
							+ 3 * omt * omt * u * c1X
							+ 3 * omt * u * u * c2X
							+ u * u * u * endX;
					double y = omt * omt * omt * startY
							+ 3 * omt * omt * u * c1Y
							+ 3 * omt * u * u * c2Y
							+ u * u * u * endY;

					if (k < steps) {
						x += rng.nextGaussian() * 1.8;
						y += rng.nextGaussian() * 1.8;
					}
					page.mouse().move(x, y);
				}

				if (secondSettlePause) {
					sleepMs(55 + rng.nextInt(55));
				}
				page.mouse().down();
				sleepMs(35 + rng.nextInt(45));
				page.mouse().up();
			}
		}
	}

	private static List<ActorType> buildShuffledSchedule(int visits, Random rng) {
		int humanCount = (int) Math.round(visits * 0.50);
		int dumbBotCount = (int) Math.round(visits * 0.30);
		int smartBotCount = Math.max(0, visits - humanCount - dumbBotCount);

		List<ActorType> schedule = new ArrayList<>(visits);
		for (int i = 0; i < humanCount; i++) {
			schedule.add(ActorType.HUMAN);
		}
		for (int i = 0; i < dumbBotCount; i++) {
			schedule.add(ActorType.DUMB_BOT);
		}
		for (int i = 0; i < smartBotCount; i++) {
			schedule.add(ActorType.SMART_BOT);
		}
		Collections.shuffle(schedule, rng);
		return schedule;
	}

	private static void printSummary(List<VisitOutcome> outcomes) {
		Map<String, List<VisitOutcome>> byFlag = new LinkedHashMap<>();
		for (VisitOutcome outcome : outcomes) {
			byFlag.computeIfAbsent(outcome.flagValue(), ignored -> new ArrayList<>()).add(outcome);
		}

		System.out.println();
		System.out.println("=== Simulation Summary ===");
		System.out.printf("%-14s %-8s %-18s %-18s %-20s %-16s%n",
				"flagValue", "visits", "humanPassRate", "botBlockRate", "correctDecisionRate", "medianDurationMs");
		System.out.println("-".repeat(98));

		for (Map.Entry<String, List<VisitOutcome>> entry : byFlag.entrySet()) {
			String flag = entry.getKey();
			List<VisitOutcome> list = entry.getValue();

			long humanTotal = list.stream().filter(o -> o.actor().isHuman()).count();
			long humanPassed = list.stream().filter(o -> o.actor().isHuman() && o.passed()).count();
			long botTotal = list.stream().filter(o -> !o.actor().isHuman()).count();
			long botBlocked = list.stream().filter(o -> !o.actor().isHuman() && !o.passed()).count();
			long correct = list.stream().filter(VisitOutcome::isCorrectDecision).count();

			List<Long> durations = list.stream().map(VisitOutcome::durationMs).sorted().toList();
			long medianDuration = computeMedian(durations);

			System.out.printf("%-14s %-8d %-18s %-18s %-20s %-16d%n",
					flag,
					list.size(),
					formatRate(humanPassed, humanTotal),
					formatRate(botBlocked, botTotal),
					formatRate(correct, list.size()),
					medianDuration);
		}
	}

	private static String formatRate(long numerator, long denominator) {
		if (denominator == 0) {
			return "n/a";
		}
		double pct = (100.0 * numerator) / denominator;
		return String.format("%.1f%% (%d/%d)", pct, numerator, denominator);
	}

	private static long computeMedian(List<Long> sorted) {
		if (sorted.isEmpty()) {
			return 0L;
		}
		int n = sorted.size();
		if (n % 2 == 1) {
			return sorted.get(n / 2);
		}
		return (sorted.get(n / 2 - 1) + sorted.get(n / 2)) / 2L;
	}

	private static Config parseArgs(String[] args) {
		int visits = 300;
		String baseUrl = "http://localhost:8080";
		long seed = 42L;

		List<String> positional = new ArrayList<>();
		for (String arg : args) {
			if (arg.startsWith("--visits=")) {
				visits = Integer.parseInt(arg.substring("--visits=".length()));
			} else if (arg.startsWith("--baseUrl=")) {
				baseUrl = arg.substring("--baseUrl=".length());
			} else if (arg.startsWith("--seed=")) {
				seed = Long.parseLong(arg.substring("--seed=".length()));
			} else if (!arg.startsWith("--")) {
				positional.add(arg);
			}
		}
		if (positional.size() >= 1) {
			visits = Integer.parseInt(positional.get(0));
		}
		if (positional.size() >= 2) {
			baseUrl = positional.get(1);
		}
		if (positional.size() >= 3) {
			seed = Long.parseLong(positional.get(2));
		}
		if (baseUrl.endsWith("/")) {
			baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
		}
		return new Config(visits, baseUrl, seed);
	}

	private static void sleepMs(long ms) {
		if (ms <= 0) {
			return;
		}
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new RuntimeException("Simulation interrupted", e);
		}
	}

}
