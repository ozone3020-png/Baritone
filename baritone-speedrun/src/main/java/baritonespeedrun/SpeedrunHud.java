package baritonespeedrun;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Top-left run panel: timer, stage, pace against MCSR Gold, and what is being recorded for the next run's
 * calibration. Plain text rows, one colour per meaning (green ahead, red behind, grey labels).
 */
final class SpeedrunHud {
	private static final int BG = 0xB0101418, ACCENT = 0xFFFFB347;
	private static final int WHITE = 0xFFFFFFFF, GREY = 0xFF9AA0A8, GREEN = 0xFF55E07A, RED = 0xFFFF6B6B, CYAN = 0xFF6FD3FF;
	private static final int LINE = 10, PAD = 5;

	private record Seg(String text, int color) {}

	static void register(java.util.function.Supplier<SpeedrunProcess> process) {
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritone_speedrun", "hud"), (g, delta) -> {
			SpeedrunProcess p = process.get();
			if (p != null) render(g, p);
		});
	}

	private static void render(GuiGraphicsExtractor g, SpeedrunProcess proc) {
		Minecraft mc = Minecraft.getInstance();
		if (!proc.cfg.hud || mc.player == null) return;
		RunLog log = proc.log;
		if (!proc.running() && log == null) return;
		Font font = mc.font;
		List<List<Seg>> rows = new ArrayList<>();
		long igt = proc.igt();
		Map<String, Integer> pace = Reference.pace(proc.cfg, proc.cfg.comparePace);

		rows.add(List.of(new Seg("SPEEDRUN BOT  ", ACCENT), new Seg(proc.running() ? "running" : (log.outcome == null ? "stopped" : log.outcome), proc.running() ? GREEN : GREY)));

		// Timer and stage.
		Stage st = proc.stage;
		rows.add(List.of(new Seg(clock(igt), WHITE), new Seg("  IGT", GREY)));
		rows.add(List.of(new Seg("Stage " + (st.ordinal() + 1) + "/" + (Stage.values().length - 1) + "  ", GREY),
				new Seg(st.label, WHITE), new Seg("  " + clock(log.stageElapsed(igt, st)), GREY)));
		if (proc.running() && !proc.detail().isEmpty()) rows.add(List.of(new Seg("  " + proc.detail(), GREY)));
		if (mc.player.isUnderWater() || proc.water.active()) {
			double air = proc.water.air(mc.player);
			rows.add(List.of(new Seg("  Air ", GREY), new Seg(String.format("%.0f%%", air * 100), air < 0.5 ? RED : air < 0.8 ? ACCENT : GREEN),
					new Seg(proc.water.active() ? "  " + proc.water.status() : "", GREY)));
		}

		// Pace: next split target, last split delta.
		String next = null;
		if (pace != null) for (String s : Reference.SPLITS) if (!log.splits().containsKey(s) && pace.containsKey(s)) {
			next = s;
			break;
		}
		if (next != null) {
			long left = pace.get(next) - igt / 20;
			rows.add(List.of(new Seg("Target " + next + " at " + clock(pace.get(next) * 20L) + "  ", GREY),
					new Seg(left >= 0 ? clock(left * 20) + " left" : "+" + clock(-left * 20) + " over", left >= 0 ? GREEN : RED)));
		}
		if (log.lastSplit != null) {
			List<Seg> r = new ArrayList<>(List.of(new Seg("Last split " + log.lastSplit + " " + clock(log.lastSplitTicks), GREY)));
			if (log.lastSplitDelta != null) {
				long d = log.lastSplitDelta;
				r.add(new Seg("  " + (d > 0 ? "+" : "-") + clock(Math.abs(d) * 20), d > 0 ? RED : GREEN));
			}
			rows.add(r);
		}

		// What is recorded for the next run.
		double jump = log.movingTicks == 0 ? 0 : 100.0 * log.sprintJumpTicks / log.movingTicks;
		double sprint = log.movingTicks == 0 ? 0 : 100.0 * log.sprintTicks / log.movingTicks;
		rows.add(List.of(new Seg("Recording ", CYAN), new Seg(log.splits().size() + " splits, " + log.samples + " samples, "
				+ log.events + " events", WHITE)));
		rows.add(List.of(new Seg("  speed ", GREY), new Seg(String.format("%.1f b/s", log.avgSpeed()), WHITE),
				new Seg("  sprint ", GREY), new Seg(String.format("%.0f%%", sprint), WHITE),
				new Seg("  jump ", GREY), new Seg(String.format("%.0f%%", jump), WHITE),
				new Seg("  deaths ", GREY), new Seg(String.valueOf(log.deaths), log.deaths > 0 ? RED : WHITE)));
		if (proc.water.surfacings + proc.water.escapes + proc.golems.kills > 0) {
			rows.add(List.of(new Seg("  surfaced ", GREY), new Seg(String.valueOf(proc.water.surfacings), WHITE),
					new Seg("  water escapes ", GREY), new Seg(String.valueOf(proc.water.escapes), WHITE),
					new Seg("  golems ", GREY), new Seg(String.valueOf(proc.golems.kills), WHITE)));
		}
		if (!log.leftovers.isEmpty()) {
			StringBuilder sb = new StringBuilder();
			log.leftovers.forEach((k, v) -> sb.append(k.replace('_', ' ')).append(' ').append(v).append("  "));
			rows.add(List.of(new Seg("  leftover ", GREY), new Seg(sb.toString().trim(), WHITE)));
		}
		String rank = proc.cfg.comparePace.replace("mcsr_", "");
		rows.add(List.of(new Seg("Target ", GREY), new Seg(Character.toUpperCase(rank.charAt(0)) + rank.substring(1), ACCENT),
				new Seg("  streak " + proc.cfg.paceStreak + "/3 to rank up  (goal: Netherite)", GREY)));
				if (!Calibrator.lastSummary.isEmpty()) rows.add(List.of(new Seg("Last run: ", GREY), new Seg(Calibrator.lastSummary, WHITE)));

		int width = 0;
		for (List<Seg> r : rows) width = Math.max(width, rowWidth(font, r));
		int w = width + PAD * 2, h = rows.size() * LINE + PAD * 2 - 1;
		float scale = Math.min(1f, (g.guiWidth() / 2f - 8f) / w);
		var pose = g.pose();
		pose.pushMatrix();
		pose.translate(4, 4);
		pose.scale(scale, scale);
		g.fill(0, 0, w, h, BG);
		g.fill(0, 0, 2, h, ACCENT);
		int y = PAD;
		for (List<Seg> r : rows) {
			int x = PAD + 1;
			for (Seg s : r) {
				g.text(font, s.text(), x, y, s.color(), true);
				x += font.width(s.text());
			}
			y += LINE;
		}
		pose.popMatrix();
	}

	private static int rowWidth(Font font, List<Seg> r) {
		int w = 0;
		for (Seg s : r) w += font.width(s.text());
		return w;
	}

	private static String clock(long ticks) {
		long s = Math.max(0, ticks) / 20;
		return s >= 3600 ? String.format("%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format("%d:%02d", s / 60, s % 60);
	}
}
