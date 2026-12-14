package baritonesurvival;

import baritone.api.BaritoneAPI;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.AbstractCauldronBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.ComposterBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.StonecutterBlock;

import java.util.ArrayList;
import java.util.List;

/** Adds player-made blocks to Baritone's never-break list so pathing and mining leave bases alone. */
final class BlockProtection {
	private BlockProtection() {}

	static void apply(SurvivalConfig cfg) {
		if (!cfg.protectBlocks) return;
		var setting = BaritoneAPI.getSettings().blocksToDisallowBreaking;
		List<Block> list = new ArrayList<>(setting.value);
		int added = 0;
		for (Block b : BuiltInRegistries.BLOCK) {
			if (!list.contains(b) && isProtected(b, cfg)) {
				list.add(b);
				added++;
			}
		}
		setting.value = list;
		BaritoneSurvival.LOGGER.info("Protected {} block types from Baritone", added);
	}

	private static boolean isProtected(Block b, SurvivalConfig cfg) {
		// Every block entity: chests, barrels, furnaces, shulker boxes, hoppers, beds, signs, banners, spawners...
		return b instanceof EntityBlock || b instanceof BedBlock
				|| b instanceof CraftingTableBlock || b instanceof CartographyTableBlock || b instanceof LoomBlock
				|| b instanceof StonecutterBlock || b instanceof GrindstoneBlock || b instanceof AnvilBlock
				|| b instanceof ComposterBlock || b instanceof AbstractCauldronBlock
				|| cfg.protectedBlocks.contains(BuiltInRegistries.BLOCK.getKey(b).toString());
	}
}
