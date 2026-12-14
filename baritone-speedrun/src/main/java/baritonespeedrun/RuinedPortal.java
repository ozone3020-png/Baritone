package baritonespeedrun;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Opening #4: ruined portals read from loaded chunks only. Detection pairs obsidian with the netherrack/magma the structure leaves
 * around it; the fit slides the 4x5 frame (corners optional) over the existing obsidian and lists what is missing or in the way.
 * Frame coordinates match {@link ObsidianFrame}: x along {@code right}, y up, z along {@code forward} (-1 = the side we work from).
 */
final class RuinedPortal {
	/** @param missing frame cells that still need obsidian; @param obstructions non-replaceable non-obsidian blocks in the frame or interior. */
	record Fit(BlockPos origin, Direction right, Direction forward, List<BlockPos> missing, List<BlockPos> obstructions) {}

	private static final int[][] REQUIRED = new int[10][];

	static {
		int i = 0;
		for (int x = 1; x <= 2; x++) {
			REQUIRED[i++] = new int[]{x, 0};
			REQUIRED[i++] = new int[]{x, 4};
		}
		for (int y = 1; y <= 3; y++) {
			REQUIRED[i++] = new int[]{0, y};
			REQUIRED[i++] = new int[]{3, y};
		}
	}

	private RuinedPortal() {}

	private static BlockPos cell(BlockPos origin, Direction right, Direction forward, int x, int y, int z) {
		return origin.relative(right, x).relative(forward, z).above(y);
	}

	private static boolean netherStuff(Level level, BlockPos b) {
		var s = level.getBlockState(b);
		return s.is(Blocks.NETHERRACK) || s.is(Blocks.MAGMA_BLOCK);
	}

	/** Nearest obsidian / crying obsidian with netherrack or magma within 3 blocks (a plain lava-water obsidian has neither). */
	static BlockPos detect(World world, Level level, BlockPos from) {
		for (BlockPos b : world.scan(List.of(Blocks.OBSIDIAN, Blocks.CRYING_OBSIDIAN), 160, 8)) {
			for (BlockPos n : BlockPos.betweenClosed(b.offset(-3, -3, -3), b.offset(3, 3, 3))) {
				if (netherStuff(level, n)) return b; // scan() is sorted by distance
			}
		}
		return null;
	}

	/** Best frame placement around {@code anchor}; null when none fits (crying obsidian, fluid or bedrock in the way, < 2 obsidian). */
	static Fit fit(World world, Level level, BlockPos anchor) {
		Set<Long> seen = new HashSet<>();
		Fit best = null;
		int bestMissing = 99;
		double bestD = Double.MAX_VALUE;
		for (BlockPos b : world.scan(List.of(Blocks.OBSIDIAN), 128, 8)) {
			if (b.distSqr(anchor) > 16 * 16) continue;
			for (Direction right : new Direction[]{Direction.EAST, Direction.SOUTH}) {
				for (int[] r : REQUIRED) {
					BlockPos origin = b.relative(right, -r[0]).below(r[1]);
					if (!seen.add(origin.asLong() * 2 + (right == Direction.EAST ? 0 : 1))) continue;
					for (Direction forward : new Direction[]{right.getClockWise(), right.getCounterClockWise()}) {
						Fit f = evaluate(level, origin, right, forward);
						if (f == null) continue;
						double d = f.origin().distSqr(anchor);
						if (f.missing().size() < bestMissing || f.missing().size() == bestMissing && d < bestD) {
							best = f;
							bestMissing = f.missing().size();
							bestD = d;
						}
					}
				}
			}
		}
		return best;
	}

	private static Fit evaluate(Level level, BlockPos origin, Direction right, Direction forward) {
		List<BlockPos> missing = new ArrayList<>(), obstructions = new ArrayList<>();
		int have = 0;
		for (int[] r : REQUIRED) {
			BlockPos c = cell(origin, right, forward, r[0], r[1], 0);
			var s = level.getBlockState(c);
			if (s.is(Blocks.CRYING_OBSIDIAN)) return null; // can't be broken without a diamond pickaxe
			if (s.is(Blocks.OBSIDIAN)) have++;
			else {
				if (s.getDestroySpeed(level, c) < 0) return null;
				missing.add(c);
				if (!s.canBeReplaced() && level.getFluidState(c).isEmpty()) obstructions.add(c);
			}
		}
		if (have < 2) return null;
		for (int x = 1; x <= 2; x++) {
			for (int y = 1; y <= 3; y++) {
				BlockPos c = cell(origin, right, forward, x, y, 0);
				var s = level.getBlockState(c);
				if (s.is(Blocks.CRYING_OBSIDIAN) || s.is(Blocks.OBSIDIAN) || !level.getFluidState(c).isEmpty() || s.getDestroySpeed(level, c) < 0) return null;
				if (!s.canBeReplaced()) obstructions.add(c);
			}
		}
		// Work from the more open side (z = -1): fewer solid cells in front of the bottom three rows.
		int solid = 0, solidOther = 0;
		for (int x = 1; x <= 2; x++) {
			for (int y = 0; y <= 2; y++) {
				if (!level.getBlockState(cell(origin, right, forward, x, y, -1)).getCollisionShape(level, cell(origin, right, forward, x, y, -1)).isEmpty()) solid++;
				if (!level.getBlockState(cell(origin, right, forward, x, y, 1)).getCollisionShape(level, cell(origin, right, forward, x, y, 1)).isEmpty()) solidOther++;
			}
		}
		if (solidOther < solid) return null; // the mirrored candidate (forward flipped) covers it
		missing.sort(java.util.Comparator.comparingInt(BlockPos::getY));
		return new Fit(origin, right, forward, missing, obstructions);
	}
}
