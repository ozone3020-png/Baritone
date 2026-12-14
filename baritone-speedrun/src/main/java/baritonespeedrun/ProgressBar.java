package baritonespeedrun;

import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.resources.Identifier;

/**
 * Run progress bar just above the hearts and hunger: one segment per stage (green done, amber current, grey to
 * go, ticks at the speedrun splits) with a little pixel Steve running along the top. He jumps and flips each
 * time a stage is completed.
 */
final class ProgressBar {
	private static final int W = 182, H = 5;
	private static final int BG = 0xA0101418, DONE = 0xFF55E07A, CUR = 0xFFFFB347, TODO = 0xFF3A3F47, TICK = 0xFFFFFFFF;
	private static final long FLIP_MS = 650;

	private static int lastStage = -1;
	private static long flipStart;
	private static float shownFrac;

	static void register(java.util.function.Supplier<SpeedrunProcess> process) {
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritone_speedrun", "progress"), (g, delta) -> {
			SpeedrunProcess p = process.get();
			if (p != null) render(g, p);
		});
	}

	private static void render(GuiGraphicsExtractor g, SpeedrunProcess proc) {
		Minecraft mc = Minecraft.getInstance();
		if (!proc.cfg.hud || mc.player == null || proc.log == null || !proc.running()) return;
		int stages = Stage.values().length - 1; // DONE is not a stage
		int idx = Math.min(proc.stage.ordinal(), stages);
		long now = System.currentTimeMillis();
		if (lastStage >= 0 && idx > lastStage) flipStart = now;
		lastStage = idx;

		// Fraction through the current stage: time used against its budget, never quite full until done.
		double within = Math.min(0.9, proc.log.stageElapsed(proc.igt(), proc.stage) / (20.0 * Math.max(1, proc.cfg.timeout(proc.stage))));
		float target = (float) ((idx + within) / stages);
		shownFrac += (target - shownFrac) * 0.15f; // ease so Steve glides instead of teleporting
		if (Math.abs(target - shownFrac) > 0.5f) shownFrac = target;

		int x0 = g.guiWidth() / 2 - W / 2;
		int y0 = g.guiHeight() - 59; // above hearts/hunger (and the armour row)
		g.fill(x0 - 1, y0 - 1, x0 + W + 1, y0 + H + 1, BG);
		for (int i = 0; i < stages; i++) {
			int a = x0 + Math.round((float) W * i / stages), b = x0 + Math.round((float) W * (i + 1) / stages);
			int color = i < idx ? DONE : i == idx ? TODO : TODO;
			g.fill(a, y0, b - 1, y0 + H, color);
			if (i == idx) g.fill(a, y0, a + Math.round((b - 1 - a) * (float) within), y0 + H, CUR);
			if (Stage.values()[i].split != null) g.fill(b - 1, y0 - 2, b, y0, TICK); // split marker
		}

		// Stage label, small, left of the bar's top.
		Font font = mc.font;
		String label = (idx + 1) + "/" + stages + " " + proc.stage.label;
		var pose = g.pose();
		pose.pushMatrix();
		pose.translate(x0, y0 - 9);
		pose.scale(0.75f, 0.75f);
		g.text(font, label, 0, 0, 0xFFFFFFFF, true);
		pose.popMatrix();

		// Steve: runs on top of the bar at the progress point; jump + flip after each stage.
		float sx = x0 + W * shownFrac;
		float t = Math.min(1f, (now - flipStart) / (float) FLIP_MS);
		boolean flipping = t < 1f;
		float jump = flipping ? (float) Math.sin(Math.PI * t) * 14f : (float) Math.abs(Math.sin(now / 90.0)) * 1.2f;
		pose.pushMatrix();
		pose.translate(sx, y0 - 1 - jump - 7); // centre of the 6x14 sprite
		if (flipping) pose.rotate((float) (-2 * Math.PI * t));
		pose.translate(-3, -7);
		steve(g, flipping ? 0 : (int) (now / 110) % 2);
		pose.popMatrix();
	}

	/** 6x14 pixel Steve; {@code step} alternates the legs and arms for a run cycle. */
	private static void steve(GuiGraphicsExtractor g, int step) {
		int hair = 0xFF3B2A1A, skin = 0xFFC8956C, eye = 0xFF3D2F8A, shirt = 0xFF00A8A8, pants = 0xFF3A3AA8, shoe = 0xFF5A5A5A;
		g.fill(1, 0, 5, 1, hair);          // hair
		g.fill(1, 1, 5, 4, skin);          // face
		g.fill(1, 1, 5, 2, hair);
		g.fill(2, 2, 3, 3, eye);
		g.fill(4, 2, 5, 3, eye);
		g.fill(1, 4, 5, 9, shirt);         // body
		int armA = step == 0 ? 0 : 1, armB = step == 0 ? 1 : 0;
		g.fill(0, 4 + armA, 1, 8 + armA, skin); // arms swing
		g.fill(5, 4 + armB, 6, 8 + armB, skin);
		int legA = step == 0 ? 0 : 1, legB = step == 0 ? 1 : 0;
		g.fill(1, 9, 3, 13 - legA, pants);  // legs alternate
		g.fill(3, 9, 5, 13 - legB, pants);
		g.fill(1, 13 - legA, 3, 14 - legA, shoe);
		g.fill(3, 13 - legB, 5, 14 - legB, shoe);
	}
}
