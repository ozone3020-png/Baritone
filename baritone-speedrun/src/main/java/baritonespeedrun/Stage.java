package baritonespeedrun;

/**
 * Route stages in order, following the MCSR overworld formula: wood, stone tools, iron for buckets, lava
 * bucket, cast a portal, then nether, stronghold, end. {@link #split} names the split a stage's completion
 * maps to (matched to MCSR Ranked timeline events); null = internal stage, still timed and logged.
 */
enum Stage {
	WOOD(null, "Wood"),
	WOOD_TOOLS(null, "Wooden pickaxe"),
	STONE(null, "Cobblestone"),
	STONE_TOOLS("stone_tools", "Stone tools"),
	IRON(null, "Iron ore"),
	SMELT("iron", "Smelting iron"),
	BUCKETS(null, "Buckets"),
	FLINT(null, "Flint and steel"),
	COBBLE(null, "Cobble for the mold"),
	WATER(null, "Water bucket"),
	LAVA("bucket", "Lava pool"),
	PORTAL("nether_enter", "Casting portal"),
	/** Guide 26.3 §0: the nether phases in their binding order (PhaseRules enforces it). */
	NETHER_SCOUT(null, "Scouting for a bastion"),
	BASTION("bastion", "Bastion: gold & barter"),
	PEARLS("pearls", "Ender pearls"),
	FORTRESS("fortress", "Finding fortress"),
	BLAZE_RODS("rods", "Blaze rods"),
	RETURN("overworld_return", "Back to overworld"),
	EYES(null, "Crafting eyes"),
	STRONGHOLD("stronghold", "Locating stronghold"),
	FILL_PORTAL("end_enter", "Filling end portal"),
	DRAGON("dragon", "Dragon fight"),
	/** Enter the exit portal: credits end the run, as on the leaderboards. */
	CREDITS("credits", "Exit portal"),
	DONE(null, "Done");

	final String split;
	final String label;

	Stage(String split, String label) {
		this.split = split;
		this.label = label;
	}

	Stage next() {
		return values()[Math.min(ordinal() + 1, values().length - 1)];
	}

	static Stage parse(String s) {
		try {
			return valueOf(s.trim().toUpperCase());
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
}
