package baritonespeedrun;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Between-run tuning ("training"): compares the run with the MCSR Gold pace and nudges config values from
 * evidence in the run — shortages that failed a stage, surplus materials that cost gathering time,
 * sprint-jumps that never fired. Every change and the gap to Gold per split go to
 * speedrun-logs/calibration.log, so each run's adjustment can be traced and reverted.
 */
final class Calibrator {
	private Calibrator() {}

	/** Gap summary of the last run for the HUD. */
	static String lastSummary = "";

	static List<String> afterRun(SpeedrunConfig cfg, RunLog log) {
		List<String> changes = new ArrayList<>();
		String reason = log.endReason == null ? "" : log.endReason;
		Map<String, Integer> left = log.leftovers;

		if (cfg.autoCalibrate) {
			// Shortages that ended or bounced a stage.
			if (reason.contains("logs") || reason.contains("planks") || reason.contains("fuel") || reason.contains("no crafting table and no wood")) {
				cfg.targetLogs = bump(changes, "targetLogs", cfg.targetLogs, +1, 4, 12, reason);
			}
			if (reason.contains("cobble") || reason.contains("mold")) {
				cfg.targetCobble = bump(changes, "targetCobble", cfg.targetCobble, +3, 30, 64, reason);
			}
			if (reason.contains("iron")) cfg.targetIron = bump(changes, "targetIron", cfg.targetIron, +1, 7, 10, reason);
			if (reason.contains("out of eyes")) cfg.targetPearls = bump(changes, "targetPearls", cfg.targetPearls, +2, 10, 18, reason);
			if (reason.contains("rods") || reason.contains("powder")) cfg.targetRods = bump(changes, "targetRods", cfg.targetRods, +1, 5, 10, reason);

			// Surplus: every extra item was gathering time a Gold runner doesn't spend.
			if (left.getOrDefault("logs_at_nether", 0) >= 3) {
				cfg.targetLogs = bump(changes, "targetLogs", cfg.targetLogs, -1, 4, 12, left.get("logs_at_nether") + " logs unused at nether entry");
			}
			if (left.getOrDefault("cobble_at_nether", 0) >= 8) {
				cfg.targetCobble = bump(changes, "targetCobble", cfg.targetCobble, -2, 30, 64, left.get("cobble_at_nether") + " cobble unused at nether entry");
			}
			if (left.getOrDefault("iron_after_flint", 0) >= 1) {
				cfg.targetIron = bump(changes, "targetIron", cfg.targetIron, -1, 7, 10, left.get("iron_after_flint") + " iron unused");
			}
			if (left.getOrDefault("rods_after_eyes", 0) >= 2) {
				cfg.targetRods = bump(changes, "targetRods", cfg.targetRods, -1, 5, 10, left.get("rods_after_eyes") + " rods unused");
			}

			// Movement: sprint-jump is a free 27% on straight paths; make it trigger more if it rarely does.
			double jumpPct = log.movingTicks == 0 ? 0 : 100.0 * log.sprintJumpTicks / log.movingTicks;
			if (cfg.sprintJump && log.movingTicks > 20 * 60 && jumpPct < 10) {
				cfg.sprintJumpLookahead = bump(changes, "sprintJumpLookahead", cfg.sprintJumpLookahead, -1, 2, 8,
						String.format("sprint-jumped only %.0f%% of moving time", jumpPct));
			}
			if (!changes.isEmpty()) cfg.save();
		}

		// Gap to Gold per split reached.
		Map<String, Integer> gold = Reference.pace(cfg, Reference.DEFAULT_PACE);
		List<String> gaps = new ArrayList<>();
		int met = 0, compared = 0;
		String worst = null;
		long worstGap = Long.MIN_VALUE;
		for (String split : Reference.SPLITS) {
			Long t = log.splits().get(split);
			if (t == null || gold == null || !gold.containsKey(split)) continue;
			long gap = t / 20 - gold.get(split);
			compared++;
			if (gap <= 0) met++;
			gaps.add(split + " " + (gap >= 0 ? "+" : "") + gap + "s");
			if (gap > worstGap) {
				worstGap = gap;
				worst = split;
			}
		}
		lastSummary = compared == 0 ? "no Gold splits reached" : met + "/" + compared + " splits at Gold pace"
				+ (worst != null && worstGap > 0 ? ", furthest behind: " + worst + " +" + worstGap + "s" : "");

		// Target ladder: 3 runs in a row at the current pace (every split reached, at least 3 of them) moves the target
		// up one rank. "iron" is left out: ranked players loot it, the comparison isn't like for like.
		String promotion = "";
		Map<String, Integer> target = Reference.pace(cfg, cfg.comparePace);
		int reached = 0, ok = 0;
		if (target != null) for (String split : Reference.SPLITS) {
			Long t = log.splits().get(split);
			if (t == null || split.equals("iron") || !target.containsKey(split)) continue;
			reached++;
			if (t / 20 <= target.get(split)) ok++;
		}
		if (reached >= 3) {
			cfg.paceStreak = ok == reached ? cfg.paceStreak + 1 : 0;
			int idx = cfg.paceLadder.indexOf(cfg.comparePace);
			if (cfg.paceStreak >= 3 && idx >= 0 && idx < cfg.paceLadder.size() - 1) {
				promotion = cfg.comparePace + " -> " + cfg.paceLadder.get(idx + 1);
				cfg.comparePace = cfg.paceLadder.get(idx + 1);
				cfg.paceStreak = 0;
				changes.add("PROMOTED target " + promotion + " (3 runs in a row at pace)");
			}
			cfg.save();
		}

		StringBuilder sb = new StringBuilder();
		sb.append(LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME)).append(" run ").append(log.id)
				.append(" ").append(log.outcome).append(" at ").append(log.endStage)
				.append(reason.isEmpty() ? "" : " (" + reason + ")").append('\n')
				.append("  vs mcsr_gold: ").append(gaps.isEmpty() ? "-" : String.join(", ", gaps)).append('\n')
				.append("  ").append(lastSummary).append('\n')
				.append("  target ").append(cfg.comparePace).append(", streak ").append(cfg.paceStreak).append("/3")
				.append(promotion.isEmpty() ? "" : ", promoted " + promotion).append('\n')
				.append("  leftovers: ").append(left.isEmpty() ? "-" : left.toString()).append('\n')
				.append("  changes: ").append(changes.isEmpty() ? (cfg.autoCalibrate ? "none" : "autoCalibrate off") : String.join("; ", changes)).append("\n\n");
		try {
			Files.writeString(RunLog.dir().resolve("calibration.log"), sb.toString(), StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (IOException e) {
			BaritoneSpeedrun.LOGGER.warn("calibration.log write failed", e);
		}
		return changes;
	}

	private static int bump(List<String> changes, String name, int cur, int delta, int min, int max, String why) {
		int next = Math.max(min, Math.min(max, cur + delta));
		if (next != cur) changes.add(name + " " + cur + " -> " + next + " (" + why + ")");
		return next;
	}
}
