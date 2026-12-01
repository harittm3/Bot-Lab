package com.harit.botlab;

import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Service;

/**
 * Simple rule-based pointer-motion scorer (no ML).
 * Evaluates passive PointerEvent traces using three human-motion signals:
 * speed variation, path curvature, and natural pauses/timing irregularity.
 */
@Service
public class CursorMotionScorer {

	public static final int MIN_SAMPLES = 10;
	public static final double MIN_PATH_LENGTH_PX = 40.0;
	public static final long MIN_ELAPSED_MS = 250L;
	public static final long PAUSE_GAP_MS = 45L;
	public static final int PASS_SCORE_THRESHOLD = 60;

	public record PointerSample(double x, double y, long t, String type) {
	}

	public record ScorerResult(
			boolean human,
			int score,
			String reason,
			double speedCv,
			double tortuosity,
			double meanTurnRad,
			int pauseCount,
			double dtCv) {
	}

	public ScorerResult evaluate(List<PointerSample> samples) {
		if (samples == null || samples.size() < MIN_SAMPLES) {
			return fail("insufficient_samples", 0, 0, 1.0, 0, 0, 0);
		}

		PointerSample first = samples.get(0);
		PointerSample last = samples.get(samples.size() - 1);
		long elapsedMs = last.t() - first.t();
		if (elapsedMs < MIN_ELAPSED_MS) {
			return fail("too_fast", 0, 0, 1.0, 0, 0, 0);
		}

		double totalLength = 0.0;
		List<Double> speeds = new ArrayList<>();
		List<Double> dts = new ArrayList<>();
		List<Double> unitDx = new ArrayList<>();
		List<Double> unitDy = new ArrayList<>();
		int pauseCount = 0;

		for (int i = 1; i < samples.size(); i++) {
			PointerSample prev = samples.get(i - 1);
			PointerSample curr = samples.get(i);
			long dt = curr.t() - prev.t();
			if (dt < 0) {
				continue;
			}
			if (dt >= PAUSE_GAP_MS) {
				pauseCount++;
			}
			if (dt > 0) {
				dts.add((double) dt);
			}

			double dx = curr.x() - prev.x();
			double dy = curr.y() - prev.y();
			double ds = Math.hypot(dx, dy);
			totalLength += ds;

			// Ignore tiny sub-pixel jitter and zero-time duplicates when computing speed and turning angle
			if (ds >= 1.0 && dt > 0) {
				speeds.add(ds / dt);
				unitDx.add(dx / ds);
				unitDy.add(dy / ds);
			}
		}

		if (totalLength < MIN_PATH_LENGTH_PX || speeds.size() < 4) {
			return fail("insufficient_movement", 0, 0, 1.0, 0, pauseCount, 0);
		}

		double straightDistance = Math.hypot(last.x() - first.x(), last.y() - first.y());
		// If start and end are nearly identical after significant travel, treat path as non-straight
		double tortuosity = straightDistance > 1.0 ? totalLength / straightDistance : 2.0;

		List<Double> turnAngles = new ArrayList<>();
		for (int i = 1; i < unitDx.size(); i++) {
			double dot = unitDx.get(i - 1) * unitDx.get(i) + unitDy.get(i - 1) * unitDy.get(i);
			dot = Math.max(-1.0, Math.min(1.0, dot));
			turnAngles.add(Math.acos(dot));
		}

		double speedCv = coefficientOfVariation(speeds);
		double dtCv = coefficientOfVariation(dts);
		double meanTurnRad = mean(turnAngles);

		// Hard rules for unmistakably robotic trajectories (perfect straight line or fixed speed)
		if (tortuosity < 1.005 && meanTurnRad < 0.02) {
			return fail("straight_line_motion", 0, speedCv, tortuosity, meanTurnRad, pauseCount, dtCv);
		}
		if (speedCv < 0.12) {
			return fail("constant_speed", 0, speedCv, tortuosity, meanTurnRad, pauseCount, dtCv);
		}

		int score = 0;
		if (speedCv >= 0.22) {
			score += 30;
		} else if (speedCv >= 0.15) {
			score += 15;
		}

		if (tortuosity >= 1.02 || meanTurnRad >= 0.06) {
			score += 35;
		} else if (tortuosity >= 1.008 || meanTurnRad >= 0.025) {
			score += 15;
		}

		if (pauseCount >= 1) {
			score += 20;
		}
		if (dtCv >= 0.20) {
			score += 15;
		}

		boolean human = score >= PASS_SCORE_THRESHOLD;
		String reason = human ? "human_motion_verified" : "low_motion_variance";
		return new ScorerResult(human, score, reason, speedCv, tortuosity, meanTurnRad, pauseCount, dtCv);
	}

	private ScorerResult fail(
			String reason,
			int score,
			double speedCv,
			double tortuosity,
			double meanTurnRad,
			int pauseCount,
			double dtCv) {
		return new ScorerResult(false, score, reason, speedCv, tortuosity, meanTurnRad, pauseCount, dtCv);
	}

	private double mean(List<Double> values) {
		if (values.isEmpty()) {
			return 0.0;
		}
		double sum = 0.0;
		for (double v : values) {
			sum += v;
		}
		return sum / values.size();
	}

	private double coefficientOfVariation(List<Double> values) {
		if (values.size() < 2) {
			return 0.0;
		}
		double mean = mean(values);
		if (mean <= 1e-9) {
			return 0.0;
		}
		double sqDiffSum = 0.0;
		for (double v : values) {
			double d = v - mean;
			sqDiffSum += d * d;
		}
		double stdDev = Math.sqrt(sqDiffSum / values.size());
		return stdDev / mean;
	}

}
