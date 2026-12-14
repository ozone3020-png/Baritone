package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Mines blocks the way runners grab stone: the nearest exposed, dry block (never one touching water, where
 * mining is 5x slower and drags the bot under), then steps onto the drop.
 */
final class DryMiner {
	private final IPlayerContext ctx;
	private final World world;
	private final Map<BlockPos, Integer> bad = new HashMap<>();
	private BlockPos target, dropAt;
	private int ticks, reachTicks, dropTicks, giveUps;
	int mined, skippedWet, scanChunks = 3;
	private boolean patient;
	private Predicate<BlockPos> where = b -> true;
	java.util.function.Consumer<String> onNote;

	DryMiner(IBaritone baritone, World world) {
		this.ctx = baritone.getPlayerContext();
		this.world = world;
	}

	void reset() {
		dug = 0;
		giveUps = 0;
		target = dropAt = null;
		bad.clear();
	}

	/** One tick; null when nothing dry is known nearby (caller explores or falls back). */
	PathingCommand tick(List<Block> blocks, Predicate<ItemStack> drop) {
		return tick(blocks, drop, b -> true);
	}

	/** {@code where} limits candidate blocks (e.g. surface only). */
	PathingCommand tick(List<Block> blocks, Predicate<ItemStack> drop, Predicate<BlockPos> where) {
		return tick(blocks, drop, where, 3);
	}

	/** {@code chunks}: scan radius, which must be at least the caller's own "is there any" check (bastion gold used 4, the miner 3, so it saw nothing). */
	PathingCommand tick(List<Block> blocks, Predicate<ItemStack> drop, Predicate<BlockPos> where, int chunks) {
		this.where = where;
		this.scanChunks = chunks;
		this.patient = chunks > 3; // bastion gold: 20-40 blocks up/across ramparts, 8 s + 5 ticks a block timed out every path
		LocalPlayer p = ctx.player();
		Level level = ctx.world();
		if (dropAt != null) {
			Optional<ItemEntity> it = world.droppedItem(drop, 5);
			if (it.isPresent() && ++dropTicks < 40) return new PathingCommand(new GoalBlock(it.get().blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			dropAt = null;
		}
		if (target != null && level.getBlockState(target).isAir()) { // broke it last tick
			mined++;
			giveUps = 0;
			dropAt = target;
			dropTicks = 0;
			target = null;
			return Crafter.pause();
		}
		if (target == null || !blocks.contains(level.getBlockState(target).getBlock())) {
			target = pick(p, level, blocks);
			ticks = reachTicks = 0;
			// Stone only: gravel isn't under every field, and digging for it left the bot in 1x1 holes (seen live).
			if ((target == null || !near(p, target)) && blocks.contains(net.minecraft.world.level.block.Blocks.STONE)) {
				// No stone at hand: dig straight down to it like runners do (stone is 1-4 blocks under the grass).
				if (digDown(p, level)) {
					target = null;
					return Crafter.pause();
				}
			}
			if (target == null) return null;
		}
		boolean reach = world.inReach(target) && world.canSee(target); // in reach but covered (dirt over the stone): path to it/dig through, don't stand and hit nothing
		// ticks = the whole attempt incl. the walk to the block; reachTicks = only time spent in reach (the walk used to eat the mining allowance).
		ticks++;
		reachTicks = reach ? reachTicks + 1 : 0;
		if (reach && reachTicks > (world.canSee(target) ? 20 * 4 : 15) || ticks > (patient ? 20 * 25 + 20 * Math.sqrt(target.distSqr(p.blockPosition())) : 20 * 8 + 5 * Math.sqrt(target.distSqr(p.blockPosition())))) { // in reach but not breaking: 3 s (4 ticks if no clear line); else 8 s + travel
			if (onNote != null) onNote.accept("dry miner gave up on " + World.pos(target) + (reach ? " (in reach, not breaking; " + level.getBlockState(target).getBlock().getName().getString() + ", dist "
					+ String.format("%.1f", world.eyeDist(net.minecraft.world.phys.Vec3.atCenterOf(target))) + ", feet y " + p.getBlockY() + ", sees " + world.canSee(target) + ")" : " (couldn't path there)"));
			// The neighbours are usually the same unreachable patch: skip it all, not 8 s per block.
			int r = reach ? Math.min(1 + giveUps, 4) : 2; // consecutive in-reach give-ups widen the skip: 6 scattered blocks of one patch cost ~9 s (run 023913)
			giveUps++; // in-reach give-ups came 3 in a row on adjacent blocks of one patch in every C2 run (~1.5 s each)
			for (BlockPos b : BlockPos.betweenClosed(target.offset(-r, -r, -r), target.offset(r, r, r))) bad.put(b.immutable(), p.tickCount);
			target = null;
			return Crafter.pause();
		}
		if (!world.inReach(target) || !world.canSee(target)) return new PathingCommand(new GoalGetToBlock(target), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		if (world.breakBlock(target)) {
			mined++;
			giveUps = 0;
			dropAt = target;
			dropTicks = 0;
			target = null;
		}
		return Crafter.pause();
	}

	private BlockPos pick(LocalPlayer p, Level level, List<Block> blocks) {
		BlockPos feet = p.blockPosition();
		bad.values().removeIf(t -> p.tickCount - t > 20 * 120);
		int[] wet = {0};
		BlockPos best = world.scan(blocks, 400, scanChunks).stream()
				.filter(b -> !bad.containsKey(b) && where.test(b))
				.filter(b -> !world.inReach(b) || world.canSee(b)) // in reach but walled off (e.g. 2 under our feet in a dug shaft): can't be broken, don't wait 3-8 s on it
				.filter(b -> {
					boolean w = WaterSafety.wet(level, b) || WaterSafety.wet(level, b.above());
					if (w) wet[0]++;
					return !w;
				})
				.min(Comparator.comparingDouble(b -> (world.inReach(b) && world.canSee(b) ? -1000 : 0) // mine the whole face before moving
						+ b.distSqr(feet) + (exposed(level, b) ? 0 : 150) + 8.0 * Math.abs(feet.getY() - b.getY()))) // buried stone costs ~12 blocks of walking: digging to it was slower than walking to an exposed face
				.orElse(null);
		skippedWet = wet[0];
		return best;
	}

	private int dug;

	/** Exposed stone close by, at about our height: worth walking to instead of digging. */
	private boolean near(LocalPlayer p, BlockPos b) {
		return world.inReach(b) && world.canSee(b) || !world.inReach(b) && b.distSqr(p.blockPosition()) < 16 * 16 && Math.abs(b.getY() - p.getBlockY()) <= 6
				&& exposed(ctx.world(), b);
	}

	/** Break the block under our feet if that is safe (no cave, lava or water under it). */
	private BlockPos digging;
	private int digTicks, digCooldownUntil;

	private boolean digDown(LocalPlayer p, Level level) {
		if (!p.onGround() || dug >= 12 || p.tickCount < digCooldownUntil) return false;
		BlockPos under = p.blockPosition().below();
		if (!under.equals(digging)) {
			digging = under;
			digTicks = 0;
		} else if (++digTicks > 20 * 5) { // not breaking: stop digging for a while
			if (onNote != null) onNote.accept("dig-down stuck on " + World.pos(under) + " (" + level.getBlockState(under).getBlock() + "), pausing digging");
			digCooldownUntil = p.tickCount + 20 * 30;
			digging = null;
			return false;
		}
		var st = level.getBlockState(under);
		if (st.isAir() || st.getDestroySpeed(level, under) < 0 || !level.getFluidState(under).isEmpty()) return false;
		for (int k = 2; k <= 3; k++) {
			BlockPos b = p.blockPosition().below(k);
			if (level.getBlockState(b).getCollisionShape(level, b).isEmpty() || !level.getFluidState(b).isEmpty()) return false;
		}
		if (WaterSafety.wet(level, under)) return false;
		if (world.breakBlock(under)) dug++;
		return true;
	}

	static boolean exposed(Level level, BlockPos b) {
		for (Direction d : Direction.values()) if (level.getBlockState(b.relative(d)).isAir()) return true;
		return false;
	}
}
