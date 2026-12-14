package baritonesurvival;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.core.BlockPos;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Persistent settings, stored in config/baritone-survival.json. Homes are kept per world/server. */
public final class SurvivalConfig {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final Path FILE = FabricLoader.getInstance().getConfigDir().resolve("baritone-survival.json");

	public boolean combat = true;
	public boolean autoEat = true;
	public boolean resupply = true;
	public boolean autoRespawn = true;
	/** Fight back against players who hit us. Off by default. */
	public boolean attackPlayers = false;

	/** Hostiles closer than this get engaged. */
	public double combatRange = 10.0;
	/** Melee reach used for attacking (vanilla survival is 3.0). */
	public double attackReach = 2.9;
	/** Give up on a target we have not hit for this many ticks. */
	public int chaseTimeoutTicks = 200;
	/** Entity ids never engaged (fighting these is suicide or pointless). */
	public List<String> ignoreMobs = new ArrayList<>(List.of("minecraft:warden", "minecraft:wither",
			"minecraft:ender_dragon", "minecraft:elder_guardian"));
	/** Keep a shield in the off hand and block between swings. */
	public boolean useShield = true;
	/** Run away from hostiles at or below this health when no emergency food is available. */
	public float fleeHealth = 6.0f;

	/** Eat when the hunger bar is at or below this value (0-20). */
	public int eatHungerAtOrBelow = 14;
	/** At or below this health, eat golden apples or any food immediately, even mid-fight. */
	public float emergencyHealth = 8.0f;

	/** Go home when carrying fewer than this many food items. */
	public int minFoodItems = 6;
	/** Restock food up to this many items. */
	public int targetFoodItems = 32;
	/** Tools below this fraction of durability count as worn out. */
	public double minToolDurability = 0.10;
	/** Tool types the bot must carry: pickaxe, axe, shovel, sword. */
	public List<String> requiredTools = new ArrayList<>(List.of("pickaxe", "shovel", "sword"));
	/** Go home to unload when the main inventory is full. */
	public boolean depositWhenFull = true;
	/** Throwaway block stacks (Baritone's acceptableThrowawayItems) kept when unloading. */
	public int keepThrowawayStacks = 2;
	/** Extra item ids never deposited. */
	public List<String> keepItems = new ArrayList<>(List.of(
			"minecraft:torch", "minecraft:water_bucket", "minecraft:shield",
			"minecraft:totem_of_undying", "minecraft:ender_pearl"));
	/** Search radius around the home chest for a crafting table and furnace/smoker. */
	public int stationRadius = 8;
	/** Use and sort chests/barrels within stationRadius of the home chest (home chest is the inbox). */
	public boolean useStorageChests = true;
	/** Stop Baritone from breaking beds, chests, barrels, furnaces, shulker boxes, workstations, etc. */
	public boolean protectBlocks = true;
	/** Extra block ids Baritone must never break. */
	public List<String> protectedBlocks = new ArrayList<>();
	/** Within this many blocks of home, building blocks and valuables (glass, planks, bricks, doors...) are unbreakable too. */
	public int homeProtectRadius = 32;
	/** Extra block ids protected only near home. */
	public List<String> homeProtectedBlocks = new ArrayList<>();
	/** Baritone never breaks torches, and the bot mounts its torches on walls instead of at its feet. */
	public boolean protectTorches = true;
	/** Minimum seconds between automatic trips home. */
	public int resupplyCooldownSeconds = 300;
	/** Place torches at our feet when it gets dark underground. */
	public boolean autoTorch = true;
	/** Also place torches on the surface at night (uses a lot of torches). */
	public boolean torchOnSurface = false;
	/** Place a torch when block light at our feet is below this (mobs spawn at 0). */
	public int torchBelowBlockLight = 2;
	/** Restock or craft torches up to this many. */
	public int targetTorches = 64;
	/** Go home when carrying fewer torches than this (only with autoTorch). */
	public int minTorches = 4;
	/** Let Baritone pull the best tool from the whole inventory, not just the hotbar. */
	public boolean baritoneUseInventory = true;
	/** Container clicks sent per tick. */
	public int clicksPerTick = 2;

	/** Show the status panel in the top-right corner. */
	public boolean hud = true;

	/** Write every trip's chest contents and sorting decisions to <game dir>/baritone-survival-logs/. */
	public boolean tripLog = true;

	/** Ease head turns, wait for the crosshair before acting, vary timings, and use Baritone's smooth look. */
	public boolean naturalMovement = true;
	/** Baritone smoothLookTicks: client camera averages this many ticks of rotation. */
	public int smoothLookTicks = 6;
	/** Multiplier for how fast the head turns when aiming (1.0 = ~35 degrees per tick max). */
	public float turnSpeed = 1.0f;

	/** Harvest and replant crops around the farm point (or the home chest) on trips home. */
	public boolean farm = true;
	/** Half-width of the square farm area. */
	public int farmRadius = 12;
	/** Farm when at least this many crops are fully grown (or any are, when short on food). */
	public int farmMinMature = 8;
	/** Stop farming after this long. */
	public int farmMaxSeconds = 120;

	/** Furnaces burn only lava, scooped with buckets from lava cauldrons near home (dripstone lava generators). */
	public boolean lavaFuelOnly = true;

	/** Smelt raw iron/copper for missing tools and logs into charcoal for torches, waiting up to this long. */
	public int smeltWaitSeconds = 90;
	/** Craft and place a crafting table and furnace next to the home chest if none are nearby. */
	public boolean buildStations = true;
	/** Repair worn tools at an anvil near the home chest (keeps enchantments; needs XP levels and material). */
	public boolean repairTools = true;
	/** On a trip home, repair any carried tool below this fraction of durability. */
	public double repairBelow = 0.5;
	/** Baritone itemSaver: stop using a tool this many uses before it breaks (0 = off). */
	public int itemSaverUses = 10;

	/** Replace required tools below diamond with diamond ones when enough diamonds are carried or stored. */
	public boolean upgradeToDiamond = true;
	/** Diamonds never spent on tool upgrades. */
	public int diamondReserve = 0;
	/** Craft and place an anvil by home when a tool needs repair and there is none (31 iron ingots). */
	public boolean buildAnvil = true;

	/** Craft bone meal from bones/bone blocks at home and use it on crops (when short on food) and saplings. */
	public boolean useBoneMeal = true;
	/** Keep about this much bone meal on hand. */
	public int boneMealTarget = 32;
	/** Most bone meal spent on crops per farming run. */
	public int boneMealPerFarm = 24;

	/** Plant, bone-meal and chop trees in caves when low on wood. */
	public boolean treeFarm = true;
	/** "Low on wood" means fewer than this many logs (4 planks count as one). */
	public int minWood = 16;
	/** Most tree plots kept within treeRange of the bot. */
	public int treePlots = 4;
	/** Plots further than this are ignored until the bot is near them again. */
	public int treeRange = 48;
	/** Stop a tree job after this long. */
	public int treeMaxSeconds = 180;
	/** After chopping, circle the tree breaking leaves for up to this long until a sapling is picked up. */
	public int saplingWaitSeconds = 60;
	/** Remembered tree plots (all worlds). */
	public List<TreePlot> trees = new ArrayList<>();

	/** When the home chest is full, craft chests and place them by home as new sorted storage. */
	public boolean buildChests = true;
	/** Most chests built per trip home. */
	public int maxChestsPerTrip = 2;
	/** Craft a shield when useShield is on and none is carried (6 planks + 1 iron ingot). */
	public boolean craftShield = true;

	public Map<String, Home> homes = new HashMap<>();

	public static final class Home {
		public int x, y, z;
		public String dimension;
		/** Optional farm point; the home chest is used when unset. */
		public Integer fx, fy, fz;

		public Home(BlockPos pos, String dimension) {
			this.x = pos.getX();
			this.y = pos.getY();
			this.z = pos.getZ();
			this.dimension = dimension;
		}

		public BlockPos pos() {
			return new BlockPos(x, y, z);
		}

		public BlockPos farmPos() {
			return fx == null || fy == null || fz == null ? pos() : new BlockPos(fx, fy, fz);
		}
	}

	public static final class TreePlot {
		public String world, dimension;
		public int x, y, z;

		public TreePlot(String world, String dimension, BlockPos pos) {
			this.world = world;
			this.dimension = dimension;
			this.x = pos.getX();
			this.y = pos.getY();
			this.z = pos.getZ();
		}

		public BlockPos pos() {
			return new BlockPos(x, y, z);
		}
	}

	public static SurvivalConfig load() {
		if (Files.exists(FILE)) {
			try (Reader r = Files.newBufferedReader(FILE)) {
				SurvivalConfig cfg = GSON.fromJson(r, SurvivalConfig.class);
				if (cfg != null) {
					if (cfg.homes == null) cfg.homes = new HashMap<>();
					if (cfg.requiredTools == null) cfg.requiredTools = new ArrayList<>();
					if (cfg.keepItems == null) cfg.keepItems = new ArrayList<>();
					if (cfg.ignoreMobs == null) cfg.ignoreMobs = new ArrayList<>();
					if (cfg.protectedBlocks == null) cfg.protectedBlocks = new ArrayList<>();
					if (cfg.trees == null) cfg.trees = new ArrayList<>();
					if (cfg.homeProtectedBlocks == null) cfg.homeProtectedBlocks = new ArrayList<>();
					return cfg;
				}
			} catch (Exception e) {
				BaritoneSurvival.LOGGER.error("Failed to read {}, using defaults", FILE, e);
			}
		}
		SurvivalConfig cfg = new SurvivalConfig();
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
			BaritoneSurvival.LOGGER.error("Failed to write {}", FILE, e);
		}
	}

	/** Identifies the current world so each save/server has its own home. */
	public static String worldKey() {
		Minecraft mc = Minecraft.getInstance();
		IntegratedServer sp = mc.getSingleplayerServer();
		if (sp != null) return "sp:" + sp.getWorldData().getLevelName();
		ServerData server = mc.getCurrentServer();
		return server != null ? "mp:" + server.ip : "unknown";
	}

	public Home home() {
		return homes.get(worldKey());
	}

	public void setHome(Home home) {
		if (home == null) homes.remove(worldKey());
		else homes.put(worldKey(), home);
		save();
	}
}
