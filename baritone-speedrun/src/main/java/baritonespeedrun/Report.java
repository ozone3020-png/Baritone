package baritonespeedrun;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Aggregates every attempt in runs.csv into speedrun-logs/report.md: where runs die, which stages eat the
 * clock, how splits compare with the reference paces, and whether movement is close to runner speed.
 */
final class Report {
	private Report() {}

	/** Writes report.md and returns a short summary for chat. */
	static List<String> build(SpeedrunConfig cfg) throws IOException {
		Path csv = RunLog.dir().resolve("runs.csv");
		if (!Files.exists(csv)) return List.of("No runs logged yet (" + csv + ")");
		List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
		if (lines.size() < 2) return List.of("No runs logged yet");
		String[] header = lines.get(0).split(",", -1);
		List<Map<String, String>> runs = new ArrayList<>();
		for (String line : lines.subList(1, lines.size())) {
			String[] cells = line.split(",", -1);
			Map<String, String> r = new HashMap<>();
			for (int i = 0; i < header.length && i < cells.length; i++) r.put(header[i], cells[i]);
			runs.add(r);
		}

		StringBuilder md = new StringBuilder("# Speedrun bot report\n\n");
		md.append("Target: `").append(Reference.DEFAULT_PACE).append("` (").append(Reference.mcsrSource).append(").\n")
				.append("Note: MCSR Gold players usually loot iron from chests, so their `iron` split is far earlier than mining and smelting it.\n\n");
		List<String> chat = new ArrayList<>();
		long wins = runs.stream().filter(r -> "WIN".equals(r.get("outcome"))).count();
		md.append("Attempts: ").append(runs.size()).append(", completed: ").append(wins).append("\n\n");
		chat.add("Attempts " + runs.size() + ", dragon kills " + wins);

		// Where runs end.
		Map<String, Integer> endStage = new LinkedHashMap<>();
		for (Stage s : Stage.values()) endStage.put(s.name(), 0);
		Map<String, Integer> reasons = new HashMap<>();
		for (Map<String, String> r : runs) {
			if ("WIN".equals(r.get("outcome"))) continue;
			endStage.merge(r.getOrDefault("stage", "?"), 1, Integer::sum);
			reasons.merge(r.getOrDefault("stage", "?") + ": " + r.getOrDefault("reason", ""), 1, Integer::sum);
		}
		md.append("## Where failed runs stopped\n\n| Stage | Runs |\n|---|---|\n");
		String worst = null;
		int worstN = 0;
		for (var e : endStage.entrySet()) {
			if (e.getValue() == 0) continue;
			md.append("| ").append(e.getKey()).append(" | ").append(e.getValue()).append(" |\n");
			if (e.getValue() > worstN) {
				worstN = e.getValue();
				worst = e.getKey();
			}
		}
		if (worst != null) chat.add("Most runs die at " + worst + " (" + worstN + ")");
		md.append("\n## Top failure reasons\n\n");
		reasons.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(8)
				.forEach(e -> md.append("- ").append(e.getValue()).append("x ").append(e.getKey()).append("\n"));

		// Stage durations vs budgets.
		md.append("\n## Stage times (s)\n\n| Stage | Runs | Best | Median | Budget | Note |\n|---|---|---|---|---|---|\n");
		List<String> slow = new ArrayList<>();
		for (Stage s : Stage.values()) {
			if (s == Stage.DONE) continue;
			List<Double> t = values(runs, "stage_" + s.name());
			if (t.isEmpty()) continue;
			double med = median(t);
			int budget = cfg.timeout(s);
			String note = med > budget * 0.8 ? "bottleneck" : "";
			if (!note.isEmpty()) slow.add(s.name());
			md.append(String.format("| %s | %d | %.0f | %.0f | %d | %s |%n", s, t.size(), Collections.min(t), med, budget, note));
		}
		if (!slow.isEmpty()) chat.add("Bottleneck stages: " + String.join(", ", slow));

		// Splits vs paces.
		md.append("\n## Splits (IGT s) vs reference paces\n\n| Split | Best | Median |");
		List<String> paces = Reference.paceNames(cfg);
		for (String p : paces) md.append(" ").append(p).append(" |");
		md.append("\n|---|---|---|").append("---|".repeat(paces.size())).append("\n");
		for (String split : Reference.SPLITS) {
			List<Double> t = values(runs, "split_" + split);
			if (t.isEmpty()) continue;
			md.append(String.format("| %s | %.0f | %.0f |", split, Collections.min(t), median(t)));
			for (String p : paces) {
				Map<String, Integer> pace = Reference.pace(cfg, p);
				Integer ref = pace == null ? null : pace.get(split);
				md.append(ref == null ? " - |" : String.format(" %d (%+.0f) |", ref, Collections.min(t) - ref));
			}
			md.append("\n");
		}

		// Movement.
		List<Double> speed = values(runs, "avg_speed"), sprint = values(runs, "sprint_pct"), jump = values(runs, "jump_pct");
		if (!speed.isEmpty()) {
			double avg = speed.stream().mapToDouble(d -> d).average().orElse(0);
			md.append(String.format("%n## Movement%n%nAverage travel speed %.2f b/s (walk %.2f, sprint %.2f, sprint-jump %.2f). "
							+ "Sprinting %.0f%% of moving time, sprint-jumping %.0f%%.%n", avg, Reference.WALK_SPEED,
					Reference.SPRINT_SPEED, Reference.SPRINT_JUMP_SPEED, median(sprint), median(jump)));
			chat.add(String.format("Avg speed %.2f b/s (runner sprint-jump %.2f)", avg, Reference.SPRINT_JUMP_SPEED));
			if (speed.size() >= 6) {
				double first = speed.subList(0, 3).stream().mapToDouble(d -> d).average().orElse(0);
				double last = speed.subList(speed.size() - 3, speed.size()).stream().mapToDouble(d -> d).average().orElse(0);
				md.append(String.format("Trend: first 3 runs %.2f b/s, last 3 runs %.2f b/s.%n", first, last));
			}
		}

		// Regression check: latest build against the previous one, stage by stage.
		List<String> builds = new ArrayList<>();
		for (Map<String, String> r : runs) {
			String b = r.getOrDefault("build", "");
			if (!b.isEmpty() && !builds.contains(b)) builds.add(b);
		}
		List<String> regressions = new ArrayList<>();
		if (builds.size() >= 2) {
			String cur = builds.get(builds.size() - 1), prev = builds.get(builds.size() - 2);
			List<Map<String, String>> a = runs.stream().filter(r -> cur.equals(r.get("build"))).toList();
			List<Map<String, String>> b = runs.stream().filter(r -> prev.equals(r.get("build"))).toList();
			md.append("\n## Build ").append(cur).append(" vs ").append(prev).append(" (").append(a.size()).append(" vs ")
					.append(b.size()).append(" runs)\n\n| Stage | Reached now | Reached before | Median now (s) | Median before (s) | Verdict |\n|---|---|---|---|---|---|\n");
			for (Stage st : Stage.values()) {
				if (st == Stage.DONE) continue;
				String col = "stage_" + st.name();
				double ra = reach(a, col), rb = reach(b, col);
				List<Double> ta = values(a, col), tb = values(b, col);
				if (ta.isEmpty() && tb.isEmpty()) continue;
				String verdict = "";
				if (b.size() >= 2 && a.size() >= 2 && ra < rb - 0.2) verdict = "REGRESSION: reached less often";
				else if (!ta.isEmpty() && !tb.isEmpty() && median(ta) > median(tb) * 1.25 + 5) verdict = "REGRESSION: slower";
				else if (ra > rb + 0.2 || !ta.isEmpty() && !tb.isEmpty() && median(ta) < median(tb) * 0.8) verdict = "improved";
				if (verdict.startsWith("REGRESSION")) regressions.add(st + " (" + verdict.substring(12) + ")");
				md.append(String.format("| %s | %.0f%% | %.0f%% | %s | %s | %s |%n", st, ra * 100, rb * 100,
						ta.isEmpty() ? "-" : String.format("%.0f", median(ta)), tb.isEmpty() ? "-" : String.format("%.0f", median(tb)), verdict));
			}
			chat.add(regressions.isEmpty() ? "Build " + cur + ": no regressions vs " + prev
					: "REGRESSIONS in build " + cur + ": " + String.join(", ", regressions));
		}

		// Suggestions.
		md.append("\n## Suggestions\n\n");
		if (worst != null) md.append("- Most attempts end in ").append(worst)
				.append(": read the matching run-*.log entries around that stage first.\n");
		for (String s : slow) md.append("- ").append(s).append(" regularly uses >80% of its budget; tune its targets or route.\n");
		if (!sprint.isEmpty() && median(sprint) < 60) md.append("- Sprinting under 60% of moving time: check hunger (sprint needs >6) and allowSprint.\n");
		if (!jump.isEmpty() && median(jump) < 10 && cfg.sprintJump) md.append("- Sprint-jumping rarely triggers; lower sprintJumpLookahead.\n");
		long deaths = runs.stream().mapToLong(r -> parseLong(r.get("deaths"))).sum();
		if (deaths > 0) md.append("- ").append(deaths).append(" deaths across all runs; raise emergencyHealth/fleeHealth if they cluster in one stage.\n");

		Path out = RunLog.dir().resolve("report.md");
		Files.writeString(out, md.toString(), StandardCharsets.UTF_8);
		chat.add("Full report: " + out);
		return chat;
	}

	private static List<Double> values(List<Map<String, String>> runs, String col) {
		List<Double> out = new ArrayList<>();
		for (Map<String, String> r : runs) {
			String v = r.get(col);
			if (v == null || v.isEmpty()) continue;
			try {
				out.add(Double.parseDouble(v));
			} catch (NumberFormatException ignored) {
			}
		}
		return out;
	}

	/** Fraction of runs that entered this stage. */
	private static double reach(List<Map<String, String>> runs, String col) {
		if (runs.isEmpty()) return 0;
		return runs.stream().filter(r -> !r.getOrDefault(col, "").isEmpty()).count() / (double) runs.size();
	}

	private static double median(List<Double> v) {
		if (v.isEmpty()) return 0;
		List<Double> s = new ArrayList<>(v);
		Collections.sort(s);
		int n = s.size();
		return n % 2 == 1 ? s.get(n / 2) : (s.get(n / 2 - 1) + s.get(n / 2)) / 2;
	}

	private static long parseLong(String s) {
		try {
			return s == null || s.isEmpty() ? 0 : Long.parseLong(s);
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
