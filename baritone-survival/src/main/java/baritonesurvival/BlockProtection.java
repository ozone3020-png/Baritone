package baritonesurvival;

import baritone.api.BaritoneAPI;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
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
import java.util.Set;

/**
 * Keeps Baritone from breaking things it shouldn't. Always: workstations, containers, beds and torches. Near the
 * home chest: also building blocks and valuables (planks, glass, bricks, doors, mineral blocks, crops...), so
 * pathing around the base never digs through it. The near-home list is swapped in and out as the bot moves.
 */
final class BlockProtection {
	private BlockProtection() {}

	private static final Set<String> HOME_KEYWORDS = Set.of("glass", "brick", "concrete", "terracotta", "lantern",
			"quartz", "copper", "prismarine", "polished", "smooth", "chiseled", "cut_", "tiles", "wool", "carpet",
			"bookshelf", "sea_lantern", "glowstone", "shroomlight", "froglight", "hay_block", "ladder", "scaffolding",
			"iron_bars", "chain", "candle", "pressure_plate", "button", "lever", "sign", "banner", "flower_pot",
			"farmland", "dirt_path", "amethyst_block", "target", "honeycomb_block", "slime_block", "obsidian");
	private static final Set<String> MINERAL_BLOCKS = Set.of("iron_block", "gold_block", "diamond_block", "emerald_block",
			"lapis_block", "redstone_block", "coal_block", "netherite_block", "copper_block", "raw_iron_block",
			"raw_gold_block", "raw_copper_block", "beacon", "conduit");

	private static List<Block> base = List.of();
	private static List<Block> nearHome = List.of();
	private static Boolean wasNear;

	static void apply(SurvivalConfig cfg) {
		var setting = BaritoneAPI.getSettings().blocksToDisallowBreaking;
		List<Block> always = new ArrayList<>(setting.value);
		List<Block> home = new ArrayList<>();
		for (Block b : BuiltInRegistries.BLOCK) {
			if ((cfg.protectBlocks && isProtected(b, cfg)) || (cfg.protectTorches && isTorch(b))) {
				if (!always.contains(b)) always.add(b);
			} else if (cfg.protectBlocks && isHomeValuable(b, cfg)) {
				home.add(b);
			}
		}
		base = List.copyOf(always);
		nearHome = home;
		wasNear = null;
		setting.value = new ArrayList<>(base);
		BaritoneSurvival.LOGGER.info("Protected {} block types everywhere, {} more near home", base.size(), home.size());
	}

	/** Swap the near-home list in or out; cheap, call about once a second. */
	static void tick(SurvivalConfig cfg, LocalPlayer p) {
		SurvivalConfig.Home h = cfg.home();
		boolean near = false;
		if (cfg.protectBlocks && h != null && h.dimension.equals(p.level().dimension().identifier().toString())) {
			double r = cfg.homeProtectRadius + (Boolean.TRUE.equals(wasNear) ? 8 : 0); // hysteresis at the edge
			near = h.pos().distSqr(p.blockPosition()) <= r * r;
		}
		if (wasNear != null && wasNear == near) return;
		wasNear = near;
		List<Block> list = new ArrayList<>(base);
		if (near) list.addAll(nearHome);
		BaritoneAPI.getSettings().blocksToDisallowBreaking.value = list;
	}

	static boolean isTorch(Block b) {
		String id = BuiltInRegistries.BLOCK.getKey(b).getPath();
		return id.contains("torch") && !id.contains("torchflower");
	}

	private static boolean isProtected(Block b, SurvivalConfig cfg) {
		// Every block entity: chests, barrels, furnaces, shulker boxes, hoppers, beds, signs, banners, spawners...
		return b instanceof EntityBlock || b instanceof BedBlock
				|| b instanceof CraftingTableBlock || b instanceof CartographyTableBlock || b instanceof LoomBlock
				|| b instanceof StonecutterBlock || b instanceof GrindstoneBlock || b instanceof AnvilBlock
				|| b instanceof ComposterBlock || b instanceof AbstractCauldronBlock
				|| cfg.protectedBlocks.contains(BuiltInRegistries.BLOCK.getKey(b).toString());
	}

	/** Things players build with or keep around a base. */
	private static boolean isHomeValuable(Block b, SurvivalConfig cfg) {
		var state = b.defaultBlockState();
		// Natural logs stay breakable so Baritone (and #mine) can still gather wood near the base; stripped ones
		// are almost always player-placed.
		if (BuiltInRegistries.BLOCK.getKey(b).getPath().startsWith("stripped_")) return true;
		if (state.is(BlockTags.PLANKS) || state.is(BlockTags.STAIRS) || state.is(BlockTags.SLABS)
				|| state.is(BlockTags.WALLS) || state.is(BlockTags.FENCES) || state.is(BlockTags.FENCE_GATES)
				|| state.is(BlockTags.DOORS) || state.is(BlockTags.TRAPDOORS) || state.is(BlockTags.RAILS)
				|| state.is(BlockTags.CROPS)) return true;
		String id = BuiltInRegistries.BLOCK.getKey(b).toString();
		String path = BuiltInRegistries.BLOCK.getKey(b).getPath();
		if (cfg.homeProtectedBlocks.contains(id) || MINERAL_BLOCKS.contains(path)) return true;
		if (path.endsWith("_ore")) return false;
		for (String k : HOME_KEYWORDS) if (path.contains(k)) return true;
		return false;
	}
}
