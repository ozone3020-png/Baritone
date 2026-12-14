package baritonesurvival;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Makes the bot look and act less robotic: head turns are eased over several ticks with a little overshoot noise
 * instead of snapping, and actions wait until the crosshair is actually on target.
 */
final class Humanizer {
	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;

	Humanizer(IBaritone baritone, SurvivalConfig cfg) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
	}

	/** Baritone's own look settings: eased client camera, a touch of random wobble while pathing. */
	static void applyBaritoneSettings(SurvivalConfig cfg) {
		Settings s = BaritoneAPI.getSettings();
		if (cfg.itemSaverUses > 0) {
			// Never let Baritone snap a tool: it goes home for repair (minToolDurability) long before this.
			s.itemSaver.value = true;
			s.itemSaverThreshold.value = cfg.itemSaverUses;
		}
		if (!cfg.naturalMovement) return;
		s.smoothLook.value = true;
		s.smoothLookTicks.value = Math.max(1, cfg.smoothLookTicks);
		s.randomLooking.value = Math.max(s.randomLooking.value, 0.05);
		s.antiCheatCompatibility.value = true;
	}

	/**
	 * Turn toward {@code target} by at most one eased step. Returns true when we were already within
	 * {@code tolerance} degrees at the start of this tick, i.e. it is fine to click now.
	 */
	boolean look(Rotation target, float maxStep, float tolerance) {
		Rotation cur = ctx.playerRotations();
		if (!cfg.naturalMovement) {
			baritone.getLookBehavior().updateTarget(target, true);
			return true;
		}
		float dYaw = Rotation.normalizeYaw(target.getYaw() - cur.getYaw());
		float dPitch = target.getPitch() - cur.getPitch();
		float dist = (float) Math.sqrt(dYaw * dYaw + dPitch * dPitch);
		if (dist <= tolerance) {
			baritone.getLookBehavior().updateTarget(cur, true);
			return true;
		}
		ThreadLocalRandom rnd = ThreadLocalRandom.current();
		// Ease out: big turns are fast, the last few degrees slow down, like a hand settling on a mouse.
		float step = Math.min(dist, Math.max(2.5f, dist * (0.35f + rnd.nextFloat() * 0.25f)));
		step = Math.min(step, maxStep * cfg.turnSpeed);
		float k = step / dist;
		float noise = Math.min(1.2f, dist * 0.05f);
		float yaw = cur.getYaw() + dYaw * k + (rnd.nextFloat() - 0.5f) * noise;
		float pitch = Rotation.clampPitch(cur.getPitch() + dPitch * k + (rnd.nextFloat() - 0.5f) * noise * 0.5f);
		baritone.getLookBehavior().updateTarget(new Rotation(yaw, pitch), true);
		return false; // act next tick, once the server has seen us facing the target
	}

	boolean lookAt(Vec3 point, float maxStep, float tolerance) {
		return look(RotationUtils.calcRotationFromVec3d(ctx.player().getEyePosition(), point, ctx.playerRotations()),
				maxStep, tolerance);
	}

	/** Random delay in ticks within [min, max], or 0 when natural movement is off. */
	int delay(int min, int max) {
		if (!cfg.naturalMovement) return 0;
		return min + ThreadLocalRandom.current().nextInt(Math.max(1, max - min + 1));
	}

	/** Attack-strength threshold, varied per swing so hits aren't metronome-perfect. */
	float attackThreshold() {
		if (!cfg.naturalMovement) return 0.95f;
		return 0.9f + ThreadLocalRandom.current().nextFloat() * 0.1f;
	}
}
