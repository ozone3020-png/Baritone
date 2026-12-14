package baritonespeedrun;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.Settings;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.utils.BetterBlockPos;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.input.Input;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

/**
 * Runner-style movement on top of Baritone: aggressive settings (sprint, parkour, diagonal moves, water-bucket
 * drops, no smooth/random look) and sprint-jumping on straight, flat, open stretches of the current path,
 * which is ~27% faster than plain sprinting (7.1 vs 5.6 b/s).
 */
final class Movement {
	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SpeedrunConfig cfg;
	private boolean jumping;
	/** Player tick until which risky movement (sprint-jumps, parkour) stays off after a bad fall. */
	private int cautiousUntil;

	/** After a real fall: no parkour or sprint-jumping for two minutes. */
	void cautious(int nowTick) {
		cautiousUntil = nowTick + 20 * 120;
		Settings s = BaritoneAPI.getSettings();
		s.allowParkour.value = false;
		s.allowParkourAscend.value = false;
	}

	boolean isCautious(int nowTick) {
		return cautiousUntil != 0 && nowTick < cautiousUntil;
	}

	/** Restore runner movement once the cautious window is over. */
	void tickCaution(int nowTick) {
		if (cautiousUntil != 0 && nowTick >= cautiousUntil) {
			cautiousUntil = 0;
			Settings s = BaritoneAPI.getSettings();
			s.allowParkour.value = !lavaGuard;
			s.allowParkourAscend.value = !lavaGuard;
		}
	}
	private double lastX, lastZ;
	private boolean hasLast;

	Movement(IBaritone baritone, SpeedrunConfig cfg) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
	}

	static void applySettings(SpeedrunConfig cfg) {
		Settings s = BaritoneAPI.getSettings();
		s.allowSprint.value = true;
		s.sprintAscends.value = true;
		s.sprintInWater.value = true;
		// Desert temple trap (seed 5693528444470099160: looted the 4 chests, then died to the TNT under the plate): never step on plates or break TNT.
		var plates = java.util.List.of(net.minecraft.world.level.block.Blocks.STONE_PRESSURE_PLATE, net.minecraft.world.level.block.Blocks.POLISHED_BLACKSTONE_PRESSURE_PLATE,
				net.minecraft.world.level.block.Blocks.TNT);
		var avoid = new java.util.ArrayList<>(s.blocksToAvoid.value);
		for (var b : plates) if (!avoid.contains(b)) avoid.add(b);
		s.blocksToAvoid.value = avoid;
		var noBreak = new java.util.ArrayList<>(s.blocksToDisallowBreaking.value);
		for (var b : plates) if (!noBreak.contains(b)) noBreak.add(b);
		s.blocksToDisallowBreaking.value = noBreak;
		s.allowParkour.value = true;
		s.allowParkourAscend.value = true;
		s.allowParkourPlace.value = true;
		s.allowDiagonalDescend.value = true;
		s.allowDiagonalAscend.value = true;
		s.allowOvershootDiagonalDescend.value = true;
		s.allowWaterBucketFall.value = cfg.waterBucketFall;
		s.blockBreakSpeed.value = 1;
		s.rightClickSpeed.value = 1; // placing (pillars, bridges) every tick, not every 4th
		s.jumpPenalty.value = 1.0;
		s.cancelOnGoalInvalidation.value = false; // ore/log mining keeps its path when the nearest ore changes
		s.allowInventory.value = true;
		s.allowBreak.value = true;
		s.allowPlace.value = true;
		s.smoothLook.value = false;
		s.randomLooking.value = 0.0;
		s.antiCheatCompatibility.value = false;
		s.legitMine.value = false;
		s.mineScanDroppedItems.value = true;
		// Look where we go, like a runner: camera follows the path, sprint-jumps line up with travel.
		s.freeLook.value = false;
		s.blockFreeLook.value = false;
		s.avoidance.value = true;
		s.acceptableThrowawayItems.value = new java.util.ArrayList<>(List.of(
				net.minecraft.world.item.Items.COBBLESTONE, net.minecraft.world.item.Items.COBBLED_DEEPSLATE,
				net.minecraft.world.item.Items.NETHERRACK, net.minecraft.world.item.Items.DIRT,
				net.minecraft.world.item.Items.BLACKSTONE, net.minecraft.world.item.Items.BASALT,
				net.minecraft.world.item.Items.END_STONE, net.minecraft.world.item.Items.STONE_BRICKS));
	}

	private static final List<net.minecraft.world.item.Item> COBBLE = List.of(
			net.minecraft.world.item.Items.COBBLESTONE, net.minecraft.world.item.Items.COBBLED_DEEPSLATE);

	/**
	 * Cobble is a crafting/portal material until the portal is built: keep Baritone from spending it on
	 * scaffolding (that starved the furnace craft and looped STONE <-> STONE_TOOLS).
	 */
	static void cobbleAsThrowaway(boolean allow) {
		List<net.minecraft.world.item.Item> list = BaritoneAPI.getSettings().acceptableThrowawayItems.value;
		if (allow) {
			for (var i : COBBLE) if (!list.contains(i)) list.add(i);
		} else {
			list.removeAll(COBBLE);
		}
	}

	/** Per tick: sprint-jump decision and movement stats for the log. */
	void tick(RunLog log) {
		LocalPlayer p = ctx.player();
		if (p == null) return;
		double step = hasLast ? Math.hypot(p.getX() - lastX, p.getZ() - lastZ) : 0;
		if (step > 10) step = 0; // teleport / dimension change
		lastX = p.getX();
		lastZ = p.getZ();
		hasLast = true;

		if (p.tickCount % 10 == 0) tuneForSurroundings(p);
		boolean want = cfg.sprintJump && shouldJump(p);
		if (want) {
			baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, true);
			jumping = true;
		} else if (jumping) {
			baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
			jumping = false;
		}
		if (log != null) log.movement(step, p.isSprinting(), want);
	}

	private boolean lavaGuard;

	/** Cheap periodic tuning: bridge more freely with plenty of blocks; no parkour or diagonal descents beside open Nether lava. */
	private void tuneForSurroundings(LocalPlayer p) {
		Settings s = BaritoneAPI.getSettings();
		int blocks = 0;
		for (var item : s.acceptableThrowawayItems.value) blocks += Inv.count(p.getInventory(), item);
		s.blockPlacementPenalty.value = blocks >= 16 ? 8.0 : 20.0;
		boolean nearLava = false;
		if (ctx.world().dimension() == net.minecraft.world.level.Level.NETHER) {
			net.minecraft.core.BlockPos f = p.blockPosition();
			for (net.minecraft.core.BlockPos b : net.minecraft.core.BlockPos.betweenClosed(f.offset(-5, -3, -5), f.offset(5, 2, 5))) {
				if (ctx.world().getFluidState(b).is(net.minecraft.tags.FluidTags.LAVA)) {
					nearLava = true;
					break;
				}
			}
		}
		if (nearLava != lavaGuard) {
			lavaGuard = nearLava;
			s.allowDiagonalDescend.value = !nearLava;
			if (nearLava) {
				s.allowParkour.value = false;
				s.allowParkourAscend.value = false;
			} else if (!isCautious(p.tickCount)) {
				s.allowParkour.value = true;
				s.allowParkourAscend.value = true;
			}
		}
	}

	void stop() {
		if (jumping) baritone.getInputOverrideHandler().setInputForceState(Input.JUMP, false);
		jumping = false;
		hasLast = false;
	}

	/** Straight, level path ahead with headroom: jumping can't make us miss a turn or bonk a ceiling. */
	private boolean shouldJump(LocalPlayer p) {
		if (!p.onGround() || !p.isSprinting() || p.isInWater() || p.isInLava() || p.isShiftKeyDown()) return false;
		if (p.tickCount < cautiousUntil) return false;
		// Runners don't sprint-jump through caves: a jump that overshoots a turn there drops you into a ravine.
		if (!ctx.world().canSeeSky(p.blockPosition())) return false;
		if (!baritone.getPathingBehavior().isPathing()) return false;
		IPathExecutor exec = baritone.getPathingBehavior().getCurrent();
		if (exec == null) return false;
		IPath path = exec.getPath();
		List<BetterBlockPos> pos = path.positions();
		int i = exec.getPosition();
		int need = Math.max(2, cfg.sprintJumpLookahead);
		if (i < 0 || i + need >= pos.size()) return false;
		BetterBlockPos a = pos.get(i);
		int dx = pos.get(i + 1).x - a.x, dz = pos.get(i + 1).z - a.z;
		if (Math.abs(dx) + Math.abs(dz) != 1) return false; // only cardinal straight lines
		Level level = ctx.world();
		for (int k = 1; k <= need; k++) {
			BetterBlockPos b = pos.get(i + k);
			BetterBlockPos prev = pos.get(i + k - 1);
			if (b.y != a.y || b.x - prev.x != dx || b.z - prev.z != dz) return false;
			BlockPos head = new BlockPos(b.x, b.y + 2, b.z);
			if (!level.getBlockState(head).isAir() || !level.getBlockState(head.above()).isAir()) return false;
			BlockPos floor = new BlockPos(b.x, b.y - 1, b.z);
			if (level.getBlockState(floor).is(Blocks.MAGMA_BLOCK) || !level.getFluidState(floor).isEmpty()) return false;
			if (!level.getBlockState(floor).isFaceSturdy(level, floor, net.minecraft.core.Direction.UP)) return false;
		}
		return true;
	}
}
