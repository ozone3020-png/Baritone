package baritonespeedrun;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/** Persistent settings, stored in config/baritone-speedrun.json. Every route target is tunable here. */
public final class SpeedrunConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("baritone-speedrun.json");

	// ---- route targets (speedrunner-style minimums) ----
	public int targetLogs = 4; // 4 logs = tools + furnace fuel; more wood only on demand (fuel/doors)
	/** Cobble mined with the wooden pickaxe: just enough for the stone pickaxe + axe (the rest comes faster later). */
	public int cobbleForTools = 7; // pickaxe 3 + axe 3 + shovel 1
	/** Cobble carried into the cast: 21 for the mold (frame, water caps, standing step) + golem pillars. */
	public int targetCobble = 26;
	/** 2 buckets (water + lava, for casting the portal) + 1 flint and steel. */
	public int targetIron = 7;
	/** MCSR iron: loot structure chests (shipwreck, buried treasure, village, ruined portal) before mining. */
	public boolean lootChests = true;
	/** How far to look for chests (chunks). */
	public int lootRadiusChunks = 4;
	/** Give up looting after this long in the IRON stage and mine the rest. */
	public int lootBudgetSec = 150;
	/** Skip chests with more water than this above them (deep dives drown runs). */
	public int lootMaxWaterDepth = 8;
	/** Lava sources a pool needs before the bot casts a portal there (10 pours + spare). */
	public int minLavaSources = 12;
	/** Only pools within this many blocks above/below the bot (deep cave lava costs minutes to reach). */
	public int lavaMaxDepth = 30;
	/** Lava sources counted within this radius of a candidate (separate pockets add up). */
	public int lavaRadius = 10;
	/** Craft 3 doors at the stone tools table for underwater air pockets. */
	public boolean carryDoors = true;
	/**
	 * Reset the seed (end the run as RESET; grind/autotest moves to a fresh world) when a stage takes longer
	 * than this many seconds, the way runners reset bad seeds.
	 */
	public Map<String, Integer> resetAfterSec = new LinkedHashMap<>(Map.of("LAVA", 120, "IRON", 240, "FORTRESS", 480));
	/** Seconds to look for surface lava before cave lava lakes are allowed. */
	public int lavaSurfaceOnlySec = 60;
	/** Hay bales to grab in a village for bread (each = 3 bread), when food is short. */
	public int hayBales = 2;
	/** Kill iron golems for iron from a 3-block pillar (they can't reach up there). */
	public boolean fightIronGolems = true;
	/** Bumped when defaults change in a way old config files must pick up. */
	public int configVersion;
	static final int CURRENT_VERSION = 12;
	/** Runners usually leave the fortress with 6-7 rods (12-14 powder). */
	public int targetRods = 7;
	/** 12 eyes covers an average portal fill plus two throws; extra pearls cover broken eyes. */
	public int targetPearls = 12;
	/** 26.3 guide: 5-7 regular (wool) beds for the End one-cycle; straw beds are useless there. Village beds first. */
	public int targetBeds = 6;
	/** Craft a shield (1 iron + 6 planks) with the buckets and block blaze fireballs with it. */
	public boolean craftShield = true;
	/** Guide 26.3 §2: bastion phase budget (find, gold, barter); then on to the fortress with what we have. */
	public int bastionBudgetSec = 240;
	public int bastionSearchSec = 60;
	/** Runners carry ONE bucket (scoop water, cast, scoop lava): the second one cost 3 iron + a smelt each. */
	public int bucketTarget = 1;
	/** Light the portal with planks and lava when a golem/chest left exactly 3 iron (no flint and steel): skips the 4th iron and the gravel detour. */
	public boolean woodLight = true;
	/** Single-bucket lava-pool cast (docs/POOL_CAST.md) instead of the mold-and-curtain cast; falls back when no straight pool edge. */
	public boolean poolCast = true;
	/** Blocks gathered before the portal with the pool cast: 6 mold blocks + 2 spare. */
	public int poolBlocks = 8;
	public int bedBudgetSec = 20;
	/** 26.3 guide nether-entry fallback 4: after this long in LAVA, dig toward deep lava (y ~ -54). */
	public int lavaDeepAfterSec = 120;
	public int deepLavaY = -54;
	/** Throwaway blocks kept for bridging and pillaring (Baritone needs these). */
	public int targetThrowaway = 64;

	// ---- movement ----
	/** Sprint-jump on straight flat path segments, the way runners travel. */
	public boolean sprintJump = true;
	/** Minimum straight, flat, open path nodes ahead before a jump is allowed. */
	public int sprintJumpLookahead = 4;
	/** Let Baritone MLG with the water bucket instead of walking around drops. */
	public boolean waterBucketFall = true;

	// ---- combat / survival ----
	public float eatBelowHunger = 14;
	public float emergencyHealth = 8;
	public float fleeHealth = 7;
	public double attackReach = 3.0;
	public double combatRange = 8;
	/** Speedrunners reset on death; set true to respawn and restart the route instead (logged either way). */
	public boolean continueAfterDeath = false;

	// ---- stronghold ----
	/** Distance walked sideways between the two triangulation throws. */
	public int triangulationOffset = 40;
	/** Ring-1 stronghold mean distance from 0,0 used for the single-throw estimate. */
	public int ringDistance = 2048;

	// ---- stage timeouts in seconds; a stage over budget is logged as a failure and the run aborts ----
	public Map<String, Integer> stageTimeoutSec = new LinkedHashMap<>(Map.ofEntries(
			Map.entry("WOOD", 180), Map.entry("WOOD_TOOLS", 60), Map.entry("STONE", 180), Map.entry("STONE_TOOLS", 90),
			Map.entry("IRON", 480), Map.entry("SMELT", 240), Map.entry("BUCKETS", 60), Map.entry("FLINT", 300), Map.entry("COBBLE", 120),
			Map.entry("WATER", 300), Map.entry("LAVA", 600), Map.entry("PORTAL", 600),
			Map.entry("BASTION", 900), Map.entry("FORTRESS", 900), Map.entry("BLAZE_RODS", 900), Map.entry("PEARLS", 1200),
			Map.entry("RETURN", 600), Map.entry("EYES", 60), Map.entry("STRONGHOLD", 1500),
			Map.entry("FILL_PORTAL", 300), Map.entry("DRAGON", 900), Map.entry("CREDITS", 120)));

	// ---- logging ----
	/** Seconds between position/health/speed samples in the run log. */
	public int sampleSeconds = 5;
	/** Reference pace the splits are compared against; see Reference.PACES. */
	public String comparePace = Reference.DEFAULT_PACE;
	/** Targets in order: the bot is promoted to the next one after 3 runs in a row at pace (goal: Netherite). */
	public java.util.List<String> paceLadder = new java.util.ArrayList<>(java.util.List.of("mcsr_gold", "mcsr_emerald", "mcsr_diamond", "mcsr_netherite"));
	/** Runs in a row that matched the current target on every split they reached. */
	public int paceStreak;
	/** Show the on-screen run panel. */
	public boolean hud = true;
	/** After each run, nudge targets/tuning from what the run showed (see speedrun-logs/calibration.log). */
	public boolean autoCalibrate = true;
	/** Override or add paces: name -> split -> seconds. Merged over the built-in ones. */
	public Map<String, Map<String, Integer>> customPaces = new LinkedHashMap<>();

	public static SpeedrunConfig load() {
		if (Files.exists(FILE)) {
			try (Reader r = Files.newBufferedReader(FILE)) {
				SpeedrunConfig cfg = GSON.fromJson(r, SpeedrunConfig.class);
				if (cfg != null) {
					SpeedrunConfig def = new SpeedrunConfig();
					if (cfg.stageTimeoutSec == null) cfg.stageTimeoutSec = def.stageTimeoutSec;
					else def.stageTimeoutSec.forEach(cfg.stageTimeoutSec::putIfAbsent);
					if (cfg.customPaces == null) cfg.customPaces = new LinkedHashMap<>();
					if (cfg.resetAfterSec == null) cfg.resetAfterSec = def.resetAfterSec;
					if (cfg.paceLadder == null || cfg.paceLadder.isEmpty()) cfg.paceLadder = def.paceLadder;
					if (cfg.comparePace == null || Reference.pace(cfg, cfg.comparePace) == null) cfg.comparePace = def.comparePace;
					cfg.stageTimeoutSec.keySet().removeIf(k -> Stage.parse(k) == null);
					// Upgrades, oldest first; each applies once.
					int v = cfg.configVersion;
					if (v < 3) cfg.targetLogs = def.targetLogs; // v3: cast portal route
										if (v < 5) cfg.targetCobble = def.targetCobble; // v5: stone tools first, mold cobble later
					if (v < 6) cfg.lootRadiusChunks = Math.max(cfg.lootRadiusChunks, 8); // v6: villages ~100 blocks out
					if (v < 7) cfg.cobbleForTools = Math.max(cfg.cobbleForTools, 7);
		if (v < 8) cfg.stageTimeoutSec.merge("PORTAL", 420, Math::max); // the hand cast needs ~4-5 min for now
		// v9, 26.3 guide: a phase budget means "take the next fallback", not "reset": LAVA digs toward deep lava
		// after lavaDeepAfterSec and only resets the seed after this.
		if (v < 9) cfg.resetAfterSec.merge("LAVA", 300, Math::max); // v7: stone shovel for the gravel loop
		if (v < 11) cfg.targetLogs = 4; // v11: 4 logs upfront for every run; extra wood on demand
					if (v < 10) cfg.lootRadiusChunks = 4; // v10: 70-95 block chest treks gave +0 iron in 5/6 C2 runs (~40s lost)
					if (v < 12) cfg.bedBudgetSec = def.bedBudgetSec; // v12: 60s bed hunts delayed iron past the C2 target
					cfg.configVersion = CURRENT_VERSION;
					cfg.save(); // writes any newly added fields
					return cfg;
				}
			} catch (Exception e) {
				BaritoneSpeedrun.LOGGER.error("Failed to read {}, using defaults", FILE, e);
			}
		}
		SpeedrunConfig cfg = new SpeedrunConfig();
		cfg.configVersion = CURRENT_VERSION;
		cfg.save();
		return cfg;
	}

	public void save() {
		try {
			Files.createDirectories(FILE.getParent());
			try (Writer w = Files.newBufferedWriter(FILE)) {
				GSON.toJson(this, w);
			}
		} catch (IOException e) {
			BaritoneSpeedrun.LOGGER.error("Failed to write {}", FILE, e);
		}
	}

	int timeout(Stage s) {
		return stageTimeoutSec.getOrDefault(s.name(), 600);
	}
}
