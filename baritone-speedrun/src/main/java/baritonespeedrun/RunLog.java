package baritonespeedrun;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Per-attempt logs in {@code <game dir>/speedrun-logs/}:
 * <ul>
 * <li>{@code run-<id>.log}: readable timeline (stage changes, splits vs pace, decisions, failures, samples)</li>
 * <li>{@code run-<id>.jsonl}: the same events as JSON lines for tooling</li>
 * <li>{@code runs.csv}: one row per attempt with stage durations, split times, outcome and movement stats</li>
 * </ul>
 * {@link Report} aggregates runs.csv into report.md so every attempt feeds the next round of tuning.
 */
final class RunLog {
	private static final Gson GSON = new Gson();
	private static final DateTimeFormatter ID = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

	static Path dir() {
		return FabricLoader.getInstance().getGameDir().resolve("speedrun-logs");
	}

	final String id;
	private final SpeedrunConfig cfg;
	private BufferedWriter text, json;

	/** IGT in ticks when each stage started / ended. */
	private final Map<Stage, Long> stageStart = new EnumMap<>(Stage.class);
	private final Map<Stage, Long> stageTicks = new EnumMap<>(Stage.class);
	private final Map<String, Long> splits = new LinkedHashMap<>();
	private final List<String> notes = new ArrayList<>();
	int deaths;
	/** Lines written to the logs, samples among them (shown on the HUD). */
	int events, samples;
	/** Last split reached, its time and delta vs the compared pace (null delta = pace has no such split). */
	String lastSplit;
	long lastSplitTicks;
	Long lastSplitDelta;
	/** Materials left over at checkpoints: tells calibration what was over- or under-gathered. */
	final Map<String, Integer> leftovers = new LinkedHashMap<>();
	String outcome, endReason;
	Stage endStage;
	double distance;
	long movingTicks, sprintJumpTicks, sprintTicks;
	final String seed;

	RunLog(SpeedrunConfig cfg, String seed, String world) {
		this.cfg = cfg;
		this.seed = seed;
		this.id = LocalDateTime.now().format(ID);
		try {
			Files.createDirectories(dir());
			text = open("run-" + id + ".log");
			json = open("run-" + id + ".jsonl");
		} catch (IOException e) {
			BaritoneSpeedrun.LOGGER.error("Can't open run log", e);
		}
		event(0, "start", "Run " + id + " world=" + world + " seed=" + seed + " pace=" + cfg.comparePace, null);
	}

	private static BufferedWriter open(String name) throws IOException {
		return Files.newBufferedWriter(dir().resolve(name), StandardCharsets.UTF_8, StandardOpenOption.CREATE,
				StandardOpenOption.APPEND);
	}

	/** Write one event to both logs. {@code data} may be null. */
	synchronized void event(long igt, String type, String msg, JsonObject data) {
		BaritoneSpeedrun.LOGGER.info("[{}] {} {}", fmt(igt), type, msg);
		events++;
		if (type.equals("sample")) samples++;
		try {
			if (text != null) {
				text.write(fmt(igt) + "  " + String.format("%-8s", type) + " " + msg);
				text.newLine();
				text.flush();
			}
			if (json != null) {
				JsonObject o = data == null ? new JsonObject() : data.deepCopy();
				o.addProperty("t", igt / 20.0);
				o.addProperty("type", type);
				o.addProperty("msg", msg);
				json.write(GSON.toJson(o));
				json.newLine();
				json.flush();
			}
		} catch (IOException e) {
			BaritoneSpeedrun.LOGGER.warn("Run log write failed", e);
		}
	}

	void stageStart(long igt, Stage s) {
		stageStart.put(s, igt);
		event(igt, "stage", "-> " + s, null);
	}

	void stageEnd(long igt, Stage s) {
		Long start = stageStart.get(s);
		long dur = start == null ? 0 : igt - start;
		stageTicks.merge(s, dur, Long::sum);
		JsonObject d = new JsonObject();
		d.addProperty("stage", s.name());
		d.addProperty("duration", dur / 20.0);
		event(igt, "done", s + " in " + fmt(dur) + " (budget " + cfg.timeout(s) + "s)", d);
		if (s.split != null && !splits.containsKey(s.split)) split(igt, s.split);
	}

	/** Record split {@code name} now if it hasn't been reached yet. */
	void mark(long igt, String name) {
		if (!splits.containsKey(name)) split(igt, name);
	}

	void leftover(long igt, String what, int n) {
		leftovers.put(what, n);
		event(igt, "leftover", what + "=" + n, null);
	}

	long stageElapsed(long igt, Stage s) {
		Long start = stageStart.get(s);
		return start == null ? 0 : igt - start;
	}

	Map<Stage, Long> stageTicks() {
		return stageTicks;
	}

	private void split(long igt, String name) {
		splits.put(name, igt);
		lastSplit = name;
		lastSplitTicks = igt;
		Map<String, Integer> cmpPace = Reference.pace(cfg, cfg.comparePace);
		lastSplitDelta = cmpPace != null && cmpPace.containsKey(name) ? igt / 20 - cmpPace.get(name) : null;
		StringBuilder cmp = new StringBuilder();
		JsonObject d = new JsonObject();
		d.addProperty("split", name);
		for (String pace : Reference.paceNames(cfg)) {
			Integer ref = Reference.pace(cfg, pace).get(name);
			if (ref == null) continue;
			long delta = igt / 20 - ref;
			d.addProperty("vs_" + pace, delta);
			cmp.append(" ").append(pace).append(delta >= 0 ? " +" : " -").append(fmt(Math.abs(delta) * 20));
		}
		event(igt, "split", name + " @ " + fmt(igt) + " |" + cmp, d);
	}

	synchronized List<String> recentNotes(int n) {
		return new ArrayList<>(notes.subList(Math.max(0, notes.size() - n), notes.size()));
	}

	void note(long igt, String msg) {
		notes.add(msg);
		event(igt, "note", msg, null);
	}

	/** Called once per tick while the run is active. */
	void movement(double horizontalStep, boolean sprinting, boolean jumped) {
		distance += horizontalStep;
		if (horizontalStep > 0.05) {
			movingTicks++;
			if (sprinting) sprintTicks++;
			if (jumped) sprintJumpTicks++;
		}
	}

	double avgSpeed() {
		return movingTicks == 0 ? 0 : distance / (movingTicks / 20.0);
	}

	/** Close the run and append the CSV row. {@code failStage} null means the dragon died. */
	synchronized void finish(long igt, Stage reached, String outcome, String reason) {
		this.outcome = outcome;
		this.endReason = reason;
		this.endStage = reached;
		Stage cur = reached;
		if (cur != null && stageStart.containsKey(cur) && !stageTicks.containsKey(cur)) {
			stageTicks.put(cur, igt - stageStart.get(cur));
		}
		JsonObject d = new JsonObject();
		d.addProperty("outcome", outcome);
		d.addProperty("stage", reached == null ? "" : reached.name());
		d.addProperty("reason", reason);
		d.addProperty("deaths", deaths);
		d.addProperty("avg_speed", round(avgSpeed()));
		d.addProperty("distance", Math.round(distance));
		event(igt, "end", outcome + " at " + reached + " after " + fmt(igt) + (reason == null ? "" : ": " + reason)
				+ String.format(" | deaths=%d dist=%.0f avgSpeed=%.2f b/s (sprint %.2f, sprint-jump %.2f) sprint%%=%.0f jump%%=%.0f",
				deaths, distance, avgSpeed(), Reference.SPRINT_SPEED, Reference.SPRINT_JUMP_SPEED,
				pct(sprintTicks), pct(sprintJumpTicks)), d);
		writeCsv(igt, reached, outcome, reason);
		try {
			if (text != null) text.close();
			if (json != null) json.close();
		} catch (IOException ignored) {
		}
		text = json = null;
	}

	private double pct(long ticks) {
		return movingTicks == 0 ? 0 : 100.0 * ticks / movingTicks;
	}

	static List<String> csvHeader() {
		List<String> h = new ArrayList<>(List.of("id", "seed", "outcome", "stage", "reason", "igt_s", "deaths",
				"distance", "avg_speed", "sprint_pct", "jump_pct"));
		for (Stage s : Stage.values()) if (s != Stage.DONE) h.add("stage_" + s.name());
		for (String s : Reference.SPLITS) h.add("split_" + s);
		h.add("build");
		return h;
	}

	/** Mod build stamp (version+MMddHHmm), recorded per run for build-vs-build comparison. */
	static String build() {
		return FabricLoader.getInstance().getModContainer("baritone_speedrun")
				.map(m -> m.getMetadata().getVersion().getFriendlyString()).orElse("?");
	}

	private void writeCsv(long igt, Stage reached, String outcome, String reason) {
		Path csv = dir().resolve("runs.csv");
		List<String> row = new ArrayList<>(List.of(id, seed, outcome, reached == null ? "" : reached.name(),
				reason == null ? "" : reason.replace(',', ';').replace('\n', ' '), fmtSec(igt), String.valueOf(deaths),
				String.valueOf(Math.round(distance)), String.valueOf(round(avgSpeed())),
				String.valueOf(Math.round(pct(sprintTicks))), String.valueOf(Math.round(pct(sprintJumpTicks)))));
		for (Stage s : Stage.values()) if (s != Stage.DONE) row.add(stageTicks.containsKey(s) ? fmtSec(stageTicks.get(s)) : "");
		for (String s : Reference.SPLITS) row.add(splits.containsKey(s) ? fmtSec(splits.get(s)) : "");
		row.add(build());
		try {
			boolean fresh = !Files.exists(csv);
			if (!fresh) {
				String first = Files.readAllLines(csv).stream().findFirst().orElse("");
				String now = String.join(",", csvHeader());
				if (!first.equals(now)) {
					List<String> oldH = List.of(first.split(",", -1)), newH = csvHeader();
					if (newH.containsAll(oldH)) {
						// New columns only: rewrite old rows under the new header so history stays comparable.
						List<String> lines = Files.readAllLines(csv);
						List<String> out = new ArrayList<>(List.of(now));
						for (String line : lines.subList(1, lines.size())) {
							String[] cells = line.split(",", -1);
							List<String> r = new ArrayList<>();
							for (String col : newH) {
								int i = oldH.indexOf(col);
								r.add(i >= 0 && i < cells.length ? cells[i] : "");
							}
							out.add(String.join(",", r));
						}
						Files.write(csv, out);
					} else {
						// Columns removed or renamed: keep the old file, start a new one.
						Files.move(csv, dir().resolve("runs-" + id + "-old.csv"));
						fresh = true;
					}
				}
			}
			try (BufferedWriter w = Files.newBufferedWriter(csv, StandardCharsets.UTF_8, StandardOpenOption.CREATE,
					StandardOpenOption.APPEND)) {
				if (fresh) {
					w.write(String.join(",", csvHeader()));
					w.newLine();
				}
				w.write(String.join(",", row));
				w.newLine();
			}
		} catch (IOException e) {
			BaritoneSpeedrun.LOGGER.warn("runs.csv write failed", e);
		}
	}

	Map<String, Long> splits() {
		return splits;
	}

	static String fmt(long ticks) {
		long s = ticks / 20;
		return String.format("%d:%02d:%02d.%d", s / 3600, s / 60 % 60, s % 60, (ticks % 20) / 2);
	}

	private static String fmtSec(long ticks) {
		return String.format("%.1f", ticks / 20.0);
	}

	private static double round(double v) {
		return Math.round(v * 100) / 100.0;
	}
}
