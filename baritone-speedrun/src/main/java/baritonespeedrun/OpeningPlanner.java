package baritonespeedrun;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

import java.util.List;

/**
 * Scaffold of the run's opening (docs/OPENINGS.md): from the loaded chunks only (no locate, nothing test-specific) pick the
 * structure worth a detour, give it a time budget and a loot target, and fall back to the structureless cave-iron route when it
 * doesn't pay. The existing stage machine still does the work; each opening reorders or inserts stages around it.
 */
final class OpeningPlanner {
	enum Opening { STRUCTURELESS, VILLAGE, SHIPWRECK, BURIED_TREASURE, RUINED_PORTAL, DESERT_TEMPLE }

	/** 1-bucket meta: 3 iron for the bucket + 1 for flint and steel (3 once flintless lighting exists). */
	static final int IRON_TARGET = 4;

	record Plan(Opening opening, BlockPos target, int budgetSec, String why) {}

	private OpeningPlanner() {}

	/** Priority order: village (blacksmith/golem iron), shipwreck, buried treasure, ruined portal, desert temple. */
	static Plan scan(World world, baritone.api.utils.IPlayerContext ctx, BlockPos from) {
		BlockPos village = nearest(world, List.of(Blocks.BELL, Blocks.HAY_BLOCK, Blocks.COMPOSTER), from);
		if (village != null) return new Plan(Opening.VILLAGE, village, 150, "bell/hay/composter in loaded chunks");
		BlockPos wreck = nearest(world, ctx, List.of(Blocks.CHEST), from, true);
		if (wreck != null && wreck.distSqr(from) <= 90 * 90) return new Plan(Opening.SHIPWRECK, wreck, 90, "chest under water");
		BlockPos buried = nearest(world, ctx, List.of(Blocks.CHEST), from, false);
		if (buried != null && buried.distSqr(from) <= 90 * 90) return new Plan(Opening.BURIED_TREASURE, buried, 90, "chest under sand/gravel");
		BlockPos portal = RuinedPortal.detect(world, ctx.world(), from);
		if (portal != null) return new Plan(Opening.RUINED_PORTAL, portal, 90, "obsidian beside netherrack/magma");
		BlockPos temple = nearest(world, List.of(Blocks.STONE_PRESSURE_PLATE), from);
		if (temple != null) return new Plan(Opening.DESERT_TEMPLE, temple, 120, "pressure plate (temple trap)");
		return new Plan(Opening.STRUCTURELESS, null, 0, "nothing in the loaded chunks");
	}

	private static BlockPos nearest(World world, List<net.minecraft.world.level.block.Block> blocks, BlockPos from) {
		return world.scan(blocks, 64, 8).stream().min(java.util.Comparator.comparingDouble(b -> b.distSqr(from))).orElse(null);
	}

	/** Chests: {@code wet} = water above (shipwreck), else sand/gravel above (buried treasure). */
	private static BlockPos nearest(World world, baritone.api.utils.IPlayerContext ctx, List<net.minecraft.world.level.block.Block> blocks, BlockPos from, boolean wet) {
		var level = ctx.world();
		return world.scan(blocks, 256, 8).stream().filter(b -> {
			var above = level.getBlockState(b.above());
			if (wet) return !level.getFluidState(b.above()).isEmpty();
			return above.is(Blocks.SAND) || above.is(Blocks.GRAVEL) || above.is(Blocks.SANDSTONE) || above.is(Blocks.RED_SAND);
		}).min(java.util.Comparator.comparingDouble(b -> b.distSqr(from))).orElse(null);
	}
}
