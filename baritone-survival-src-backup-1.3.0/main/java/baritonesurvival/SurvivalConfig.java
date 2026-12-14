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

	public Map<String, Home> homes = new HashMap<>();

	public static final class Home {
		public int x, y, z;
		public String dimension;

		public Home(BlockPos pos, String dimension) {
			this.x = pos.getX();
			this.y = pos.getY();
			this.z = pos.getZ();
			this.dimension = dimension;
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
