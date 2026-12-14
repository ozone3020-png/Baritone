package baritonespeedrun;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.schematic.ISchematic;
import baritone.api.utils.Helper;
import baritone.api.utils.IPlayerContext;
import com.google.gson.JsonObject;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.WinScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.Blaze;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.projectile.EyeOfEnder;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.EndPortalFrameBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The run controller. Each client tick {@link #update} picks what to do: survive (flee, eat, fight, hunt),
 * otherwise drive the current {@link Stage}. Stages either delegate to Baritone (mine, explore) or return their
 * own pathing command, which this process hands to Baritone while it holds control.
 */
final class SpeedrunProcess implements IBaritoneProcess {
	static final List<Block> LOGS = BuiltInRegistries.BLOCK.stream()
			.filter(b -> b.defaultBlockState().is(BlockTags.LOGS)).toList();
	private static final Set<String> FOOD_ANIMALS = Set.of("cow", "pig", "sheep", "rabbit", "mooshroom", "hoglin");

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	final SpeedrunConfig cfg;
	private final World world;
	private final Crafter crafter;
	private final Fighter fighter;
	private final EndFight endFight;
	private final Movement movement;
	private final Stronghold stronghold = new Stronghold();
	final WaterSafety water;
	private final DryMiner dryMiner;
	final GolemHunter golems;

	private boolean running, selfCancel;
	private PathingCommand pending;
	Stage stage = Stage.WOOD;
	RunLog log;
	private long startGameTime, stageStartIgt, lastSample, igt;
	private int sub, subTicks, stageFailures, deathTicks;
	private final java.util.Map<Stage, Integer> stageFails = new java.util.EnumMap<>(Stage.class);
	private boolean eating, deathLogged, dragonSeen;
	private net.minecraft.resources.ResourceKey<Level> lastDim;
	private long lastDimChange;
	private String status = "";

	// delegation / watchdog
	private long lastMineStart = -1000, exploreUntil, lastProgressIgt;
	private List<Block> mineBlocks = List.of();
	private int lastProgressValue = Integer.MIN_VALUE;

	// remembered places
	private BlockPos netherArrival, fortressPos, furnacePos, frameTarget, lavaPool;
	private CastLayout cast;
	private PoolCast pool;
	private ObsidianFrame obsFrame;
	private boolean woodLightChosen;
	private OpeningPlanner.Plan openingPlan;
	private BlockPos lootAnchor;
	private boolean earlyLootDone;
	private boolean frameFailed;
	private RuinedPortal.Fit ruinedFit;
	private boolean ruinedTried;
	private long ruinedFitIgt = -1000;
	private int frameSearchTicks, frameSearches;
	private boolean moldNeedsCobble;
	private int poolAttempts;
	private int portalAttempts;
	private double[] throwTarget;
	private Vec3 throwFrom, eyeLast;
	private int eyeId = -1, throwsDone, smeltLoaded;
	private final Set<Integer> knownEyes = new HashSet<>();

	SpeedrunProcess(IBaritone baritone, SpeedrunConfig cfg) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.world = new World(baritone);
		this.crafter = new Crafter(baritone, world);
		this.fighter = new Fighter(baritone, cfg, world);
		this.endFight = new EndFight(baritone, cfg, world, fighter);
		this.movement = new Movement(baritone, cfg);
		this.water = new WaterSafety(baritone, world);
		this.climb = new ClimbOut(baritone.getPlayerContext(), world);
		this.dryMiner = new DryMiner(baritone, world);
		this.golems = new GolemHunter(baritone, cfg, world);
		this.dryMiner.onNote = msg -> {
			if (log != null) log.note(igt, msg);
		};
		this.water.onNote = msg -> {
			if (log != null) log.note(igt, msg);
		};
		this.golems.onShot = () -> shot(String.format("%03d-golem-pillar", igt / 20));
		this.golems.onNote = msg -> {
			if (log != null) log.event(igt, "golem", msg, null);
		};
	}

	// ------------------------------------------------------------------ lifecycle

	boolean running() {
		return running;
	}

	World worldHelper() {
		return world;
	}

	Stage stage() {
		return stage;
	}

	long igt() {
		return igt;
	}

	String detail() {
		return status;
	}

	String status() {
		return running ? stage + " " + RunLog.fmt(igt) + " " + status : "idle";
	}

	void start(Stage from) {
		if (running) finish("STOP", "restarted");
		Movement.applySettings(cfg);
		endFight.reset();
		Minecraft mc = ctx.minecraft();
		String seed = "?";
		String worldName = "?";
		var sp = mc.getSingleplayerServer();
		if (sp != null) {
			worldName = sp.getWorldData().getLevelName();
			try {
				seed = String.valueOf(sp.overworld().getSeed());
			} catch (Throwable ignored) {
			}
		}
		log = new RunLog(cfg, seed, worldName);
		startGameTime = ctx.world().getGameTime();
		lastDim = ctx.world().dimension();
		lastDimChange = -1000;
		igt = 0;
		lastSample = 0;
		running = true;
		deathLogged = false;
		dragonSeen = false;
		lastHealth = -1;
		stageFailures = 0;
		stageFails.clear();
		portalAttempts = 0;
		stronghold.rays.clear();
		throwsDone = 0;
		lootVisited.clear();
		villageApproachTicks = 0;
		villageBlock = null;
		radarScanned = false;
		earlySmelt = false;
		earlySmeltDone = false;
		earlyLoads = 0;
		earlySmeltStart = -1000;
		smeltLoaded = 0; // carried over from the last run, it skipped loading and waited on an empty furnace
		furnacePos = null;
		stashedFurnace = null;
		stashedLoaded = 0;
		furnaceCraft = 0;
		furnacePlaceTries = 0;
		furnaceLoadTries = 0;
		eatBackoffUntil = 0;
		eatFailStreak = 0;
		gravelCell = null;
		gravelDig = null;
		gravelBad.clear();
		gravelTries = 0;
		gravelPlaceTicks = 0;
		gravelMoveUntil = 0;
		// Every game-time stamp restarts with the run: a stall "move away until" left from the last run froze
		// the next run 3 min at spawn (seen live).
		stallPos = null;
		stallSince = unstickUntil = 0;
		moveAnchor = null;
		movedAt = 0;
		climbUntil = 0;
		lastMineStart = -1000;
		exploreUntil = 0;
		lastProgressIgt = 0;
		lastProgressValue = Integer.MIN_VALUE;
		smeltDoneAt = 0;
		bucketTarget = null;
		bucketSince = 0;
		bucketBest = Double.MAX_VALUE;
		lavaPool = null;
		cast = null;
		pool = null;
		obsFrame = null;
		woodLightChosen = false;
		openingPlan = null;
		lootAnchor = null;
		earlyLootDone = false;
		frameFailed = false;
		ruinedFit = null;
		ruinedTried = false;
		ruinedFitIgt = -1000;
		frameSearchTicks = frameSearches = 0;
		poolAttempts = 0;
		moldNeedsCobble = false;
		mineBlocks = List.of();
		bucketBlacklist.clear();
		knownLava.clear();
		bastionPos = null;
		knownFortress = null;
		bastionType = null;
		netherVia = null;
		phaseStartIgt = 0;
		bastionCraft = goldThrown = drinkTicks = bruteTriggers = bruteFleeTicks = 0;
		harvestDone = false;
		nuggetCraftFailed = false;
		goldPeak = goldPeakLoggedAt = 0;
		minedAtBastion = -1;
		tradesSeen = lootDropsSeen = 0;
		stallExemptSince = -1;
		brutePlanTries = 0;
		brutePlanSince = -1;
		brutePlanFails = 0;
		boatWatchIgt = -1;
		boatGaveUp = false;
		lavaPlacedAt = null;
		boatedBrutes.clear();
		lootDoneIgt = -1;
		pitReset();
		lootSeen.clear();
		admiring.clear();
		harvestRefIgt = -1;
		harvestNullTicks = 0;
		bruteFleeing = false;
		pocketPos = null;
		pocketBuilt = pocketDone = windowPlugged = pocketEmpty = pocketEverBuilt = false;
		bruteTicksAtPocket = bruteTriggersAtPocket = 0;
		pearlsAtBastion = -1;
		enderRoofPos = roofAbandonedAt = null;
		roofFailUntil = 0;
		relightSince = 0;
		returnHomeBest = -1;
		returnDownTarget = null;
		returnDownAttempt = 0;
		goldBootsFailed = false;
		spawnerCleared = spawnerClearTicks = 0;
		chaseStartIgt = chaseCooldownUntil = lastBlazeSeenIgt = 0;
		campSpot = null;
		pocketSpawner = null;
		pocketGaveUp = false;
		pocketBuildStart = 0;
		deepLavaLogged = false;
		lavaCubesChecked.clear();
		dryMiner.reset();
		water.stop();
		golems.abort("new run");
		golems.leftAngry = null;
		water.surfacings = water.escapes = 0;
		lootTarget = null;
		lootDone = false;
		hayDone = false;
		bedsDone = false;
		bedsStartIgt = 0;
		lootChests = lootIron = 0;
		if (FabricLoader.getInstance().isModLoaded("baritone_survival")) {
			log.note(0, "baritone_survival is loaded: turn its resupply off (#survival resupply off) or it may walk home mid-run");
		}
		// A run that starts inside the Nether (mid-route start) treats the start point as its way home.
		netherArrival = from != null && from.ordinal() > Stage.PORTAL.ordinal() && ctx.world().dimension() == Level.NETHER ? ctx.player().blockPosition() : null;
		enter(from == null ? Stage.WOOD : from);
		chat("Speedrun started at " + stage + ", logging to " + RunLog.dir());
	}

	void stop(String why) {
		if (running) finish("STOP", why);
	}

	private void finish(String outcome, String reason) {
		shot(String.format("%03d-end-%s", igt / 20, outcome));
		running = false;
		pending = null;
		releaseKeys();
		movement.stop();
		fighter.reset();
		water.stop();
		golems.abort("run ended");
		crafter.close();
		stopDelegates();
		if (log != null) {
			log.event(igt, "fighter", "kills=" + fighter.kills + " hits=" + fighter.hits, null);
			log.finish(igt, stage, outcome, reason);
			List<String> changes = Calibrator.afterRun(cfg, log);
			for (String ch : changes) chat("Calibrated: " + ch);
			chat(Calibrator.lastSummary);
		}
		chat("Run " + outcome + " at " + stage + " after " + RunLog.fmt(igt) + (reason == null ? "" : ": " + reason));
	}

	/** Screenshot into screenshots/speedrun-<run>-<tag>.png (autotest only): lets a remote tester see the world. */
	void shot(String tag) {
		if (BaritoneSpeedrun.autotest == null || log == null) return;
		try {
			Minecraft mc = ctx.minecraft();
			net.minecraft.client.Screenshot.grab(mc.gameDirectory, "speedrun-" + log.id + "-" + tag.replace(' ', '_') + ".png",
					mc.gameRenderer.mainRenderTarget(), 1, c -> {
					});
		} catch (Throwable t) {
			BaritoneSpeedrun.LOGGER.warn("screenshot failed", t);
		}
	}

	private void enter(Stage s) {
		stage = s;
		sub = 0;
		subTicks = 0;
		stageStartIgt = igt;
		if (s == Stage.BASTION) { // bastion chests: the loot code runs again here (it was finished in IRON)
			lootDone = false;
			lootTarget = null;
		}
		lastProgressIgt = igt;
		lastProgressValue = Integer.MIN_VALUE;
		exploreUntil = 0;
		lastMineStart = -1000;
		stopDelegates();
		crafter.close();
		Movement.cobbleAsThrowaway(s.ordinal() > Stage.PORTAL.ordinal());
		BaritoneAPI.getSettings().allowWaterBucketFall.value = cfg.waterBucketFall
				&& (s.ordinal() < Stage.WATER.ordinal() || s.ordinal() > Stage.PORTAL.ordinal())
				&& s != Stage.STRONGHOLD && s != Stage.FILL_PORTAL // the bucket is for the End fight
				&& !(ctx.world() != null && ctx.world().dimension() == Level.NETHER); // water evaporates in the Nether: planned bucket falls ended 30 blocks down in the lava sea (seen live)
		log.stageStart(igt, s);
		shot(String.format("%03d-%s", igt / 20, s.name()));
		if (s == Stage.DONE) finish("WIN", null);
	}

	private void advance() {
		Inventory inv = ctx.player().getInventory();
		switch (stage) {
			case FLINT -> log.leftover(igt, "iron_after_flint", c(Items.IRON_INGOT));
			case PORTAL -> {
				log.leftover(igt, "logs_at_nether", Inv.count(inv, Crafter.LOG));
				log.leftover(igt, "cobble_at_nether", Inv.count(inv, Crafter.STONE));
			}
			case EYES -> log.leftover(igt, "rods_after_eyes", c(Items.BLAZE_ROD));
			case FILL_PORTAL -> {
				boolean sword = Inv.count(inv, s -> Inv.weaponScore(s) > 30) > 0;
				log.note(igt, "end arrival kit: beds " + beds() + ", water bucket " + c(Items.WATER_BUCKET) + ", throwaway "
						+ throwaway() + ", sword " + sword + ", eyes " + c(Items.ENDER_EYE));
			}
			default -> {
			}
		}
		Stage nxt = stage.next();
		if (obsidianSkip()) {
			// 10+ obsidian: no bucket, no water, no lava (the frame is built from the inventory); cobble only if the throwaways are already there.
			while (nxt == Stage.BUCKETS || nxt == Stage.WATER || nxt == Stage.LAVA || nxt == Stage.COBBLE && Inv.count(inv, GolemHunter.PILLAR) >= 7) nxt = nxt.next();
			if (nxt != stage.next()) log.note(igt, "obsidian skip: " + stage + " -> " + nxt + " (" + c(Items.OBSIDIAN) + " obsidian)");
		}
		transition(nxt, "exit: " + stage + " done", null);
	}

	/** Enough obsidian for a direct frame (blacksmith loot): the bucket/lava stages are skipped. */
	private boolean hasPickaxe() {
		Inventory inv = ctx.player().getInventory();
		return c(Items.WOODEN_PICKAXE) + c(Items.STONE_PICKAXE) + c(Items.IRON_PICKAXE) + c(Items.DIAMOND_PICKAXE) + c(Items.GOLDEN_PICKAXE) > 0 && inv != null;
	}

	private boolean obsidianSkip() {
		return !frameFailed && (c(Items.OBSIDIAN) >= 10 || ruinedReady());
	}

	/** Opening #4: a ruined portal's frame can be finished with the obsidian in the bag and lit with flint and steel / a fire charge. */
	private boolean ruinedReady() {
		if (openingPlan == null && dimension() == Level.OVERWORLD && ctx.player() != null) openingPlan = OpeningPlanner.scan(world, ctx, ctx.player().blockPosition()); // a run entering at PORTAL has not scanned yet
		if (ruinedTried || openingPlan == null || dimension() != Level.OVERWORLD) return false;
		if (c(Items.FLINT_AND_STEEL) + c(Items.FIRE_CHARGE) == 0) return false;
		if (ruinedFit == null && igt - ruinedFitIgt >= 40) { // scan at most every 2 s; a found fit is kept (far chunks unload)
			ruinedFitIgt = igt;
			BlockPos anchor = openingPlan.opening() == OpeningPlanner.Opening.RUINED_PORTAL ? openingPlan.target() : RuinedPortal.detect(world, ctx.world(), ctx.player().blockPosition());
			if (anchor != null && anchor.distSqr(ctx.player().blockPosition()) > 90 * 90) anchor = null; // same trip limit as the planned chests
			ruinedFit = anchor == null ? null : RuinedPortal.fit(world, ctx.world(), anchor);
			if (ruinedFit != null) log.note(igt, "ruined portal frame at " + World.pos(ruinedFit.origin()) + ": " + ruinedFit.missing().size()
					+ " obsidian missing, " + ruinedFit.obstructions().size() + " blocks to clear (" + c(Items.OBSIDIAN) + " obsidian in the bag)");
		}
		return ruinedFit != null && ruinedFit.missing().size() <= c(Items.OBSIDIAN);
	}

	/**
	 * The only way the stage changes (guide 26.3 §0.2 rules 1, 5, 6; §7.6): checked against PhaseRules and logged with
	 * from, to, reason, elapsed time and key counts. An illegal transition is refused and logged as a bug.
	 */
	private boolean transition(Stage to, String reason, String exception) {
		Stage from = stage;
		if (!PhaseRules.allowed(from, to, exception)) {
			log.note(igt, "ILLEGAL transition " + from + " -> " + to + " (" + reason + (exception == null ? "" : ", " + exception) + "): refused");
			return false;
		}
		LocalPlayer p = ctx.player();
		String counts = p == null ? "" : String.format("pearls %d, rods %d, gold %d, beds %d, hp %.0f", c(Items.ENDER_PEARL), c(Items.BLAZE_ROD),
				c(Items.GOLD_INGOT), beds(), p.getHealth());
		log.event(igt, "transition", from + " -> " + to + " | " + reason + (exception == null ? "" : " [" + exception + "]")
				+ " | phase " + (igt - phaseStartIgt) / 20 + "s | " + counts, null);
		if (PhaseRules.of(from) != PhaseRules.of(to)) {
			phaseStartIgt = igt;
			if (exception != null && (exception.equals("E1") || exception.equals("E3") || exception.equals("E2"))) netherVia = exception;
			else if (PhaseRules.of(to) != PhaseRules.Phase.FORTRESS) netherVia = null;
		}
		log.stageEnd(igt, from);
		stageFailures = 0;
		enter(to);
		return true;
	}

	private long phaseStartIgt;
	/** How the current FORTRESS phase was entered: null (normal), "E1", "E2" or "E3". */
	private String netherVia;
	private BlockPos knownFortress;

	private int phaseSec() {
		return (int) ((igt - phaseStartIgt) / 20);
	}

	/** A stage that can't continue (missing items etc.): go back to the stage that gathers them, a few times. */
	private void regress(Stage to, String why) {
		log.note(igt, stage + " failed (" + why + "), back to " + to);
		// Counted per stage for the whole run: finishing the earlier stage again must not reset it.
		if (stageFails.merge(stage, 1, Integer::sum) > 3) {
			finish("FAIL", stage + ": " + why);
			return;
		}
		transition(to, "regress: " + why, "recover");
	}

	private void snapshot(String trigger) {
		FailureSnapshot.dump(ctx, log, trigger, stage, status, igt);
	}

	private void fail(String why) {
		if (!"died".equals(why)) snapshot("fail"); // a death already wrote its own snapshot
		finish("FAIL", stage + ": " + why);
	}

	void onRespawned() {
		if (!running) return;
		log.note(igt, "respawned; restarting route from WOOD with known portal/fortress kept");
		enter(Stage.WOOD);
	}

	// ------------------------------------------------------------------ per-tick driver

	/** Client END tick. */
	void update() {
		pending = null;
		if (!running) return;
		LocalPlayer p = ctx.player();
		if (p == null || ctx.world() == null) return;
		igt = ctx.world().getGameTime() - startGameTime;

		if (p.isDeadOrDying()) {
			onDeath(p);
			return;
		}
		deathLogged = false;
		deathTicks = 0;
		if (ctx.minecraft().gui.screen() instanceof WinScreen) {
			if (stage == Stage.DRAGON) advance(); // dragon split
			if (stage == Stage.CREDITS) advance(); // -> DONE finishes the run as a WIN
			else if (running) finish("WIN", null);
			return;
		}
		if (dimension() != lastDim) {
			lastDim = dimension();
			lastDimChange = igt;
			log.event(igt, "dim", "now in " + dim(), null);
		}
		Integer resetAfter = cfg.resetAfterSec.get(stage.name());
		if (resetAfter != null && igt - stageStartIgt > resetAfter * 20L) {
			// Like a runner resetting a bad seed: this world is costing too much time here.
			finish("RESET", stage + " took over " + resetAfter + "s (seed reset)");
			return;
		}
		if (igt - stageStartIgt > cfg.timeout(stage) * 20L) {
			fail("stage over its " + cfg.timeout(stage) + "s budget");
			return;
		}
		movement.tick(log);
		movement.tickCaution(p.tickCount);
		if (p.tickCount % 20 == 0) {
			// Cobble beyond the portal reserve may be used as scaffolding (with none, Baritone got stuck in holes).
			int reserve = stage.ordinal() > Stage.PORTAL.ordinal() ? 0 : cfg.targetCobble + 4;
			// Not moving for 8 s: probably trapped (in a cave below the furnace with 27 cobble and a 30 reserve, seen
			// live); a few blocks of scaffolding cost less than the run. Cobble is re-mined for the mold later.
			if (moveAnchor == null || p.blockPosition().distSqr(moveAnchor) > 4) {
				moveAnchor = p.blockPosition();
				movedAt = igt;
			}
			// No parkour in the nether: lava everywhere, and the bot walked into a lava pool twice at the same spot.
			// Guide 26.3 §7.4: nether settings. Water evaporates there, so no water-bucket falls either.
			BaritoneAPI.getSettings().allowWaterBucketFall.value = dimension() != Level.NETHER && cfg.waterBucketFall
					&& stage != Stage.STRONGHOLD && stage != Stage.FILL_PORTAL;
			if (dimension() == Level.NETHER) {
				BaritoneAPI.getSettings().allowParkour.value = false;
				BaritoneAPI.getSettings().allowParkourAscend.value = false;
			} else if (!movement.isCautious(p.tickCount)) {
				BaritoneAPI.getSettings().allowParkour.value = true;
				BaritoneAPI.getSettings().allowParkourAscend.value = true;
			}
			// Shield into the offhand as soon as we have one (swap button 40 = offhand).
			if (p.getOffhandItem().isEmpty() && p.containerMenu == p.inventoryMenu) {
				int sh = Inv.find(p.getInventory(), st -> st.is(Items.SHIELD));
				if (sh >= 0) {
					Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, sh), 40, ContainerInput.SWAP);
					log.note(igt, "shield equipped in the offhand");
				}
			}
			// Wear any armour we carry (guide 26.3 §3.1): a kit chestplate sat in the inventory while blazes hit for 6.
			if (p.containerMenu == p.inventoryMenu) {
				for (var slot : new net.minecraft.world.entity.EquipmentSlot[]{net.minecraft.world.entity.EquipmentSlot.HEAD,
						net.minecraft.world.entity.EquipmentSlot.CHEST, net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET}) {
					if (!p.getItemBySlot(slot).isEmpty()) continue;
					int idx = Inv.find(p.getInventory(), st -> {
						var eq = st.get(net.minecraft.core.component.DataComponents.EQUIPPABLE);
						return eq != null && eq.slot() == slot;
					});
					if (idx >= 0) {
						var item = p.getInventory().getItem(idx).getItem();
						Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, idx), 0, ContainerInput.QUICK_MOVE); // shift-click equips
						log.note(igt, "wearing " + item);
						break;
					}
				}
			}
			boolean trapped = igt - movedAt > 20 * 8;
			Movement.cobbleAsThrowaway(Inv.count(p.getInventory(), Crafter.STONE) > (trapped ? 0 : reserve));
		}
		trackDamage(p);
		if (stage.ordinal() < Stage.LAVA.ordinal() && p.tickCount % 100 == 0 && dimension() == Level.OVERWORLD) rememberLava(p);
		sample(p);
		subTicks++;
		PathingCommand unstick = stallWatch(p);
		if (unstick != null) {
			pending = unstick;
			return;
		}
		try {
			pending = control(p);
		} catch (Throwable t) {
			BaritoneSpeedrun.LOGGER.error("Speedrun tick failed", t);
			log.note(igt, "exception: " + t);
			fail("exception " + t.getClass().getSimpleName() + ": " + t.getMessage());
		}
	}

	private void onDeath(LocalPlayer p) {
		if (!deathLogged) {
			deathLogged = true;
			log.deaths++;
			LivingEntity by = p.getLastHurtByMob();
			if (p.getAirSupply() <= 0) log.note(igt, "cause: drowning (air 0" + (p.isUnderWater() ? ", underwater" : "") + ")");
			JsonObject d = new JsonObject();
			d.addProperty("x", p.getX());
			d.addProperty("y", p.getY());
			d.addProperty("z", p.getZ());
			log.event(igt, "death", "died in " + stage + " at " + World.pos(p.blockPosition()) + " "
					+ dim() + (by == null ? "" : " (last hit by " + by.getName().getString() + ")"), d);
			snapshot("death");
			releaseKeys();
			if (!cfg.continueAfterDeath) {
				fail("died");
				return;
			}
		}
		if (++deathTicks == 40) p.respawn();
	}

	private BlockPos stallPos, moveAnchor;
	private long movedAt, climbUntil;
	private ClimbOut climb;
	private String stallStatus = "";
	private long stallSince, unstickUntil;

	/**
	 * Generic stall guard: same spot and same status for 60s means some sub-task is spinning (seen live with a
	 * block that never broke). Log it, drop delegates and walk away a few blocks so the stage re-plans.
	 */
	private PathingCommand stallWatch(LocalPlayer p) {
		if (climbUntil > 0) {
			if (igt < climbUntil && holeDepthGround(p) != Integer.MIN_VALUE) return climb.tick(p);
			climb.stop();
			log.note(igt, "climb-out " + (holeDepthGround(p) == Integer.MIN_VALUE ? "reached the surface" : "timed out") + " at " + World.pos(p.blockPosition()));
			climbUntil = 0;
			movedAt = igt;
		}
		// Down a hole and not moving for 30 s, whatever the status says (it flipped between climbing and gravel
		// search every few seconds, so the status-based check below never fired): tower up by hand.
		// Not moving AND no stage progress: mining in place at the bottom of a dig-down is progress (it interrupted
		// the STONE dig for 2 min, seen live).
		if (igt - movedAt > 20 * 30 && igt - lastProgressIgt > 20 * 30 && stage != Stage.PORTAL && !(stage == Stage.SMELT && smeltLoaded > 0 && igt < smeltDoneAt + 20 * 15) && !golems.active() && !(stage == Stage.FLINT && gravelDig != null) && !(p.containerMenu instanceof AbstractFurnaceMenu)
				&& holeDepthGround(p) != Integer.MIN_VALUE) {
			log.note(igt, "stuck " + (igt - movedAt) / 20 + "s down a hole at " + World.pos(p.blockPosition()) + " (" + status + "): towering up by hand");
			shot(String.format("%03d-hole", igt / 20));
			stopDelegates();
			climbUntil = igt + 20 * 25;
			status = "towering out of a hole";
			return climb.tick(p);
		}
		if (igt < unstickUntil) return new PathingCommand(new GoalRunAway(6, stallPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		BlockPos here = p.blockPosition();
		if (stallPos == null || here.distSqr(stallPos) > 25 || !status.equals(stallStatus) // 5 blocks: bouncing in a hole isn't progress
				|| p.containerMenu instanceof AbstractFurnaceMenu) {
			stallPos = here;
			stallStatus = status;
			stallSince = igt;
			return null;
		}
		// Deliberately waiting out a Brute (pocket anchor, pillar, box): walking out "to re-plan" put w1 next to the Brute (died 4 s later).
		// Bounded: at most 45 s of exemption, then the normal stall handling applies (and the Bastion budget check ends the stage anyway).
		if (boxedIn || status.contains("anchored in the barter pocket") || status.contains("waiting out a piglin brute")) {
			if (stallExemptSince < 0) stallExemptSince = igt;
			if (igt - stallExemptSince < 45 * 20) {
				stallSince = igt;
				return null;
			}
			stallSince = igt - 20 * 60; // exemption used up: fall through to the stall action now
		} else stallExemptSince = -1;
		if (igt - stallSince < 20 * 60) return null;
		log.note(igt, "stalled 60s at " + World.pos(here) + " (" + status + "): moving away and re-planning");
		shot(String.format("%03d-stall", igt / 20));
		snapshot("stall-" + igt / 20);
		stopDelegates();
		crafter.close();
		dryMiner.reset();
		stallSince = igt;
		unstickUntil = igt + 20 * 5;
		return new PathingCommand(new GoalRunAway(6, here), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private float lastHealth = -1;
	/** Whatever last hit us: fought even if the threat scan missed it (caves, odd hitboxes). */
	private LivingEntity lastAttacker;

	/** Every hit taken goes in the log with its cause: the main data for fixing deaths. */
	private void trackDamage(LocalPlayer p) {
		float hp = p.getHealth();
		if (lastHealth >= 0 && hp < lastHealth - 0.01f) {
			var src = p.getLastDamageSource();
			LivingEntity by = src != null && src.getEntity() instanceof LivingEntity le ? le : p.getLastHurtByMob();
			if (by != null && by != p && by.isAlive() && !(by instanceof net.minecraft.world.entity.animal.golem.IronGolem)
					&& !(by instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)) lastAttacker = by;
			String type = src == null ? "?" : src.typeHolder().unwrapKey().map(k -> k.identifier().getPath()).orElse(src.getMsgId());
			JsonObject d = new JsonObject();
			d.addProperty("amount", lastHealth - hp);
			d.addProperty("type", type);
			d.addProperty("hp", hp);
			String who = "";
			if (by != null && by.isAlive() && by.distanceTo(p) < 16) {
				who = String.format(" by %s %.1f away, dy %+.1f", by.getName().getString(), by.distanceTo(p), p.getY() - by.getY());
				d.addProperty("by", by.getName().getString());
			}
			if ("fall".equals(type) && lastHealth - hp >= 3) {
				movement.cautious(p.tickCount);
				log.note(igt, String.format("fell for %.0f damage: parkour and sprint-jumps off for 120s", lastHealth - hp));
			}
			log.event(igt, "hurt", String.format("-%.1f (%s)%s, hp %.0f, y %.1f%s%s", lastHealth - hp, type, who, hp, p.getY(),
					p.isInWater() ? ", in water" : "", (p.isUsingItem() ? ", using " + p.getUseItem().getItem() + (p.isBlocking() ? " (blocking)" : " (not blocking)") : "")
							+ " [" + status + "]"), d);
		}
		lastHealth = hp;
	}

	private void sample(LocalPlayer p) {
		if (igt - lastSample < cfg.sampleSeconds * 20L) return;
		lastSample = igt;
		Inventory inv = p.getInventory();
		JsonObject d = new JsonObject();
		d.addProperty("stage", stage.name());
		d.addProperty("dim", dim());
		d.addProperty("x", Math.round(p.getX()));
		d.addProperty("y", Math.round(p.getY()));
		d.addProperty("z", Math.round(p.getZ()));
		d.addProperty("hp", p.getHealth());
		d.addProperty("food", p.getFoodData().getFoodLevel());
		d.addProperty("avg_speed", Math.round(log.avgSpeed() * 100) / 100.0);
		String ctl = baritone.getPathingControlManager().mostRecentInControl().map(IBaritoneProcess::displayName).orElse("none");
		d.addProperty("control", ctl);
		String items = String.format("logs=%d cobble=%d iron=%d raw_iron=%d buckets=%d/%dw/%dl rods=%d pearls=%d eyes=%d throwaway=%d food=%d",
				Inv.count(inv, Crafter.LOG), Inv.count(inv, Crafter.STONE), c(Items.IRON_INGOT), c(Items.RAW_IRON),
				c(Items.BUCKET), c(Items.WATER_BUCKET), c(Items.LAVA_BUCKET), c(Items.BLAZE_ROD), c(Items.ENDER_PEARL), c(Items.ENDER_EYE),
				throwaway(), Inv.count(inv, Inv::isFood));
		d.addProperty("items", items);
		log.event(igt, "sample", String.format("%s %s (%d,%d,%d) hp=%.0f food=%d ctl=%s | %s | %s", stage, dim(),
				Math.round(p.getX()), Math.round(p.getY()), Math.round(p.getZ()), p.getHealth(),
				p.getFoodData().getFoodLevel(), ctl, items, status), d);
	}

	/** Survival layer first, then the stage. Null = let the delegated Baritone process drive. */
	private PathingCommand control(LocalPlayer p) {
		// A crafting table left open by an interrupted craft blocks everything else (seen live): close it.
		if (p.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu && !crafterBusy()) crafter.close();
		Optional<LivingEntity> near = fighter.threat();
		boolean threatClose = near.isPresent() && near.get().distanceTo(p) < 6;
		// Lit end portal: dropping through it lands in the lava below for a moment before the teleport; the water
		// bucket is for the End fight, so keep it (the fire goes out at arrival or costs a few hearts).
		boolean portalLit = stage == Stage.FILL_PORTAL && dimension() == Level.OVERWORLD
				&& world.nearest(List.of(Blocks.END_PORTAL), 2, b -> true).isPresent();
		// Only while dropping through the portal itself: the room's outer lava pools still need the bucket (death seen live).
		water.noPour = portalLit && world.nearest(List.of(Blocks.END_PORTAL), 1,
				b -> Math.hypot(b.getX() + 0.5 - p.getX(), b.getZ() + 0.5 - p.getZ()) <= 2.5).isPresent();
		// Water evaporates in the Nether: Baritone's planned bucket falls (up to 20 blocks) there are plain falls, and iteration 4's w4 walked
		// off a ledge 24 blocks into the lava sea 6 s into PEARLS. No bucket falls in the Nether.
		BaritoneAPI.getSettings().allowWaterBucketFall.value = cfg.waterBucketFall && dimension() != Level.NETHER;
		// PEARLS walks warped-forest ledges above the lava sea: w4 dropped ~20 blocks into it 6 s in, on the same seed twice. No parkour there.
		boolean parkourOk = stage != Stage.PEARLS && stage != Stage.BASTION && !(stage == Stage.RETURN && dimension() == Level.NETHER); // RETURN: w3 fell into the lava sea walking back, twice
		BaritoneAPI.getSettings().allowParkour.value = parkourOk;
		BaritoneAPI.getSettings().allowParkourAscend.value = parkourOk;
		BaritoneAPI.getSettings().allowParkourPlace.value = parkourOk;
		// Digging through netherrack next to lava lets it flow in (w4 walked into a hillside pool in RETURN, earlier into a lava pocket).
		// Not in RETURN: iteration 13 with breaking off there, "path calc failed (to portal)" stranded 3 of 4 workers for 5 minutes.
		BaritoneAPI.getSettings().allowBreak.value = !(dimension() == Level.NETHER && stage == Stage.PEARLS);
		PathingCommand lv = water.lava(p, msg -> log.note(igt, msg));
		if (lv != null) {
			fighter.reset();
			eating = false;
			ctx.minecraft().options.keyUse.setDown(false);
			status = "escaping lava";
			return lv;
		}
		PathingCommand w = water.tick(p, threatClose, msg -> log.note(igt, msg));
		if (w != null) {
			fighter.reset();
			status = water.status();
			return w;
		}
		// On the pillar nothing on the ground can reach us: keep hitting the golem.
		if (golems.active() && stage == Stage.IRON) {
			PathingCommand g = golemTick();
			if (g != null) return g;
		}
		if (p.getLastHurtByMob() instanceof net.minecraft.world.entity.animal.golem.IronGolem ig && ig.isAlive()
				&& ig.distanceTo(p) < 8 && !golems.active()) {
			status = "running from an angry iron golem";
			return fighter.flee(ig, 16);
		}
		var left = golems.leftAngry;
		if (left != null && left.isAlive() && !golems.active() && p.tickCount - golems.leftAngryTick < 20 * 90 && left.distanceTo(p) < 28) {
			if (lootTarget != null && left.blockPosition().distSqr(lootTarget) < 20 * 20) lootTarget = null; // re-pick away from it
			status = "keeping away from the angry iron golem";
			return fighter.flee(left, 28); // at least 28 blocks away before mining/looting resumes (angry-golem deaths after pillar aborts)
		}
		if (stage == Stage.BASTION && dimension() == Level.NETHER && lavaPlacedAt != null) {
			PathingCommand sc = lavaScoop(p);
			if (sc != null) return sc;
		}
		// The pillar / box / pocket-anchor code returns before bastion() runs, so its time budget never fired (w1 sat on a pillar to the 420 s limit).
		if (stage == Stage.BASTION && dimension() == Level.NETHER && phaseSec() >= PhaseRules.BASTION_BUDGET
				&& (boxedIn || ctx.entitiesStream().anyMatch(e -> bruteThreat(e, p)))) {
			log.note(igt, "bastion: budget " + phaseSec() + "s used while evading a brute, leaving with " + c(Items.ENDER_PEARL) + " pearls");
			transition(Stage.PEARLS, "budget: bastion " + phaseSec() + "s (brute evasion)", null);
			return null;
		}
		// Inside the barter pocket with a Brute within 16 (seen or not): stay anchored, plug the window, no skeleton fights/shielding outside.
		if (stage == Stage.BASTION && pocketBuilt && pocketPos != null && !pocketDone && p.blockPosition().equals(pocketPos)
				&& ctx.entitiesStream().anyMatch(e -> bruteThreat(e, p))) {
			BlockPos win = pocketPos.above().relative(pocketDir);
			if (!windowPlugged && ctx.world().getBlockState(win).canBeReplaced() && Inv.hold(ctx, GolemHunter.PILLAR)) {
				if (world.placeBlockAt(win)) {
					windowPlugged = true;
					log.note(igt, "barter pocket: window plugged, brute within 16");
				}
			}
			status = "anchored in the barter pocket (brute within 16)";
			return Crafter.pause();
		}
		if (dimension() == Level.NETHER) { // Brutes ignore gold and two-shot us: never melee, always run
			Optional<Entity> brute = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute b && b.isAlive()
					&& bruteThreat(e, p))
					.min(java.util.Comparator.comparingDouble(e -> e.distanceToSqr(p)));
			if (brute.isPresent()) {
				if (!bruteFleeing) {
					bruteFleeing = true;
					if (igt - lastBruteTriggerIgt >= 100) {
						lastBruteTriggerIgt = igt;
						bruteTriggers++;
						log.note(igt, String.format("piglin brute at %.1f: fleeing (trigger %d, %d ticks so far)", brute.get().distanceTo(p), bruteTriggers, bruteFleeTicks));
					}
				}
				bruteFleeTicks++;
				// Only brute time after the first pocket was built counts towards leaving (a patrol Brute on entry must not abort the bastion).
				int exitTicks = bruteFleeTicks - bruteTicksAtPocket, exitTriggers = bruteTriggers - bruteTriggersAtPocket;
				if (stage == Stage.BASTION && pocketEverBuilt && (exitTicks > 20 * 45 || exitTriggers >= 5 && exitTicks > 20 * 15) && (c(Items.ENDER_PEARL) >= 2 || c(Items.GOLD_INGOT) >= 12)) {
					log.note(igt, "bastion: brutes block progress (" + bruteTriggers + " triggers, " + bruteFleeTicks / 20 + "s), leaving with " + c(Items.ENDER_PEARL) + " pearls");
					transition(Stage.PEARLS, "brutes: " + bruteTriggers + " flee triggers, " + bruteFleeTicks / 20 + "s", "brutes");
					return null;
				}
				status = "running from a piglin brute";
				if (pocketBuilt && pocketPos != null && !pocketDone) {
					double bd = brute.get().distanceTo(p);
					if (p.blockPosition().equals(pocketPos)) { // inside: stay, plug the window when it gets close
						status = String.format("in the barter pocket, brute at %.1f", bd);
						BlockPos win = pocketPos.above().relative(pocketDir);
						if (bd < 3.5 && !windowPlugged && ctx.world().getBlockState(win).canBeReplaced() && Inv.hold(ctx, GolemHunter.PILLAR)) {
							if (world.placeBlockAt(win)) {
								windowPlugged = true;
								log.note(igt, "barter pocket: window plugged, brute at " + String.format("%.1f", bd));
							}
							return Crafter.pause();
						}
						if (bd < 4.0 && p.getOffhandItem().is(Items.SHIELD) && !eating) {
							world.face(brute.get().position());
							if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
							ctx.minecraft().options.keyUse.setDown(true);
							shielding = true;
						}
						return Crafter.pause();
					}
					// Back to the pocket only when it is close (<= 6), closer to us than to the Brute, and the way is free of lava/fire.
					if (!boxedIn && !windowPlugged && p.blockPosition().distSqr(pocketPos) <= 36
							&& p.blockPosition().distSqr(pocketPos) < brute.get().blockPosition().distSqr(pocketPos)
							&& !lavaOnLine(p.blockPosition(), pocketPos)) {
						status = "retreating to the barter pocket";
						return new PathingCommand(new GoalBlock(pocketPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
					}
				}
				// Practical neutralisation first: a boat under its feet (it boards and is stuck), else lava at its feet. Ground box-in is the last resort.
				PathingCommand plan = brutePlan(p, brute.get());
				if (plan != null) return plan;
				boolean haveBruteTool = brutePlanTries < 4 && (haveBoat(p) || haveLava(p));
				// Caught outside any pocket: box in (1x1x2 + roof) on the spot instead of running through hallways (a Brute two-shots through the shield).
				if (!haveBruteTool && !boxGaveUp && p.onGround() && Inv.count(p.getInventory(), GolemHunter.PILLAR) >= 9 && (boxedIn || (brute.get().distanceTo(p) < 6 || brute.get().distanceTo(p) < 8 && world.canSeeEntity(brute.get())) && igt - boxReleasedIgt > 5 * 20)) {
					// 8-16 blocks (or re-appearing within 5 s of leaving a box): no box, fall through to fleeing 28 blocks away
					// 25 s, but not while the Brute still waits within 10: w1 left the box then and died 4 s later in the open.
					// ...but only for a Brute that can see us: w1 sat 130 s in a box for one pacing behind a wall at 8-9 blocks (0 mined, 0 thrown).
					if (boxedIn && igt - boxStartIgt > (brute.get().distanceTo(p) < 10 && world.canSeeEntity(brute.get()) ? 20 * 75 : 20 * 10)) {
						boxGaveUp = true;
						log.note(igt, "brute box-in: 25 s, giving up the box");
					} else {
						PathingCommand box = emergencyBox(p, brute.get());
						if (box != null) return box;
					}
				}
				// Brutes ignore the gold: a swing is -8.6. Shield up while it is within 4 (its golden axe can disable it, so keep moving).
				if (brute.get().distanceTo(p) < 4.0 && p.getOffhandItem().is(Items.SHIELD) && !eating) {
					world.face(brute.get().position());
					if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
					ctx.minecraft().options.keyUse.setDown(true);
					shielding = true;
					status += ", shield up";
				} else if (shielding && !(brute.get().distanceTo(p) < 4.0)) {
					shieldDown();
				}
				// Known anchor instead of a blind run-away (that ran off ledges and into bastion corners).
				if (netherArrival != null && netherArrival.distSqr(brute.get().blockPosition()) >= 12 * 12
						&& p.blockPosition().distSqr(netherArrival) > 4 * 4 && !lavaOnLine(p.blockPosition(), netherArrival)) {
					return new PathingCommand(new GoalNear(netherArrival, 4), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
				return fighter.flee(brute.get(), 28);
			}
			bruteFleeing = false;
			brutePlanSince = -1;
			if (boxedIn) {
				log.note(igt, "brute box-in: brute gone, leaving the box");
				boxReleasedIgt = igt;
			}
			boxedIn = boxGaveUp = false;
			boxTries.clear();
		}
		Creeper creeper = fighter.swellingCreeper();
		if (creeper != null) {
			status = "fleeing creeper";
			return fighter.flee(creeper, 8);
		}
		Optional<LivingEntity> threat = near;
		// Portal lit: ignore silverfish and the like (they pulled the bot away for 69 s) unless badly hurt.
		if (portalLit && p.getHealth() > 8) {
			threat = Optional.empty();
		}
		if (threat.isEmpty() && !(portalLit && p.getHealth() > 8) && lastAttacker != null && lastAttacker.isAlive() && lastAttacker.distanceTo(p) < 6) {
			threat = Optional.of(lastAttacker);
		} else if (lastAttacker != null && (!lastAttacker.isAlive() || lastAttacker.distanceTo(p) > 16)) {
			lastAttacker = null;
		}
		// Any stage: an arrow or fireball flying at us gets the shield (skeleton arrows + a ghast fireball killed the
		// bot 17 s into the bastion, seen live). Faces the shot; held >= 10 ticks so the server sees it raised.
		if (p.getOffhandItem().is(Items.SHIELD) && !eating && drinkTicks == 0) {
			Optional<Entity> shot = ctx.entitiesStream().filter(e -> (e instanceof net.minecraft.world.entity.projectile.arrow.AbstractArrow
							|| e instanceof net.minecraft.world.entity.projectile.hurtingprojectile.AbstractHurtingProjectile)
					&& ((net.minecraft.world.entity.projectile.Projectile) e).getOwner() != p && e.distanceTo(p) < 14
					&& e.getDeltaMovement().lengthSqr() > 0.01 && e.getDeltaMovement().dot(p.getEyePosition().subtract(e.position())) > 0)
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
			// Archers aiming at us (drawing a bow / charging a crossbow, in sight): arrows arrive faster than the
			// shield's raise delay, so every arrow hit "not blocking" (seen live). Raise early, facing the archer.
			if (shot.isEmpty()) shot = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.Mob m && m.isAlive()
							&& m.isUsingItem() && (m.getUseItem().is(Items.BOW) || m.getUseItem().is(Items.CROSSBOW))
							&& e.distanceTo(p) < 20 && world.canSeeEntity(e))
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
			if (shot.isPresent() || shielding && igt - shieldUpIgt < 10) {
				if (!shielding) shieldUpIgt = igt;
				int wpn = Inv.bestWeapon(p.getInventory());
				if (wpn >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, wpn));
				shot.ifPresent(e -> world.face(e.position()));
				if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
				ctx.minecraft().options.keyUse.setDown(true);
				shielding = true;
				status = "shield up" + shot.map(e -> " (" + e.getType().getDescription().getString() + ")").orElse("");
				return Crafter.pause();
			}
			if (shielding && stage != Stage.BLAZE_RODS) shieldDown();
		}
		// Guide §0.4 E4: below 6 hearts in a nether phase, wall in (4 sides at feet and head + roof), eat, regenerate;
		// same phase afterwards. The blaze stage has its own pocket; Baritone breaks out when pathing on.
		// Not with an angry Enderman within 6: it teleports and hits (3.8 a second) while we place blocks or eat, so the bot
		// died walling in / eating twice (seen live, PEARLS); fighting on is the better odds.
		boolean enderClose = threat.isPresent() && threat.get() instanceof Enderman && threat.get().distanceTo(p) < (walledIn ? 3 : 6); // it teleports in behind our walls, too (died "healing behind walls", seen live)
		// Same for a Hoglin / Piglin Brute within 7 (bastion deaths: walling in and eating with a Hoglin adjacent).
		boolean beastClose = ctx.entitiesStream().anyMatch(e -> (e instanceof net.minecraft.world.entity.monster.hoglin.Hoglin
				|| e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute) && ((LivingEntity) e).isAlive() && e.distanceTo(p) < 7);
		// At 10 hp or less walling in beats trading hits with an Enderman / Hoglin (w4 fought on from 20 to 2 hp, w1 died fleeing a Hoglin).
		// 12, not 10: w3 sat at 10.x hp trading with an Enderman (3.8 a hit) until 6 hp, and the wall went up at 3.
		// Iteration 2: walling in with an Enderman adjacent killed 3 of 4 workers (it stands in a wall cell, keeps hitting 3.8 a second,
		// "hitting what got inside" never finishes it): Endermen are fought on with the shield weave, only beasts get the early wall.
		boolean wallNow = p.getHealth() <= 10 && beastClose && !enderClose;
		// An angry regular piglin on us (w2: aggroed by breaking gold, E4 walled in beside it and took 4 hits, 20 -> 0): fight it, it dies in 3 sword hits.
		boolean piglinOnUs = ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
				&& q.isAlive() && e.distanceTo(p) < 4 && Fighter.recentPiglinAttack(p)); // Mob.getTarget() is always null on the client: use who hurt us
		if (stage != Stage.BLAZE_RODS && !piglinOnUs && (wallNow || !enderClose && !beastClose) && (walledIn || solidFooting(p.blockPosition())) && (PhaseRules.e4(p.getHealth(), stage) || walledIn && p.getHealth() < 16)) {
			if (!walledIn) log.note(igt, String.format("E4: %.0f hp in %s, walling in to heal", p.getHealth(), stage));
			walledIn = true;
			if (shielding) shieldDown();
			// Something already inside (w4 died to an Enderman at 0.7 behind its walls): hit it before sealing in.
			if (threat.isPresent() && threat.get().distanceTo(p) <= 2.5) {
				status = "E4: hitting what got inside";
				PathingCommand hit = fighter.fight(threat.get(), threat.get(), false);
				if (hit != null) return hit;
			}
			BlockPos f = p.blockPosition();
			// Eat first if we can (burning while placing blocks for 12 s, never eating, killed the bot, seen live).
			if (p.getFoodData().getFoodLevel() < 20 && Inv.find(p.getInventory(), Inv::isFood) >= 0 && (eating || p.isOnFire())) {
				status = "E4: eating";
				PathingCommand e = eat(p);
				if (e != null) return e;
			}
			for (BlockPos c : List.of(f.north(), f.south(), f.east(), f.west(), f.above().north(), f.above().south(), f.above().east(),
					f.above().west(), f.above(2))) {
				if (!ctx.world().getBlockState(c).canBeReplaced() || world.aimToPlaceAt(c).isEmpty()) continue;
				if (wallTries.merge(c, 1, Integer::sum) > 10) continue; // a cell that won't take: skip it
				if (!Inv.hold(ctx, st -> st.is(Items.COBBLESTONE) || st.is(Items.NETHERRACK) || st.is(Items.DIRT) || st.is(Items.BLACKSTONE))) break;
				world.placeBlockAt(c);
				status = "E4: walling in";
				return Crafter.pause();
			}
			status = "E4: healing behind walls";
			if (p.getFoodData().getFoodLevel() < 20 && Inv.find(p.getInventory(), Inv::isFood) >= 0) {
				PathingCommand e = eat(p);
				if (e != null) return e;
			}
			return Crafter.pause();
		}
		if (walledIn) {
			walledIn = false;
			wallTries.clear();
			log.note(igt, String.format("E4 over: %.0f hp, back to %s", p.getHealth(), stage));
		}
		// Blazes during the rod stage are the stage's job (cover, reach-only hits, heal out of sight): the generic
		// chase/flee here overrode it and the bot burned to death fleeing in the open (seen live).
		if (stage == Stage.BLAZE_RODS && threat.isPresent() && threat.get() instanceof Blaze) threat = Optional.empty();
		// Under a finished ender roof: only mobs at the roof edge are fought, and without leaving it (a Hoglin pulled w1 out and an Enderman killed it).
		boolean roofHold = stage == Stage.PEARLS && enderRoofPos != null && roofDone(enderRoofPos);
		// Outside melee reach (3.2) enderRoof stays in control (staring / waiting / stall timer): chase=false fights froze w2 for 105 s.
		if (roofHold && threat.isPresent() && threat.get().distanceTo(p) > 3.2) threat = Optional.empty();
		// No Hoglin fights on a ledge over lava unless it is already on us: knockback dropped w1 36 blocks into the lava sea.
		if (threat.isPresent() && threat.get() instanceof net.minecraft.world.entity.monster.hoglin.Hoglin && dimension() == Level.NETHER
				&& stage != Stage.BLAZE_RODS && threat.get().distanceTo(p) > 3.0 && lavaBelow(p)) { // BASTION too: w3 was knocked 36 blocks into the lava sea
			if (subTicks % 100 == 1) log.note(igt, "hoglin ignored: lava below the ledge, not engaging beyond 3 blocks");
			threat = Optional.empty();
		}
		// Outnumbered or hurt: disengage like a runner would (no shield, no armour this early).
		// One melee mob: fight it (running from a spider/zombie just gets you hit in the back).
		boolean outnumbered = threat.isPresent() && fighter.threatCount(6) >= 2 && p.getHealth() < 16;
		boolean losing = threat.isPresent() && p.getHealth() <= cfg.fleeHealth && fighter.threatCount(8) >= 2;
		// Never turn our back on a Hoglin within 6 (w1 took 4 hits fleeing it, 16 -> 3 hp): above 10 hp fight it with the shield, at 10 or less E4 walls in.
		boolean hoglinClose = threat.isPresent() && threat.get() instanceof net.minecraft.world.entity.monster.hoglin.Hoglin && threat.get().distanceTo(p) < 6;
		if (threat.isPresent() && (losing || outnumbered) && !hoglinClose && stage != Stage.DRAGON) {
			if (outnumbered && !fleeLogged) {
				fleeLogged = true;
				log.note(igt, fighter.threatCount(6) + " hostiles close at " + Math.round(p.getHealth()) + " hp: retreating");
			}
			status = "fleeing (low hp)";
			if (eating || wantsFood(p, true)) {
				PathingCommand e = eat(p);
				if (e != null) return e;
			}
			return fighter.flee(threat.get(), 16);
		}
		// Not in a blaze's sight unless desperate: it stopped to eat in the open and was shot to death (seen live).
		boolean blazeSees = dimension() == Level.NETHER && p.getHealth() >= 8 && ctx.entitiesStream()
				.anyMatch(e -> e instanceof Blaze b && b.isAlive() && e.distanceTo(p) < 16 && world.canSeeEntity(e));
		// Dragon breath beats eating: stop and let the End fight escape the cloud first (a -6/tick cloud killed an eater).
		boolean breathNear = dimension() == Level.END && ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.AreaEffectCloud c
				&& Math.abs(c.getY() - p.getY()) < 4 && Math.hypot(c.getX() - p.getX(), c.getZ() - p.getZ()) < 12);
		// A hostile closing in (an Enderman killed an eater at 2.5 blocks): stop eating, let combat/EndFight handle it.
		// Also an Enderman in the Nether: the eating flag kept the bot eating while one hit it at 0.6 blocks until it died (seen live).
		boolean mobClose = threat.isPresent() && threat.get().distanceTo(p) < 4 && !(threat.get() instanceof Blaze); // any melee mob (Wither Skeleton at 0.9 killed an eater too, seen live)
		if ((mobClose || beastClose) && eating) {
			eating = false;
			ctx.minecraft().options.keyUse.setDown(false);
		}
		if (mobClose) breathNear = true;
		if (breathNear && eating) {
			eating = false;
			ctx.minecraft().options.keyUse.setDown(false);
		}
		// Standing in a fire block: eating there burned the bot from 6 hp to 0 (blaze stage, seen live); the stage punches fire out first.
		boolean inFire = stage == Stage.BLAZE_RODS && (ctx.world().getBlockState(p.blockPosition()).is(Blocks.FIRE) || ctx.world().getBlockState(p.blockPosition()).is(Blocks.SOUL_FIRE));
		if (inFire && eating) {
			eating = false;
			ctx.minecraft().options.keyUse.setDown(false);
		}
		if (!inFire && !blazeSees && !breathNear && (eating || (wantsFood(p, false) && (threat.isEmpty() || threat.get().distanceTo(p) > 4)))) {
			PathingCommand e = eat(p);
			if (e != null) return e;
		}
		if (threat.isEmpty()) {
			fleeLogged = false;
			fighter.releaseWeave();
		}
		if (threat.isPresent() && stage != Stage.DRAGON) {
			LivingEntity t = threat.get();
			status = "fighting " + t.getName().getString();
			crafter.close();
			fighter.noCrit = dimension() == Level.NETHER && lavaBelow(p);
			PathingCommand f = fighter.fight(t, t, !roofHold && !(dimension() == Level.NETHER && lavaNear(p))); // no chasing along lava (iteration 11: w1 walked in at 32 s)
			if (f != null) return f;
		}
		if (stage != Stage.DRAGON && dimension() != Level.END && Inv.count(p.getInventory(), Inv::isFood) == 0
				&& p.getFoodData().getFoodLevel() <= 10) {
			PathingCommand h = hunt(p);
			if (h != null) return h;
		}
		if (openingPlan == null && stage.ordinal() <= Stage.PORTAL.ordinal() && dimension() == Level.OVERWORLD && igt >= 40) {
			openingPlan = OpeningPlanner.scan(world, ctx, p.blockPosition());
			log.note(igt, "opening: " + openingPlan.opening() + (openingPlan.target() == null ? "" : " at " + World.pos(openingPlan.target()))
					+ " (" + openingPlan.why() + "), budget " + openingPlan.budgetSec() + "s, iron target " + OpeningPlanner.IRON_TARGET);
			BlockPos rp = RuinedPortal.detect(world, ctx.world(), p.blockPosition());
			if (rp != null) log.note(igt, "ruined portal detected at " + World.pos(rp) + " (" + Math.round(Math.sqrt(rp.distSqr(p.blockPosition()))) + " blocks)");
		}
		// Already in the nether (lit early by a wood fire, a ruined portal, ...): the portal is done. Never build or regress to a cast from here.
		if (dimension() == Level.NETHER && stage.ordinal() <= Stage.PORTAL.ordinal()) {
			if (stage != Stage.PORTAL) transition(Stage.PORTAL, "already in the nether", null);
			if (stage == Stage.PORTAL) return portal(p);
			return null;
		}
		return switch (stage) {
			case WOOD -> gather(Inv.count(p.getInventory(), Crafter.LOG), cfg.targetLogs, LOGS);
			case WOOD_TOOLS -> {
				// Opening #1 (village): a pickaxe already looted/held skips the wooden one; 6+ ingots (3 stay for the bucket) or 10+ obsidian
				// (no bucket) pay for an iron pickaxe right away. Village chests within reach are looted first.
				if (igt - stageStartIgt <= 2 && hasPickaxe()) { // on entry only: after our own craft the stage still has to pick the table up
					log.note(igt, "opening: pickaxe already in the inventory, skipping the wooden pickaxe");
					advance();
					yield null;
				}
				// Only a weaponsmith (grindstone) is worth a trip before the pickaxe: its chest holds iron/obsidian; other village chests are bread.
				if (cfg.lootChests && !lootDone && !earlyLootDone) {
					if (lootAnchor == null) lootAnchor = world.nearest(List.of(Blocks.GRINDSTONE), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48).orElse(null);
					if (lootAnchor == null) earlyLootDone = true;
					else {
						log.note(igt, "opening: blacksmith (grindstone) at " + World.pos(lootAnchor) + ", looting its chests before the pickaxe");
						PathingCommand cmd = loot(p);
						if (cmd != null) yield cmd;
						if (lootDone) { // endLoot ran: let the IRON stage visit the rest of the village
							lootDone = false;
							lootAnchor = null;
							earlyLootDone = true;
						} else yield Crafter.pause();
					}
				}
				boolean ironPick = c(Items.IRON_INGOT) >= (c(Items.OBSIDIAN) >= 10 ? 3 : 6);
				yield craftStage(Stage.WOOD, ironPick ? new Crafter.Goal(Crafter.IRON_PICK, 1) : new Crafter.Goal(Crafter.WOOD_PICK, 1));
			}
			case STONE -> stone(p, cfg.cobbleForTools);
			case STONE_TOOLS -> {
				// Doors only from 6 planks of one wood type; optional, never worth failing the stage over.
				Crafter.Recipe doors = cfg.carryDoors && sub == 0 ? Crafter.doorsFrom(p.getInventory()) : null;
				yield doors != null
						? craftStage(Stage.STONE, new Crafter.Goal(Crafter.STONE_PICK, 1), new Crafter.Goal(Crafter.STONE_AXE, 1),
						new Crafter.Goal(Crafter.STONE_SHOVEL, 1), new Crafter.Goal(doors, 1))
						: craftStage(Stage.STONE, new Crafter.Goal(Crafter.STONE_PICK, 1), new Crafter.Goal(Crafter.STONE_AXE, 1),
						new Crafter.Goal(Crafter.STONE_SHOVEL, 1));
			}
			case COBBLE -> stone(p, cfg.poolCast && cfg.bucketTarget == 1 && !moldNeedsCobble ? cfg.poolBlocks : cfg.targetCobble); // the pool cast needs 6 blocks + a spare, not a 26-cobble mold
			case IRON -> iron(p);
			case SMELT -> smelt(p);
			case BUCKETS -> {
				// Looted nuggets become ingots first; looted buckets count towards the two.
				int filled = c(Items.WATER_BUCKET) + c(Items.LAVA_BUCKET);
				int ingotsFromNuggets = c(Items.IRON_NUGGET) / 9;
				if (sub == 0 && (c(Items.HAY_BLOCK) > 0 || c(Items.WHEAT) >= 3)) {
					// Bread at the same table: hay -> wheat -> bread.
					int wheat = c(Items.WHEAT) + 9 * c(Items.HAY_BLOCK);
					yield craftStage(Stage.IRON, with(sub == 0 ? shieldGoals() : new Crafter.Goal[0], new Crafter.Goal(Crafter.WHEAT, wheat), new Crafter.Goal(Crafter.BREAD, c(Items.BREAD) + wheat / 3),
							new Crafter.Goal(Crafter.BUCKET, Math.max(0, cfg.bucketTarget - filled))));
				}
				yield ingotsFromNuggets > 0
						? craftStage(Stage.IRON, with(sub == 0 ? shieldGoals() : new Crafter.Goal[0], new Crafter.Goal(Crafter.NUGGETS_TO_INGOT, c(Items.IRON_INGOT) + ingotsFromNuggets),
						new Crafter.Goal(Crafter.BUCKET, Math.max(0, cfg.bucketTarget - filled))))
						: craftStage(Stage.IRON, with(sub == 0 ? shieldGoals() : new Crafter.Goal[0], new Crafter.Goal(Crafter.BUCKET, Math.max(0, cfg.bucketTarget - filled))));
			}
			case FLINT -> flint();
			case WATER -> water(p);
			case LAVA -> lava(p);
			case PORTAL -> portal(p);
			case NETHER_SCOUT -> netherScout(p);
			case BASTION -> bastion(p);
			case FORTRESS -> fortress(p);
			case BLAZE_RODS -> blazeRods(p);
			case PEARLS -> pearls(p);
			case RETURN -> returnToOverworld(p);
			case EYES -> eyes();
			case STRONGHOLD -> strongholdStage(p);
			case FILL_PORTAL -> fillPortal(p);
			case DRAGON -> dragon(p);
			case CREDITS -> credits(p);
			case DONE -> null;
		};
	}

	// ------------------------------------------------------------------ survival helpers

	private boolean wantsFood(LocalPlayer p, boolean emergency) {
		if (!emergency && igt < eatBackoffUntil) return false;
		int food = p.getFoodData().getFoodLevel();
		if (food >= 20 || Inv.find(p.getInventory(), Inv::isFood) < 0) return false;
		// Hurt and hunger below full: eat so natural regeneration (needs 18+) keeps running, like runners do.
		return emergency || food <= cfg.eatBelowHunger || p.getHealth() <= cfg.emergencyHealth
				|| p.getHealth() < 16 && food < 18;
	}

	private PathingCommand eat(LocalPlayer p) {
		Minecraft mc = ctx.minecraft();
		if (shielding) shieldDown(); // both use the use key: eating with the shield up never landed (seen live)
		if (!eating) {
			if (eatResync) { // last bite never landed: change slot so the server re-reads what we hold
				eatResync = false;
				Inv.select(ctx, (p.getInventory().getSelectedSlot() + 1) % 9);
				return Crafter.pause();
			}
			if (!Inv.hold(ctx, Inv::isFood)) return null;
			if (p.containerMenu != p.inventoryMenu) {
				// Using an item with the furnace open does nothing: eating and reopening the furnace alternated for
				// 3 min at 6 hp (seen live). Close it and eat next tick.
				crafter.close();
				p.closeContainer();
				status = "eating";
				return Crafter.pause();
			}
			// Stop Baritone first: a path still running swapped the hand to dirt/cobble for scaffolding every few
			// ticks and cancelled the eat, 100+ times in a row (seen live).
			stopDelegates();
			mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
			if (!p.isUsingItem()) return null;
			eating = true;
			subTicksEat = 0;
			eatStartFood = p.getFoodData().getFoodLevel();
		}
		status = "eating";
		if (!Inv.isFood(p.getMainHandItem())) { // swapped out from under us: back to the food and restart the bite
			Inv.hold(ctx, Inv::isFood);
			mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
		}
		mc.options.keyUse.setDown(true);
		// A bite takes 32 ticks: still "using" after 45 without the food level rising means the server never ate it (w2: "using true"
		// for 81 ticks, 16 times in a row). Drop the use and force a hotbar re-sync before the next try.
		if ((!p.isUsingItem() && ++subTicksEat > 3) || subTicksEat > 45) {
			mc.options.keyUse.setDown(false);
			eating = false;
			if (p.getFoodData().getFoodLevel() <= eatStartFood) {
				if (p.isUsingItem()) mc.gameMode.releaseUsingItem(p);
				eatResync = true;
			}
			if (p.getFoodData().getFoodLevel() <= eatStartFood && ++eatFailStreak >= 10) {
				eatBackoffUntil = igt + 20 * 30; // don't burn the run on a bite that won't land
				eatFailStreak = 0;
			} else if (p.getFoodData().getFoodLevel() > eatStartFood) eatFailStreak = 0;
			if (p.getFoodData().getFoodLevel() <= eatStartFood && ++eatFails % 5 == 1) {
				// Eating that never lands (food stuck at 14 for 4 min, half the time spent "eating", seen live).
				log.note(igt, "eat didn't land (" + eatFails + "x): food " + eatStartFood + " -> " + p.getFoodData().getFoodLevel()
						+ " after " + subTicksEat + " ticks, holding " + p.getMainHandItem().getItem() + ", using " + p.isUsingItem()
						+ ", screen " + (mc.gui.screen() == null ? "none" : mc.gui.screen().getClass().getSimpleName()));
			}
			return null;
		}
		subTicksEat++;
		return Crafter.pause();
	}

	private boolean eatResync;
	private int eatStartFood, eatFails, eatFailStreak;
	private long eatBackoffUntil;
	private int subTicksEat, furnaceCraft, furnacePlaceTries, furnaceLoadTries;

	private PathingCommand hunt(LocalPlayer p) {
		Optional<ItemEntity> drop = world.droppedItem(Inv::isFood, 16);
		if (drop.isPresent()) {
			status = "picking up food";
			return goTo(drop.get().blockPosition());
		}
		Optional<LivingEntity> animal = ctx.entitiesStream().filter(e -> e instanceof LivingEntity l && l.isAlive()
						&& FOOD_ANIMALS.contains(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath()) && e.distanceTo(p) < 40)
				.map(e -> (LivingEntity) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
		if (animal.isEmpty()) return null;
		status = "hunting " + animal.get().getName().getString();
		return fighter.fight(animal.get(), animal.get(), true);
	}

	// ------------------------------------------------------------------ generic stage helpers

	/** Mine {@code blocks} until {@code have >= want}; explores when Baritone knows none or progress stalls. */
	private PathingCommand gather(int have, int want, List<Block> blocks) {
		status = have + "/" + want;
		if (have >= want) {
			advance();
			return null;
		}
		progress(have);
		delegateMine(blocks);
		return null;
	}

	private void progress(int value) {
		if (value != lastProgressValue) {
			lastProgressValue = value;
			lastProgressIgt = igt;
		} else if (igt - lastProgressIgt > 20 * 120 && exploreUntil < igt) {
			log.note(igt, stage + " no progress for 120s, exploring 30s");
			lastProgressIgt = igt;
			startExplore(600);
		}
	}

	private void delegateMine(List<Block> blocks) {
		if (exploreUntil > igt) return;
		if (exploreUntil != 0) {
			exploreUntil = 0;
			stopDelegates();
		}
		if (baritone.getMineProcess().isActive()) {
			if (blocks.equals(mineBlocks)) return;
			// Targets changed (e.g. got the coal it needed): Baritone keeps its old list, so restart it.
			stopDelegates();
		}
		if (igt - lastMineStart < 60 && blocks.equals(mineBlocks)) {
			// Mine gave up straight away: nothing known nearby.
			log.note(igt, stage + ": Baritone knows no " + blocks.get(0) + (blocks.size() > 1 ? " (+" + (blocks.size() - 1) + ")" : "") + ", exploring 30s");
			startExplore(600);
			return;
		}
		baritone.getMineProcess().mine(0, blocks.toArray(new Block[0]));
		mineBlocks = List.copyOf(blocks);
		lastMineStart = igt;
	}

	private void startExplore(int ticks) {
		stopDelegates();
		BlockPos f = ctx.playerFeet();
		baritone.getExploreProcess().explore(f.getX(), f.getZ());
		exploreUntil = igt + ticks;
	}

	private void stopDelegates() {
		selfCancel = true;
		try {
			baritone.getPathingBehavior().cancelEverything();
		} finally {
			selfCancel = false;
		}
	}

	private PathingCommand craftStage(Stage gatherStage, Crafter.Goal... goals) {
		if (sub == 0) {
			crafter.request(goals);
			sub = 1;
		}
		if (sub == 1) {
			PathingCommand cmd = crafter.tick();
			status = "crafting";
			if (cmd != null) return cmd;
			if (crafter.failure() != null) {
				regress(gatherStage, crafter.failure());
				return null;
			}
			sub = 2;
		}
		// Carry the table on, like runners do.
		PathingCommand pick = crafter.reclaim();
		status = "picking up crafting table";
		if (pick != null) return pick;
		advance();
		return null;
	}

	private PathingCommand goTo(BlockPos pos) {
		return new PathingCommand(new GoalBlock(pos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private PathingCommand near(BlockPos pos, int r) {
		return new PathingCommand(new GoalNear(pos, r), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private BlockPos portalStepAway;
	private long portalStepUntil, portalWaitSince, portalWaitLast;
	private net.minecraft.resources.ResourceKey<Level> portalWaitDim;

	/** Walk straight into a portal block with vanilla keys (Baritone won't path into portals). */
	private PathingCommand walkInto(BlockPos portal) {
		Vec3 c = Vec3.atBottomCenterOf(portal);
		LocalPlayer p = ctx.player();
		BlockState in = ctx.world().getBlockState(p.blockPosition());
		// Stepping off the portal to reset a stuck portal cooldown (w4 stood 60 s+ until the stall detector moved it).
		if (portalStepAway != null) {
			if (igt > portalStepUntil || p.blockPosition().distSqr(portalStepAway) <= 2) {
				portalStepAway = null;
			} else {
				releaseKeys();
				status = "off the portal to reset its cooldown";
				return near(portalStepAway, 0);
			}
		}
		if (in.is(Blocks.NETHER_PORTAL) || in.is(Blocks.END_PORTAL)) {
			releaseKeys(); // stand still inside until the teleport
			status = "waiting in portal";
			if (igt - portalWaitLast > 5 || portalWaitDim != dimension()) portalWaitSince = igt;
			portalWaitLast = igt;
			portalWaitDim = dimension();
			if (igt - portalWaitSince > 120) { // a teleport takes 80 ticks
				BlockPos here = p.blockPosition();
				for (Direction d : Direction.Plane.HORIZONTAL) {
					BlockPos t = standableAt(here.getX() + d.getStepX() * 3, here.getZ() + d.getStepZ() * 3, here.getY());
					if (t != null && !ctx.world().getBlockState(t).is(Blocks.NETHER_PORTAL)) {
						portalStepAway = t;
						portalStepUntil = igt + 20 * 8;
						break;
					}
				}
				log.note(igt, "waiting in portal for " + (igt - portalWaitSince) / 20 + "s without teleporting: stepping "
						+ (portalStepAway != null ? "to " + World.pos(portalStepAway) : "nowhere (no free spot)") + " and back in");
				portalWaitSince = igt;
			}
			return Crafter.pause();
		}
		world.face(new Vec3(c.x, p.getEyeY(), c.z));
		Minecraft mc = ctx.minecraft();
		mc.options.keyUp.setDown(true);
		mc.options.keyJump.setDown(p.horizontalCollision || hopIn);
		keysHeld = true;
		return Crafter.pause();
	}

	private boolean keysHeld, fleeLogged, hopIn;
	private int portalWalkTicks;

	private void releaseKeys() {
		Minecraft mc = ctx.minecraft();
		if (keysHeld) {
			mc.options.keyUp.setDown(false);
			mc.options.keyJump.setDown(false);
			keysHeld = false;
		}
		if (eating) {
			mc.options.keyUse.setDown(false);
			eating = false;
		}
		endFight.release();
		fighter.reset();
	}

	private static List<Block> concat(List<Block> a, List<Block> b) {
		List<Block> out = new java.util.ArrayList<>(a);
		out.addAll(b);
		return out;
	}

	private int c(Item item) {
		return Inv.count(ctx.player().getInventory(), item);
	}

	private int throwaway() {
		Inventory inv = ctx.player().getInventory();
		return Inv.count(inv, s -> BaritoneAPI.getSettings().acceptableThrowawayItems.value.contains(s.getItem()));
	}

	private net.minecraft.resources.ResourceKey<Level> dimension() {
		return ctx.world().dimension();
	}

	private String dim() {
		var d = dimension();
		return d == Level.NETHER ? "nether" : d == Level.END ? "end" : "overworld";
	}

	// ------------------------------------------------------------------ overworld stages

	/** Cobble from dry, exposed stone (never underwater: 5x slower); Baritone #mine only as a fallback. */
	private PathingCommand stone(LocalPlayer p, int want) {
		int have = Inv.count(p.getInventory(), Crafter.STONE);
		status = have + "/" + want + " cobble";
		if (have >= want) {
			log.event(igt, "miner", "dry miner: " + dryMiner.mined + " blocks, skipped " + dryMiner.skippedWet + " wet candidates", null);
			advance();
			return null;
		}
		progress(have);
		if (exploreUntil < igt) {
			PathingCommand cmd = dryMiner.tick(List.of(Blocks.STONE, Blocks.COBBLESTONE), Crafter.STONE);
			if (cmd != null) {
				if (baritone.getMineProcess().isActive()) stopDelegates();
				return cmd;
			}
		}
		status += " (no dry stone known, Baritone mine)";
		delegateMine(List.of(Blocks.STONE, Blocks.COBBLESTONE));
		return null;
	}

	/**
	 * Surface tasks start at the surface: after iron mining the bot sat at the bottom of its hole and the explorer
	 * couldn't path out (seen live). Climb to ground level at this x/z first. Null once there.
	 */
	/** Ground height without trees: dark-oak trunks counted as walls and a flat forest floor read as a hole (seen live). */
	private static int terrainHeight(Level level, int x, int z) {
		int y = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
		BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos(x, y - 1, z);
		for (int i = 0; i < 40 && m.getY() > level.getMinY(); i++, m.move(Direction.DOWN)) {
			BlockState st = level.getBlockState(m);
			if (!(st.is(net.minecraft.tags.BlockTags.LOGS) || st.is(net.minecraft.tags.BlockTags.LEAVES) || st.canBeReplaced()
					|| st.getCollisionShape(level, m).isEmpty())) break;
		}
		return m.getY() + 1;
	}

	private PathingCommand toSurface(LocalPlayer p, String why) {
		int ground = holeDepthGround(p);
		if (ground == Integer.MIN_VALUE) return null;
		status = "climbing to the surface (" + why + ")";
		if (baritone.getExploreProcess().isActive() || baritone.getMineProcess().isActive()) stopDelegates();
		return new PathingCommand(new baritone.api.pathing.goals.GoalYLevel(ground), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	/** Ground level around us if we're down a hole (surrounded, 3+ below), else Integer.MIN_VALUE. */
	private int holeDepthGround(LocalPlayer p) {
		Level level = ctx.world();
		// Overworld only: in the nether the heightmap is the bedrock roof, so every fortress corridor read as a hole
		// and the bot towered in place for 5 min instead of fighting blazes (seen live).
		if (p.isInWater() || dimension() != Level.OVERWORLD) return Integer.MIN_VALUE;
		// Ground height here, not sky visibility: a mined shaft is open to the sky 15 blocks down (seen live).
		// Median of the area: a 1x1 shaft (bottom = us) and a few house roofs (seen live in a village) don't move it.
		java.util.List<Integer> hs = new java.util.ArrayList<>();
		for (BlockPos b : BlockPos.betweenClosed(p.blockPosition().offset(-3, 0, -3), p.blockPosition().offset(3, 0, 3))) {
			hs.add(terrainHeight(level, b.getX(), b.getZ()));
		}
		java.util.Collections.sort(hs);
		int ground = hs.get(hs.size() / 2);
		// In a hole means surrounded: on a hillside (high ground one side) the median alone flip-flopped
		// between climbing and exploring (seen live).
		int y = p.getBlockY();
		long higher = hs.stream().filter(h -> h >= y + 2).count();
		if (higher < hs.size() * 0.75) return Integer.MIN_VALUE;
		if (ground - p.getBlockY() < 3) return Integer.MIN_VALUE; // a 3-deep 1x1 hole trapped the explorer 90s (seen live)
		return ground;
	}

	private PathingCommand golemTick() {
		status = golems.status();
		PathingCommand cmd = golems.tick();
		if (cmd == null) {
			log.event(igt, "golem", "golem hunt ended: " + golems.lastResult + " (kills " + golems.kills + ", iron now " + ironValue() + ")", null);
		}
		return cmd;
	}

	// ------------------------------------------------------------------ iron: loot first (MCSR), mine as fallback

	private static final List<Block> LOOT_CONTAINERS = List.of(Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.BARREL);
	private final Set<BlockPos> lootVisited = new HashSet<>();
	private BlockPos lootTarget;
	private int lootTicks, lootChests, lootIron;
	private boolean lootDone, hayDone, bedsDone;
	private long bedsStartIgt;
	private static final List<Block> BED_BLOCKS = BuiltInRegistries.BLOCK.stream()
			.filter(b -> b.defaultBlockState().is(net.minecraft.tags.BlockTags.BEDS)).toList();

	private int beds() {
		return Inv.count(ctx.player().getInventory(), st -> st.is(net.minecraft.tags.ItemTags.BEDS));
	}

	/** Bread-equivalents carried (hay and wheat count as the bread they'll make). */
	private int foodUnits() {
		return Inv.count(ctx.player().getInventory(), Inv::isFood) + c(Items.HAY_BLOCK) * 3 + c(Items.WHEAT) / 3;
	}

	/**
	 * Iron the bot can count on: ingots, raw iron, nuggets (9 = 1), an iron block, and the iron saved by a
	 * looted flint and steel or bucket.
	 */
	private int ironValue() {
		return c(Items.IRON_INGOT) + c(Items.RAW_IRON) + c(Items.IRON_NUGGET) / 9 + c(Items.IRON_BLOCK) * 9;
	}

	/** Iron still needed for what isn't made yet: 3 per missing bucket, 1 for flint and steel. */
	private boolean wantShield() {
		// Opportunistic: never mine an extra ore for it (~10-15s on the IRON split), only use spare iron.
		return cfg.craftShield && c(Items.SHIELD) == 0 && ctx.player().getOffhandItem().isEmpty() && ironValue() > ironNeeded();
	}

	/** Extra crafting goals for the shield: planks first if short (6 needed), then the shield. */
	private Crafter.Goal[] shieldGoals() {
		// Gold boots too when looted gold allows (4 ingots): piglins stay neutral from the first second in the nether.
		Crafter.Goal[] boots = !wearingGold(ctx.player()) && c(Items.GOLDEN_BOOTS) + c(Items.GOLDEN_HELMET) + c(Items.GOLDEN_CHESTPLATE)
				+ c(Items.GOLDEN_LEGGINGS) == 0 && c(Items.GOLD_INGOT) >= 4 ? new Crafter.Goal[]{new Crafter.Goal(Crafter.GOLD_BOOTS, 1)} : new Crafter.Goal[0];
		if (woodLightChosen && Inv.count(ctx.player().getInventory(), Crafter.PLANK) < 6) { // the wood light needs 6 planks in the bag
			int have = Inv.count(ctx.player().getInventory(), Crafter.PLANK), logs = Inv.count(ctx.player().getInventory(), Crafter.LOG);
			if (have + logs * 4 >= 6) boots = with(boots, new Crafter.Goal[]{new Crafter.Goal(Crafter.PLANKS, Math.min(8, have + logs * 4))});
		}
		if (!wantShield()) return boots;
		Crafter.Goal[] sh = shieldGoalsOnly();
		return with(boots, sh);
	}

	private Crafter.Goal[] shieldGoalsOnly() {
		int planks = Inv.count(ctx.player().getInventory(), Crafter.PLANK);
		int logs = Inv.count(ctx.player().getInventory(), Crafter.LOG);
		if (planks >= 6) return new Crafter.Goal[]{new Crafter.Goal(Crafter.SHIELD, 1)};
		if (planks + logs * 4 < 6) return new Crafter.Goal[0]; // not worth a wood trip
		return new Crafter.Goal[]{new Crafter.Goal(Crafter.PLANKS, 6), new Crafter.Goal(Crafter.SHIELD, 1)};
	}

	private static Crafter.Goal[] with(Crafter.Goal[] extra, Crafter.Goal... goals) {
		Crafter.Goal[] out = java.util.Arrays.copyOf(goals, goals.length + extra.length);
		System.arraycopy(extra, 0, out, goals.length, extra.length);
		return out;
	}

	private int ironNeeded() {
		int buckets = c(Items.BUCKET) + c(Items.WATER_BUCKET) + c(Items.LAVA_BUCKET);
		if (obsidianSkip()) buckets = cfg.bucketTarget; // no bucket needed with 10 obsidian: only flint and steel
		int missing = Math.max(0, cfg.bucketTarget - buckets);
		boolean fire = c(Items.FLINT_AND_STEEL) > 0 || c(Items.FIRE_CHARGE) > 0;
		// Flintless: iron from a golem/chest that covers the buckets but not the 4th ingot lights the portal with wood instead of digging for it.
		if (!fire && (woodLightChosen || cfg.woodLight && missing > 0 && (golems.kills > 0 || lootChests > 0) && ironValue() >= 3 * missing
				&& c(Items.GRAVEL) + c(Items.FLINT) == 0 && Inv.count(ctx.player().getInventory(), Crafter.PLANK) + 4 * Inv.count(ctx.player().getInventory(), Crafter.LOG) >= 6)) {
			if (!woodLightChosen) log.note(igt, "flintless: " + ironValue() + " iron covers the bucket, lighting the portal with wood (no 4th iron, no gravel)");
			woodLightChosen = true;
			return 3 * missing;
		}
		return 3 * missing + (fire ? 0 : 1);
	}

	/** What runners grab from structure chests: iron in any form, portal/route items, food, better weapons. */
	private static boolean lootWanted(ItemStack s) {
		if (s.isEmpty()) return false;
		return s.is(Items.IRON_INGOT) || s.is(Items.IRON_NUGGET) || s.is(Items.RAW_IRON) || s.is(Items.IRON_BLOCK)
				|| s.is(Items.FLINT_AND_STEEL) || s.is(Items.FLINT) || s.is(Items.BUCKET) || s.is(Items.WATER_BUCKET)
				|| s.is(Items.LAVA_BUCKET) || s.is(Items.OBSIDIAN) || s.is(Items.ENDER_PEARL) || s.is(Items.GOLD_INGOT)
				|| Inv.isFood(s) || Inv.weaponScore(s) > 30 || s.is(net.minecraft.tags.ItemTags.BEDS)
				// Guide 26.3 §3.1: gold armour is critical before piglins; ruined portal chests are the usual source.
				|| s.is(Items.FIRE_CHARGE) || s.is(Items.GOLDEN_PICKAXE) || s.is(Items.GOLDEN_AXE) || s.is(Items.GOLDEN_SHOVEL) || s.is(Items.GOLDEN_SWORD)
				|| s.is(Items.GOLD_NUGGET) || s.is(Items.GOLD_BLOCK) || s.is(Items.GOLDEN_HELMET) || s.is(Items.GOLDEN_CHESTPLATE)
				|| s.is(Items.GOLDEN_LEGGINGS) || s.is(Items.GOLDEN_BOOTS) || s.is(Items.IRON_HELMET) || s.is(Items.IRON_CHESTPLATE)
				|| s.is(Items.IRON_LEGGINGS) || s.is(Items.IRON_BOOTS) || s.is(Items.IRON_PICKAXE) || s.is(Items.DIAMOND_PICKAXE)
				|| s.is(Items.IRON_AXE) || s.is(Items.IRON_SHOVEL) || s.is(Items.DIAMOND) || s.is(Items.EMERALD)
				// Bastion chests: barter material and pit supplies
				|| s.is(Items.CRYING_OBSIDIAN) || s.is(Items.POTION) || s.is(Items.SPLASH_POTION) || s.is(Items.GRAVEL) || s.is(Items.STRING)
				|| s.is(Items.SPECTRAL_ARROW) || s.is(Items.ARROW) || s.is(Items.CROSSBOW);
	}

	private PathingCommand iron(LocalPlayer p) {
		int have = ironValue() + (earlySmeltDone ? smeltLoaded : 0); // iron already in the furnace counts
		int need = ironNeeded();
		status = have + "/" + need + " iron";
		// Village block radar: runs every IRON tick-second regardless of villagers/golems (the old copy sat behind the beds, loot and
		// golem branches and never ran); logs the first hit/miss and every change.
		if (cfg.fightIronGolems && villageApproachTicks < 20 * 30 && golems.attempts == 0 && (p.tickCount % 20 == 0 || !radarScanned)) {
			radarScanned = true;
			Optional<BlockPos> found = world.nearest(List.of(Blocks.BELL, Blocks.HAY_BLOCK, Blocks.COMPOSTER), 8, b -> true);
			long vcount = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.npc.villager.Villager && e.isAlive()).count();
			if (found.isPresent() && !found.get().equals(villageBlock)) {
				log.note(igt, "village radar: " + ctx.world().getBlockState(found.get()).getBlock().getName().getString() + " at " + World.pos(found.get())
						+ ", " + Math.round(Math.sqrt(found.get().distSqr(p.blockPosition()))) + " blocks, villagers in view " + vcount);
			} else if (found.isEmpty() && villageBlock == null && igt - radarMissLogIgt > 20 * 20) {
				radarMissLogIgt = igt;
				log.note(igt, "village radar: no bell/hay/composter in loaded chunks (radius 8) from " + World.pos(p.blockPosition()) + ", villagers in view " + vcount);
			}
			if (found.isPresent()) villageBlock = found.get();
		}
		// Beds before the stage can end: a golem kill finished IRON first and the run left the village with none.
		if (!golems.active()) {
		// Guide 26.3 §3.1: 5-7 regular beds for the End, village beds are the fastest. The beds tag holds only wool
			// beds (straw beds aren't in it: checked in the 26.3 jar), so straw beds are never taken.
			if (cfg.targetBeds > 0 && !bedsDone && (bedsStartIgt > 0 || p.tickCount % 40 == 0)) { // scan every 2 s until found
				int beds = beds();
				Optional<BlockPos> bed = beds >= cfg.targetBeds ? Optional.empty()
						: world.nearest(BED_BLOCKS, 4, b -> b.distSqr(p.blockPosition()) < 24 * 24);
				if (bed.isEmpty() && bedsStartIgt == 0) {
					// none in sight yet (not at the village): look again later in the stage
				} else if (bed.isEmpty() || bedsStartIgt > 0 && igt - bedsStartIgt > 20L * cfg.bedBudgetSec) {
					bedsDone = true;
					if (bedsStartIgt > 0) log.note(igt, "beds: " + beds + "/" + cfg.targetBeds + (bed.isEmpty() ? "" : " (budget used)"));
				} else {
					if (bedsStartIgt == 0) bedsStartIgt = igt;
					status = "village beds " + beds + "/" + cfg.targetBeds;
					PathingCommand b = dryMiner.tick(BED_BLOCKS, st -> st.is(net.minecraft.tags.ItemTags.BEDS));
					if (b != null) return b;
				}
			}
		}
		if (have >= need) {
			crafter.close();
			log.leftover(igt, "iron_from_loot", lootIron);
			advance();
			return null;
		}
		if (cfg.fightIronGolems && !golems.active() && golems.attempts < 3) {
			var g = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.animal.golem.IronGolem ig && ig.isAlive()
							&& !ig.isInWater() && ig.distanceTo(p) < 64)
					.map(e -> (net.minecraft.world.entity.animal.golem.IronGolem) e)
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
			if (g.isPresent() && golems.consider(g.get(), p)) {
				log.note(igt, "iron golem at " + World.pos(g.get().blockPosition()) + ": pillar and kill it");
				lootTarget = null;
			}
		}
		if (golems.active()) {
			PathingCommand g = golemTick();
			if (g != null) return g;
		}
		// No golem in sight but villagers are: the golem stands in their village. Walk there (30 s max) instead of
		// mining 60-80 s for ore; once it is within 64 blocks the check above starts the fight.
		if (cfg.fightIronGolems && golems.attempts == 0 && !golems.active() && villageApproachTicks < 20 * 30) {
			var vil = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.npc.villager.Villager && e.isAlive())
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
			BlockPos vp = vil.isPresent() ? vil.get().blockPosition() : null;
			// Villager entities only sync within ~48-64 blocks: fall back to the village block radar above.
			if (vp == null) vp = villageBlock;
			if (vp != null && Math.sqrt(vp.distSqr(p.blockPosition())) > 24 && Math.sqrt(vp.distSqr(p.blockPosition())) < 140) {
				villageApproachTicks++;
				status = "heading to the village for an iron golem";
				if (baritone.getMineProcess().isActive()) stopDelegates();
				return new PathingCommand(new GoalNear(vp, 10), PathingCommandType.SET_GOAL_AND_PATH);
			}
		}
		// Village hay for bread, like runners (food for the whole run), while we're here anyway.
		if (cfg.hayBales > 0 && !hayDone && foodUnits() < 8 && c(Items.HAY_BLOCK) < cfg.hayBales) {
			Optional<BlockPos> hay = world.nearest(List.of(Blocks.HAY_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 24 * 24);
			if (hay.isPresent()) {
				status = "hay for bread " + c(Items.HAY_BLOCK) + "/" + cfg.hayBales;
				PathingCommand h = dryMiner.tick(List.of(Blocks.HAY_BLOCK), st -> st.is(Items.HAY_BLOCK));
				if (h != null) return h;
			}
			if (hay.isEmpty() || igt - stageStartIgt > 20 * 90) hayDone = true;
		}
		if (cfg.lootChests && !lootDone) {
			PathingCommand cmd = loot(p);
			if (cmd != null) return cmd;
			if (!lootDone) return Crafter.pause();
		}
		// Overlap the 10s/ingot furnace with the rest of the mining: load it as soon as 3 raw iron is in hand.
		// One early load only (3+ raw iron, fuel already in hand; a 4-load fired so late in 2/6 runs that all 7 were smelted serially, 70s): a second trip back to the furnace cost 12-16s of mining,
		// so the rest loads once at the start of SMELT. Without fuel the furnace would sit unlit; coal is on the mine list.
		int earlyRaw = c(Items.RAW_IRON);
		// Coal/charcoal only: 1-2 logs/planks burn out after 1-3 items, leave the furnace unlit and force a return walk (runs 023305, 222830).
		boolean earlyFuel = c(Items.COAL) + c(Items.CHARCOAL) > 0;
		boolean earlyFurnace = c(Items.FURNACE) > 0 || Inv.count(p.getInventory(), Crafter.FURNACE_STONE) >= 8
				|| furnacePos != null && ctx.world().getBlockState(furnacePos).is(Blocks.FURNACE);
		if (!earlySmelt && earlyLoads < 1 && earlyRaw >= 3 && !golems.active() && earlyFuel && earlyFurnace
				&& !(p.containerMenu instanceof net.minecraft.world.inventory.CraftingMenu)) {
			if (!earlySmelt) {
				earlySmelt = true;
				earlyLoads++;
				earlySmeltStart = igt;
				sub = 0;
				subTicks = 0;
				log.note(igt, "early smelt: " + c(Items.RAW_IRON) + " raw iron, loading the furnace while mining continues");
			}
		}
		if (earlySmelt) {
			Stage keep = stage;
			PathingCommand es = smelt(p);
			if (stage != keep) return es; // smelt() never advances with raw iron in hand; belt and braces
			if (smeltLoaded > 0 && sub == 4 || igt - earlySmeltStart > 20 * 45) {
				earlySmelt = false;
				earlySmeltDone = true;
				sub = 0;
				subTicks = 0;
				return Crafter.pause();
			}
			return es;
		}
		status += " (mining)";
		progress(have);
		if (c(Items.GRAVEL) + c(Items.FLINT) + c(Items.FLINT_AND_STEEL) == 0 && !woodLightChosen) {
			// One block of gravel on the way, like runners: some seeds have none on the surface and the FLINT stage
			// explored 5 min for it (seen live on the practice seed). Exposed, dry and close only.
			Level lvl = ctx.world();
			BlockPos here = p.blockPosition();
			PathingCommand g = dryMiner.tick(List.of(Blocks.GRAVEL), st -> st.is(Items.GRAVEL) || st.is(Items.FLINT),
					b -> b.distSqr(here) < 8 * 8 && Math.abs(b.getY() - here.getY()) <= 4 && DryMiner.exposed(lvl, b) && world.canSee(b)); // walled-off gravel in a shaft cost 2 give-ups + ~8 s mid-descent (run 095041)
			if (g != null) {
				status += ", gravel on the way"; // our command outranks the mine process; it resumes after
				return g;
			}
		}
		// Runners pick up coal on the way: it smelts 8 items, so smelting needs no extra trip for wood.
		delegateMine(c(Items.COAL) == 0 && have < need
				? List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE, Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE)
				: List.of(Blocks.IRON_ORE, Blocks.DEEPSLATE_IRON_ORE));
		return null;
	}

	private int villageApproachTicks;
	private BlockPos villageBlock;
	private long radarMissLogIgt = -100000;
	private boolean radarScanned;
	private net.minecraft.world.entity.vehicle.minecart.MinecartChest lootMinecart;

	private PathingCommand loot(LocalPlayer p) {
		if (igt - stageStartIgt > cfg.lootBudgetSec * 20L) {
			endLoot("loot budget " + cfg.lootBudgetSec + "s used");
			return null;
		}
		AbstractContainerMenu menu = p.containerMenu;
		if (lootTarget != null && menu != p.inventoryMenu && !(menu instanceof net.minecraft.world.inventory.CraftingMenu)) {
			status = "looting chest " + World.pos(lootTarget);
			if (++lootTicks < 4) return Crafter.pause(); // let the contents arrive
			int before = ironValue();
			StringBuilder took = new StringBuilder();
			for (int i = 0; i < Inv.containerSlots(menu); i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (!lootWanted(s)) continue;
				took.append(BuiltInRegistries.ITEM.getKey(s.getItem()).getPath()).append("x").append(s.getCount()).append(' ');
				Inv.click(ctx, menu, i, 0, ContainerInput.QUICK_MOVE);
			}
			p.closeContainer();
			lootChests++;
			int gained = Math.max(0, ironValue() - before);
			lootIron += gained;
			JsonObject d = new JsonObject();
			d.addProperty("x", lootTarget.getX());
			d.addProperty("y", lootTarget.getY());
			d.addProperty("z", lootTarget.getZ());
			d.addProperty("iron", gained);
			log.event(igt, "loot", "chest " + World.pos(lootTarget) + ": " + (took.length() == 0 ? "nothing useful" : took.toString().trim())
					+ " (+" + gained + " iron, " + ironValue() + "/" + ironNeeded() + ")", d);
			markVisited(lootTarget);
			lootTarget = null;
			return Crafter.pause();
		}
		if (lootTarget == null || lootVisited.contains(lootTarget)) {
			BlockPos feet = p.blockPosition();
			int r = cfg.lootRadiusChunks * 16;
			var angry = golems.leftAngry != null && golems.leftAngry.isAlive() ? golems.leftAngry : null;
			lootTarget = world.nearest(LOOT_CONTAINERS, cfg.lootRadiusChunks, b -> !lootVisited.contains(b)
					&& b.distSqr(feet) < (double) r * r && lootSafe(b, true) && (lootAnchor == null || b.distSqr(lootAnchor) < 14 * 14)
					// Not past a golem we left angry: fleeing it and heading back to the chest looped (seen live).
					&& (angry == null || angry.blockPosition().distSqr(b) > 20 * 20)
					// In a bastion: only chests the type's route allows (treasure room / stables floor are off-limits).
					// Bastion: chests within 48 blocks, down to the type's descent limit (TREASURE's is 4: never the magma-cube room), none with a live Brute within 8.
					&& (stage != Stage.BASTION || b.distSqr(feet) < 48 * 48)
					&& (stage != Stage.BASTION || bastionType == null || b.getY() >= bastionEntryY - bastionType.maxDescend
					&& ctx.entitiesStream().noneMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute pb && pb.isAlive() && !pb.isPassenger() && pb.blockPosition().distSqr(b) < 64))).orElse(null);
			lootMinecart = null;
			// The planned shipwreck / buried-treasure chests are worth a longer trip than ordinary chests (iron, gold, food in one place).
			if (lootTarget == null && openingPlan != null && openingPlan.target() != null
					&& (openingPlan.opening() == OpeningPlanner.Opening.SHIPWRECK || openingPlan.opening() == OpeningPlanner.Opening.BURIED_TREASURE
					|| openingPlan.opening() == OpeningPlanner.Opening.RUINED_PORTAL)
					&& openingPlan.target().distSqr(feet) < 90 * 90) { // 113-150 block trips cost 50-90 s for 0-1 iron (seeds -5428..., measured)
				BlockPos pt = openingPlan.target();
				lootTarget = world.nearest(LOOT_CONTAINERS, 10, b -> !lootVisited.contains(b) && b.distSqr(pt) < 14 * 14 && lootSafe(b, true)).orElse(null);
				if (lootTarget != null) log.note(igt, "opening " + openingPlan.opening() + ": heading for the planned chests");
			}
			if (lootTarget == null) {
				// Chest minecarts (mineshafts, rails in the open): same loot as a chest, and the bot walked past them.
				lootMinecart = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.vehicle.minecart.MinecartChest m
								&& m.isAlive() && m.distanceToSqr(Vec3.atCenterOf(feet)) < (double) r * r && !lootVisited.contains(m.blockPosition())
								&& lootSafe(m.blockPosition(), true))
						.map(e -> (net.minecraft.world.entity.vehicle.minecart.MinecartChest) e)
						.min((a, b) -> Double.compare(a.distanceToSqr(Vec3.atCenterOf(feet)), b.distanceToSqr(Vec3.atCenterOf(feet)))).orElse(null);
				if (lootMinecart != null) lootTarget = lootMinecart.blockPosition();
			}
			lootTicks = 0;
			if (lootTarget == null) {
				// Bastion: not in the first 5 s (chunks around us are still loading) and not while we are > 24 blocks from the bastion centre.
				// (It used to end here at 0:05 for good: the chunks around the bot weren't scanned yet, and later a 24-block cap found nothing.)
				if (stage == Stage.BASTION && (phaseSec() < 15 || bastionPos != null && p.blockPosition().distSqr(bastionPos) > 24 * 24)) return null;
				endLoot(lootChests == 0 ? "no chests within " + r + " blocks" : "no more chests in range");
				return null;
			}
			log.note(igt, "heading for chest " + World.pos(lootTarget) + " (" + Math.round(Math.sqrt(lootTarget.distSqr(feet))) + " blocks)");
		}
		lootTicks++;
		// The opening's time budget: a planned chest that eats more than its budget is dropped and the cave-iron route takes over.
		if (openingPlan != null && openingPlan.target() != null && lootTarget.distSqr(openingPlan.target()) < 12 * 12 && lootTicks > openingPlan.budgetSec() * 20
				&& ironValue() < OpeningPlanner.IRON_TARGET) {
			log.note(igt, "opening " + openingPlan.opening() + " over its " + openingPlan.budgetSec() + "s budget with " + ironValue() + " iron: falling back to cave iron");
			markVisited(lootTarget);
			lootTarget = null;
			return Crafter.pause();
		}
		status = "to chest " + World.pos(lootTarget);
		if (!lootSafe(lootTarget, false)) {
			markVisited(lootTarget);
			lootTarget = null;
			return Crafter.pause();
		}

		if (lootTicks > 20 * (openingPlan != null && openingPlan.target() != null && lootTarget.distSqr(openingPlan.target()) < 14 * 14 ? 120 : 60)) {
			log.note(igt, "gave up on chest " + World.pos(lootTarget) + " (unreachable)");
			markVisited(lootTarget);
			lootTarget = null;
			return Crafter.pause();
		}
		// Buried chest (buried treasure under sand/gravel/dirt): stand on the column above it and dig straight down, clearing the cell over it.
		if (lootMinecart == null && buriedUnder(lootTarget) != null) {
			PathingCommand dig = digToChest(p);
			if (dig != null) return dig;
			if (lootTarget == null) return Crafter.pause();
		}
		if (!world.inReach(lootTarget)) {
			// Shipwreck / ruin chest under water: once we're in the water, sprint-swim straight at it (a dive is faster than any dig-around).
			boolean wet = !ctx.world().getFluidState(lootTarget).isEmpty() || !ctx.world().getFluidState(lootTarget.above()).isEmpty();
			if (wet && p.isInWater() && lootTarget.distSqr(p.blockPosition()) < 170 * 170) {
				status = "diving to chest " + World.pos(lootTarget);
				boolean far = Math.hypot(lootTarget.getX() - p.getX(), lootTarget.getZ() - p.getZ()) > 12;
				Vec3 aimAt = Vec3.atCenterOf(lootTarget);
				if (far) { // sprint-swimming needs the head under water: travel one block under the surface (WaterSafety comes up for air at 50%)
					BlockPos q = p.blockPosition();
					while (q.getY() < p.getBlockY() + 40 && !ctx.world().getFluidState(q.above()).isEmpty()) q = q.above();
					aimAt = new Vec3(aimAt.x, Math.max(aimAt.y, q.getY() + 0.5 - 1.6), aimAt.z);
				}
				water.dive(p, aimAt, false);
				return Crafter.pause();
			}
			water.endDive();
			return new PathingCommand(new GoalGetToBlock(lootTarget), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		water.endDive();
		if (lootMinecart != null) {
			if (!lootMinecart.isAlive()) {
				markVisited(lootTarget);
				lootTarget = null;
				lootMinecart = null;
				return Crafter.pause();
			}
			if (lootTicks % 10 == 0) {
				world.face(lootMinecart.getBoundingBox().getCenter());
				ctx.minecraft().gameMode.interact(p, lootMinecart, new net.minecraft.world.phys.EntityHitResult(lootMinecart), InteractionHand.MAIN_HAND);
			}
			if (lootTicks % 10 == 0 && lootTicks > 20 * 30) markVisited(lootTarget);
			return Crafter.pause();
		}
		if (!ctx.world().getBlockState(lootTarget).is(Blocks.CHEST) && !ctx.world().getBlockState(lootTarget).is(Blocks.TRAPPED_CHEST)
				&& !ctx.world().getBlockState(lootTarget).is(Blocks.BARREL)) {
			markVisited(lootTarget);
			lootTarget = null;
			return Crafter.pause();
		}
		if (lootTicks % 10 == 0) world.useOn(lootTarget, Direction.UP);
		if (lootTicks % 10 == 0 && lootTicks > 20 * 50) markVisited(lootTarget);
		return Crafter.pause();
	}

	/** The solid block right over the chest if it is buried (diggable ground), else null. */
	private BlockPos buriedUnder(BlockPos chest) {
		var level = ctx.world();
		BlockPos up = chest.above();
		var st = level.getBlockState(up);
		if (st.isAir() || !level.getFluidState(up).isEmpty() || st.getDestroySpeed(level, up) < 0) return null;
		return st.is(net.minecraft.tags.BlockTags.MINEABLE_WITH_SHOVEL) || st.is(Blocks.SANDSTONE) || st.is(Blocks.RED_SANDSTONE) || st.is(Blocks.STONE) ? up : null;
	}

	private int digTicks;

	/** One tick of the dig-down: walk onto the column above the chest, then break the block under the feet (or the cell over the chest once close). */
	private PathingCommand digToChest(LocalPlayer p) {
		var level = ctx.world();
		BlockPos chest = lootTarget;
		status = "digging down to chest " + World.pos(chest);
		if (p.getBlockX() == chest.getX() && p.getBlockZ() == chest.getZ() && ++digTicks > 20 * 40) { // only the digging counts, not the walk to the column
			log.note(igt, "gave up digging to chest " + World.pos(chest));
			markVisited(chest);
			lootTarget = null;
			digTicks = 0;
			return null;
		}
		// Cell over the chest cleared and the chest in reach: open it.
		if (level.getBlockState(chest.above()).isAir() && world.inReach(chest)) {
			digTicks = 0;
			return null;
		}
		// Top of the column: first walkable cell above the chest's column.
		int topY = chest.getY() + 1;
		for (int y = chest.getY() + 1; y < chest.getY() + 40; y++) {
			if (level.getBlockState(new BlockPos(chest.getX(), y, chest.getZ())).isAir()) { topY = y; break; }
			topY = y + 1;
		}
		boolean inColumn = p.getBlockX() == chest.getX() && p.getBlockZ() == chest.getZ();
		if (!inColumn) { // also from a hole beside the chest (the STONE stage ended in one): get onto the column first
			return new PathingCommand(new GoalBlock(new BlockPos(chest.getX(), topY, chest.getZ())), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		ctx.minecraft().options.keyUp.setDown(false);
		BlockPos below = p.blockPosition().below();
		if (!level.getFluidState(below).isEmpty() || !level.getFluidState(p.blockPosition()).isEmpty() && p.getBlockY() < topY - 1) {
			log.note(igt, "chest " + World.pos(chest) + " is under water: giving the dig up");
			markVisited(chest);
			lootTarget = null;
			digTicks = 0;
			return null;
		}
		// Close enough to take the cell over the chest straight away.
		BlockPos over = chest.above();
		if (!level.getBlockState(over).isAir() && world.inReach(over) && p.getBlockY() >= over.getY() + 1) {
			world.breakBlock(over);
			return Crafter.pause();
		}
		if (p.getBlockY() <= chest.getY() + 1) { // standing next to/over the chest: clear what is left over it
			if (!level.getBlockState(over).isAir()) world.breakBlock(over);
			return Crafter.pause();
		}
		if (level.getBlockState(below).isAir()) return Crafter.pause(); // falling
		if (level.getBlockState(below).is(Blocks.CHEST)) return null;
		world.breakBlock(below);
		return Crafter.pause();
	}

	/** Skip chests too deep to dive to, or guarded by drowned (no fighting underwater). */
	private boolean lootSafe(BlockPos chest, boolean quiet) {
		// Dungeon / mineshaft chests sit next to spawners: runners skip them.
		boolean spawner = false;
		for (BlockPos b : BlockPos.betweenClosed(chest.offset(-7, -4, -7), chest.offset(7, 4, 7))) {
			if (ctx.world().getBlockState(b).is(Blocks.SPAWNER)) {
				spawner = true;
				break;
			}
		}
		if (spawner) {
			if (!quiet) log.note(igt, "skipping chest " + World.pos(chest) + ": spawner next to it (dungeon)");
			return false;
		}
		// Desert temple pit (opening #5 will dig in from the side and pull the plate): until then a plate or TNT near the chest means a trap.
		for (BlockPos b : BlockPos.betweenClosed(chest.offset(-6, -9, -6), chest.offset(6, 2, 6))) {
			var bs = ctx.world().getBlockState(b);
			if (bs.is(Blocks.STONE_PRESSURE_PLATE) || bs.is(Blocks.TNT)) {
				if (!quiet) log.note(igt, "skipping chest " + World.pos(chest) + ": trap (" + bs.getBlock().getName().getString() + " at " + World.pos(b) + ")");
				return false;
			}
		}
		if (chest.getY() < ctx.player().getY() - 20) {
			if (!quiet) log.note(igt, "skipping chest " + World.pos(chest) + ": " + Math.round(ctx.player().getY() - chest.getY()) + " blocks underground");
			return false;
		}
		int depth = WaterSafety.waterAbove(ctx.world(), chest);
		if (depth == 0 && ctx.world().getFluidState(chest.above()).isEmpty()) return true;
		String why = null;
		if (depth > cfg.lootMaxWaterDepth) why = depth + " blocks of water above it";
		else if (ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.zombie.Drowned d && d.isAlive()
				&& d.distanceToSqr(Vec3.atCenterOf(chest)) < 16 * 16)) why = "drowned nearby";
		if (why != null && !quiet) log.note(igt, "skipping underwater chest " + World.pos(chest) + ": " + why);
		return why == null;
	}

	/** Both halves of a double chest are the same container. */
	private void markVisited(BlockPos pos) {
		lootVisited.add(pos);
		for (Direction d : Direction.Plane.HORIZONTAL) {
			BlockPos n = pos.relative(d);
			if (ctx.world().getBlockState(n).is(ctx.world().getBlockState(pos).getBlock())) lootVisited.add(n);
		}
	}

	private long lootDoneIgt = -1;

	private void endLoot(String why) {
		lootDone = true;
		lootDoneIgt = igt;
		lootTarget = null;
		crafter.close();
		log.note(igt, "looting done: " + why + "; " + lootChests + " chests, +" + lootIron + " iron, "
				+ (ironValue() >= ironNeeded() ? "enough" : "mining the rest"));
	}

	private PathingCommand smelt(LocalPlayer p) {
		int raw = c(Items.RAW_IRON);
		AbstractContainerMenu menu = p.containerMenu;
		if (raw == 0 && !(menu instanceof AbstractFurnaceMenu) && smeltLoaded == 0) { // iron still in the furnace counts
			status = "smelted";
			advance();
			return null;
		}
		switch (sub) {
			case 0 -> { // furnace placed and enough fuel?
				int fuelNeeded = (int) Math.ceil(raw / 1.5);
				int fuel = Inv.count(p.getInventory(), Crafter.PLANK) + Inv.count(p.getInventory(), Crafter.LOG)
						+ c(Items.COAL) * 6 + c(Items.CHARCOAL) * 6;
				if (fuel < fuelNeeded) {
					// Top up right here (nearest logs or coal) instead of restarting the route at WOOD.
					status = "fuel " + fuel + "/" + fuelNeeded;
					progress(fuel);
					delegateMine(c(Items.COAL) == 0 ? concat(LOGS, List.of(Blocks.COAL_ORE, Blocks.DEEPSLATE_COAL_ORE)) : LOGS);
					return null;
				}
				// The early furnace is still busy with its batch: smelt this load in a second furnace beside us in
				// parallel (7 ingots serial in one furnace were 70s after the first load, the whole stage's floor).
				if (stashedFurnace == null && !earlySmelt && earlySmeltDone && smeltLoaded > 0 && raw >= 3
						&& furnacePos != null && ctx.world().getBlockState(furnacePos).is(Blocks.FURNACE)
						&& furnacePos.distSqr(p.blockPosition()) < 20 * 20
						&& smeltLoaded - (igt - earlySmeltStart) / 200 >= 2
						&& Inv.count(p.getInventory(), Crafter.FURNACE_STONE) >= 8) {
					stashedFurnace = furnacePos;
					stashedLoaded = smeltLoaded;
					furnacePos = null;
					smeltLoaded = 0;
					log.note(igt, "second furnace: early one still holds " + stashedLoaded + ", smelting " + raw + " in parallel");
				}
				if (furnacePos == null || !ctx.world().getBlockState(furnacePos).is(Blocks.FURNACE)) {
					furnacePos = world.nearest(List.of(Blocks.FURNACE), 2, b -> b.distSqr(p.blockPosition()) < 24 * 24 && !b.equals(stashedFurnace)).orElse(null);
				}
				if (furnacePos == null) {
					if (c(Items.FURNACE) == 0) {
						// Only now is a furnace worth 8 cobble (loot/golem routes skip smelting entirely).
						if (Inv.count(p.getInventory(), Crafter.FURNACE_STONE) < 8) {
							status = "cobble for a furnace";
							PathingCommand m = dryMiner.tick(List.of(Blocks.STONE, Blocks.COBBLESTONE), Crafter.STONE);
							if (m != null) return m;
							delegateMine(List.of(Blocks.STONE, Blocks.COBBLESTONE));
							return null;
						}
						// Stop the fuel/cobble mining only once it has done its job: stopping it every tick cancelled
						// the furnace-cobble mine the tick after it started and the bot stood idle 4 min (seen live).
						if (baritone.getMineProcess().isActive()) stopDelegates();
						if (furnaceCraft == 0) {
							crafter.request(new Crafter.Goal(Crafter.FURNACE, 1));
							furnaceCraft = 1;
						}
						PathingCommand cmd = crafter.tick();
						if (cmd != null) return cmd;
						furnaceCraft = 0;
						if (crafter.failure() != null && stashedFurnace != null) {
							unstashFurnace(); // second furnace is optional: back to the early one
							return Crafter.pause();
						}
						if (crafter.failure() != null) {
							regress(Stage.STONE_TOOLS, "furnace: " + crafter.failure());
							return null;
						}
						return Crafter.pause();
					}
					if (p.containerMenu != p.inventoryMenu) {
						crafter.close(); // a table left open swallowed the placement clicks
						return Crafter.pause();
					}
					status = "placing furnace";
					Optional<BlockPos> spot = world.placeSpot();
					if (spot.isEmpty()) return near(p.blockPosition().offset(3, 0, 3), 1);
					Inv.hold(ctx, s -> s.is(Items.FURNACE));
					world.useOn(spot.get().below(), Direction.UP);
					if (++furnacePlaceTries % 5 == 0) log.note(igt, "furnace placement try " + furnacePlaceTries + " at " + World.pos(spot.get())
							+ " on " + ctx.world().getBlockState(spot.get().below()).getBlock() + ", holding " + p.getMainHandItem().getItem());
					furnacePos = spot.get();
					return Crafter.pause();
				}
				if (baritone.getMineProcess().isActive()) stopDelegates();
				sub = 1;
				subTicks = 0;
				return Crafter.pause();
			}
			case 1 -> { // open it
				status = "opening furnace";
				if (menu instanceof AbstractFurnaceMenu) {
					sub = smeltLoaded > 0 && raw == 0 ? 3 : 2;
					subTicks = 0;
					return Crafter.pause();
				}
				if (!world.inReach(furnacePos)) return new PathingCommand(new GoalGetToBlock(furnacePos), PathingCommandType.SET_GOAL_AND_PATH);
				if (subTicks % 10 == 1) world.useOn(furnacePos, Direction.UP);
				if (subTicks > 100) {
					furnacePos = null;
					sub = 0;
				}
				return Crafter.pause();
			}
			case 2 -> { // load ore and just enough fuel
				if (!(menu instanceof AbstractFurnaceMenu) || subTicks < 4) {
					if (!(menu instanceof AbstractFurnaceMenu)) sub = 1;
					return Crafter.pause();
				}
				Inventory inv = p.getInventory();
				int idx = Inv.find(inv, s -> s.is(Items.RAW_IRON));
				int prevLoaded = smeltLoaded;
				int added = 0;
				// Idle furnace and 4+ raw left: smelt half here and half in a second furnace (10s per ingot per furnace).
				splitLoad = idx >= 0 && !earlySmelt && stashedFurnace == null && furnaceLoadTries == 0 && raw >= 4
						&& menu.getSlot(0).getItem().isEmpty()
						&& (c(Items.FURNACE) > 0 || Inv.count(inv, Crafter.FURNACE_STONE) >= 8);
				if (splitLoad) {
					int half = raw / 2, src0 = Inv.menuSlot(menu, idx);
					added = half;
					smeltLoaded = prevLoaded + half;
					Inv.click(ctx, menu, src0, 0, ContainerInput.PICKUP);
					for (int i = 0; i < half; i++) Inv.click(ctx, menu, 0, 1, ContainerInput.PICKUP);
					Inv.click(ctx, menu, src0, 0, ContainerInput.PICKUP);
				} else if (idx >= 0) {
					added = inv.getItem(idx).getCount();
					smeltLoaded = prevLoaded + added;
					Inv.click(ctx, menu, Inv.menuSlot(menu, idx), 0, ContainerInput.QUICK_MOVE);
				}
				int fuelIdx = Inv.find(inv, s -> s.is(Items.COAL) || s.is(Items.CHARCOAL));
				int units = fuelIdx >= 0 ? (int) Math.ceil(added / 8.0) : (int) Math.ceil(added / 1.5);
				if (prevLoaded > 0 && !menu.getSlot(1).getItem().isEmpty() && fuelIdx >= 0 && !ItemStack.isSameItem(menu.getSlot(1).getItem(), inv.getItem(fuelIdx))) units = 0;
				if (fuelIdx < 0) {
					// Wood fuel: take whichever stack covers the whole load (1 plank for 3 ore stalled the furnace, seen in C2).
					int pi = Inv.find(inv, Crafter.PLANK), li = Inv.find(inv, Crafter.LOG);
					int pc = pi >= 0 ? inv.getItem(pi).getCount() : 0, lc = li >= 0 ? inv.getItem(li).getCount() : 0;
					fuelIdx = pc >= units || pc >= lc ? pi : li;
					if (fuelIdx < 0) fuelIdx = pi >= 0 ? pi : li;
				}
				if (fuelIdx >= 0 && units > 0) {
					int src = Inv.menuSlot(menu, fuelIdx);
					Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);
					for (int i = 0; i < units; i++) Inv.click(ctx, menu, 1, 1, ContainerInput.PICKUP);
					Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);
				}
				// Verify half a second later, once the server has answered: checked in the same tick, the slots
				// still showed the client's guess and the retry spun every tick (seen live).
				sub = 5;
				subTicks = 0;
				return Crafter.pause();
			}
			case 5 -> { // verify the load
				if (!(menu instanceof AbstractFurnaceMenu fm)) {
					sub = 1;
					return Crafter.pause();
				}
				if (subTicks < 10) return Crafter.pause();
				Inv.returnCarried(ctx, menu);
				var in0 = menu.getSlot(0).getItem();
				var in1 = menu.getSlot(1).getItem();
				if (in0.isEmpty() || in1.isEmpty() && !fm.isLit()) {
					Inventory inv = p.getInventory();
					int fuelIdx = Inv.find(inv, st -> st.is(Items.COAL) || st.is(Items.CHARCOAL));
					if (fuelIdx < 0) fuelIdx = Inv.find(inv, Crafter.PLANK);
					if (fuelIdx < 0) fuelIdx = Inv.find(inv, Crafter.LOG);
					log.note(igt, "furnace load check failed (try " + (++furnaceLoadTries) + "): input "
							+ (in0.isEmpty() ? "empty" : in0.getCount() + " " + in0.getItem())
							+ ", fuel " + (in1.isEmpty() ? "empty" : in1.getCount() + " " + in1.getItem())
							+ (fuelIdx >= 0 ? ", have " + inv.getItem(fuelIdx).getCount() + " " + inv.getItem(fuelIdx).getItem()
							+ " (fuel to the client: " + menu.getSlot(1).mayPlace(inv.getItem(fuelIdx)) + ")" : ", no fuel item"));
					smeltLoaded = in0.isEmpty() ? 0 : in0.getCount();
					splitLoad = false;
					if (in1.isEmpty() && fuelIdx >= 0 && furnaceLoadTries <= 3) {
						// Shift-click: the game routes fuel to the fuel slot itself.
						Inv.click(ctx, menu, Inv.menuSlot(menu, fuelIdx), 0, ContainerInput.QUICK_MOVE);
						subTicks = 0;
						return Crafter.pause();
					}
					if (in1.isEmpty() && fuelIdx < 0) {
						p.closeContainer();
						sub = 0; // tops up fuel (coal or logs), then reloads
						return Crafter.pause();
					}
					if (furnaceLoadTries > 6) {
						regress(Stage.WOOD, "furnace won't take fuel");
						return null;
					}
					sub = 2;
					subTicks = 0;
					return Crafter.pause();
				}
				log.note(igt, "furnace loaded with " + in0.getCount() + " " + in0.getItem() + ", " + in1.getCount() + " " + in1.getItem()
						+ "; ~" + smeltLoaded * 10 + "s, doing side jobs meanwhile");
				int stillNeeded = Math.max(1, Math.min(in0.getCount(), ironNeeded() - c(Items.IRON_INGOT) - stashedLoaded - menu.getSlot(2).getItem().getCount()));
				smeltDoneAt = igt + stillNeeded * 200L + 20; // leave once the needed ingots are out, not the whole batch
				p.closeContainer();
				if (splitLoad && c(Items.RAW_IRON) > 0) { // rest goes into a second furnace right away
					splitLoad = false;
					stashedFurnace = furnacePos;
					stashedLoaded = smeltLoaded;
					furnacePos = null;
					smeltLoaded = 0;
					sub = 0;
					subTicks = 0;
					return Crafter.pause();
				}
				splitLoad = false;
				sub = 4; // runners never stand and watch a furnace
				subTicks = 0;
				return Crafter.pause();
			}
			case 4 -> { // side jobs while it smelts: mold cobble, then flint, within reach of the furnace
				if (igt >= smeltDoneAt) {
					stopDelegatesIfExploring();
					sub = 1;
					return Crafter.pause();
				}
				PathingCommand side = smeltSideJob(p);
				if (side != null) return side;
				return baritone.getMineProcess().isActive() ? null : near(furnacePos, 2);
			}
			default -> { // wait and collect
				if (!(menu instanceof AbstractFurnaceMenu)) {
					sub = 1;
					return Crafter.pause();
				}
				status = "smelting " + menu.getSlot(2).getItem().getCount() + "/" + smeltLoaded;
				boolean inputEmpty = !menu.getSlot(0).hasItem();
				boolean stalled = !((AbstractFurnaceMenu) menu).isLit() && subTicks > 60 && !inputEmpty;
				int outCount = menu.getSlot(2).getItem().getCount();
				boolean enough = outCount > 0 && c(Items.IRON_INGOT) + outCount >= ironNeeded();
				if (inputEmpty && menu.getSlot(2).hasItem() || stalled || enough) {
					Inv.click(ctx, menu, 2, 0, ContainerInput.QUICK_MOVE);
					if (menu.getSlot(0).hasItem()) Inv.click(ctx, menu, 0, 0, ContainerInput.QUICK_MOVE);
					if (stalled) log.note(igt, "furnace ran out of fuel");
					p.closeContainer();
					smeltLoaded = 0;
					if (stashedFurnace != null) { // the early furnace's batch is next
						unstashFurnace();
						return Crafter.pause();
					}
					if (c(Items.RAW_IRON) > 0 && c(Items.IRON_INGOT) < ironNeeded()) {
						sub = 0;
						return Crafter.pause();
					}
					advance();
					return null;
				}
				return Crafter.pause();
			}
		}
	}

	private BlockPos stashedFurnace;
	private boolean splitLoad;
	private int stashedLoaded;

	private void unstashFurnace() {
		furnacePos = stashedFurnace;
		smeltLoaded = stashedLoaded;
		stashedFurnace = null;
		stashedLoaded = 0;
		furnaceCraft = 0;
		sub = 1;
		subTicks = 0;
	}

	private long smeltDoneAt, earlySmeltStart;
	private int earlyLoads;
	private boolean earlySmelt, earlySmeltDone;

	/** One tick of useful work near the furnace; null when there's nothing left worth doing nearby. */
	private PathingCommand smeltSideJob(LocalPlayer p) {
		BlockPos f = furnacePos;
		if (Inv.count(p.getInventory(), Crafter.STONE) < cfg.targetCobble
				&& world.nearest(List.of(Blocks.STONE), 2, b -> b.distSqr(f) < 20 * 20).isPresent()) { // near the furnace only
			status = "smelting; cobble " + Inv.count(p.getInventory(), Crafter.STONE) + "/" + cfg.targetCobble + " meanwhile";
			PathingCommand m = dryMiner.tick(List.of(Blocks.STONE, Blocks.COBBLESTONE), Crafter.STONE);
			if (m != null) return m;
		}
		if (c(Items.FLINT) == 0 && c(Items.FLINT_AND_STEEL) == 0 && c(Items.GRAVEL) == 0 && !woodLightChosen) {
			// One exposed dry block near the furnace's level: Baritone's unrestricted gravel mine led the bot 20 blocks
			// down a cave, two 8-damage falls and stuck below the furnace (seen live).
			Level lvl = ctx.world();
			status = "smelting; gravel for flint meanwhile";
			PathingCommand g = dryMiner.tick(List.of(Blocks.GRAVEL), st -> st.is(Items.GRAVEL) || st.is(Items.FLINT),
					b -> b.distSqr(f) < 16 * 16 && Math.abs(b.getY() - f.getY()) <= 4 && DryMiner.exposed(lvl, b));
			if (g != null) {
				if (baritone.getMineProcess().isActive()) stopDelegates();
				return g;
			}
		}
		if (baritone.getMineProcess().isActive()) stopDelegates();
		status = "smelting " + Math.max(0, (smeltDoneAt - igt) / 20) + "s left";
		return null;
	}

	private PathingCommand flint() {
		LocalPlayer p = ctx.player();
		if (woodLightChosen && c(Items.FLINT_AND_STEEL) == 0 && c(Items.FLINT) == 0) {
			log.note(igt, "flintless: skipping the gravel/flint stage");
			advance();
			return null;
		}
		if (c(Items.FLINT_AND_STEEL) > 0) {
			advance();
			return null;
		}
		if (c(Items.FLINT) > 0 || sub > 0) {
			// Only before the craft starts: mid-craft the ingot sits in the grid and counts as 0.
			if (sub == 0 && c(Items.IRON_INGOT) == 0) {
				regress(Stage.IRON, "no iron left for flint and steel");
				return null;
			}
			stopDelegatesOnce();
			return craftStage(Stage.FLINT, new Crafter.Goal(Crafter.FLINT_STEEL, 1));
		}
		// Runner trick: one block of gravel is enough. Place it, break it (10% flint), pick it up, repeat.
		if (c(Items.GRAVEL) > 0 || gravelCell != null && ctx.world().getBlockState(gravelCell).is(Blocks.GRAVEL)) {
			if (baritone.getMineProcess().isActive()) stopDelegates();
			return gravelLoop(ctx.player());
		}
		// Digging down to buried gravel on purpose: don't climb back out (they fought, 5 climb-outs, seen live).
		if (gravelDig != null && !ctx.world().getBlockState(gravelDig).is(Blocks.GRAVEL)) gravelDig = null;
		PathingCommand up = gravelDig != null ? null : toSurface(p, "gravel");
		if (up != null) return up;
		status = "finding gravel for flint";
		progress(c(Items.GRAVEL));
		// One dry block is all the loop needs: river-bed gravel is slow and drowns the bot.
		// Surface gravel only: the deep fallback walked the bot into a flooded skeleton cave at y 14 twice.
		Level lvl = ctx.world();
		int py = p.getBlockY();
		PathingCommand g = dryMiner.tick(List.of(Blocks.GRAVEL), st -> st.is(Items.GRAVEL) || st.is(Items.FLINT),
				b -> DryMiner.exposed(lvl, b) && (lvl.canSeeSky(b.above()) || Math.abs(b.getY() - py) <= 8 && b.getY() > 50)
						);
		// Buried gravel is the dig fallback's job below (it keeps the bot from climbing back out); here the miner kept
		// picking buried blocks it "couldn't path" to and fought the surface climb (seen live).
		if (g != null) {
			if (baritone.getMineProcess().isActive()) stopDelegates();
			return g;
		}
		if (igt - stageStartIgt > 20 * 45 || gravelDig != null) {
			// Last resort: Baritone's miner, which digs and paths far better than ours. Gravel buried 5-10 down was
			// "couldn't path there" for 5 min and FLINT failed (seen live). Not deep (y > 40) to keep out of caves.
			// A dig that runs us out of air (gravel 20 blocks under a lake, seen live: 4 min of dive/surface cycles) is dropped for good.
			if (gravelDig != null && p.isUnderWater() && p.getAirSupply() < p.getMaxAirSupply() * 0.7) {
				log.note(igt, "gravel at " + World.pos(gravelDig) + " is under water: giving it up");
				gravelBad.add(gravelDig);
				gravelDig = null;
			}
			Optional<BlockPos> g2 = world.nearest(List.of(Blocks.GRAVEL), 4, b -> b.getY() > 40 && !WaterSafety.wet(lvl, b) && !WaterSafety.wet(lvl, b.above())
					&& !gravelBad.contains(b) && !(p.isInWater() && b.getY() < p.getBlockY() - 6));
			Optional<ItemEntity> drop = world.droppedItem(st -> st.is(Items.GRAVEL) || st.is(Items.FLINT), 6);
			if (drop.isPresent()) return goTo(drop.get().blockPosition());
			if (g2.isPresent()) {
				gravelDig = g2.get();
				status = "digging to gravel at " + World.pos(g2.get());
				if (world.inReach(g2.get())) {
					world.breakBlock(g2.get());
					return Crafter.pause();
				}
				return new PathingCommand(new GoalGetToBlock(g2.get()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
		}
		status = "exploring the surface for gravel";
		if (!baritone.getExploreProcess().isActive()) startExplore(400);
		return null;
	}

	private BlockPos gravelCell, gravelMoveFrom, gravelDig;
	private final java.util.Set<BlockPos> gravelBad = new java.util.HashSet<>();
	private int gravelPlaceTicks, gravelFarTicks;
	private long gravelMoveUntil;
	private int gravelTries;

	private PathingCommand gravelLoop(LocalPlayer p) {
		Level level = ctx.world();
		status = "gravel loop for flint (try " + gravelTries + ")";
		if (gravelMoveUntil > igt) return new PathingCommand(new GoalRunAway(5, gravelMoveFrom), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		// Our gravel block out of reach (fell onto a ledge): go to it rather than wait (stood 3 min, seen live).
		if (gravelCell != null && level.getBlockState(gravelCell).is(Blocks.GRAVEL) && !world.inReach(gravelCell)) {
			if (++gravelFarTicks > 20 * 15) {
				log.note(igt, "gravel block at " + World.pos(gravelCell) + " unreachable: searching again");
				gravelCell = null;
				gravelFarTicks = 0;
				return null;
			}
			return new PathingCommand(new GoalGetToBlock(gravelCell), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		gravelFarTicks = 0;
		if (gravelCell == null || !level.getBlockState(gravelCell).isAir() && !level.getBlockState(gravelCell).is(Blocks.GRAVEL)
				|| !world.inReach(gravelCell) || gravelPlaceTicks > 20) {
			if (gravelPlaceTicks > 20) {
				// Placing never took (stood 4 min in a pit with "try 0", seen live): note it and move to open ground.
				log.note(igt, "gravel won't place at " + World.pos(gravelCell) + " (on " + level.getBlockState(gravelCell.below()).getBlock()
						+ ", holding " + p.getMainHandItem().getItem() + "): moving to open ground");
				gravelMoveFrom = p.blockPosition();
				gravelMoveUntil = igt + 20 * 4;
				gravelPlaceTicks = 0;
				gravelCell = null;
				return Crafter.pause();
			}
			gravelCell = world.placeSpot().orElse(null);
			if (gravelCell == null) return new PathingCommand(new GoalRunAway(3, p.blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
		}
		BlockState st = level.getBlockState(gravelCell);
		if (st.is(Blocks.GRAVEL)) {
			gravelPlaceTicks = 0;
			if (world.breakBlock(gravelCell)) gravelTries++;
			return Crafter.pause();
		}
		// Pick up what the last break dropped (flint or the gravel back).
		Optional<ItemEntity> drop = world.droppedItem(s -> s.is(Items.FLINT) || s.is(Items.GRAVEL), 4);
		if (drop.isPresent()) return goTo(drop.get().blockPosition());
		if (c(Items.GRAVEL) == 0) { // nothing left to place: back to searching
			gravelCell = null;
			return null;
		}
		Inv.hold(ctx, s -> s.is(Items.GRAVEL));
		world.useOn(gravelCell.below(), Direction.UP);
		gravelPlaceTicks++;
		return Crafter.pause();
	}

	/** The crafter is mid-job only inside a craft stage (or the furnace craft). */
	private boolean crafterBusy() {
		return (stage == Stage.WOOD_TOOLS || stage == Stage.STONE_TOOLS || stage == Stage.BUCKETS || stage == Stage.EYES
				|| stage == Stage.FLINT || (stage == Stage.SMELT || earlySmelt) && furnaceCraft == 1) && !crafter.done() && crafter.failure() == null;
	}

	private boolean delegatesStopped;

	private void stopDelegatesOnce() {
		if (!delegatesStopped) {
			stopDelegates();
			delegatesStopped = true;
		}
	}

	private PathingCommand water(LocalPlayer p) {
		if (cfg.bucketTarget == 1 && cast == null && pool == null && c(Items.WATER_BUCKET) == 0) {
			// One bucket: it must be empty at the lava pool. The cast fetches water next to the mold when it needs the curtain.
			log.note(igt, "single bucket: skipping the standalone water stage (water is fetched at the mold)");
			advance();
			return null;
		}
		if (c(Items.WATER_BUCKET) > 0) {
			if (pool != null) {
				log.note(igt, "water filled, back to the pool cast");
				log.stageEnd(igt, stage);
				transition(Stage.PORTAL, "water filled, back to the pool cast", null);
				return null;
			}
			if (cast != null && (cast.moldDone(ctx.world()) || cellsDone() > 0)) {
				// Back to a part-cast portal even if knocked about: the cast repairs the mold, a new site starts over
				// (it built a second mold 60 blocks away and lost 5 obsidian, seen live).
				// Came back for water mid-cast: the mold is still standing, carry on casting it.
				log.note(igt, "water refilled, back to the existing mold at " + World.pos(cast.base));
				log.stageEnd(igt, stage);
				transition(Stage.PORTAL, "water refilled, back to the part-cast mold", null);
				sub = C_WATER;
				castCol = 0;
				return null;
			}
			advance();
			return null;
		}
		if (c(Items.BUCKET) == 0) {
			regress(Stage.BUCKETS, "no bucket");
			return null;
		}
		Level level = ctx.world();
		PathingCommand up = toSurface(p, "water");
		if (up != null) return up;
		// Open-topped water we can actually stand next to; sources we failed to reach are skipped.
		Optional<BlockPos> water = world.scan(List.of(Blocks.WATER), 512, 8).stream()
				.filter(b -> level.getFluidState(b).isSource() && level.getBlockState(b.above()).isAir() && !bucketBlacklist.contains(b)
						&& level.canSeeSky(b.above())) // surface water: no cave trips
				.min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition()) + 64.0 * Math.abs(b.getY() - p.getY())));
		if (water.isEmpty()) {
			status = "looking for water";
			progress(0);
			if (!baritone.getExploreProcess().isActive()) startExplore(1200);
			return null;
		}
		stopDelegatesIfExploring();
		return fillBucket(water.get(), "water");
	}

	private final Set<BlockPos> bucketBlacklist = new HashSet<>();
	private BlockPos bucketTarget;
	private long bucketSince;
	private double bucketBest = Double.MAX_VALUE;

	/** Walk to a fluid source and fill an empty bucket from it; give up on it after 20s. */
	private PathingCommand fillBucket(BlockPos src, String what) {
		double d = Math.sqrt(src.distSqr(ctx.player().blockPosition()));
		if (!src.equals(bucketTarget) || d < bucketBest - 2) { // still closing in: keep going
			if (!src.equals(bucketTarget)) bucketBest = Double.MAX_VALUE;
			bucketTarget = src;
			bucketSince = igt;
			bucketBest = Math.min(bucketBest, d);
		} else if (igt - bucketSince > 20 * 20) {
			log.note(igt, "couldn't reach " + what + " at " + World.pos(src) + " in 20s, trying another source");
			bucketBlacklist.add(src);
			// The whole lava pool: picking the next source of the same unreachable lake bounced the bot between
			// exploring and standing still until the seed reset (seen live, lake 120 blocks down).
			if (isLavaSource(src)) bucketBlacklist.addAll(lavaNear(src, cfg.lavaRadius));
			bucketTarget = null;
			if (src.equals(lavaPool)) lavaPool = null;
			return Crafter.pause();
		}
		status = "filling " + what + " at " + World.pos(src);
		Optional<Vec3> aim = world.aimAtSource(src);
		if (aim.isEmpty() && d <= 7) {
			// Close to the pool but this block is hidden: any source of the same pool we can see will do.
			for (BlockPos b : sourcesAround(src, 48)) {
				aim = world.aimAtSource(b);
				if (aim.isPresent()) break;
			}
		}
		if (aim.isEmpty()) return near(src, subTicks > 200 ? 1 : 2);
		Inv.hold(ctx, s -> s.is(Items.BUCKET));
		if (subTicks % 5 == 0) world.useAt(aim.get());
		return Crafter.pause();
	}

	/** MCSR "lava bucket" split: find a lava pool, fill a bucket, lay out the cast site facing away from it. */
	private PathingCommand lava(LocalPlayer p) {
		Level level = ctx.world();
		final boolean single = cfg.bucketTarget == 1;
		if ((c(Items.LAVA_BUCKET) > 0 || single && p.blockPosition().distSqr(lavaPool == null ? p.blockPosition() : lavaPool) < 10 * 10) && lavaPool != null
				&& isLavaSource(lavaPool) && world.aimAtSource(lavaPool).isPresent()) {
			if (cfg.poolCast && single && poolAttempts < 2) {
				pool = PoolCast.find(baritone.getPlayerContext(), world, lavaPool);
				if (pool != null) {
					pool.onNote = msg -> log.note(igt, msg);
					log.note(igt, "pool cast site at " + World.pos(pool.c(0, 0, 0)) + " facing " + pool.c(0, 0, 1).subtract(pool.c(0, 0, 0)));
					advance();
					return null;
				}
				log.note(igt, "no straight 4x2 pool edge near " + World.pos(lavaPool) + ": using the mold cast (" + PoolCast.lastReport + ")");
			}
			if (cfg.poolCast && single && !moldNeedsCobble && Inv.count(p.getInventory(), Crafter.STONE) < cfg.targetCobble) {
				moldNeedsCobble = true; // the fallback mold cast needs its 26 cobble after all
				regress(Stage.COBBLE, "mold cast fallback needs " + cfg.targetCobble + " cobble");
				return null;
			}
			Direction away = Direction.getApproximateNearest(p.getX() - (lavaPool.getX() + 0.5), 0, p.getZ() - (lavaPool.getZ() + 0.5));
			if (away.getAxis() == Direction.Axis.Y) away = Direction.SOUTH;
			cast = bestCastSite(p, away);
			log.note(igt, "lava pool " + World.pos(lavaPool) + ", casting portal at " + World.pos(cast.base) + " facing "
					+ cast.forward + " (site cost " + cast.cost(ctx.world()) + ")");
			advance();
			return null;
		}
		if (subTicks % 40 == 1 || lavaPool == null || !isLavaSource(lavaPool)) {
			// Prefer open-topped pools near our height: quick to reach and safe to stand beside.
			// The cast needs 10 pours and every bucket removes a source for good: a village blacksmith's
			// 2-3 blocks of lava can't cast a portal, so only pools with enough sources count.
			Set<BlockPos> rejected = new HashSet<>();
			BlockPos best = null;
			// One bucket: the cast fetches water at the mold, so a pool beside natural water saves the trip (poolDist + 2.5 * waterDist).
			final List<BlockPos> waters = single ? world.scan(List.of(Blocks.WATER), 256, 8).stream().filter(w -> level.getFluidState(w).isSource()).toList() : List.of();
			java.util.function.ToDoubleFunction<BlockPos> waterDist = x -> waters.stream().mapToDouble(w -> Math.sqrt(w.distSqr(x))).min().orElse(40.0);
			int band = igt - stageStartIgt > 20L * cfg.lavaDeepAfterSec ? 400 : cfg.lavaMaxDepth * 2;
			for (BlockPos b : world.scanBand(st -> st.is(Blocks.LAVA) && st.getFluidState().isSource(), 8, p.getBlockY() - band, p.getBlockY() + band).stream()
					.filter(this::isLavaSource)
					.filter(x -> level.getBlockState(x.above()).isAir() && !bucketBlacklist.contains(x))
					// Surface pools are preferred (sort bonus), but cave pools within lavaMaxDepth count from the start:
					// many seeds have no surface lava at all, and a minute of surface-only search was wasted there
					// (seen live on the practice seed: pools at y 16-36). After lavaSurfaceOnlySec the depth limit
					// doubles; the deep-lava level (y -55, 120 blocks down) is never worth it.
					// Guide 26.3 fallback order: surface, near-surface caves, then (after lavaDeepAfterSec) deep lava.
					.filter(x -> igt - stageStartIgt > 20L * cfg.lavaDeepAfterSec
							|| Math.abs(x.getY() - p.getY()) <= cfg.lavaMaxDepth * (igt - stageStartIgt > 20 * cfg.lavaSurfaceOnlySec ? 2 : 1))
					.sorted(java.util.Comparator.comparingDouble(x -> (single ? Math.pow(Math.sqrt(x.distSqr(p.blockPosition())) + 2.5 * Math.min(40.0, waterDist.applyAsDouble(x)), 2)
									: x.distSqr(p.blockPosition())) + 64.0 * Math.abs(x.getY() - p.getY())
							+ (level.canSeeSky(x.above()) ? 0 : 1600)))
					.toList()) {
				if (rejected.contains(b)) continue;
				Set<BlockPos> pool = lavaNear(b, cfg.lavaRadius);
				if (pool.size() >= cfg.minLavaSources) {
					best = b;
					break;
				}
				rejected.addAll(pool);
				if (smallPoolsLogged.add(b.asLong() >> 4)) log.note(igt, "lava at " + World.pos(b) + " is only " + pool.size()
						+ " source(s) (need " + cfg.minLavaSources + " to cast): skipping");
			}
			// Guide 26.3 §3.3: surface pool first. A remembered open pool beats a nearer cave pool (the cave mold at
			// y 36 got stuck while a cast-friendly pool sat 70 blocks from spawn, seen live).
			final BlockPos found = best;
			if (best != null && !level.canSeeSky(best.above()) && !knownLava.isEmpty()
					&& knownLava.stream().noneMatch(k -> k.distSqr(found) < 16 * 16)) { // not when this IS the known pool
				BlockPos k = knownLava.stream().filter(b -> !bucketBlacklist.contains(b) && b.distSqr(p.blockPosition()) < 160 * 160)
						.min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition()))).orElse(null);
				if (k != null) best = null; // handled by the known-pool branch below
			}
			lavaPool = best;
		}
		if (lavaPool == null && !knownLava.isEmpty()) {
			// A pool seen earlier in the run: the bot dug for flint 160 blocks from the one near spawn and spent the
			// 120 s reset window searching (seen live).
			BlockPos k = knownLava.stream().filter(b -> !bucketBlacklist.contains(b))
					.min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition()))).orElse(null);
			if (k != null) {
				if (p.blockPosition().distSqr(k) < 24 * 24 && !isLavaSource(k)) {
					knownLava.remove(k);
					return Crafter.pause();
				}
				status = "to a lava pool seen earlier at " + World.pos(k);
				progress(0);
				stopDelegatesIfExploring();
				return near(k, 4);
			}
		}
		if (lavaPool == null && igt - stageStartIgt > 20L * cfg.lavaDeepAfterSec && p.getBlockY() > cfg.deepLavaY + 4) {
			// Guide 26.3 §3.3 step 4: caves below y ~ -55 fill with lava. Dig down (Baritone staircases) with water ready.
			if (!deepLavaLogged) {
				deepLavaLogged = true;
				log.note(igt, "no castable lava in " + cfg.lavaDeepAfterSec + "s: digging toward deep lava (y " + cfg.deepLavaY + ")");
			}
			status = "digging toward deep lava (y " + p.getBlockY() + " -> " + cfg.deepLavaY + ")";
			stopDelegatesIfExploring();
			return new PathingCommand(new baritone.api.pathing.goals.GoalYLevel(cfg.deepLavaY + 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		if (lavaPool == null) {
			status = "looking for a lava pool";
			progress(0);
			if (!baritone.getExploreProcess().isActive()) startExplore(1200);
			return null;
		}
		stopDelegatesIfExploring();
		if (!single && c(Items.WATER_BUCKET) == 0) {
			regress(Stage.WATER, "water bucket lost");
			return null;
		}
		if (c(Items.LAVA_BUCKET) > 0) { // already carrying lava (small pool): just get to the big one
			status = "to lava pool " + World.pos(lavaPool);
			return near(lavaPool, 2);
		}
		if (single) { // walk to the pool and lay out the cast site; the bucket is filled with lava at the mold (C_FILL)
			status = "to the lava pool " + World.pos(lavaPool);
			return near(lavaPool, 3);
		}
		return fillBucket(lavaPool, "lava");
	}

	private final Set<Long> smallPoolsLogged = new HashSet<>();
	private boolean deepLavaLogged;
	private final List<BlockPos> knownLava = new java.util.ArrayList<>();
	private final Set<Long> lavaCubesChecked = new HashSet<>();

	/** Note castable pools (enough sources, near the surface) seen on the way, for the LAVA stage. */
	private void rememberLava(LocalPlayer p) {
		Level level = ctx.world();
		for (BlockPos b : world.scanBand(st -> st.is(Blocks.LAVA) && st.getFluidState().isSource(), 6, 40, 120)) {
			if (knownLava.size() >= 12) return;
			if (!isLavaSource(b) || !level.getBlockState(b.above()).isAir() || b.getY() < 40) continue;
			if (knownLava.stream().anyMatch(k -> k.distSqr(b) < 12 * 12)) continue;
			// One pool check per 8-block cube: lavaNear is ~4k block reads, and a lake has hundreds of sources.
			if (!lavaCubesChecked.add(BlockPos.asLong(b.getX() >> 3, b.getY() >> 3, b.getZ() >> 3))) continue;
			if (lavaNear(b, cfg.lavaRadius).size() >= cfg.minLavaSources) {
				knownLava.add(b.immutable());
				log.note(igt, "lava pool noted at " + World.pos(b) + " for later");
			}
		}
	}

	/** Connected lava source blocks around {@code start}, up to {@code cap}. */
	private Set<BlockPos> lavaPool(BlockPos start, int cap) {
		Set<BlockPos> seen = new HashSet<>();
		java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>(List.of(start));
		Set<BlockPos> visited = new HashSet<>(List.of(start));
		while (!q.isEmpty() && seen.size() < cap) {
			BlockPos c = q.poll();
			if (!isLavaSource(c)) continue;
			seen.add(c);
			for (Direction d : Direction.values()) {
				BlockPos n = c.relative(d);
				if (visited.add(n) && ctx.world().getFluidState(n).is(net.minecraft.tags.FluidTags.LAVA)) q.add(n);
			}
		}
		return seen;
	}

	/** Lava source blocks within {@code r} of {@code c}, connected or not: separate pockets add up for a cast. */
	private Set<BlockPos> lavaNear(BlockPos c, int r) {
		Set<BlockPos> out = new HashSet<>();
		for (BlockPos b : BlockPos.betweenClosed(c.offset(-r, -4, -r), c.offset(r, 4, r))) {
			if (isLavaSource(b) && b.distSqr(c) <= (double) r * r) out.add(b.immutable());
		}
		return out;
	}

	/** Connected source blocks of the same fluid as {@code start}. */
	private List<BlockPos> sourcesAround(BlockPos start, int cap) {
		var fluid = ctx.world().getFluidState(start).getType();
		List<BlockPos> out = new java.util.ArrayList<>();
		java.util.ArrayDeque<BlockPos> q = new java.util.ArrayDeque<>(List.of(start));
		Set<BlockPos> seen = new HashSet<>(List.of(start));
		while (!q.isEmpty() && out.size() < cap) {
			BlockPos c = q.poll();
			var f = ctx.world().getFluidState(c);
			if (!f.isSource() || !f.getType().isSame(fluid)) continue;
			out.add(c);
			for (Direction dd : Direction.values()) {
				BlockPos n = c.relative(dd);
				if (seen.add(n)) q.add(n);
			}
		}
		out.sort(java.util.Comparator.comparingDouble(b -> b.distSqr(ctx.player().blockPosition())));
		return out;
	}

	private boolean isLavaSource(BlockPos b) {
		var f = ctx.world().getFluidState(b);
		return f.isSource() && f.is(net.minecraft.tags.FluidTags.LAVA);
	}

	/**
	 * The cheapest mold site near the pool: fewest blocks to dig or place, no falling blocks (gravel/sand made
	 * the builder crawl), no fluids in the frame/curtain, all four facings tried.
	 */
	private CastLayout bestCastSite(LocalPlayer p, Direction preferred) {
		Level level = ctx.world();
		CastLayout best = new CastLayout(p.blockPosition(), preferred);
		int bestCost = best.cost(level);
		BlockPos here = p.blockPosition();
		// Up to 8 blocks out: the mold must stand clear of the pool (lava within 2 blocks costs +100).
		for (int dx = -8; dx <= 8; dx++) {
			for (int dz = -8; dz <= 8; dz++) {
				for (int dy = -2; dy <= 2; dy++) {
					BlockPos b = here.offset(dx, dy, dz);
					if (!level.getBlockState(b.below()).isFaceSturdy(level, b.below(), Direction.UP)) continue;
					if (lavaPool != null && b.distSqr(lavaPool) > 12 * 12) continue;
					for (Direction f : Direction.Plane.HORIZONTAL) {
						CastLayout c = new CastLayout(b, f);
						int cost = c.cost(level) + (f == preferred ? 0 : 2);
						if (cost < bestCost) {
							bestCost = cost;
							best = c;
						}
					}
				}
			}
		}
		return best;
	}

	private boolean moldBroken(Level level) {
		return !cast.solidWanted(level).isEmpty() || !cast.airWanted(level).isEmpty();
	}

	private int moldLeft, moldIdleTicks;
	private boolean moldRepairing;

	/** One tick of building the mold by hand; null once there's nothing left it can do. */
	private PathingCommand handMold(LocalPlayer p, Level level) {
		List<BlockPos> clear = cast.airWanted(level);
		List<BlockPos> solid = cast.solidWanted(level);
		int left = clear.size() + solid.size();
		if (subTicks <= 1) moldLeft = Integer.MAX_VALUE;
		// Progress = a new best: the count flickered 2 <-> 3 and the no-progress check never fired for 6 min (seen live).
		if (left < moldLeft) {
			moldLeft = left;
			moldIdleTicks = 0;
		} else if (++moldIdleTicks > 20 * 30) {
			BlockPos c0 = clear.isEmpty() ? null : clear.get(0), s0 = solid.isEmpty() ? null : solid.get(0);
			log.note(igt, "hand mold made no progress for 30s (" + left + " cells left; at " + World.pos(p.blockPosition())
					+ ", clear " + World.pos(c0) + (c0 == null ? "" : " " + level.getBlockState(c0).getBlock() + " reach=" + world.inReach(c0))
					+ ", place " + World.pos(s0) + (s0 == null ? "" : " reach=" + world.inReach(s0) + " aim=" + world.aimToPlaceAt(s0).isPresent())
					+ ", pathing=" + baritone.getPathingBehavior().isPathing() + ", holding " + p.getMainHandItem().getItem()
					+ ")");
			shot(String.format("%03d-handmold", igt / 20));
			// No Baritone builder fallback: it dug into caves under the site and died in lava twice (seen live).
			fail("portal mold stuck with " + left + " cells left");
			return null;
		}
		if (baritone.getBuilderProcess().isActive()) stopDelegates();
		status = "building portal mold by hand (" + left + " cells left)";
		var feetBox = p.getBoundingBox();
		for (BlockPos c : clear) {
			// Visible only: "in reach" through other stone from a hole below the site broke nothing for 15 s (seen live).
			if (world.inReach(c) && world.canSee(c)) {
				world.breakBlock(c);
				return Crafter.pause();
			}
		}
		// Underground: cells hidden in rock. Dig toward the nearest one through whatever is in the way, except mold
		// blocks (32 cells stuck behind stone, seen live).
		for (BlockPos c : clear.stream().sorted(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition()))).toList()) {
			if (!world.inReach(c)) continue;
			BlockPos block = world.blockerTo(c);
			if (block != null && !cast.mustBeSolid(block) && world.inReach(block) && !level.getBlockState(block).is(Blocks.OBSIDIAN)
					&& java.util.Arrays.stream(Direction.values()).noneMatch(d -> level.getFluidState(block.relative(d)).is(net.minecraft.tags.FluidTags.LAVA))) {
				world.breakBlock(block);
				return Crafter.pause();
			}
		}
		for (BlockPos c : solid) {
			if (feetBox.intersects(new net.minecraft.world.phys.AABB(c))) continue;
			if (!world.inReach(c)) continue;
			Optional<Vec3> aim = world.aimToPlaceAt(c);
			if (aim.isEmpty()) continue;
			if (!Inv.hold(ctx, GolemHunter.PILLAR)) {
				regress(Stage.COBBLE, "out of cobble for the mold");
				return null;
			}
			if (subTicks % 4 == 0) world.placeBlockAt(c);
			return Crafter.pause();
		}
		// The upper frame is out of reach from the ground: stand on the mold's own pillar (k1, 2 up), as designed.
		// Same for upper cells to clear (7 stuck at y 3-4 while the bot sat in a hole below the site, seen live).
		int baseY = cast.cell(0, 0, 0).getY();
		boolean highWork = !solid.isEmpty() ? solid.get(0).getY() - baseY >= 2
				: clear.stream().allMatch(c -> c.getY() - baseY >= 2);
		if (highWork && !(solid.isEmpty() && clear.isEmpty()) && cast.solidAt(level, cast.cell(1, 1, 1))) {
			PathingCommand go = toStand(p);
			if (go != null) {
				status += ", climbing onto the pillar";
				return go;
			}
		}
		// Nothing in reach: walk next to the lowest missing cell (outside the mold), else the nearest to clear.
		// Only blocks to place, none placeable from here (the top corner has no face the stand can see, seen live):
		// a standing spot checked to be able to place it.
		if (clear.isEmpty() && !solid.isEmpty()) return frontOf(solid.get(0));
		// Clear first (it opens the way), from the cell nearest us; then the lowest block to place.
		BlockPos goal = !clear.isEmpty() ? clear.stream().min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition()))).get()
				: !solid.isEmpty() ? solid.get(0) : null;
		if (goal == null) return null;
		return new PathingCommand(new baritone.api.pathing.goals.GoalNear(goal, 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private static final int C_MOLD = 0, C_WATER = 1, C_BREAK = 2, C_FILL = 3, C_POUR = 4, C_TAKE = 5, C_LIGHT = 6, C_ENTER = 7;
	private int castCol, castCell;

	/**
	 * Bucket-cast portal: build the cobble mold, then per column pour a water curtain, and per cell mine the
	 * cobble and pour lava in (instant obsidian). Needs one water bucket + one more bucket and a nearby pool.
	 */
	private PathingCommand poolPortal(LocalPlayer p) {
		if (pool.done) {
			status = "entering portal";
			BlockPos in = pool.interior();
			if (p.blockPosition().distSqr(in) > 9) return near(in, 2);
			return walkInto(in);
		}
		if (pool.needsWaterBucket() && c(Items.WATER_BUCKET) == 0) {
			if (c(Items.BUCKET) == 0) {
				regress(Stage.BUCKETS, "no bucket");
				return null;
			}
			regress(Stage.WATER, "pool cast needs the bucket filled with water first");
			return null;
		}
		status = "pool cast: " + pool.stepName();
		PathingCommand cmd = pool.tick(p);
		if (cmd != null) return cmd;
		if (pool.failure != null) {
			log.note(igt, "pool cast failed: " + pool.failure);
			shot(String.format("%03d-poolfail", igt / 20));
			pool = null;
			poolAttempts++;
			regress(Stage.LAVA, "pool cast failed");
			return null;
		}
		return Crafter.pause();
	}

	/** 10+ obsidian in the inventory (blacksmith, ruined portal): no bucket, no lava, no cast - build the frame and light it. */
	private PathingCommand obsidianPortal(LocalPlayer p) {
		if (obsFrame == null && ruinedReady()) { // fitted ruined portal first: places only the missing obsidian
			obsFrame = ObsidianFrame.ruined(ctx, world, ruinedFit);
			obsFrame.onNote = m -> log.note(igt, m);
			log.note(igt, "completing the ruined portal: " + ruinedFit.missing().size() + " obsidian to place, " + ruinedFit.obstructions().size() + " blocks to clear");
		}
		if (obsFrame == null) {
			if (Inv.count(p.getInventory(), GolemHunter.PILLAR) < 5) {
				regress(Stage.COBBLE, "obsidian frame needs throwaway blocks");
				return null;
			}
			// No flint and steel / fire charge: the frame is lit with planks and lava instead (needs the lava bucket and 4+ planks).
			if (c(Items.FLINT_AND_STEEL) + c(Items.FIRE_CHARGE) == 0 && (c(Items.LAVA_BUCKET) == 0 || Inv.count(p.getInventory(), Crafter.PLANK) < 4)) {
				regress(Stage.FLINT, "obsidian frame needs flint and steel (or a lava bucket and planks)");
				return null;
			}
			status = "looking for a spot for the obsidian frame";
			if (frameSearchTicks++ % 20 != 0) return Crafter.pause();
			obsFrame = ObsidianFrame.find(ctx, world, p.blockPosition());
			if (obsFrame == null) {
				if (++frameSearches > 8) {
					frameFailed = true;
					log.note(igt, "no flat spot for the obsidian frame: using the bucket route");
					return Crafter.pause();
				}
				return new PathingCommand(new GoalRunAway(12, p.blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
			}
			obsFrame.onNote = m -> log.note(igt, m);
			log.note(igt, "obsidian frame at " + World.pos(obsFrame.interior()) + " (" + c(Items.OBSIDIAN) + " obsidian)");
		}
		if (obsFrame.done) {
			status = "entering portal";
			BlockPos in = obsFrame.interior();
			if (p.blockPosition().distSqr(in) > 9) return near(in, 2);
			return walkInto(in);
		}
		status = "obsidian frame: " + obsFrame.stepName();
		PathingCommand cmd = obsFrame.tick(p);
		if (cmd != null) return cmd;
		if (obsFrame.failure != null) {
			log.note(igt, "obsidian frame failed: " + obsFrame.failure);
			shot(String.format("%03d-framefail", igt / 20));
			obsFrame = null;
			frameFailed = true;
			if (ruinedFit != null && !ruinedTried) { // the ruined portal failed: back to the normal stage flow (the chest loot stays)
				ruinedTried = true;
				ruinedFit = null;
				log.note(igt, "ruined portal completion failed: falling back to the bucket route");
			}
			return Crafter.pause();
		}
		return Crafter.pause();
	}

	private PathingCommand portal(LocalPlayer p) {
		if (dimension() == Level.NETHER) {
			releaseKeys();
			netherArrival = p.blockPosition();
			log.note(igt, "nether arrival " + World.pos(netherArrival) + ", overworld portal " + World.pos(cast == null ? null : cast.interior()));
			log.leftover(igt, "beds_at_nether", beds()); // guide 26.3: 5-7 wool beds reserved for the End
			advance();
			return null;
		}
		if (obsFrame != null || !frameFailed && pool == null && cast == null && (c(Items.OBSIDIAN) >= 10 || ruinedReady())) return obsidianPortal(p);
		if (pool != null) return poolPortal(p);
		if (cast == null) {
			regress(Stage.LAVA, "no cast site");
			return null;
		}
		Level level = ctx.world();
		switch (sub) {
			case C_MOLD -> {
				status = "building portal mold";
				if (cast.moldDone(level)) {
					stopDelegates();
					log.note(igt, "mold done");
					sub = C_WATER;
					castCol = 0;
					castCell = 1;
					subTicks = 0;
					return Crafter.pause();
				}
				if (subTicks % 200 == 199) {
					log.note(igt, "mold still wrong at: " + cast.moldMismatches(level));
					shot(String.format("%03d-mold", igt / 20));
				}
				// By hand first: Baritone's builder left cells unbroken, fell into a cave under the site and dug a
				// 26-block shaft instead of placing 12 cobble (seen live, 3 runs). Its builder is only the fallback.
				PathingCommand h = handMold(p, level);
				if (h != null) return h;
				if (!running || stage != Stage.PORTAL) return null;
				if (!baritone.getBuilderProcess().isActive()) {
					if (++portalAttempts > 4) {
						fail("portal mold could not be built");
						return null;
					}
					baritone.getBuilderProcess().build("speedrun-cast", cast.mold(), cast.origin());
					log.note(igt, "building mold at " + World.pos(cast.origin()) + " (attempt " + portalAttempts + ")");
				}
				return null;
			}
			case C_WATER -> {
				if (castCol >= CastLayout.COLUMNS.length) {
					sub = C_LIGHT;
					subTicks = 0;
					return Crafter.pause();
				}
				// Mold blocks knocked out while walking around (Baritone broke a frame corner, seen live): put them
				// back by hand before hanging the next curtain on them.
				// Also cells that must be open: lava meeting the curtain set cobble in the curtain spot (seen live).
				if (subTicks < 4 && moldBroken(level) || moldRepairing) {
					moldRepairing = moldBroken(level);
					if (moldRepairing) {
						PathingCommand h = handMold(p, level);
						if (h != null) return h;
						return null;
					}
					subTicks = 0;
				}
				int x = CastLayout.COLUMNS[castCol][0];
				status = "water curtain, column " + (castCol + 1) + "/4";
				// A source only: flow left over from the last column vanished once that source was scooped back, and
				// the lava poured next to nothing (seen live, column x1).
				if (level.getFluidState(cast.curtainTop(x)).isSource() && level.getFluidState(cast.curtainTop(x)).is(net.minecraft.tags.FluidTags.WATER)) {
					sub = C_BREAK;
					castCell = 1;
					subTicks = 0;
					return Crafter.pause();
				}
				if (c(Items.WATER_BUCKET) == 0) {
					if (subTicks < (cfg.bucketTarget == 1 ? 2 : 60)) return Crafter.pause(); // Baritone may be picking a bucket drop back up
					regress(Stage.WATER, "no water for the curtain");
					return null;
				}
				PathingCommand go = toStand(p, cast.curtainTop(x));
				if (go != null) return go;
				Optional<Vec3> aim = world.aimToPlaceAt(cast.curtainTop(x));
				BlockPos backing = cast.frame(x, 4);
				if (aim.isEmpty() && level.getBlockState(backing).canBeReplaced() && level.getFluidState(backing).isEmpty()) {
					// Recasting a column whose top cell was already broken: put the cobble back to click the water on.
					Inv.hold(ctx, GolemHunter.PILLAR);
					if (subTicks % 4 == 0) world.placeBlockAt(backing);
					if (subTicks > 100) return castStuck("can't restore the frame cell at " + World.pos(backing));
					return Crafter.pause();
				}
				if (aim.isEmpty()) return aimBlocked(p, cast.curtainTop(x), "can't aim water at " + World.pos(cast.curtainTop(x)));
				Inv.hold(ctx, s -> s.is(Items.WATER_BUCKET));
				world.face(aim.get());
				if (subTicks % 6 == 0 && steady(p)) world.useAt(aim.get());
				return Crafter.pause();
			}
			case C_BREAK -> {
				int[] col = CastLayout.COLUMNS[castCol];
				if (castCell >= col.length) {
					sub = C_TAKE;
					subTicks = 0;
					return Crafter.pause();
				}
				BlockPos cell = cast.frame(col[0], col[castCell]);
				status = "casting " + cellsDone() + "/10 obsidian";
				if (level.getBlockState(cell).is(Blocks.OBSIDIAN)) {
					castCell++;
					return Crafter.pause();
				}
				// Lava in hand before breaking: the curtain's water floods an open cell within 5 ticks and lava can't
				// be poured into water (seen live on the top row). Poured the tick after the break, the water flows onto
				// the lava source instead and sets it.
				if (c(Items.LAVA_BUCKET) == 0) {
					sub = C_FILL;
					subTicks = 0;
					return Crafter.pause();
				}
				PathingCommand go = toStand(p, cell);
				if (go != null) return go;
				Inv.hold(ctx, st -> st.is(Items.LAVA_BUCKET)); // breakBlock swaps to the pickaxe; swapped back next tick
				if (!world.breakBlock(cell)) return Crafter.pause();
				sub = C_POUR;
				subTicks = 0;
				lastPourTick = -100;
				return Crafter.pause();
			}
			case C_FILL -> {
				if (c(Items.LAVA_BUCKET) > 0) {
					sub = C_BREAK; // break only now, with lava in hand
					subTicks = 0;
					return Crafter.pause();
				}
				if (lavaPool == null || !isLavaSource(lavaPool)) {
					// Refill from the same pool; if it ran dry, any pool nearby that still covers the remaining cells.
					int remaining = 10 - cellsDone();
					lavaPool = world.scan(List.of(Blocks.LAVA), 256, 4).stream().filter(this::isLavaSource)
							.sorted(java.util.Comparator.comparingDouble(b -> b.distSqr(cast.base)))
							.filter(b -> b.distSqr(cast.base) < 24 * 24)
							.findFirst().orElse(null);
					if (lavaPool == null) return castStuck("pool ran dry with " + remaining + " cells left");
				}
				return fillBucket(lavaPool, "lava");
			}
			case C_POUR -> {
				int[] col = CastLayout.COLUMNS[castCol];
				BlockPos cell = cast.frame(col[0], col[castCell]);
				status = "casting " + cellsDone() + "/10 obsidian";
				if (level.getBlockState(cell).is(Blocks.OBSIDIAN)) {
					castCell++;
					sub = C_BREAK;
					subTicks = 0;
					return Crafter.pause();
				}
				if (isLavaSource(cell) && subTicks - lastPourTick < 12) return Crafter.pause(); // server's obsidian not here yet
				if (isLavaSource(cell)) {
					// Lava didn't set (curtain missing): scoop it back before it spreads.
					Optional<Vec3> back = world.aimAtSource(cell);
					Inv.hold(ctx, s -> s.is(Items.BUCKET));
					if (back.isPresent()) world.useAt(back.get());
					StringBuilder curtain = new StringBuilder();
					for (int yy = 5; yy >= -1; yy--) {
						var fs = level.getFluidState(cast.cell(col[0], yy, 2));
						curtain.append(fs.isEmpty() ? (level.getBlockState(cast.cell(col[0], yy, 2)).isAir() ? '.' : '#')
								: fs.is(net.minecraft.tags.FluidTags.WATER) ? (fs.isSource() ? 'W' : 'w') : (fs.isSource() ? 'L' : 'l'));
					}
					log.note(igt, "lava at " + World.pos(cell) + " (column x" + col[0] + " y" + col[castCell] + ") didn't turn to obsidian; curtain y5..y-1 = "
							+ curtain + ", water bucket " + c(Items.WATER_BUCKET) + ", standing " + World.pos(p.blockPosition()) + "; re-pouring the curtain");
					shot(String.format("%03d-cast", igt / 20));
					sub = C_WATER;
					return Crafter.pause();
				}
				BlockState cs = level.getBlockState(cell);
				if (!cs.canBeReplaced() && !cs.is(Blocks.OBSIDIAN)) {
					// Something set in the cell (cobble from lava meeting flowing water, or the mold block back):
					// note it and break it again (the pour retried on a filled cell for 6 s, seen live).
					log.note(igt, "cast cell " + World.pos(cell) + " holds " + cs.getBlock() + " after the pour; breaking it again");
					shot(String.format("%03d-cast", igt / 20));
					sub = C_BREAK;
					subTicks = 0;
					return Crafter.pause();
				}
				PathingCommand go = toStand(p, cell);
				if (go != null) return go;
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) return aimBlocked(p, cell, "can't aim lava at " + World.pos(cell));
				Inv.hold(ctx, s -> s.is(Items.LAVA_BUCKET));
				world.face(aim.get());
				if (subTicks <= 2 || subTicks % 6 == 0 && steady(p)) { // first tries at once: water is 5 ticks away
					world.useAt(aim.get());
					lastPourTick = subTicks;
				}
				if (subTicks > 200 && !isLavaSource(cell)) { // lava in the cell: it sets next tick, not a failure
					var fs = level.getFluidState(cell);
					log.note(igt, "lava pour not taking at " + World.pos(cell) + ": cell " + cs.getBlock() + (fs.isEmpty() ? "" : " fluid " + fs.getType())
							+ ", aim " + aim.get() + ", holding " + p.getMainHandItem().getItem() + ", standing " + World.pos(p.blockPosition()));
					shot(String.format("%03d-pour", igt / 20));
					return castStuck("lava pour not taking at " + World.pos(cell));
				}
				return Crafter.pause();
			}
			case C_TAKE -> {
				int x = CastLayout.COLUMNS[castCol][0];
				BlockPos top = cast.curtainTop(x);
				status = "taking water back";
				if (!level.getFluidState(top).isSource() || subTicks > 240) {
					if (subTicks > 240) { log.note(igt, "couldn't take curtain water back at " + World.pos(top) + " standing " + World.pos(p.blockPosition())); shot(String.format("%03d-take", igt / 20)); }
					castCol++;
					sub = C_WATER;
					subTicks = 0;
					return Crafter.pause();
				}
				PathingCommand go = toStand(p, top);
				if (go != null) return go;
				Optional<Vec3> aim = world.aimAtSource(top);
				if (aim.isEmpty()) return aimBlocked(p, top, "can't reach curtain water");
				Inv.hold(ctx, s -> s.is(Items.BUCKET));
				world.face(aim.get());
				if (subTicks % 6 == 0 && steady(p)) world.useAt(aim.get());
				return Crafter.pause();
			}
			case C_LIGHT -> {
				status = "lighting portal";
				if (level.getBlockState(cast.interior()).is(Blocks.NETHER_PORTAL)) {
					log.note(igt, "portal lit");
					sub = C_ENTER;
					subTicks = 0;
					return Crafter.pause();
				}
				if (!cast.frameDone(level)) {
					log.note(igt, "frame incomplete, recasting");
					sub = C_WATER;
					castCol = 0;
					return Crafter.pause();
				}
				if (!Inv.hold(ctx, s -> s.is(Items.FLINT_AND_STEEL))) {
					regress(Stage.FLINT, "no flint and steel");
					return null;
				}
				PathingCommand go = toStand(p, cast.interior());
				if (go != null) return go;
				Optional<Vec3> aim = world.aimToPlaceAt(cast.interior());
				if (aim.isEmpty()) return aimBlocked(p, cast.interior(), "can't reach the portal base");
				if (subTicks % 10 == 1) world.clickAt(aim.get());
				return Crafter.pause();
			}
			default -> {
				status = "entering portal";
				BlockPos in = cast.interior();
				// Fill the curtain pit in front of the opening: from it the portal floor is a 2-block climb and the bot
				// circled there for a minute (seen live).
				for (int x = 1; x <= 2; x++) {
					BlockPos pit = cast.cell(x, -1, 2);
					if (level.getBlockState(pit).canBeReplaced() && !p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(pit))) {
						if (world.inReach(pit) && world.aimToPlaceAt(pit).isPresent()) {
							Inv.hold(ctx, GolemHunter.PILLAR);
							if (subTicks % 4 == 0) world.placeBlockAt(pit);
							return Crafter.pause();
						}
					}
				}
				if (p.blockPosition().distSqr(in) > 9) return near(in, 2);
				return walkInto(in);
			}
		}
	}

	private int cellsDone() {
		int n = 0;
		for (int[] col : CastLayout.COLUMNS) for (int i = 1; i < col.length; i++) if (ctx.world().getBlockState(cast.frame(col[0], col[i])).is(Blocks.OBSIDIAN)) n++;
		return n;
	}

	/** Get onto the pillar top; null once there. */
	/**
	 * Get where {@code target} is in reach: from wherever we already are, else the stand. Walking back to the
	 * stand every step got the bot stuck 4 blocks off it, unable to path back through the curtain water (seen live).
	 */
	private PathingCommand toStand(LocalPlayer p, BlockPos target) {
		// Close enough to break it AND pour into it (aim margin 0.6 + the face is up to ~0.5 off the centre).
		if (p.getEyePosition().distanceTo(Vec3.atCenterOf(target)) <= ctx.playerController().getBlockReachDistance() - 0.8 && (p.onGround() || p.isInWater())) return null; // the curtain runs over the spots
		if (subTicks % 200 == 199) {
			log.note(igt, "cast: reaching " + World.pos(target) + " from " + World.pos(p.blockPosition()) + String.format(" (eye dist %.2f)",
					p.getEyePosition().distanceTo(Vec3.atCenterOf(target))) + ", spot " + World.pos(target.equals(spotFor) ? spot : null)
					+ ", onGround " + p.onGround() + ", pathing " + baritone.getPathingBehavior().isPathing() + ", goal " + baritone.getPathingBehavior().getGoal());
			shot(String.format("%03d-reach", igt / 20));
		}
		if (target.getY() <= cast.cell(0, 1, 0).getY()) return frontOf(target); // low cells: from the ground, not the stand
		PathingCommand go = toStand(p);
		if (go == null || subTicks > 20 * 8) return frontOf(target);
		return go;
	}

	private PathingCommand toStand(LocalPlayer p) {
		BlockPos s = cast.stand();
		if (p.blockPosition().equals(s) && p.onGround()) return null;
		return new PathingCommand(new GoalBlock(s), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	/**
	 * Still and on the ground: bucket rays are cast by the server from where it thinks we are, so pours made
	 * while still sliding missed for seconds (seen live). Faced a tick earlier too, so the rotation is synced.
	 */
	private int lastPourTick = -100;

	private boolean steady(LocalPlayer p) {
		var v = p.getDeltaMovement();
		return subTicks > 30 || p.onGround() && v.x * v.x + v.z * v.z < 0.0025; // standing in the curtain's flow never gets still (seen live)
	}

	/** In reach but no clear face to click: try the stand, then right next to it; give up after 10 s. */
	private PathingCommand aimBlocked(LocalPlayer p, BlockPos target, String why) {
		if (subTicks > 300) return castStuck(why);
		PathingCommand go = subTicks < 60 ? toStand(p) : null;
		if (go != null) return go;
		// Two blocks in front of it, past the curtain: "near the cell" put the bot in the cell or the curtain pit,
		// and the bottom cells are out of reach from the stand (seen live).
		return frontOf(target);
	}

	/**
	 * A standable spot in front of {@code target}, past the curtain: same column, else one to either side. For the
	 * x1 bottom cell "in front" is the mold's own pillar base and the bot circled it for minutes (seen live).
	 */
	private PathingCommand frontOf(BlockPos target) {
		// Search real standing spots and check the pour from each one's eye: guessed spots were solid (the pillar
		// base), in the pit, or out of reach, and the x1 bottom cell failed run after run (seen live).
		if (!target.equals(spotFor) || subTicks % 40 == 0) {
			boolean first = !target.equals(spotFor);
			spotFor = target;
			spot = null;
			Level level = ctx.world();
			LocalPlayer p = ctx.player();
			BlockPos stand = cast.stand();
			double best = Double.MAX_VALUE;
			for (BlockPos c : BlockPos.betweenClosed(target.offset(-4, -2, -4), target.offset(4, 3, 4))) {
				if (cast.inMold(c) && !c.equals(stand)) continue;
				// Water is fine (the curtain runs over the stand); lava never.
				if (!level.getBlockState(c).getCollisionShape(level, c).isEmpty() || level.getFluidState(c).is(net.minecraft.tags.FluidTags.LAVA)) continue;
				if (!level.getBlockState(c.above()).getCollisionShape(level, c.above()).isEmpty()) continue;
				if (!level.getBlockState(c.below()).isFaceSturdy(level, c.below(), Direction.UP)) continue;
				Vec3 eye = new Vec3(c.getX() + 0.5, c.getY() + 1.62, c.getZ() + 0.5);
				if (eye.distanceTo(Vec3.atCenterOf(target)) > ctx.playerController().getBlockReachDistance() - 0.8) continue;
				if (!world.canPlaceFrom(target, eye)) continue;
				// Near our own level: it chose a perch 3 up that needed pillaring to reach (seen live).
				double d = c.distSqr(p.blockPosition()) + 30.0 * Math.abs(c.getY() - cast.cell(0, 0, 0).getY()) + (c.equals(stand) ? -20 : 0);
				if (d < best) {
					best = d;
					spot = c.immutable();
				}
			}
			if (spot == null && first) log.note(igt, "no standing spot can pour into " + World.pos(target));
		}
		if (spot != null) return new PathingCommand(new GoalBlock(spot), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		return new PathingCommand(new baritone.api.pathing.goals.GoalNear(target.relative(cast.forward.getOpposite(), 2), 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private BlockPos spotFor, spot;


	private PathingCommand castStuck(String why) {
		if (subTicks < 100) return Crafter.pause();
		log.note(igt, "cast stuck: " + why + " (step " + sub + ", column " + castCol + ")");
		fail("portal cast: " + why);
		return null;
	}

	// ------------------------------------------------------------------ nether stages

	// ------------------------------------------------------------------ nether scout (guide 26.3 §0.5)

	/**
	 * Look for a bastion; a fortress seen meanwhile is only recorded (rule 2), never pathed to. E1 after the scout
	 * budget. Scouting = Baritone's explore around the arrival point, which loads chunks for the block scan.
	 */
	private PathingCommand netherScout(LocalPlayer p) {
		if (dimension() != Level.NETHER) {
			regress(Stage.PORTAL, "not in the nether");
			return null;
		}
		if (subTicks % 40 == 1) {
			world.nearest(BASTION_BLOCKS, 10, x -> true).ifPresent(b -> bastionPos = b);
			if (knownFortress == null) world.nearest(List.of(Blocks.NETHER_BRICKS), 10, x -> true).ifPresent(f -> {
				knownFortress = f;
				log.note(igt, "fortress seen at " + World.pos(f) + ": recorded, not visited (guide §0.2 rule 2)");
			});
		}
		PhaseRules.Decision d = PhaseRules.scout(bastionPos != null, knownFortress != null, phaseSec());
		if (d != null) {
			if (bastionPos != null) log.note(igt, "bastion at " + World.pos(bastionPos));
			if (d.to() == Stage.FORTRESS && knownFortress != null) fortressPos = knownFortress;
			transition(d.to(), d.reason(), d.exception());
			return null;
		}
		status = "scouting for a bastion (" + phaseSec() + "/" + PhaseRules.SCOUT_BUDGET + "s)";
		progress(phaseSec() / 10);
		if (!baritone.getExploreProcess().isActive()) {
			BlockPos a = netherArrival != null ? netherArrival : p.blockPosition();
			baritone.getExploreProcess().explore(a.getX(), a.getZ());
		}
		return null;
	}

	// ------------------------------------------------------------------ bastion (guide 26.3 §2, §4.2, §4.3)

	/**
	 * Bastion types and the per-type route policy. From speedrun routing guides (Metacor's 1.16.1 guide, an MCSR
	 * community guide) and the 26.3 guide §4.3: housing and bridge are the safe ones; treasure has the most brutes, a
	 * magma cube spawner and lava (route through the ramparts, never down into the treasure room); stables has hoglins
	 * and falls, with gold under the rampart chests. Recognised from what the bot can scan, since the exact paths are
	 * only published as videos.
	 */
	enum BastionType {
		HOUSING(16, 240, 10), BRIDGE(10, 200, 10), STABLES(6, 150, 14), TREASURE(4, 120, 16);
		final int maxDescend, budgetSec, bruteAvoid;

		BastionType(int maxDescend, int budgetSec, int bruteAvoid) {
			this.maxDescend = maxDescend;
			this.budgetSec = budgetSec;
			this.bruteAvoid = bruteAvoid;
		}
	}

	private BastionType bastionType;
	private boolean harvestDone, nuggetCraftFailed;
	private int goldPeak, minedAtBastion = -1, goldPeakLoggedAt;
	private long harvestRefIgt = -1;
	private int harvestRefGold, harvestNullTicks;
	private Vec3 harvestRefPos = Vec3.ZERO;
	private boolean walledIn;
	private final java.util.Map<BlockPos, Integer> wallTries = new java.util.HashMap<>();
	private int bastionEntryY;

	private BastionType classifyBastion(LocalPlayer p) {
		BlockPos c = bastionPos;
		boolean spawner = world.nearest(List.of(Blocks.SPAWNER), 4, b -> b.distSqr(c) < 48 * 48).isPresent();
		long hoglins = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.hoglin.Hoglin && e.blockPosition().distSqr(c) < 48 * 48).count();
		List<BlockPos> gold = world.scan(List.of(Blocks.GOLD_BLOCK), 64, 4).stream().filter(b -> b.distSqr(c) < 48 * 48).toList();
		long chalice = gold.stream().filter(g -> gold.stream().filter(h -> h.distSqr(g) <= 25).count() >= 8).count();
		BastionType t = spawner ? BastionType.TREASURE : hoglins >= 2 ? BastionType.STABLES : chalice > 0 ? BastionType.BRIDGE : BastionType.HOUSING;
		log.note(igt, "bastion type " + t + " (spawner " + spawner + ", hoglins " + hoglins + ", gold blocks " + gold.size()
				+ ", chalice " + (chalice > 0) + "): descend <= " + t.maxDescend + ", budget " + t.budgetSec + "s");
		return t;
	}

	private static final List<Block> BASTION_BLOCKS = List.of(Blocks.GILDED_BLACKSTONE, Blocks.POLISHED_BLACKSTONE_BRICKS,
			Blocks.CRACKED_POLISHED_BLACKSTONE_BRICKS, Blocks.CHISELED_POLISHED_BLACKSTONE);
	private BlockPos bastionPos;
	private int bastionCraft, pearlsAtBastion = -1, goldThrown;
	private long barterPickLogIgt = -1;
	private boolean bruteFleeing;
	private int bruteTriggers, bruteFleeTicks;
	// Walled-in barter pocket (1x1x2, roof, one 1-block window towards the piglins).
	private BlockPos pocketPos;
	private Direction pocketDir = Direction.NORTH;
	private boolean pocketBuilt, pocketDone, windowPlugged;
	private long barterIdleSince = -1;
	private final java.util.Map<BlockPos, Integer> pocketTries = new java.util.HashMap<>();

	private boolean pocketEmpty;
	private long barterHarvestLogIgt = -1, pocketBuiltIgt;

	private boolean pocketEverBuilt, pocketOpened;
	private long selfPickupLogIgt = -1000;
	private int selfPickupStreak;
	private boolean boxedIn, boxGaveUp;
	private long boxStartIgt;
	private final java.util.Map<BlockPos, Integer> boxTries = new java.util.HashMap<>();

	/** Wall in 1x1x2 with a roof (E4's cells) while a Brute is near and there is no barter pocket; null if nothing to do. */
	/** Solid, dry floor under f and no more than a 6-block drop on any of the 4 sides (a box on a ledge fell 38 blocks into lava, seen live). */
	private boolean solidFooting(BlockPos f) {
		var below = ctx.world().getBlockState(f.below());
		return !below.canBeReplaced() && below.getFluidState().isEmpty(); // the 4-side drop scan refused most bastion floors (stairs, ledges)
	}

	private PathingCommand emergencyBox(LocalPlayer p, Entity brute) {
		if (!boxedIn && !solidFooting(p.blockPosition())) return null; // no floor / ledge: the caller runs instead
		if (!boxedIn) {
			boxedIn = true;
			boxStartIgt = igt;
			log.note(igt, String.format("brute at %.1f, no pocket: boxing in", brute.distanceTo(p)));
		}
		// A Hoglin hitting through a corner / unfinished wall: hit it back (entity attacks need no line of sight). Walls stay shut.
		Optional<Entity> hog = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.hoglin.Hoglin h && h.isAlive() && e.distanceTo(p) < 2.5)
				.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
		if (hog.isPresent()) {
			if (shielding) shieldDown();
			int wpn = Inv.bestWeapon(p.getInventory());
			if (wpn >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, wpn));
			world.face(hog.get().position().add(0, hog.get().getBbHeight() * 0.5, 0));
			status = "boxed in, hitting a hoglin";
			if (p.getAttackStrengthScale(0.0f) >= 0.9f) {
				ctx.minecraft().gameMode.attack(p, hog.get());
				p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
			}
			return Crafter.pause();
		}
		BlockPos f = p.blockPosition();
		// The wall facing the Brute goes up first (w4 died with the west side still open: the Brute stood in the gap, which then
		// could not be filled), feet cell before head cell; the roof last.
		List<BlockPos> boxCells = new java.util.ArrayList<>(List.of(f.north(), f.south(), f.east(), f.west(), f.above().north(), f.above().south(),
				f.above().east(), f.above().west()));
		Vec3 bp = brute.position();
		boxCells.sort(java.util.Comparator.comparingDouble((BlockPos c) -> Vec3.atCenterOf(c).distanceToSqr(bp.x, c.getY() + 0.5, bp.z) + (c.getY() > f.getY() ? 0.5 : 0)));
		boxCells.add(f.above(2));
		for (BlockPos c : boxCells) {
			if (!ctx.world().getBlockState(c).canBeReplaced() || world.aimToPlaceAt(c).isEmpty()) continue;
			if (boxTries.merge(c, 1, Integer::sum) > 10) continue;
			if (!Inv.hold(ctx, GolemHunter.PILLAR)) break;
			world.placeBlockAt(c);
			status = "boxing in against a piglin brute";
			return Crafter.pause();
		}
		status = "boxed in, waiting out a piglin brute";
		if (brute.distanceTo(p) < 4.0 && p.getOffhandItem().is(Items.SHIELD) && !eating) {
			world.face(brute.position());
			if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
			ctx.minecraft().options.keyUse.setDown(true);
			shielding = true;
		}
		return Crafter.pause();
	}
	private int bruteTicksAtPocket, bruteTriggersAtPocket;
	private long pocketNoPiglinSince = -1, stallExemptSince = -1, boxReleasedIgt = -1000;

	// ------------------------------------------------------------------ piglin pit (speedrun barter): trap piglins in a 1x1x2 hole, bulk-barter, collect

	enum PitState { IDLE, DIG, LURE, BARTER, COLLECT }
	private PitState pitState = PitState.IDLE;
	private BlockPos pitPos, pitPos2, pitStand, pitLure;
	private boolean pitLandLogged;
	private long pitLastBaitIgt = -1, pitFirstTrappedIgt = -1;
	private int pitAttempts, pitSpotFails, pitBait, pitGravel, pitTrappedLogged;
	private boolean pitFailed, pitGravelDone;
	private long pitStateIgt, pitLastThrowIgt, pitEmptySince = -1;

	private void pitReset() {
		pitState = PitState.IDLE;
		pitPos = pitPos2 = pitStand = pitLure = null;
		pitLandLogged = false;
		pitLastBaitIgt = -1;
		pitFirstTrappedIgt = -1;
		pitUnequipped = pitAggroDone = false;
		pitAttempts = pitSpotFails = pitBait = pitGravel = pitTrappedLogged = 0;
		pitFailed = pitGravelDone = false;
		pitStateIgt = pitLastThrowIgt = 0;
		pitEmptySince = -1;
	}

	private boolean pitSolid(BlockPos b) {
		var st = ctx.world().getBlockState(b);
		return !st.isAir() && st.getFluidState().isEmpty() && !st.getCollisionShape(ctx.world(), b).isEmpty();
	}

	private boolean pitBreakable(BlockPos b) {
		return pitSolid(b) && ctx.world().getBlockState(b).getDestroySpeed(ctx.world(), b) >= 0;
	}

	private boolean pitAir(BlockPos b) {
		return ctx.world().getBlockState(b).isAir();
	}

	private List<net.minecraft.world.entity.monster.piglin.Piglin> adultPiglins(LocalPlayer p, double r) {
		List<net.minecraft.world.entity.monster.piglin.Piglin> out = new java.util.ArrayList<>();
		ctx.entitiesStream().forEach(e -> {
			if (e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
					&& q.isAlive() && !q.isBaby() && e.distanceTo(p) < r) out.add(q);
		});
		out.sort(java.util.Comparator.comparingDouble(q -> q.distanceToSqr(p)));
		return out;
	}

	/** Adult piglins standing in the pit hole. */
	private List<net.minecraft.world.entity.monster.piglin.Piglin> pitTrapped(LocalPlayer p) {
		List<net.minecraft.world.entity.monster.piglin.Piglin> out = new java.util.ArrayList<>();
		if (pitPos == null) return out;
		for (var q : adultPiglins(p, 40)) {
			if (inPit(q.getX(), q.getZ()) && q.getY() <= pitPos.getY() + 0.1) out.add(q);
		}
		return out;
	}

	/** The 2x1 hole: horizontally within 1.2 of either upper cell's centre. */
	private boolean inPit(double x, double z) {
		for (BlockPos b : new BlockPos[]{pitPos, pitPos2}) {
			if (b != null && Math.hypot(x - (b.getX() + 0.5), z - (b.getZ() + 0.5)) < 1.2) return true;
		}
		return false;
	}

	/** Midpoint of the two upper cells: where bait is aimed. */
	private Vec3 pitCenter() {
		Vec3 a = Vec3.atCenterOf(pitPos);
		if (pitPos2 == null) return a;
		Vec3 b = Vec3.atCenterOf(pitPos2);
		return new Vec3((a.x + b.x) / 2, a.y, (a.z + b.z) / 2);
	}

	private boolean pitOpen() {
		return pitAir(pitPos) && pitAir(pitPos.below()) && (pitPos2 == null || pitAir(pitPos2) && pitAir(pitPos2.below()));
	}

	private long pitIngots() {
		if (pitPos == null) return 0;
		return ctx.entitiesStream().filter(e -> e instanceof ItemEntity ie && ie.isAlive() && ie.getItem().is(Items.GOLD_INGOT)
				&& inPit(e.getX(), e.getZ()) && e.getY() <= pitPos.getY() + 1.0).count();
	}

	/** Pick a pit spot 6-12 blocks from the nearest piglin: solid ground 2 deep, no lava / Brute near, a stand cell and a lure cell on the far side. */
	private boolean pickPit(LocalPlayer p, List<net.minecraft.world.entity.monster.piglin.Piglin> pgs) {
		// Centre of the cluster: the nearest piglin plus up to 2 more within 8 of it (a lone piglin is its own cluster).
		var first = pgs.get(0);
		List<net.minecraft.world.entity.monster.piglin.Piglin> cluster = new java.util.ArrayList<>();
		for (var q : pgs) if (cluster.size() < 3 && q.distanceTo(first) <= 8) cluster.add(q);
		double cx = 0, cy = 0, cz = 0;
		for (var q : cluster) {
			cx += q.getX() / cluster.size();
			cy += q.getY() / cluster.size();
			cz += q.getZ() / cluster.size();
		}
		final Vec3 pg = new Vec3(cx, cy, cz);
		BlockPos c0 = BlockPos.containing(cx, cy, cz);
		BlockPos best = null, bestStand = null, bestLure = null;
		double bestScore = Double.MAX_VALUE;
		List<Direction> hs = List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST);
		BlockPos best2 = null;
		for (int dx = -7; dx <= 7; dx++) for (int dz = -7; dz <= 7; dz++) {
			double h = Math.hypot(dx, dz);
			if (h < 3 || h > 7) continue; // 3-7 blocks from the piglin cluster
			for (int y = c0.getY() + 3; y >= c0.getY() - 4; y--) {
				BlockPos pos = new BlockPos(c0.getX() + dx, y, c0.getZ() + dz);
				if (!pitBreakable(pos) || !pitAir(pos.above()) || !pitAir(pos.above(2))) continue; // first floor from above only
				if (!pitBreakable(pos.below()) || !pitSolid(pos.below(2)) || lavaAround(pos, 3)) break;
				if (ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute b && b.isAlive() && b.blockPosition().distSqr(pos) < 100)) break;
				// stand / lure side: away from the piglin
				double ax = pos.getX() - pg.x, az = pos.getZ() - pg.z;
				List<Direction> order = new java.util.ArrayList<>(hs);
				order.sort(java.util.Comparator.comparingDouble(d -> -(d.getStepX() * ax + d.getStepZ() * az)));
				for (Direction d : order) {
					BlockPos st = pos.relative(d);
					if (!pitSolid(st) || !pitAir(st.above()) || !pitAir(st.above(2))) continue;
					// 1x1x2 again: the 2x1x2 footprint found no spot in uneven bastion terrain (w1, w2)
					boolean walls = true;
					for (Direction h2 : hs) walls &= pitSolid(pos.below().relative(h2));
					if (!walls) continue;
					BlockPos pos2 = null;
					BlockPos lure = null;
					for (int k = 3; k >= 2 && lure == null; k--) for (int oy : new int[]{0, 1, -1}) {
						BlockPos cell = pos.relative(d, k).offset(0, oy, 0);
						if (pitSolid(cell) && pitAir(cell.above()) && pitAir(cell.above(2))) {
							lure = cell.above();
							break;
						}
					}
					if (lure == null) continue;
					double score = p.blockPosition().distSqr(pos);
					if (score < bestScore) {
						bestScore = score;
						best = pos;
						best2 = pos2;
						bestStand = st;
						bestLure = lure;
					}
					break;
				}
				break;
			}
		}
		if (best == null) return false;
		pitPos = best;
		pitPos2 = best2;
		pitStand = bestStand;
		pitLure = bestLure;
		return true;
	}

	private void pitAbandon(String why) {
		pitAttempts++;
		log.note(igt, "barter pit: abandoned (" + why + "), attempt " + pitAttempts);
		pitState = PitState.IDLE;
		pitPos = pitPos2 = pitStand = pitLure = null;
		pitBait = 0;
		pitFirstTrappedIgt = -1;
		pitAggroDone = false;
		pitRequip(ctx.player(), "pit abandoned");
		if (pitAttempts >= 2) {
			pitFailed = true;
			log.note(igt, "barter pit: failed twice, falling back to pocket / open bartering");
		}
	}

	/** From the rim: look at the bottom of the hole, so a dropped ingot falls straight in. */
	private void pitAimDown(LocalPlayer p) {
		world.face(Vec3.atCenterOf(pitPos.below()).add(0, -0.3, 0));
	}

	private boolean pitUnequipped, pitAggroDone;
	private long pitUnequipIgt;

	private static boolean isGoldArmor(ItemStack s) {
		return s.is(Items.GOLDEN_HELMET) || s.is(Items.GOLDEN_CHESTPLATE) || s.is(Items.GOLDEN_LEGGINGS) || s.is(Items.GOLDEN_BOOTS);
	}

	/** Shift-click the first worn gold armour piece into the bag (piglins then see an ungilded player and turn on us). */
	private void pitUnequip(LocalPlayer p) {
		var slots = new net.minecraft.world.entity.EquipmentSlot[]{net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST,
				net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET};
		// Only unequip when we hold gold armour in no more than... the worn piece itself is all we have: that is the point.
		for (int i = 0; i < slots.length; i++) {
			if (isGoldArmor(p.getItemBySlot(slots[i])) && p.containerMenu == p.inventoryMenu) {
				Inv.click(ctx, p.inventoryMenu, 5 + i, 0, ContainerInput.QUICK_MOVE);
				pitUnequipped = true;
				pitUnequipIgt = igt;
				log.note(igt, "barter pit: gold armour off for 1.5 s (aggro lure), " + adultPiglins(p, 16).size() + " piglins within 16");
				return;
			}
		}
	}

	/** Shift-click the stashed gold armour back onto the body. */
	private void pitRequip(LocalPlayer p, String why) {
		if (!pitUnequipped) return;
		if (p.containerMenu != p.inventoryMenu) return;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			if (isGoldArmor(p.getInventory().getItem(i))) {
				Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, i), 0, ContainerInput.QUICK_MOVE);
				break;
			}
		}
		pitUnequipped = false;
		log.note(igt, "barter pit: gold armour back on (" + why + ")");
	}

	/** Aim a dropped item (drop speed 0.3 + 0.1 up, gravity 0.04, drag 0.98) so it crosses the floor plane over the pit centre. */
	private void pitAim(LocalPlayer p) {
		Vec3 eye = p.getEyePosition();
		Vec3 c = pitCenter();
		double dx = c.x - p.getX(), dz = c.z - p.getZ();
		double dist = Math.max(0.5, Math.hypot(dx, dz));
		double planeY = pitPos.getY() + 1.0;
		double bestA = 0, bestErr = 1e9;
		for (int deg = -30; deg <= 45; deg += 3) {
			double a = Math.toRadians(deg), x = 0, y = eye.y - 0.3, vh = 0.3 * Math.cos(a), vy = 0.3 * Math.sin(a) + 0.1, cross = -1;
			for (int t = 0; t < 80; t++) {
				double ny = y + vy;
				if (ny <= planeY) {
					cross = x + vh * (y - planeY) / Math.max(1e-6, y - ny);
					break;
				}
				x += vh;
				y = ny;
				vy = (vy - 0.04) * 0.98;
				vh *= 0.98;
			}
			if (cross < 0) continue;
			double err = Math.abs(cross - dist);
			if (err < bestErr) {
				bestErr = err;
				bestA = a;
			}
		}
		Vec3 dir = new Vec3(dx / dist * Math.cos(bestA), Math.sin(bestA), dz / dist * Math.cos(bestA));
		world.face(eye.add(dir.scale(10)));
	}

	private boolean pitThrow(LocalPlayer p) {
		int idx = Inv.find(p.getInventory(), st -> st.is(Items.GOLD_INGOT));
		if (idx < 0 || p.containerMenu != p.inventoryMenu) return false;
		Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, idx), 0, ContainerInput.THROW);
		goldThrown++;
		pitLastThrowIgt = igt;
		return true;
	}

	/** One tick of the pit state machine; null when it has nothing to do (the pocket / open bartering code runs instead). */
	private static final boolean PIT_ENABLED = false; // off for the Brute / chest / gold-mining tests: pocket and open bartering only

	private PathingCommand pitStep(LocalPlayer p) {
		if (!PIT_ENABLED || pitFailed) return null;
		int gold = c(Items.GOLD_INGOT);
		if (pitState == PitState.IDLE) {
			var pgs = adultPiglins(p, 24);
			if (gold <= 0 || pgs.isEmpty()) return null;
			if (!pickPit(p, pgs)) {
				if (++pitSpotFails >= 3) {
					pitFailed = true;
					log.note(igt, "barter pit: no suitable spot near the piglins, falling back to pocket / open bartering");
				}
				return null;
			}
			pitSpotFails = 0;
			pitState = PitState.DIG;
			pitStateIgt = igt;
			log.note(igt, "barter pit: spot at " + World.pos(pitPos) + " (" + pgs.size() + " piglins near, nearest " + String.format("%.1f", pgs.get(0).distanceTo(p)) + "), digging");
		}
		status += ", barter pit " + pitState.name().toLowerCase();
		if (pitState == PitState.DIG) {
			if (igt - pitStateIgt > 40 * 20) {
				pitAbandon("dig timeout");
				return null;
			}
			BlockPos feet = pitStand.above();
			if (!p.blockPosition().equals(feet)) return new PathingCommand(new GoalBlock(feet), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			if (pitSolid(pitPos)) {
				world.breakBlock(pitPos);
				return Crafter.pause();
			}
			if (pitPos2 != null && pitSolid(pitPos2)) {
				world.breakBlock(pitPos2);
				return Crafter.pause();
			}
			if (pitSolid(pitPos.below())) {
				world.breakBlock(pitPos.below());
				return Crafter.pause();
			}
			if (pitPos2 != null && pitSolid(pitPos2.below())) {
				world.breakBlock(pitPos2.below());
				return Crafter.pause();
			}
			log.note(igt, "barter pit dug at " + World.pos(pitPos) + " (1x1x2)");
			pitAggroDone = false;
			pitState = PitState.LURE;
			pitStateIgt = igt;
			pitBait = 0;
			return Crafter.pause();
		}
		if (pitState == PitState.LURE || pitState == PitState.BARTER) {
			if (!pitOpen()) { // refilled / never opened
				pitAbandon("pit blocked");
				return null;
			}
			var trapped = pitTrapped(p);
			BlockPos rimFeet = pitStand.above();
			// Drops go in straight down from the rim (a thrown ingot overshot the pit by 1.2 blocks); everything else happens 2-3 blocks back at pitLure.
			boolean atRimJob = gold > 0 && (pitState == PitState.BARTER || pitBait < 1);
			BlockPos target = atRimJob ? rimFeet : pitLure;
			if (!p.blockPosition().equals(target)) return new PathingCommand(new GoalBlock(target), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			if (atRimJob) pitAimDown(p);
			// A piglin that got past the hole to within 2.5 blocks of us: gold armour back on at once, an ingot at its feet to distract it.
			if (!atRimJob) {
				for (var q : adultPiglins(p, 2.5)) {
					if (trapped.contains(q)) continue;
					pitRequip(p, "piglin " + String.format("%.1f", q.distanceTo(p)) + " blocks away, past the pit");
					if (gold > 0 && igt - pitLastThrowIgt >= 20) {
						world.face(q.position().add(0, 0.2, 0));
						pitThrow(p);
					}
					return Crafter.pause();
				}
			}
			if (pitState == PitState.LURE) {
				double waited = (igt - pitStateIgt) / 20.0;
				if (pitBait < 1 && gold > 0 && igt - pitLastThrowIgt >= 12 && pitThrow(p)) {
					pitBait++;
					pitLastBaitIgt = igt;
					pitLandLogged = false;
				}
				// Neutral piglins won't walk into a 2-deep drop: 3 s after the bait with nobody in, take the gold piece off for 1.5 s so they rush us across the hole.
				if (pitUnequipped) {
					if (!trapped.isEmpty() || igt - pitUnequipIgt >= 30) pitRequip(p, trapped.isEmpty() ? "1.5 s up" : trapped.size() + " trapped");
				} else if (!pitAggroDone && trapped.isEmpty() && pitBait >= 1 && igt - pitLastBaitIgt >= 3 * 20 && !adultPiglins(p, 16).isEmpty()) {
					pitAggroDone = true;
					pitUnequip(p);
				}
				// 15 ticks after the bait left the hand: did it land in the pit? (once per attempt, only when none is in there)
				if (!pitLandLogged && pitLastBaitIgt >= 0 && igt - pitLastBaitIgt >= 15 && pitIngots() == 0) {
					pitLandLogged = true;
					Vec3 pc = pitCenter();
					Optional<ItemEntity> ing = world.droppedItem(st -> st.is(Items.GOLD_INGOT), 16);
					double aimDist = Math.hypot(pc.x - p.getX(), pc.z - p.getZ());
					log.note(igt, ing.isPresent()
							? String.format("barter pit: bait landed %.1f blocks from the pit centre (y %+.1f vs floor), we are %.1f away: %s", Math.hypot(ing.get().getX() - pc.x, ing.get().getZ() - pc.z),
									ing.get().getY() - (pitPos.getY() + 1), aimDist, Math.hypot(ing.get().getX() - p.getX(), ing.get().getZ() - p.getZ()) < aimDist ? "short" : "long")
							: "barter pit: bait not found 15 ticks after the throw (picked up, or lost)");
				}
				// First piglin in: wait up to 6 s for more; the whole lure gives up after 14 s (12 s + the aggro step) with nobody in.
				if (!trapped.isEmpty() && pitFirstTrappedIgt < 0) pitFirstTrappedIgt = igt;
				if (trapped.size() >= 2 || !trapped.isEmpty() && igt - pitFirstTrappedIgt >= 6 * 20) {
					pitRequip(p, "bulk barter");
					pitState = PitState.BARTER;
					pitStateIgt = igt;
					pitEmptySince = -1;
					log.note(igt, "barter pit: " + trapped.size() + " piglins trapped, bulk bartering " + gold + " gold");
				} else if (waited >= 14) {
					pitAbandon("no piglin fell in within 14 s");
					return null;
				}
				return Crafter.pause();
			}
			// BARTER: trapped piglins, rapid throws; once the gold is gone, wait for the last trades to finish
			if (gold > 0) {
				if (trapped.isEmpty()) {
					if (pitEmptySince < 0) pitEmptySince = igt;
					if (igt - pitEmptySince > 6 * 20) {
						log.note(igt, "barter pit: no piglins left in the pit, collecting");
						pitState = PitState.COLLECT;
						pitStateIgt = igt;
						pitGravel = 0;
						pitGravelDone = false;
					}
				} else pitEmptySince = -1;
				if (!trapped.isEmpty() && igt - pitLastThrowIgt >= 6 && pitIngots() < Math.max(2, trapped.size() * 2L)) pitThrow(p);
				return Crafter.pause();
			}
			boolean admiring = trapped.stream().anyMatch(q -> q.getOffhandItem().is(Items.GOLD_INGOT));
			long since = igt - pitLastThrowIgt;
			if (since >= 18 * 20 || since >= 7 * 20 && !admiring) {
				log.note(igt, "barter pit: gold thrown (" + goldThrown + "), " + tradesSeen + " accepted, " + lootDropsSeen + " loot drops, collecting");
				pitState = PitState.COLLECT;
				pitStateIgt = igt;
				pitGravel = 0;
				pitGravelDone = false;
			}
			return Crafter.pause();
		}
		// COLLECT: gravel on the trapped piglins when we have it, then sweep the loot from the rim
		if (igt - pitStateIgt > 30 * 20) {
			pitFinishCollect();
			return null;
		}
		BlockPos rim = pitStand.above();
		var trapped = pitTrapped(p);
		boolean haveGravel = Inv.count(p.getInventory(), st -> st.is(Items.GRAVEL)) >= 2;
		if (haveGravel && !trapped.isEmpty() && !pitGravelDone) {
			if (!p.blockPosition().equals(rim)) return new PathingCommand(new GoalBlock(rim), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			if (pitGravel == 0) log.note(igt, "barter pit: placing gravel to suffocate " + trapped.size() + " piglins");
			BlockPos gcell = pitAir(pitPos) ? pitPos : pitPos2 != null && pitAir(pitPos2) ? pitPos2 : null;
			if (gcell != null && world.aimToPlaceAt(gcell).isPresent() && Inv.hold(ctx, st -> st.is(Items.GRAVEL))) {
				world.placeBlockAt(gcell);
				pitGravel++;
				return Crafter.pause();
			}
			if (!pitAir(pitPos) || pitGravel >= 2) {
				pitGravelDone = true;
			}
			return Crafter.pause();
		}
		Optional<ItemEntity> loot = world.droppedItem(SpeedrunProcess::barterLoot, 8).filter(i -> Math.hypot(i.getX() - pitPos.getX() - 0.5, i.getZ() - pitPos.getZ() - 0.5) < 8);
		if (loot.isPresent()) {
			status += ", sweeping barter loot";
			return goTo(loot.get().blockPosition());
		}
		if (haveGravel && !trapped.isEmpty() && igt - pitStateIgt < 8 * 20) return Crafter.pause(); // let the gravel fall and push the loot up
		pitFinishCollect();
		return null;
	}

	private void pitFinishCollect() {
		log.note(igt, "barter pit: done, " + tradesSeen + " accepted, " + lootDropsSeen + " loot drops, " + c(Items.ENDER_PEARL) + " pearls");
		boolean reuse = c(Items.GOLD_INGOT) > 0 && pitPos != null && pitOpen();
		pitFirstTrappedIgt = -1;
		pitAggroDone = false;
		pitRequip(ctx.player(), "pit done");
		if (reuse) {
			pitState = PitState.LURE;
			pitStateIgt = igt;
			pitBait = 0;
		} else {
			pitState = PitState.IDLE;
			pitPos = pitPos2 = pitStand = pitLure = null;
		}
	}

	private final java.util.Set<Integer> lootSeen = new java.util.HashSet<>();
	private final java.util.Map<Integer, Boolean> admiring = new java.util.HashMap<>();
	private int tradesSeen, lootDropsSeen;

	/** Tells RNG from broken throws: counts piglins that accepted an ingot (gold in the off-hand) and barter loot items that dropped (logged once each). */
	private void trackBarter(LocalPlayer p) {
		for (Entity e : (Iterable<Entity>) ctx.entitiesStream()::iterator) {
			if (e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute pb && pb.isAlive() && pb.isPassenger() && boatedBrutes.add(pb.getId())) {
				log.note(igt, String.format("brute %d is riding a boat at %.1f blocks: ignored from now on", pb.getId(), pb.distanceTo(p)));
			}
			if (e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute) && q.isAlive()) {
				boolean now = q.getOffhandItem().is(Items.GOLD_INGOT);
				if (now && !admiring.getOrDefault(q.getId(), false)) {
					tradesSeen++;
					log.note(igt, "barter: piglin " + q.getId() + " took an ingot at " + String.format("%.1f", q.distanceTo(p)) + " (" + tradesSeen + " accepted, " + goldThrown + " thrown)");
				}
				admiring.put(q.getId(), now);
			} else if (e instanceof ItemEntity ie && ie.isAlive() && e.distanceTo(p) < 16 && barterLoot(ie.getItem()) && !ie.getItem().is(Items.GOLD_BLOCK)
					&& lootSeen.add(ie.getId())) {
				lootDropsSeen++;
				log.note(igt, "barter loot dropped: " + BuiltInRegistries.ITEM.getKey(ie.getItem().getItem()).getPath() + " x" + ie.getItem().getCount() + " at "
						+ String.format("%.1f", e.distanceTo(p)) + " (" + lootDropsSeen + " drops, " + tradesSeen + " accepted)");
			}
		}
	}

	/** A live Brute that actually threatens us: within 16, and either within 8 or in line of sight (not one 16 blocks away behind walls). */
	private boolean bruteThreat(Entity e, LocalPlayer p) {
		if (!(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute b) || !b.isAlive()) return false;
		double d = e.distanceTo(p);
		if (b.isPassenger()) return d < 2.5; // riding our boat: harmless unless we walk right up to it
		return d < 10 && world.canSeeEntity(e) || d < 3; // > 10 blocks or behind walls: ignored (they aborted every chest approach)
	}

	private boolean goldBlockOk(BlockPos b, int minY, boolean strict) {
		return goldBlockReason(b, minY, strict) == null;
	}

	// ---- Brute neutralisation: boat under its feet (it boards and is stuck), else a lava bucket at its feet
	private int brutePlanTries, brutePlanFails;
	/** igt when a boat spawned and we wait for the Brute to board it (-1 = not waiting); boatGaveUp = boat did not work, use lava. */
	private long boatWatchIgt = -1;
	private boolean boatGaveUp;
	private long brutePlanSince = -1, brutePlanAimIgt = -100, brutePlanUseIgt = -100, lavaPlacedIgt = -1;
	private BlockPos lavaPlacedAt;
	private int lavaScoopTries;
	private final java.util.Set<Integer> boatedBrutes = new java.util.HashSet<>();

	private boolean haveBoat(LocalPlayer p) {
		return Inv.count(p.getInventory(), s -> s.is(net.minecraft.tags.ItemTags.BOATS)) > 0;
	}

	/** Lava fallback: poured on the floor just ahead of the Brute when there is no boat or it did not board within 2 s. */
	private static final boolean LAVA_PLAN_ENABLED = true;

	private boolean haveLava(LocalPlayer p) {
		return LAVA_PLAN_ENABLED && Inv.count(p.getInventory(), Items.LAVA_BUCKET) > 0;
	}

	/** Null = no plan (no tool, out of tries, no line of sight, or it never came into range): the evasion code runs instead. */
	private PathingCommand brutePlan(LocalPlayer p, Entity brute) {
		if (stage != Stage.BASTION) return null;
		if (boatWatchIgt >= 0) { // a boat spawned: did the Brute board it within 2 s?
			if (brute.isPassenger()) {
				log.note(igt, "brute plan: Brute boarded the boat after " + (igt - boatWatchIgt) + " ticks");
				boatWatchIgt = -1;
			} else if (igt - boatWatchIgt >= 40) {
				log.note(igt, String.format("brute plan: Brute did not board within 2 s (%.1f away), falling back to lava", brute.distanceTo(p)));
				boatWatchIgt = -1;
				boatGaveUp = true;
			}
		}
		if (brute.isPassenger()) return null;
		boolean boat = haveBoat(p) && !boatGaveUp, lava = haveLava(p);
		// Verify the last placement a few ticks after it (boat entity spawned / lava block there) and say what happened.
		if (planCheckIgt >= 0 && igt - planCheckIgt >= 4) {
			planCheckIgt = -1;
			if (planWasBoat) {
				Optional<Entity> b = ctx.entitiesStream().filter(e -> BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath().endsWith("boat")
						&& e.position().distanceTo(planHit) < 3).findFirst();
				if (b.isPresent() && !brute.isPassenger()) boatWatchIgt = igt;
				log.note(igt, b.isPresent() ? String.format("brute plan: boat entity spawned at %.1f,%.1f,%.1f, brute %.1f blocks from it, riding %b", b.get().getX(), b.get().getY(), b.get().getZ(),
						brute.distanceTo(b.get()), brute.isPassenger()) : "brute plan: FAILED, no boat entity near " + planHit + " (useItemOn returned " + planResult + ")");
			} else {
				boolean lv = ctx.world().getBlockState(planFloor.above()).is(Blocks.LAVA);
				log.note(igt, lv ? "brute plan: lava block confirmed at " + World.pos(planFloor.above()) : "brute plan: FAILED, no lava at " + World.pos(planFloor.above()) + " (useItemOn returned " + planResult + ")");
			}
		}
		if (boatWatchIgt >= 0 || igt < brutePlanRetreatUntil) { // keep moving away so the brute has to run through the boat to reach us
			status = "retreating from the brute plan";
			return new PathingCommand(new GoalRunAway(boatWatchIgt >= 0 ? 6 : 4, brute.blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		if (!(boat || lava) || brutePlanTries >= 4 || !world.canSeeEntity(brute)) return null;
		double d = brute.distanceTo(p);
		if (d > 8.5) return null;
		boolean useBoat = boat && brutePlanTries < 2;
		if (!useBoat && !lava) return null;
		if (useBoat && d > 7.0) return null; // boat goes down as soon as the brute is within 7 so it is on the floor before melee range
		// Boat: 2.5-3.5 ahead of us on the line to the Brute (its hitbox must not overlap the boat's 1.375 box, or the use fails).
		// Lava: 3.5-4.5 ahead so the flow has room before it reaches us (poured at 2-3 ahead it ran to the bot and killed it).
		Vec3 dir = brute.position().subtract(p.position()).multiply(1, 0, 1);
		if (dir.lengthSqr() < 0.01) return null;
		dir = dir.normalize();
		double ahead = useBoat ? Math.max(2.5, Math.min(3.5, d - 3.0)) : Math.max(3.5, Math.min(4.5, d - 1.0));
		if (useBoat && d < 3.7 || !useBoat && d < 4.5) return null; // brute too close for a clean placement: evasion / box-in instead
		BlockPos floor = null;
		BlockPos col = BlockPos.containing(p.getX() + dir.x * ahead, p.getY(), p.getZ() + dir.z * ahead);
		for (int y = p.getBlockY(); y >= p.getBlockY() - 3 && floor == null; y--) {
			BlockPos b = new BlockPos(col.getX(), y, col.getZ());
			if (pitSolid(b) && pitAir(b.above())) floor = b;
		}
		if (floor == null) {
			if (igt - brutePlanUseIgt > 40) {
				brutePlanUseIgt = igt;
				log.note(igt, "brute plan: no solid floor block " + String.format("%.1f", ahead) + " ahead at " + World.pos(col) + ", cannot place");
			}
			return null;
		}
		Vec3 hit = new Vec3(floor.getX() + 0.5, floor.getY() + 1.0, floor.getZ() + 0.5); // centre of the top face
		Inv.hold(ctx, useBoat ? (s -> s.is(net.minecraft.tags.ItemTags.BOATS)) : (s -> s.is(Items.LAVA_BUCKET)));
		world.face(hit);
		if (igt - brutePlanAimIgt > 4) { // first tick: aim only (the server sees last tick's rotation)
			brutePlanAimIgt = igt;
			status = "aiming at the floor ahead";
			return Crafter.pause();
		}
		if (igt - brutePlanUseIgt >= 25) {
			// The right item must be in the main hand already (Inv.hold takes a tick to select / sync): otherwise wait, don't waste the try.
			java.util.function.Predicate<ItemStack> want = useBoat ? (s -> s.is(net.minecraft.tags.ItemTags.BOATS)) : (s -> s.is(Items.LAVA_BUCKET));
			if (!want.test(p.getMainHandItem())) {
				Inv.hold(ctx, want);
				if (igt % 20 == 0) log.note(igt, "brute plan: main hand holds " + BuiltInRegistries.ITEM.getKey(p.getMainHandItem().getItem()).getPath() + ", not the " + (useBoat ? "boat" : "lava bucket") + " yet, waiting");
				return Crafter.pause();
			}
			world.face(hit); // yaw / pitch set to the aimed vector right before the click
			// Boats and buckets act through Item.use (a ray from the eyes), not Item.useOn: useItemOn returned Pass for both.
			var r = ctx.minecraft().gameMode.useItem(p, InteractionHand.MAIN_HAND);
			log.note(igt, String.format("brute plan: held %s, yaw %.1f pitch %.1f, aim %s, eye %s, useItem -> %s",
					BuiltInRegistries.ITEM.getKey(p.getMainHandItem().getItem()).getPath(), p.getYRot(), p.getXRot(), hit, p.getEyePosition(), r));
			if (!(r instanceof net.minecraft.world.InteractionResult.Success)) {
				// Rejected (boat box overlaps a block/entity, ray missed): not a real try. Retry in 10 ticks from a fresh spot; 3 in a row -> next tool.
				brutePlanFails++;
				brutePlanUseIgt = igt - 15;
				String near = ctx.entitiesStream().filter(e -> e != p && e.position().distanceTo(hit) < 2.0)
						.map(e -> BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath() + String.format("@%.1f", e.position().distanceTo(hit))).collect(java.util.stream.Collectors.joining(","));
				log.note(igt, String.format("brute plan: %s rejected (%s) at floor %s, %.1f ahead, brute %.1f away, entities within 2 of the aim: [%s] (fail %d/3)",
						useBoat ? "boat" : "lava bucket", r, World.pos(floor), ahead, d, near, brutePlanFails));
				if (brutePlanFails >= 3) {
					brutePlanFails = 0;
					if (useBoat) boatGaveUp = true; else brutePlanTries = 4;
				}
				return Crafter.pause();
			}
			brutePlanFails = 0;
			p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
			brutePlanUseIgt = igt;
			brutePlanTries++;
			planCheckIgt = igt;
			planWasBoat = useBoat;
			planHit = hit;
			planFloor = floor;
			planResult = String.valueOf(r);
			log.note(igt, String.format("brute at %.1f (hp %.0f): %s on the floor at %s, %.1f ahead (try %d, useItemOn -> %s)", d, p.getHealth(), useBoat ? "oak boat" : "lava bucket",
					World.pos(floor), ahead, brutePlanTries, r));
			if (!useBoat) {
				lavaPlacedAt = floor.above();
				lavaPlacedIgt = igt;
			}
			brutePlanRetreatUntil = igt + 30;
		}
		status = useBoat ? "boating the brute" : "lava in the brute's path";
		return Crafter.pause();
	}

	private BlockPos lavaHole;

	/**
	 * Lava that cannot reach us: break a floor block 2-3 ahead (the hole's walls and floor are solid, the top is open and flush with the
	 * ground), then pour the lava into that hole by clicking the far wall's face. A source in a closed 1x1 hole does not spread.
	 * Poured onto the open floor it flowed to the bot and killed it (sandbox run).
	 */
	private PathingCommand lavaHolePlan(LocalPlayer p, Entity brute, double d) {
		Vec3 dir = brute.position().subtract(p.position()).multiply(1, 0, 1);
		if (dir.lengthSqr() < 0.01) return null;
		dir = dir.normalize();
		if (lavaHole == null) {
			double ahead = Math.max(2.0, Math.min(3.0, d - 2.0));
			BlockPos col = BlockPos.containing(p.getX() + dir.x * ahead, p.getY(), p.getZ() + dir.z * ahead);
			for (int y = p.getBlockY(); y >= p.getBlockY() - 3 && lavaHole == null; y--) {
				BlockPos b = new BlockPos(col.getX(), y, col.getZ());
				Direction away = Direction.getApproximateNearest(dir.x, 0, dir.z);
				if (pitSolid(b) && pitAir(b.above()) && pitSolid(b.below()) && pitSolid(b.relative(away)) && !lavaAround(b, 1)) lavaHole = b;
			}
			if (lavaHole == null) {
				if (igt - brutePlanUseIgt > 40) {
					brutePlanUseIgt = igt;
					log.note(igt, "brute plan: no closed floor spot " + String.format("%.1f", ahead) + " ahead for a lava hole at " + World.pos(col));
				}
				return null;
			}
			log.note(igt, "brute plan: digging a lava hole at " + World.pos(lavaHole) + String.format(" (%.1f ahead, brute %.1f away)", Math.hypot(lavaHole.getX() + 0.5 - p.getX(), lavaHole.getZ() + 0.5 - p.getZ()), d));
		}
		if (pitSolid(lavaHole)) {
			status = "digging a lava hole";
			world.breakBlock(lavaHole);
			return Crafter.pause();
		}
		if (!pitSolid(lavaHole.below())) { // opened into something: not a closed hole
			lavaHole = null;
			return null;
		}
		Direction toward = Direction.getApproximateNearest(lavaHole.getX() + 0.5 - p.getX(), 0, lavaHole.getZ() + 0.5 - p.getZ());
		BlockPos far = lavaHole.relative(toward);
		if (!pitSolid(far)) {
			lavaHole = null;
			return null;
		}
		Vec3 hit = Vec3.atCenterOf(far).add(-toward.getStepX() * 0.5, 0, -toward.getStepZ() * 0.5); // the far wall's face that looks at us
		java.util.function.Predicate<ItemStack> want = s -> s.is(Items.LAVA_BUCKET);
		if (!want.test(p.getMainHandItem())) {
			Inv.hold(ctx, want);
			return Crafter.pause();
		}
		world.face(hit);
		if (igt - brutePlanAimIgt > 4) {
			brutePlanAimIgt = igt;
			status = "aiming into the lava hole";
			return Crafter.pause();
		}
		if (igt - brutePlanUseIgt >= 25) {
			var r = ctx.minecraft().gameMode.useItem(p, InteractionHand.MAIN_HAND);
			p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
			brutePlanUseIgt = igt;
			brutePlanTries++;
			planCheckIgt = igt;
			planWasBoat = false;
			planHit = hit;
			planFloor = lavaHole.below(); // the check looks at planFloor.above() = the hole
			planResult = String.valueOf(r);
			lavaPlacedAt = lavaHole;
			lavaPlacedIgt = igt;
			log.note(igt, String.format("brute at %.1f (hp %.0f): lava poured into the hole at %s via the far wall face %s, yaw %.1f pitch %.1f (try %d, useItem -> %s)", d, p.getHealth(),
					World.pos(lavaHole), hit, p.getYRot(), p.getXRot(), brutePlanTries, r));
			lavaHole = null;
			brutePlanRetreatUntil = igt + 30;
		}
		status = "lava hole";
		return Crafter.pause();
	}

	private long planCheckIgt = -1, brutePlanRetreatUntil = -1;
	private boolean planWasBoat;
	private Vec3 planHit = Vec3.ZERO;
	private BlockPos planFloor = BlockPos.ZERO;
	private String planResult = "";

	/** Scoop the lava back up once it has burnt the Brute for 2 s, if it is close and no Brute is near; else leave it. */
	private PathingCommand lavaScoop(LocalPlayer p) {
		if (lavaPlacedAt == null) return null;
		if (igt - lavaPlacedIgt > 15 * 20 || !ctx.world().getBlockState(lavaPlacedAt).is(Blocks.LAVA)) {
			lavaPlacedAt = null;
			return null;
		}
		if (igt - lavaPlacedIgt < 40) return null;
		if (ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute b && b.isAlive() && !b.isPassenger() && e.distanceTo(p) < 5)) return null;
		if (Vec3.atCenterOf(lavaPlacedAt).distanceTo(p.getEyePosition()) > 4.3) return null;
		Inv.hold(ctx, s -> s.is(Items.BUCKET));
		world.face(Vec3.atCenterOf(lavaPlacedAt));
		if (igt % 5 == 0) {
			var r = ctx.minecraft().gameMode.useItem(p, InteractionHand.MAIN_HAND);
			// Bounded: the bot sat 25 s on a scoop that never took (spam, no progress): 4 tries, then the lava stays.
			log.note(igt, "lava bucket: scoop try " + (++lavaScoopTries) + ", held " + BuiltInRegistries.ITEM.getKey(p.getMainHandItem().getItem()).getPath() + ", useItem -> " + r
					+ ", block now " + ctx.world().getBlockState(lavaPlacedAt).getBlock().getName().getString());
			if (lavaScoopTries >= 4) {
				lavaPlacedAt = null;
				lavaScoopTries = 0;
				return null;
			}
		}
		status = "scooping the lava back up";
		return Crafter.pause();
	}

	/** Why a gold block is not mined (null = fine): lets the log say what rejects the blocks instead of guessing. */
	private String goldBlockReason(BlockPos b, int minY, boolean strict) {
		if (ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute pb && pb.isAlive() && !pb.isPassenger()
				&& pb.blockPosition().distSqr(b) < 100)) return "a Brute within 10"; // a Brute guards this block
		// Absolute floor above the lava sea (a run died at y 27 harvesting); TREASURE also stays out of the magma-cube room below it.
		if (b.getY() < 34) return "below y 34 (lava sea)";
		if (bastionType == BastionType.TREASURE && b.getY() < bastionEntryY - 6) return "TREASURE more than 6 below the entry height";
		if (lavaAround(b, 2)) return "lava / fire within 2";
		if (!strict || bastionType == null) return null;
		boolean ok = switch (bastionType) {
			case HOUSING, TREASURE -> b.getY() <= bastionEntryY - 2;
			case STABLES -> bastionPos == null || Math.hypot(b.getX() - bastionPos.getX(), b.getZ() - bastionPos.getZ()) >= 8;
			case BRIDGE -> true;
		};
		return ok ? null : "type route (" + bastionType + ")";
	}

	private long goldRejectLogIgt = -1000;

	/** Once per 15 s: how many gold blocks are in range and the reasons the rest are rejected. */
	private void logGoldRejects(LocalPlayer p, int minY, boolean strict) {
		if (igt - goldRejectLogIgt < 15 * 20) return;
		goldRejectLogIgt = igt;
		java.util.Map<String, Integer> why = new java.util.TreeMap<>();
		int total = 0;
		for (BlockPos b : world.scan(List.of(Blocks.GOLD_BLOCK), 256, 4)) {
			if (b.distSqr(p.blockPosition()) > 48 * 48) continue;
			total++;
			String r = goldBlockReason(b, minY, strict);
			why.merge(r == null ? "OK" : r, 1, Integer::sum);
		}
		log.note(igt, "gold blocks in range: " + total + " " + why + " (harvestDone " + harvestDone + ", lootDone " + lootDone + ")");
	}

	/** Lava, fire or magma within r blocks of c (a pocket next to fire burnt the bot for 30 s, seen live). */
	private boolean lavaAround(BlockPos c, int r) {
		for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) for (int dy = -2; dy <= 1; dy++) {
			var st = ctx.world().getBlockState(c.offset(dx, dy, dz));
			if (st.is(Blocks.LAVA) || st.is(Blocks.FIRE) || st.is(Blocks.SOUL_FIRE) || st.is(Blocks.MAGMA_BLOCK)) return true;
		}
		return false;
	}

	/** Heuristic check of the straight line a -> b (every 2 blocks, 1 block around): Baritone avoids lava itself, but fleeing through it killed a run. */
	private boolean lavaOnLine(BlockPos a, BlockPos b) {
		double len = Math.sqrt(a.distSqr(b));
		for (double t = 0; t <= len; t += 2) {
			double f = len == 0 ? 0 : t / len;
			BlockPos s = new BlockPos((int) Math.round(a.getX() + (b.getX() - a.getX()) * f), (int) Math.round(a.getY() + (b.getY() - a.getY()) * f),
					(int) Math.round(a.getZ() + (b.getZ() - a.getZ()) * f));
			if (lavaAround(s, 1)) return true;
		}
		return false;
	}

	/**
	 * Barter from inside a walled-in pocket: 4 sides at feet and head plus a roof, except one feet-level window towards
	 * the piglins (1 block high: a Brute can't walk in, and the window is plugged when one gets within 3.5).
	 * Null = not applicable (fall back to open-room bartering).
	 */
	private PathingCommand pocketStep(LocalPlayer p, Optional<net.minecraft.world.entity.monster.piglin.Piglin> piglin) {
		boolean near = piglin.isPresent() && piglin.get().distanceTo(p) <= 16;
		if (pocketPos == null) {
			if (!near) return null;
			if (piglin.get().distanceTo(p) > 6) return near(piglin.get().blockPosition(), 4);
			if (!p.onGround() || throwaway() < 8 || lavaAround(p.blockPosition(), 3)) return null;
			// Window direction: the horizontal side nearest the piglin whose eye-height cells 1..3 out are open (a window cut into a
			// bastion wall made every throw drop back at our feet: the ingot never left pickup range, seen live).
			Vec3 d = piglin.get().position().subtract(p.position());
			Direction first = Direction.getApproximateNearest(d.x, 0, d.z), pick = null;
			List<Direction> order = new java.util.ArrayList<>(List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST));
			order.sort(java.util.Comparator.comparingDouble(dd -> -(dd.getStepX() * d.x + dd.getStepZ() * d.z)));
			for (Direction dd : order) {
				BlockPos eye = p.blockPosition().above();
				boolean open = true;
				for (int i = 1; i <= 3; i++) open &= ctx.world().getBlockState(eye.relative(dd, i)).canBeReplaced();
				open &= ctx.world().getBlockState(p.blockPosition().relative(dd)).canBeReplaced() || ctx.world().getBlockState(p.blockPosition().relative(dd)).isSolid();
				if (open) {
					pick = dd;
					break;
				}
			}
			if (pick == null) return null; // boxed-in terrain: no throwing lane here
			pocketPos = p.blockPosition();
			pocketDir = pick;
			if (pick != first) log.note(igt, "barter pocket: window " + pick + " instead of " + first + " (blocked lane)");
			pocketBuilt = windowPlugged = false;
			pocketTries.clear();
			barterIdleSince = -1;
			log.note(igt, "barter pocket at " + World.pos(pocketPos) + ", window " + pocketDir + ", piglin at " + String.format("%.1f", piglin.get().distanceTo(p)));
		}
		if (!near) {
			if (barterIdleSince < 0) barterIdleSince = igt;
			if (igt - barterIdleSince > 20 * 20) {
				pocketDone = true;
				log.note(igt, "barter pocket: no piglin for 20 s, back to open bartering");
				return null;
			}
		} else barterIdleSince = -1;
		status += ", barter pocket";
		boolean bruteNear = windowPlugged || ctx.entitiesStream().anyMatch(e -> bruteThreat(e, p)); // a plugged window never counts towards the abandon timer
		// No neutral adult piglin within 12 in front of the window for 12 s while we hold gold: go to the piglins instead of waiting out 25 s.
		if (pocketBuilt && c(Items.GOLD_INGOT) > 0 && !bruteNear) {
			boolean any = ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
					&& q.isAlive() && !q.isBaby() && q.getTarget() == null && e.distanceTo(p) < 12
					&& q.position().subtract(p.position()).horizontal().normalize().dot(new Vec3(pocketDir.getStepX(), 0, pocketDir.getStepZ())) > 0.5);
			if (any) pocketNoPiglinSince = -1;
			else if (pocketNoPiglinSince < 0) pocketNoPiglinSince = igt;
			else if (igt - pocketNoPiglinSince > 12 * 20) {
				pocketDone = true;
				pocketNoPiglinSince = -1;
				log.note(igt, "barter pocket: no neutral piglin in front for 12 s, going to the piglins (" + goldThrown + " thrown)");
				return null;
			}
		} else pocketNoPiglinSince = -1;
		// Stalled (no piglin in front of the window, ingot never picked up): stop pocketing, go back to open bartering.
		if (pocketBuilt && !bruteNear && igt - Math.max(lastThrowIgt, pocketBuiltIgt) > 25 * 20) {
			pocketDone = true;
			log.note(igt, "barter pocket: no throw for 25 s, giving up the pocket (" + goldThrown + " thrown)");
			return null;
		}
		// Barter loot lying within 5 blocks of the pocket: step out through the (opened) window, fetch it, come back.
		if (pocketBuilt && !bruteNear && !windowPlugged) {
			Optional<ItemEntity> loot = world.droppedItem(SpeedrunProcess::barterLoot, 5).filter(i -> i.blockPosition().distSqr(pocketPos) <= 36 && i.distanceTo(p) > 1.2);
			if (loot.isPresent()) {
				BlockPos top = pocketPos.relative(pocketDir);
				if (p.blockPosition().equals(pocketPos) && !ctx.world().getBlockState(top).canBeReplaced()) {
					world.breakBlock(top); // the window is 1 high: a player doesn't fit, open the foot cell below it for the trip
					pocketOpened = true;
					return Crafter.pause();
				}
				status += ", fetching " + BuiltInRegistries.ITEM.getKey(loot.get().getItem().getItem()).getPath();
				return goTo(loot.get().blockPosition());
			}
		}
		if (!p.blockPosition().equals(pocketPos)) {
			if (p.blockPosition().distSqr(pocketPos) > 30 * 30) {
				pocketDone = true;
				return null;
			}
			return new PathingCommand(new GoalBlock(pocketPos), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		BlockPos w = pocketPos.above().relative(pocketDir); // the eye-height window
		if (windowPlugged) {
			if (ctx.world().getBlockState(w).canBeReplaced()) windowPlugged = false;
			else {
				boolean brute = ctx.entitiesStream().anyMatch(e -> bruteThreat(e, p));
				if (!brute) world.breakBlock(w);
				return Crafter.pause();
			}
		}
		// Fire that ignited inside or at the window: punch it out.
		for (BlockPos f : List.of(pocketPos, pocketPos.above(), w)) {
			var fs = ctx.world().getBlockState(f);
			if (fs.is(Blocks.FIRE) || fs.is(Blocks.SOUL_FIRE)) {
				status += ", punching fire";
				world.breakBlock(f);
				return Crafter.pause();
			}
		}
		if (pocketBuilt && pocketOpened && ctx.world().getBlockState(pocketPos.relative(pocketDir)).canBeReplaced()) {
			pocketBuilt = pocketOpened = false; // reopened for a trip: close again
		}
		if (!pocketBuilt) {
			List<BlockPos> cells = new java.util.ArrayList<>();
			// The window is at head/eye height: a throw leaves the eye, so a wall block there made the ingot drop back at our feet
			// (self-pickup loop, seen live). Feet level is walled all round, so no Brute can walk in.
			for (Direction d : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) cells.add(pocketPos.relative(d));
			for (Direction d : List.of(Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST)) if (d != pocketDir) cells.add(pocketPos.above().relative(d));
			cells.add(pocketPos.above(2));
			for (BlockPos c : cells) {
				if (!ctx.world().getBlockState(c).canBeReplaced() || world.aimToPlaceAt(c).isEmpty()) continue;
				if (pocketTries.merge(c, 1, Integer::sum) > 10) continue;
				if (!Inv.hold(ctx, GolemHunter.PILLAR)) break;
				world.placeBlockAt(c);
				status += ", walling in";
				return Crafter.pause();
			}
			if (!pocketBuilt) pocketBuiltIgt = igt;
			if (!pocketEverBuilt) {
				pocketEverBuilt = true;
				bruteTicksAtPocket = bruteFleeTicks;
				bruteTriggersAtPocket = bruteTriggers;
			}
			pocketBuilt = true;
			log.note(igt, "barter pocket built at " + World.pos(pocketPos) + " (" + throwaway() + " blocks left)");
		}
		// Our own ingot lying within pickup range (<= 1.5) of us: the throw did not clear the window (log, once per 10 s).
		if (igt - lastThrowIgt > 20 && world.droppedItem(st -> st.is(Items.GOLD_INGOT), 1.5).isPresent() && igt - selfPickupLogIgt > 200) {
			selfPickupStreak = igt - selfPickupLogIgt < 600 ? selfPickupStreak + 1 : 1;
			selfPickupLogIgt = igt;
			log.note(igt, "barter pocket: thrown ingot still within 1.5 blocks (window frame?) x" + selfPickupStreak);
			if (selfPickupStreak >= 2) { // the lane is blocked: abandon this pocket, barter in the open next to a piglin
				pocketDone = true;
				log.note(igt, "barter pocket: abandoned (window lane blocked), open bartering");
				return null;
			}
		}
		// Throw through the window in a burst (one ingot per ~15 ticks) while at most 3 of our ingots lie out there.
		long floorIngots = ctx.entitiesStream().filter(e -> e instanceof ItemEntity ie && ie.isAlive() && ie.getItem().is(Items.GOLD_INGOT) && e.distanceTo(p) <= 8
				&& ie.tickCount < 8 * 20).count(); // an ingot nobody took in 8 s is dead stock: w2 sat 40 s with 23 gold because one lay on the floor
		// Only towards idle adult piglins (one not already admiring gold), and never more of our ingots on the floor than idle piglins.
		long nearPiglins = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
				&& q.isAlive() && !q.isBaby() && e.distanceTo(p) < 12 // admiring ones count too: one queued ingot per piglin starts the next trade the moment this one ends
				// only piglins in front of the window can pick our ingots up: w3 threw 50 ingots at a lane nobody stood in (0 trades, 0 drops)
				&& q.getTarget() == null // neutral: an angry piglin doesn't barter
				&& q.position().subtract(p.position()).horizontal().normalize().dot(new Vec3(pocketDir.getStepX(), 0, pocketDir.getStepZ())) > 0.5).count();
		boolean ingotOnFloor = floorIngots >= Math.max(1, nearPiglins);
		// Aim every tick (the server only sees the rotation from the previous tick's packet), level with the eye: the ingot spawns
		// inside the open window cell and flies straight out of it.
		{
			BlockPos out = pocketPos.relative(pocketDir, 4);
			world.face(new Vec3(out.getX() + 0.5, p.getEyeY() - 0.05, out.getZ() + 0.5));
		}
		if (!windowPlugged && igt - lastThrowIgt >= 15 && nearPiglins >= 1 && !ingotOnFloor
				&& ctx.world().getBlockState(w).canBeReplaced()) {
			int idx = Inv.find(p.getInventory(), st -> st.is(Items.GOLD_INGOT));
			if (idx >= 0 && p.containerMenu == p.inventoryMenu) {
				Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, idx), 0, ContainerInput.THROW);
				if (goldThrown == 0) log.note(igt, "bartering started (" + c(Items.GOLD_INGOT) + " gold)");
				goldThrown++;
				lastThrowIgt = igt;
			}
		}
		return Crafter.pause();
	}
	private long lastBruteTriggerIgt = -1000;
	private long lastThrowIgt;
	private boolean goldBootsFailed;

	private boolean wearingGold(LocalPlayer p) {
		for (var slot : new net.minecraft.world.entity.EquipmentSlot[]{net.minecraft.world.entity.EquipmentSlot.HEAD,
				net.minecraft.world.entity.EquipmentSlot.CHEST, net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET}) {
			var it = p.getItemBySlot(slot);
			if (it.is(Items.GOLDEN_HELMET) || it.is(Items.GOLDEN_CHESTPLATE) || it.is(Items.GOLDEN_LEGGINGS) || it.is(Items.GOLDEN_BOOTS)) return true;
		}
		return false;
	}

	/** Barter loot worth picking up: pearls (the 26.3 bottleneck), fire res, obsidian, string, fire charges, ... */
	private static boolean barterLoot(ItemStack s) {
		return s.is(Items.ENDER_PEARL) || s.is(Items.POTION) || s.is(Items.SPLASH_POTION) || s.is(Items.OBSIDIAN) || s.is(Items.CRYING_OBSIDIAN)
				|| s.is(Items.STRING) || s.is(Items.FIRE_CHARGE) || s.is(Items.GOLD_BLOCK) || s.is(Items.GOLDEN_BOOTS)
				|| s.is(Items.GOLDEN_HELMET) || s.is(Items.IRON_NUGGET) || s.is(Items.LEATHER) || s.is(Items.QUARTZ) || s.is(Items.SOUL_SAND)
				|| s.is(Items.MAGMA_CREAM) || s.is(Items.SPECTRAL_ARROW);
	}

	/**
	 * Bastion first, like the guide's run plan: gold (chests, gold blocks), one gold armour piece so piglins stay
	 * neutral, then throw gold to piglins one ingot at a time and collect pearls / fire resistance / obsidian / string.
	 * Budgeted: when it runs out, on to the fortress with what we have (a fallback, not a retry).
	 */
	private PathingCommand bastion(LocalPlayer p) {
		if (dimension() != Level.NETHER) {
			regress(Stage.PORTAL, "not in the nether");
			return null;
		}
		if (pearlsAtBastion < 0) pearlsAtBastion = c(Items.ENDER_PEARL);
		int pearls = c(Items.ENDER_PEARL);
		status = "bastion: " + pearls + " pearls, " + c(Items.GOLD_INGOT) + " gold";
		trackBarter(p);
		if (minedAtBastion < 0) minedAtBastion = dryMiner.mined;
		// Gold farmed so far in ingot equivalents (what we hold + what we already threw).
		int goldAcquired = c(Items.GOLD_INGOT) + 9 * c(Items.GOLD_BLOCK) + c(Items.GOLD_NUGGET) / 9 + goldThrown;
		if (goldAcquired > goldPeak) goldPeak = goldAcquired;
		if (goldPeak >= goldPeakLoggedAt + 12) {
			goldPeakLoggedAt = goldPeak;
			log.note(igt, "gold: " + goldPeak + " ingot-equivalents acquired so far (" + lootChests + " chests looted, " + (dryMiner.mined - minedAtBastion) + " blocks mined)");
		}
		if (bastionPos == null) world.nearest(BASTION_BLOCKS, 10, x -> true).ifPresent(b -> bastionPos = b);
		if (bastionPos == null) { // only via E1-return with a bastion we can no longer see: scout again
			transition(Stage.NETHER_SCOUT, "bastion lost from view", "recover");
			return null;
		}
		if (bastionType == null && p.blockPosition().distSqr(bastionPos) < 32 * 32) {
			bastionType = classifyBastion(p);
			bastionEntryY = p.getBlockY();
		}
		int minY = bastionType == null ? Integer.MIN_VALUE : bastionEntryY - bastionType.maxDescend;
		// Per-type avoid list: HOUSING/TREASURE go for the low gold (not the open upper walkways), STABLES for the wall-side gold (not the
		// open central ramp); when none of that exists, any gold block within the descent limit will do.
		boolean strictGold = world.nearest(List.of(Blocks.GOLD_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48 && goldBlockOk(b, minY, true)).isPresent();
		java.util.function.Predicate<BlockPos> goldOk = b -> goldBlockOk(b, minY, strictGold);
		boolean goldSources = !lootDone || world.nearest(List.of(Blocks.GOLD_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48 && goldOk.test(b)).isPresent();
		// The type's budget is tighter than the phase budget for the dangerous types.
		int sec = bastionType != null && phaseSec() >= bastionType.budgetSec ? PhaseRules.BASTION_BUDGET : phaseSec();
		// Never leave "out of gold" while there is still something to farm: w1 exited at 0:15 with 0 gold and 19 gold blocks about.
		boolean goldNear = world.nearest(List.of(Blocks.GOLD_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48 && goldOk.test(b)).isPresent();
		if (!harvestDone) logGoldRejects(p, minY, strictGold);
		if (lootDone && !harvestDone && !goldNear && lootDoneIgt >= 0 && igt - lootDoneIgt > 10 * 20) {
			harvestDone = true;
			log.note(igt, "bastion: no safe gold block left to mine 10 s after looting (" + lootChests + " chests looted)");
		}
		PhaseRules.Decision d = PhaseRules.bastion(c(Items.GOLD_INGOT) > 0, goldSources || !harvestDone && !(lootDone && !goldNear && lootDoneIgt >= 0 && igt - lootDoneIgt > 10 * 20), wearingGold(p), sec);
		// Piglins still trading: after the last throw wait >= 9 s, and while any piglin within 10 still admires gold (<= 25 s), sweeping loot.
		boolean barterWait = goldThrown > 0 && c(Items.GOLD_INGOT) == 0 && (igt - lastThrowIgt < 9 * 20 || igt - lastThrowIgt < 25 * 20
				&& ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
						&& q.isAlive() && e.distanceTo(p) < 10 && q.getOffhandItem().is(Items.GOLD_INGOT)));
		if (pocketPos != null && !pocketDone && c(Items.GOLD_INGOT) == 0 && !barterWait) { // out of gold: leave the pocket and pick the drops up
			pocketDone = true;
			pocketEmpty = true;
		}
		// Gold mined meanwhile: a fresh pocket (the old walls stay where they are).
		if (pocketDone && pocketEmpty && c(Items.GOLD_INGOT) >= 18) {
			pocketPos = null;
			pocketBuilt = pocketDone = pocketEmpty = windowPlugged = false;
			log.note(igt, "barter pocket: " + c(Items.GOLD_INGOT) + " gold again, relocating");
		}
		// Barter drops still lying around after the last throw: collect them before leaving (<= 20 s).
		boolean pitBusy = !pitFailed && pitState != PitState.IDLE && sec < PhaseRules.BASTION_BUDGET + 30; // a pit in progress is finished, within a grace of 30 s
		boolean dropPending = d != null && (pitBusy || goldThrown > 0 && (barterWait || world.droppedItem(SpeedrunProcess::barterLoot, 10).isPresent() && igt - lastThrowIgt < 20 * 20));
		if (barterWait && pocketPos != null && !pocketDone) { // stay in the pocket while the piglins finish trading; pocketStep sweeps the loot
			status += ", waiting for barters";
			PathingCommand pc = pocketStep(p, ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin pg && pg.isAlive() && !pg.isBaby()
					&& !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute) && e.distanceTo(p) < 24)
					.map(e -> (net.minecraft.world.entity.monster.piglin.Piglin) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p))));
			if (pc != null) return pc;
		}
		if (barterWait && pocketPos == null && world.droppedItem(SpeedrunProcess::barterLoot, 10).isEmpty()) return Crafter.pause(); // open barter: let them finish
		if (d != null && !dropPending) {
			pocketPos = null;
			pocketBuilt = pocketDone = windowPlugged = false;
			log.note(igt, "bastion done: +" + (pearls - pearlsAtBastion) + " pearls from " + goldThrown + " gold thrown (" + tradesSeen + " accepted, " + lootDropsSeen + " loot drops; farmed: " + lootChests + " chests, "
					+ (dryMiner.mined - Math.max(0, minedAtBastion)) + " gold blocks mined, peak " + goldPeak + " ingots), fire res " + fireRes()
					+ ", wearing gold " + wearingGold(p));
			log.leftover(igt, "pearls_from_barter", pearls - pearlsAtBastion);
			transition(d.to(), d.reason(), d.exception());
			return null;
		}
		progress(pearls * 100 + c(Items.GOLD_INGOT));
		stopDelegatesIfExploring();
		// Brutes are always hostile (guide §4.3): don't melee them in the open; keep away (farther in the dangerous types).
		Optional<Entity> brute = ctx.entitiesStream().filter(e -> bruteThreat(e, p)).findFirst(); // in sight within 10 (or < 3), not boated: through-wall Brutes aborted every approach
		if (brute.isPresent()) {
			status += ", keeping away from a brute";
			return fighter.flee(brute.get(), 20);
		}
		// A running piglin pit (dig / lure / bulk barter / collect) owns the bot until it is done, gold or no gold.
		if (!pitFailed && pitState != PitState.IDLE) {
			PathingCommand pc = pitStep(p);
			if (pc != null) return pc;
		}
		// Barter drops first (they despawn and piglins pick some back up).
		Optional<ItemEntity> drop = world.droppedItem(SpeedrunProcess::barterLoot, 10);
		if (drop.isPresent() && !(pocketBuilt && !pocketDone)) {
			status += ", collecting barter";
			if (drop.get().distanceTo(p) < 2.5 && barterPickLogIgt != igt / 20) {
				barterPickLogIgt = igt / 20;
				log.note(igt, "barter drop near: " + BuiltInRegistries.ITEM.getKey(drop.get().getItem().getItem()).getPath() + "x" + drop.get().getItem().getCount());
			}
			return goTo(drop.get().blockPosition());
		}
		// 1. Gold armour piece before anything that piglins see.
		if (!wearingGold(p) && !goldBootsFailed) {
			if (bastionCraft == 1 || c(Items.GOLD_INGOT) >= 4 || c(Items.GOLD_BLOCK) > 0) {
				if (bastionCraft == 0) {
					crafter.request(c(Items.GOLD_INGOT) >= 4 ? new Crafter.Goal[]{new Crafter.Goal(Crafter.GOLD_BOOTS, 1)}
							: new Crafter.Goal[]{new Crafter.Goal(Crafter.GOLD_INGOTS, c(Items.GOLD_INGOT) + 9), new Crafter.Goal(Crafter.GOLD_BOOTS, 1)});
					bastionCraft = 1;
				}
				status += ", crafting gold boots";
				PathingCommand cmd = crafter.tick();
				if (cmd != null) return cmd;
				bastionCraft = 0;
				if (crafter.failure() != null) {
					goldBootsFailed = true; // once: no retry loop (e.g. no table or wood in the nether)
					log.note(igt, "gold boots failed (" + crafter.failure() + "): bartering without gold armour, piglins may turn");
				}
				return Crafter.pause(); // the armour code puts them on
			}
		} else if (c(Items.GOLD_BLOCK) > 0 && bastionCraft == 0) {
			crafter.request(new Crafter.Goal(Crafter.GOLD_INGOTS, c(Items.GOLD_INGOT) + 9 * c(Items.GOLD_BLOCK)));
			bastionCraft = 2;
		} else if (c(Items.GOLD_NUGGET) >= 9 && bastionCraft == 0 && !nuggetCraftFailed) {
			crafter.request(new Crafter.Goal(Crafter.GOLD_INGOTS_FROM_NUGGETS, c(Items.GOLD_INGOT) + c(Items.GOLD_NUGGET) / 9));
			bastionCraft = 3;
		}
		if (bastionCraft == 2) {
			status += ", gold blocks to ingots";
			PathingCommand cmd = crafter.tick();
			if (cmd != null) return cmd;
			bastionCraft = 0;
		}
		if (bastionCraft == 3) {
			status += ", gold nuggets to ingots";
			PathingCommand cmd = crafter.tick();
			if (cmd != null) return cmd;
			if (crafter.failure() != null) {
				nuggetCraftFailed = true;
				log.note(igt, "gold nuggets: crafting failed (" + crafter.failure() + "), keeping them");
			}
			bastionCraft = 0;
		}
		// 2. Barter: one ingot every 2 s towards an adult piglin within 3 blocks (each barter takes ~6 s per piglin).
		// Harvest first: with few ingots, no pocket yet and gold blocks in reach, stock up (a block is 9 ingots) before bartering.
		// Loot & Gold pass (rampart chests, then gold blocks) until 48 gold, nothing left to loot or mine, or < 75 s remain to barter what we hold.
		boolean goldBlocksNear = !harvestDone && world.nearest(List.of(Blocks.GOLD_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48 && goldOk.test(b)).isPresent();
		boolean harvestFirst = (pocketPos == null || pocketDone) && pitState == PitState.IDLE && c(Items.GOLD_INGOT) + 9 * c(Items.GOLD_BLOCK) < 48
				&& !(bastionType != null && bastionType.budgetSec - phaseSec() < 75) && (!lootDone || goldBlocksNear);
		if (harvestFirst && barterHarvestLogIgt < 0) {
			barterHarvestLogIgt = igt;
			log.note(igt, "bastion: harvesting gold blocks before bartering (" + c(Items.GOLD_INGOT) + " ingots)");
		}
		if (!harvestFirst && (wearingGold(p) || goldBootsFailed) && c(Items.GOLD_INGOT) > 0 && !pitFailed) {
			PathingCommand pc = pitStep(p); // starts a pit when piglins are within 24; null otherwise (approach / pocket code below)
			if (pc != null) return pc;
		}
		if (!harvestFirst && (wearingGold(p) || goldBootsFailed) && c(Items.GOLD_INGOT) > 0) {
			Optional<net.minecraft.world.entity.monster.piglin.Piglin> piglin = ctx.entitiesStream()
					.filter(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin pg && pg.isAlive() && !pg.isBaby() && e.distanceTo(p) < 48)
					.map(e -> (net.minecraft.world.entity.monster.piglin.Piglin) e)
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
			if (!pocketDone) {
				PathingCommand pc = pocketStep(p, piglin);
				if (pc != null) return pc;
			}
			if (piglin.isPresent()) {
				var pg = piglin.get();
				status += ", bartering";
				// Stand 3.0-4.5 blocks away: closer than ~2.5 our own pickup box vacuums the ingot back (w4: 56 thrown, 11 accepted).
				double pd = pg.distanceTo(p);
				if (pd > 4.5) return new PathingCommand(new GoalNear(pg.blockPosition(), 4), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				if (pd < 2.9) {
					Vec3 away = p.position().subtract(pg.position()).multiply(1, 0, 1);
					away = away.lengthSqr() < 0.01 ? new Vec3(1, 0, 0) : away.normalize();
					Vec3 spot = pg.position().add(away.scale(3.7));
					status += ", backing off to throw";
					return new PathingCommand(new GoalNear(BlockPos.containing(spot.x, p.getY(), spot.z), 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
				// ~7 s per throw (a piglin takes ~6 s to barter) and never while our own ingot lies in front of us.
				boolean ingotOnFloor = world.droppedItem(st -> st.is(Items.GOLD_INGOT), 1.5).isPresent();
				long floorIngots = ctx.entitiesStream().filter(e -> e instanceof ItemEntity ie && ie.isAlive() && ie.getItem().is(Items.GOLD_INGOT) && e.distanceTo(p) <= 8
				&& ie.tickCount < 8 * 20).count(); // an ingot nobody took in 8 s is dead stock: w2 sat 40 s with 23 gold because one lay on the floor
				long idlePiglins = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.monster.piglin.Piglin q && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
						&& q.isAlive() && !q.isBaby() && e.distanceTo(p) < 8 && q.getTarget() == null).count(); // neutral adults, admiring or not
				if (floorIngots >= Math.max(1, idlePiglins) || idlePiglins == 0) ingotOnFloor = true;
				world.face(pg.position().add(0, 0.8, 0)); // every tick: the server sees last tick's rotation, and torso height lands the ingot at the piglin
				if (igt - lastThrowIgt >= 20 && !ingotOnFloor) {
					int idx = Inv.find(p.getInventory(), st -> st.is(Items.GOLD_INGOT));
					if (idx >= 0 && p.containerMenu == p.inventoryMenu) {
						Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, idx), 0, ContainerInput.THROW); // throws one
						if (goldThrown == 0) log.note(igt, "bartering started (" + c(Items.GOLD_INGOT) + " gold)");
						goldThrown++;
						lastThrowIgt = igt;
					}
				}
				return Crafter.pause();
			}
		}
		// 3. More gold: bastion chests (the loot code takes gold, pearls, armour), then gold blocks. Only once there:
		// started 166 blocks out, it found no chest in range and marked looting done (seen live).
		if (p.blockPosition().distSqr(bastionPos) > 40 * 40) return near(bastionPos, 4);
		if (harvestFirst && !lootDone) { // rampart chests first (gold, pearls, obsidian, gravel...), then the gold blocks
			PathingCommand cmd = loot(p);
			if (cmd != null) {
				status += ", looting (gold pass)";
				return cmd;
			}
		}
		if (harvestFirst && goldBlocksNear) {
			status += ", mining gold blocks";
			PathingCommand g = dryMiner.tick(List.of(Blocks.GOLD_BLOCK), st -> st.is(Items.GOLD_BLOCK), goldOk::test, 4);
			// No progress (gold unreachable / not moving, nothing gained) for 10 s, or the miner has nothing to do: stop harvesting, barter what we hold.
			int goldTotal = c(Items.GOLD_INGOT) + 9 * c(Items.GOLD_BLOCK);
			if (harvestRefIgt < 0 || goldTotal != harvestRefGold || p.position().distanceToSqr(harvestRefPos) >= 4) {
				harvestRefIgt = igt;
				harvestRefGold = goldTotal;
				harvestRefPos = p.position();
			}
			harvestNullTicks = g == null ? harvestNullTicks + 1 : 0;
			if (harvestNullTicks >= 20 || igt - harvestRefIgt > 25 * 20) { // as patient as the miner's own path timeout
				harvestDone = true;
				log.note(igt, "bastion: harvest stopped (" + (g == null ? "no reachable gold" : "no progress for 25 s") + "), bartering " + c(Items.GOLD_INGOT) + " ingots");
			} else if (g != null) return g;
		}
		if (!lootDone) {
			PathingCommand cmd = loot(p);
			if (cmd != null) {
				status += ", looting";
				return cmd;
			}
			if (!lootDone) { // loot() held off (first 5 s, or > 24 blocks from the bastion): get to the bastion / let the chunks load
				if (p.blockPosition().distSqr(bastionPos) > 24 * 24) return near(bastionPos, 4);
				return Crafter.pause();
			}
		}
		if (world.nearest(List.of(Blocks.GOLD_BLOCK), 4, b -> b.distSqr(p.blockPosition()) < 48 * 48 && goldOk.test(b)).isPresent()) {
			status += ", mining gold blocks";
			PathingCommand g = dryMiner.tick(List.of(Blocks.GOLD_BLOCK), st -> st.is(Items.GOLD_BLOCK), goldOk::test, 4);
			if (g != null) return g;
		}
		if (p.blockPosition().distSqr(bastionPos) > 24 * 24) return near(bastionPos, 4);
		status += ", no more gold here";
		return new PathingCommand(new GoalNear(bastionPos, 6), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	/** Fire resistance active or in the bag. */
	private String fireRes() {
		LocalPlayer p = ctx.player();
		boolean active = p.hasEffect(net.minecraft.world.effect.MobEffects.FIRE_RESISTANCE);
		return active ? "active" : fireResIdx(p) >= 0 ? "carried" : "none";
	}

	private static int fireResIdx(LocalPlayer p) {
		return Inv.find(p.getInventory(), st -> {
			var pc = st.get(net.minecraft.core.component.DataComponents.POTION_CONTENTS);
			return st.is(Items.POTION) && pc != null && (pc.is(net.minecraft.world.item.alchemy.Potions.FIRE_RESISTANCE)
					|| pc.is(net.minecraft.world.item.alchemy.Potions.LONG_FIRE_RESISTANCE));
		});
	}

	private int drinkTicks;

	/** Drink fire resistance (32 ticks of use); null when done or none to drink. */
	private PathingCommand drinkFireRes(LocalPlayer p) {
		if (p.hasEffect(net.minecraft.world.effect.MobEffects.FIRE_RESISTANCE) && drinkTicks == 0) return null;
		int idx = fireResIdx(p);
		if (idx < 0 && drinkTicks == 0) return null;
		if (drinkTicks == 0) {
			Inv.select(ctx, Inv.moveToHotbar(ctx, idx));
			ctx.minecraft().gameMode.useItem(p, InteractionHand.MAIN_HAND);
			log.note(igt, "drinking fire resistance");
		}
		ctx.minecraft().options.keyUse.setDown(true);
		if (++drinkTicks > 40 || p.hasEffect(net.minecraft.world.effect.MobEffects.FIRE_RESISTANCE)) {
			ctx.minecraft().options.keyUse.setDown(false);
			drinkTicks = 0;
			return null;
		}
		status = "drinking fire resistance";
		return Crafter.pause();
	}

	private PathingCommand fortress(LocalPlayer p) {
		if (dimension() != Level.NETHER) {
			regress(Stage.PORTAL, "not in the nether");
			return null;
		}
		if (subTicks % 40 == 1 || fortressPos == null) {
			fortressPos = world.nearest(List.of(Blocks.NETHER_BRICKS), 10, b -> true).orElse(knownFortress);
		}
		if (fortressPos == null) {
			status = "exploring for a fortress";
			if (!baritone.getExploreProcess().isActive()) {
				BlockPos a = netherArrival != null ? netherArrival : p.blockPosition();
				baritone.getExploreProcess().explore(a.getX(), a.getZ());
			}
			return null;
		}
		status = "fortress at " + World.pos(fortressPos);
		if (p.blockPosition().distSqr(fortressPos) < 20 * 20) {
			log.note(igt, "fortress reached at " + World.pos(fortressPos));
			advance();
			return null;
		}
		return near(fortressPos, 3);
	}

	private PathingCommand blazeRods(LocalPlayer p) {
		int rods = c(Items.BLAZE_ROD);
		if (rods > 0) log.mark(igt, "first_rod");
		status = rods + "/" + PhaseRules.ROD_TARGET + " rods";
		// Under E1, keep looking for a bastion while here (guide §0.4): it pulls the bot back once rods are in.
		if ("E1".equals(netherVia) && bastionPos == null && subTicks % 100 == 1) {
			world.nearest(BASTION_BLOCKS, 10, x -> true).ifPresent(b -> {
				bastionPos = b;
				log.note(igt, "bastion found from the fortress at " + World.pos(b));
			});
		}
		PhaseRules.Decision exitD = PhaseRules.fortress(rods, c(Items.ENDER_PEARL), phaseSec(), netherVia, bastionPos != null);
		if (exitD != null) {
			if (shielding) shieldDown();
			transition(exitD.to(), exitD.reason(), exitD.exception());
			return null;
		}
		progress(rods);
		Optional<ItemEntity> drop = world.droppedItem(s -> s.is(Items.BLAZE_ROD), 16);
		if (drop.isPresent()) return goTo(drop.get().blockPosition());
		Optional<Blaze> blaze = ctx.entitiesStream().filter(e -> e instanceof Blaze b && b.isAlive() && e.distanceTo(p) < 24)
				.map(e -> (Blaze) e).min((a, b) -> Double.compare(a.distanceToSqr(p) + (world.canSeeEntity(a) ? 0 : 400), b.distanceToSqr(p) + (world.canSeeEntity(b) ? 0 : 400))); // a visible blaze first: the nearest one behind a wall was never chased
		if (blaze.isPresent() || drinkTicks > 0) { // guide: fire res before engaging blazes (from barters)
			PathingCommand d = drinkFireRes(p);
			if (d != null) return d;
		}
		if (blaze.isPresent() && world.canSeeEntity(blaze.get())) lastBlazeSeenIgt = igt;
		if (pocketSpawner == null || subTicks % 100 == 0) world.nearest(List.of(Blocks.SPAWNER), 6, b -> true).ifPresent(b -> pocketSpawner = b);
		// Pocket first: until it's built, only react to real shots and blazes in reach, then go and build it (the
		// shield's pre-raise kept the bot standing in the open and it never built one, seen live).
		boolean building = pocketSpawner != null && !inPocket(p) && c(Items.COBBLESTONE) + c(Items.NETHERRACK) + c(Items.DIRT) >= 7 && !pocketGaveUp;
		// While "building" the whole fight block below is skipped; the pocket never got finished (bot idle 4 min next to 3-4 blazes,
		// seen live, diag: blaze d=3 visible, pocket=false), so give it 15 s per stage and then fight without one.
		if (building && blaze.isPresent()) {
			if (pocketBuildStart == 0 || pocketBuildStart > igt) pocketBuildStart = igt;
			if (igt - pocketBuildStart > 20 * 15) {
				pocketGaveUp = true;
				building = false;
				log.note(igt, "pocket not finished after 15 s: fighting without it");
			}
		}
		if (blaze.isPresent()) {
			stopDelegatesIfExploring();
			Blaze bz = blaze.get();
			status += String.format(" [blaze d=%.1f dy=%.1f vis=%b pocket=%b cd=%b]", bz.distanceTo(p), bz.getY() - p.getY(), world.canSeeEntity(bz), inPocket(p), igt < chaseCooldownUntil);
			Level lvl = ctx.world();
			// Fire blocks from fireballs keep re-lighting us (burned from 4 hp to death, seen live). Punching a fire
			// block puts it out at once (user tip), so do that for any in reach, feet first, instead of walking off.
			Optional<BlockPos> fire = java.util.stream.StreamSupport.stream(BlockPos.betweenClosed(p.blockPosition().offset(-2, -1, -2),
							p.blockPosition().offset(2, 1, 2)).spliterator(), false).map(BlockPos::immutable)
					.filter(b -> lvl.getBlockState(b).is(Blocks.FIRE) || lvl.getBlockState(b).is(Blocks.SOUL_FIRE))
					.filter(world::inReach)
					.min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition())));
			if (fire.isPresent()) {
				status += ", putting out fire";
				if (shielding) shieldDown();
				world.face(Vec3.atCenterOf(fire.get()));
				ctx.minecraft().gameMode.startDestroyBlock(fire.get(), Direction.UP);
				p.swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
				return Crafter.pause();
			}
			// Shield (user suggestion, what runners do): blaze out of reach with a clear shot -> face it, shield up.
			// Down again to hit when one comes close. Sword in the main hand so "use" raises the shield, not a block.
			// Up only while shots are coming: a fireball flying at us, or a blaze in sight charging (glowing) a volley.
			// Held all the time it just blocked forever while blazes hovered out of reach (seen live): between
			// volleys (3 shots, then a few seconds' cooldown) close in and hit, like runners.
			// Health gate first (guide §7.5.4): below 6 hearts get out of every blaze's sight, then eat there. It kept
			// trading hits at 6 hp and died eating in the open (seen live).
			boolean pocket = inPocket(p);
			// A pocket only works while blazes come to the doorway. They hover and shoot from out of reach (4 min, 0 kills,
			// seen live), so after 10 s without a hit go out and hit between volleys for 12 s, then back to the pocket.
			if (!pocket || fighter.hits != pocketHits || p.getHealth() < 12) {
				pocketHits = fighter.hits;
				pocketIdleSince = igt;
				if (!pocket) pocketAggroUntil = 0;
			} else if (pocketAggroUntil == 0 && igt - pocketIdleSince > 20 * 10) {
				pocketAggroUntil = igt + 20 * 12;
				log.note(igt, "pocket idle 10 s without a hit: going out after the blazes");
			}
			if (pocketAggroUntil != 0) {
				if (igt < pocketAggroUntil) pocket = false;
				else {
					pocketAggroUntil = 0;
					pocketIdleSince = igt;
				}
			}
			if (!pocket && !pocketGaveUp && bz.distanceTo(p) > cfg.attackReach) {
				PathingCommand b = buildPocket(p);
				if (b != null) return b;
			}
			boolean hasShield = p.getOffhandItem().is(Items.SHIELD);
			Optional<Entity> incoming = ctx.entitiesStream().filter(e -> e instanceof net.minecraft.world.entity.projectile.hurtingprojectile.SmallFireball
					&& e.distanceTo(p) < 16 && e.getDeltaMovement().dot(p.getEyePosition().subtract(e.position())) > 0).findFirst(); // raised 5 ticks before it blocks
			Optional<Blaze> charging = ctx.entitiesStream().filter(e -> e instanceof Blaze b2 && b2.isAlive() && b2.isOnFire()
					&& e.distanceTo(p) < 16 && world.canSeeEntity(e)).map(e -> (Blaze) e).findFirst();
			// Real shots only: "charging" was true 80% of the time with 2-3 blazes up, so the shield never came down.
			// Any health: a shot coming in is blocked, never run from (shot in the back retreating at 7 hp, seen live).
			// Pre-raise for a charging blaze in sight (it needs ~5 ticks up before it blocks; close shots arrived first
			// and hit "not blocking", seen live) unless one is in reach to hit.
			boolean anyInReach = bz.distanceTo(p) <= cfg.attackReach;
			boolean preRaise = !building && charging.isPresent() && charging.get().distanceTo(p) > 3.5 && charging.get().distanceTo(p) < 12 && !anyInReach;
			// Hold it at least 15 ticks once up: toggling restarted the 5-tick raise delay, so the server never saw a
			// raised shield and "blocking" shots still hit for 4.3 (seen live).
			boolean holdShield = !building && shielding && igt - shieldUpIgt < 15 && !anyInReach;
			// Low on health with one in reach: block its melee too (a shield stops those from the front) instead of
			// trading 5.3 a hit against 4 sword hits per kill (lost 16 hp in 3 s, seen live).
			boolean blockMelee = anyInReach && p.getHealth() < 5;
			// With a blaze in reach and health to spare, hit it instead of shielding: 4 blazes keep a fireball in the air all
			// the time, so the shield stayed up for 4 min and the sword never came out (12 hits, 0 rods, seen live).
			boolean hitInstead = anyInReach && p.getHealth() >= 5;
			// Out of reach the same happens: after 4 s of continuous shielding, 5 s without it (hp permitting) to close in and hit.
			if (shielding && igt - shieldUpIgt > 20 * 4 && p.getHealth() >= 12 && noShieldUntil < igt) noShieldUntil = igt + 20 * 5;
			boolean shieldBreak = igt < noShieldUntil && p.getHealth() >= 12;
			if (hasShield && !shieldBreak && (incoming.isPresent() && !hitInstead || preRaise || holdShield || blockMelee)) {
				if (!shielding) shieldUpIgt = igt;
				int wpn = Inv.bestWeapon(p.getInventory());
				if (wpn >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, wpn));
				world.face(blockMelee && incoming.isEmpty() ? bz.getEyePosition()
						: incoming.map(Entity::position).orElseGet(() -> charging.map(Entity::getEyePosition).orElse(bz.getEyePosition())));
				// Holding the key only continues a use; it never starts one (the "raised" shield took 5 hits, seen live).
				if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
				ctx.minecraft().options.keyUse.setDown(true);
				if (!shielding) shieldUps++;
				shielding = true;
				status += ", shield up";
				return Crafter.pause();
			}
			if (shielding) shieldDown();
			// A blaze already in reach is fought, not turned away from (it hit twice for 6 as the bot turned, seen live).
			if (pocket && p.getHealth() < 12 && bz.distanceTo(p) > cfg.attackReach) {
				// Safe in the pocket: heal here (shield already covers the doorway), never run into the open.
				status += ", healing in the pocket";
				if (p.getFoodData().getFoodLevel() < 20 && Inv.find(p.getInventory(), Inv::isFood) >= 0) {
					PathingCommand e = eat(p);
					if (e != null) return e;
				}
				return Crafter.pause();
			}
			if (!pocket && p.getHealth() < 12 && !(bz.distanceTo(p) <= cfg.attackReach && p.getHealth() >= 6)) {
				if (shielding) shieldDown();
				boolean seen = ctx.entitiesStream().anyMatch(e -> e instanceof Blaze b3 && b3.isAlive() && e.distanceTo(p) < 20 && world.canSeeEntity(e));
				if (seen || bz.distanceTo(p) < 8) {
					status += ", retreating out of sight";
					return fighter.flee(bz, 18);
				}
				status += ", healing out of sight";
				if (p.getFoodData().getFoodLevel() < 20 && Inv.find(p.getInventory(), Inv::isFood) >= 0) {
					PathingCommand e = eat(p);
					if (e != null) return e;
				}
				return Crafter.pause();
			}
			// In reach and no shot incoming: hit (blocking with one next to us took a melee hit, seen live).
			if (bz.distanceTo(p) <= cfg.attackReach) {
				status += ", hitting";
				PathingCommand f = fighter.fight(bz, bz, false);
				if (f != null) return f;
			}
			if (!building) { // until the pocket is built, fall through to the spawner branch below (go there, build it)
			// Guide 26.3 §4.4 "cover": a blaze with a clear shot from out of reach gets a block in its way at head
			// height; ones that come close get hit. Fireballs + burning killed the bot at 3/7 rods (seen live).
			if (pocket) { // let them come to the doorway; face it with the sword out
				status += ", in the pocket";
				world.face(bz.getEyePosition());
				return Crafter.pause();
			}
			// Cover only without a shield: with one it built walls instead of closing in on the blazes (seen live).
			if (!hasShield && bz.distanceTo(p) > cfg.attackReach + 1.5 && world.canSeeEntity(bz) && c(Items.COBBLESTONE) + c(Items.NETHERRACK) > 0) {
				Direction toward = Direction.getApproximateNearest(bz.getX() - p.getX(), 0, bz.getZ() - p.getZ());
				BlockPos head = p.blockPosition().above().relative(toward);
				if (lvl.getBlockState(head).canBeReplaced() && world.inReach(head)) {
					status += ", cover from the blaze";
					Inv.hold(ctx, st -> st.is(Items.COBBLESTONE) || st.is(Items.NETHERRACK));
					world.placeBlockAt(head);
					return Crafter.pause();
				}
			}
			// Between volleys: with a shield, close in and hit (Fighter's chase avoids ledges); without one, only hit
			// what comes into reach (fell into holes chasing them unshielded, seen live).
			// Chase only blazes we can see, and give up after 8 s without a hit: behind fortress walls they were
			// unreachable and switching targets reset the fighter's own give-up timer, 2 min lost (seen live).
			// Then camp the spawner for 10 s: blazes come to it, like runners wait for them.
			if (!pocket && igt >= chaseCooldownUntil && (hasShield || bz.distanceTo(p) <= cfg.attackReach + 1.5) && world.canSeeEntity(bz)) {
				if (chaseStartIgt == 0 || fighter.hits != chaseHits) {
					chaseStartIgt = igt;
					chaseHits = fighter.hits;
				}
				if (igt - chaseStartIgt > 20 * 8) {
					chaseCooldownUntil = igt + 20 * 10;
					chaseStartIgt = 0;
				} else {
					status += hasShield ? ", attacking between volleys" : "";
					PathingCommand f = fighter.fight(bz, bz, hasShield);
					if (f != null) return f;
				}
			}
			}
		}
		Optional<BlockPos> spawner = world.nearest(List.of(Blocks.SPAWNER), 6, b -> true);
		if (spawner.isPresent()) {
			stopDelegatesIfExploring();
			BlockPos sp = spawner.get();
			status += ", camping spawner " + World.pos(sp);
			// Camp where we can see the spawner, at its level: "within 5 blocks" put the bot in a tunnel 3 below it,
			// blind to every blaze it spawned, doing nothing for minutes (seen live). Change sides after 20 s idle.
			boolean goodSpot = p.blockPosition().distSqr(sp) <= 25 && p.getBlockY() >= sp.getY() - 1 && world.canSee(sp);
			if (!goodSpot || !inPocket(p) && igt - lastBlazeSeenIgt > 20 * 20) { // a built pocket stays put
				if (campSpot == null || !campSpot.closerThan(sp, 6) || igt - lastBlazeSeenIgt > 20 * 20 && p.blockPosition().equals(campSpot)) {
					Level lv = ctx.world();
					BlockPos prev = campSpot;
					campSpot = java.util.stream.StreamSupport.stream(BlockPos.betweenClosed(sp.offset(-4, -1, -4), sp.offset(4, 1, 4)).spliterator(), false)
							.map(BlockPos::immutable)
							.filter(c -> !c.equals(prev) && lv.getBlockState(c).getCollisionShape(lv, c).isEmpty() && lv.getFluidState(c).isEmpty()
									&& lv.getBlockState(c.above()).getCollisionShape(lv, c.above()).isEmpty()
									&& lv.getBlockState(c.below()).isFaceSturdy(lv, c.below(), Direction.UP)
									&& c.distSqr(sp) >= 4
									&& lv.clip(new net.minecraft.world.level.ClipContext(new Vec3(c.getX() + 0.5, c.getY() + 1.62, c.getZ() + 0.5),
											Vec3.atCenterOf(sp), net.minecraft.world.level.ClipContext.Block.COLLIDER, net.minecraft.world.level.ClipContext.Fluid.NONE,
											p)).getBlockPos().equals(sp))
							.min(java.util.Comparator.comparingDouble(c -> c.distSqr(p.blockPosition()))).orElse(null);
					if (igt - lastBlazeSeenIgt > 20 * 20) lastBlazeSeenIgt = igt; // try this side for another 20 s
				}
				if (campSpot != null && !p.blockPosition().equals(campSpot)) {
					status += ", to a spot with a view of it";
					return new PathingCommand(new GoalBlock(campSpot), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
			}
			pocketSpawner = sp;
			if (campSpot != null && !pocketGaveUp && p.blockPosition().equals(campSpot)) {
				PathingCommand b = buildPocket(p);
				if (b != null) return b;
			}
			if (campSpot == null && p.blockPosition().distSqr(sp) > 25) return near(sp, 3);
			// Clear the spawn box like runners do in cramped spawners: a blaze only spawns where its 0.6x1.8 body
			// fits, at random spots within +-4 blocks and y -1..+1 of the spawner. Bounded: 12 blocks / ~10 s, never
			// the floor (y-1 row), the spawner, or our own cover blocks (placed by us: cobble/netherrack).
			if (spawnerCleared < 12 && spawnerClearTicks++ < 20 * 10) {
				Level lvl = ctx.world();
				Optional<BlockPos> block = java.util.stream.StreamSupport.stream(
								BlockPos.betweenClosed(sp.offset(-4, 0, -4), sp.offset(4, 2, 4)).spliterator(), false)
						.map(BlockPos::immutable)
						.filter(b -> !b.equals(sp) && !b.equals(p.blockPosition()) && !b.equals(p.blockPosition().above())
								&& !lvl.getBlockState(b).getCollisionShape(lvl, b).isEmpty()
								&& !lvl.getBlockState(b).is(Blocks.COBBLESTONE) && !lvl.getBlockState(b).is(Blocks.NETHERRACK)
								&& !lvl.getBlockState(b).is(Blocks.SPAWNER) && lvl.getFluidState(b).isEmpty()
								&& java.util.Arrays.stream(Direction.values()).noneMatch(d -> lvl.getFluidState(b.relative(d)).is(net.minecraft.tags.FluidTags.LAVA))
								&& world.inReach(b) && world.canSee(b))
						.min(java.util.Comparator.comparingDouble(b -> b.distSqr(p.blockPosition())));
				if (block.isPresent()) {
					status += ", clearing the spawn box (" + spawnerCleared + ")";
					if (world.breakBlock(block.get())) spawnerCleared++;
					return Crafter.pause();
				}
			}
			return Crafter.pause();
		}
		status += ", searching fortress";
		if (!baritone.getExploreProcess().isActive()) {
			BlockPos c = fortressPos != null ? fortressPos : p.blockPosition();
			baritone.getExploreProcess().explore(c.getX(), c.getZ());
		}
		return null;
	}

	/** Stare-and-wait Enderman hunting: tried in pearls batch 8, no better than chasing (0-1 pearls), left off. */
	private static final boolean STARE_HUNT = false;
	private int pocketHits, stareId = -1;
	private long stareStartIgt;
	private boolean pocketGaveUp;
	private long pocketIdleSince, pocketAggroUntil, noShieldUntil, pocketBuildStart;
	private int spawnerCleared, spawnerClearTicks, shieldUps, chaseHits;
	private long chaseStartIgt, chaseCooldownUntil, lastBlazeSeenIgt, shieldUpIgt;
	private BlockPos campSpot, pocketSpawner;
	private boolean shielding;

	/**
	 * The pocket: walls left, right and behind (2 high) and a roof, open toward the spawner. Speedrun guides: a
	 * protected spot by the spawner (walls + roof, or a 2-high doorway) where blazes come to you; with the user's
	 * steer (fight from a pocket, saves gearing time). Fireballs can only come through the doorway the shield faces.
	 */
	private List<BlockPos> pocketCells(BlockPos spot, BlockPos spawner) {
		Direction front = Direction.getApproximateNearest(spawner.getX() - spot.getX(), 0, spawner.getZ() - spot.getZ());
		if (front.getAxis() == Direction.Axis.Y) front = Direction.NORTH;
		Direction l = front.getCounterClockWise(), r = front.getClockWise(), back = front.getOpposite();
		return List.of(spot.relative(back), spot.above().relative(back), spot.relative(l), spot.above().relative(l),
				spot.relative(r), spot.above().relative(r), spot.above(2));
	}

	private boolean inPocket(LocalPlayer p) {
		if (campSpot == null || pocketSpawner == null || !p.blockPosition().equals(campSpot)) return false;
		Level lv = ctx.world();
		return pocketCells(campSpot, pocketSpawner).stream().noneMatch(c -> lv.getBlockState(c).getCollisionShape(lv, c).isEmpty());
	}

	/** One pocket block per call; null when the pocket is complete (or can't be finished from here). */
	private PathingCommand buildPocket(LocalPlayer p) {
		if (campSpot == null || pocketSpawner == null || !p.blockPosition().equals(campSpot)) return null;
		if (c(Items.COBBLESTONE) + c(Items.NETHERRACK) + c(Items.DIRT) == 0) return null;
		Level lv = ctx.world();
		for (BlockPos c : pocketCells(campSpot, pocketSpawner)) {
			if (!lv.getBlockState(c).getCollisionShape(lv, c).isEmpty()) continue;
			if (world.aimToPlaceAt(c).isEmpty()) continue;
			Inv.hold(ctx, st -> st.is(Items.COBBLESTONE) || st.is(Items.NETHERRACK) || st.is(Items.DIRT));
			if (subTicks % 3 == 0) world.placeBlockAt(c);
			status += ", building a pocket";
			return Crafter.pause();
		}
		return null;
	}

	private void shieldDown() {
		ctx.minecraft().options.keyUse.setDown(false);
		if (ctx.player() != null && ctx.player().isUsingItem()) ctx.minecraft().gameMode.releaseUsingItem(ctx.player());
		shielding = false;
	}

	private void stopDelegatesIfExploring() {
		if (baritone.getExploreProcess().isActive() || baritone.getMineProcess().isActive()) stopDelegates();
	}

	/** Lava within 3 columns of the player somewhere 4-45 blocks below the feet (a drop into the lava sea). */
	/** Lava within 3 blocks sideways of the feet (-2..+1 vertically): a shore or a flow, where chasing a mob ends in the lava. */
	private boolean lavaNear(LocalPlayer p) {
		Level lv = ctx.world();
		BlockPos f = p.blockPosition();
		for (int dx = -3; dx <= 3; dx++)
			for (int dz = -3; dz <= 3; dz++)
				for (int dy = -2; dy <= 1; dy++)
					if (lv.getBlockState(f.offset(dx, dy, dz)).is(Blocks.LAVA)) return true;
		return false;
	}

	private boolean lavaBelow(LocalPlayer p) {
		Level lv = ctx.world();
		BlockPos f = p.blockPosition();
		for (int dx = -2; dx <= 2; dx += 1) {
			for (int dz = -2; dz <= 2; dz += 1) {
				BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
				for (int y = f.getY() - 1; y >= Math.max(lv.getMinY(), f.getY() - 45); y--) {
					m.set(f.getX() + dx, y, f.getZ() + dz);
					if (lv.getBlockState(m).is(Blocks.LAVA)) return true;
					if (!lv.getBlockState(m).isAir()) break; // solid ground catches the fall: only a clear air column down to lava counts
				}
			}
		}
		return false;
	}

	private final java.util.Map<java.util.UUID, Long> enderSkip = new java.util.HashMap<>();
	private long roofAbandonedIgt;
	private BlockPos enderRoofPos, roofAbandonedAt, roofMoveTo, roofPendingTarget;
	private long roofBuildStart, roofLastEnderIgt, roofFailUntil, roofProgressIgt, roofAngryFarSince;
	private boolean roofBuiltLogged;

	private boolean solidAt(BlockPos c) {
		Level lv = ctx.world();
		return !lv.getBlockState(c).getCollisionShape(lv, c).isEmpty();
	}

	/** Empty or a replaceable plant (sprouts, roots); fungus and the like can't be built over (w4 spun 30 s on warped_fungus). */
	private boolean roofCellFree(BlockPos c) {
		BlockState st = ctx.world().getBlockState(c);
		return !solidAt(c) && (st.isAir() || st.canBeReplaced());
	}

	private boolean roofDone(BlockPos f) {
		for (int dx = -1; dx <= 1; dx++)
			for (int dz = -1; dz <= 1; dz++)
				if (!solidAt(f.offset(dx, 2, dz))) return false;
		return true;
	}

	/** Places one block of the 3x3 roof (or the support pillar it needs in the open); false when nothing is placeable. */
	private boolean placeRoofBlock(BlockPos f) {
		if (c(Items.COBBLESTONE) + c(Items.NETHERRACK) + c(Items.DIRT) == 0) return false;
		BlockPos target = null;
		// Progress only counts once a block really became solid (a placement that doesn't stick reset the stall clock for 66 s).
		if (roofPendingTarget != null && solidAt(roofPendingTarget)) {
			roofProgressIgt = igt;
			roofPendingTarget = null;
		}
		BlockPos body = ctx.player().blockPosition();
		search:
		{
			for (int dx = -1; dx <= 1; dx++)
				for (int dz = -1; dz <= 1; dz++) {
					BlockPos c = f.offset(dx, 2, dz);
					if (!c.equals(body) && !c.equals(body.above()) && roofCellFree(c) && world.aimToPlaceAt(c).isPresent()) {
						target = c;
						break search;
					}
				}
			// Open ground: nothing up there to attach to, so raise a 3-high pillar beside the roof first.
			for (Direction d : Direction.Plane.HORIZONTAL)
				for (int dy = 0; dy <= 1; dy++) {
					BlockPos c = f.relative(d, 1).above(dy); // right beside us: 2 out was over air on warped ledges
					if (!c.equals(body) && !c.equals(body.above()) && roofCellFree(c) && world.aimToPlaceAt(c).isPresent()) {
						target = c;
						break search;
					}
				}
		}
		if (target == null) {
			// Open ground: the pillar top is at y+2, above the eye (y+1.62), so its top face can't be clicked. Jump and place at the apex.
			LocalPlayer pl = ctx.player();
			for (Direction d : Direction.Plane.HORIZONTAL) {
				BlockPos top = f.relative(d, 1).above(1), cell = top.above();
				if (!solidAt(top) || !roofCellFree(cell)) continue;
				if (pl.getEyeY() > f.getY() + 2.05) {
					if (world.aimToPlaceAt(cell).isPresent()) {
						target = cell;
						break;
					}
				} else {
					if (pl.onGround()) {
						ctx.minecraft().options.keyJump.setDown(true);
						roofJumpHeld = true;
					}
					return true; // wait for the apex
				}
			}
		}
		if (target == null) return false;
		Inv.hold(ctx, st -> st.is(Items.COBBLESTONE) || st.is(Items.NETHERRACK) || st.is(Items.DIRT));
		if (subTicks % 3 == 0 && world.placeBlockAt(target)) {
			if (solidAt(target)) roofProgressIgt = igt;
			else roofPendingTarget = target; // client may confirm a tick later
		}
		return true;
	}

	private Enderman angryEnderWithin(LocalPlayer p, double r) {
		return ctx.entitiesStream().filter(e -> e instanceof Enderman m && m.isAlive() && m.getTarget() == p && e.distanceTo(p) <= r)
				.map(e -> (Enderman) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p))).orElse(null);
	}

	/**
	 * Roof trap: a 3x3 roof 2 above the feet leaves 2 blocks of headroom for us, none for a 3-tall Enderman, so it can't get
	 * under it. Stare at one until it aggros, hit it from under the roof. Null = not handled (fall through to the old hunt).
	 */
	private boolean roofJumpHeld;

	/**
	 * Off: 0 of 8 roofs worked in the last batch (builds got 6-8 of 9 cells, then failed on the south row) while direct fights + healing
	 * got w2 5 pearls, and each failed attempt burned cobble and 5-8 s. Flip on to keep working on it.
	 */
	private static final boolean ENDER_ROOF = false;

	private PathingCommand enderRoof(LocalPlayer p) {
		if (!ENDER_ROOF) return null;
		if (roofJumpHeld) { // the jump key is only held for the tick that placeRoofBlock asks for it
			ctx.minecraft().options.keyJump.setDown(false);
			roofJumpHeld = false;
		}
		BlockPos f = p.blockPosition();
		Level lv = ctx.world();
		Enderman nearest = ctx.entitiesStream().filter(e -> e instanceof Enderman m && m.isAlive() && e.distanceTo(p) < 32
						&& Math.abs(e.getY() - p.getY()) < 12)
				.map(e -> (Enderman) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p))).orElse(null);
		// Only an Enderman we can see keeps the roof alive: one behind terrain never aggroes and held w2 under a roof for 5 min.
		if (nearest != null && world.canSeeEntity(nearest) || angryEnderWithin(p, 32) != null) roofLastEnderIgt = igt;
		Enderman angry = angryEnderWithin(p, 32);
		if (enderRoofPos != null && igt - roofLastEnderIgt > 20 * 20) {
			log.note(igt, "ender roof abandoned at " + World.pos(enderRoofPos) + ": no Enderman within 32 for 20 s, exploring on");
			roofAbandonedAt = enderRoofPos;
			roofAbandonedIgt = igt;
			enderRoofPos = roofMoveTo = null;
			roofFailUntil = igt + 20 * 15; // walk away first: w4 rebuilt on the same block one tick after abandoning
			return null;
		}
		// An angry Enderman that stays outside melee reach (3.2) for 20 s: give the roof up and explore on.
		if (enderRoofPos != null && angry != null && angry.distanceTo(p) > 3.2) {
			if (roofAngryFarSince == 0) roofAngryFarSince = igt;
			if (igt - roofAngryFarSince > 20 * 20) {
				log.note(igt, "ender roof abandoned at " + World.pos(enderRoofPos) + ": angry Enderman out of melee reach for 20 s");
				roofAbandonedAt = enderRoofPos;
				roofAbandonedIgt = igt;
				enderRoofPos = roofMoveTo = null;
				roofFailUntil = igt + 20 * 15;
				roofAngryFarSince = 0;
				return null;
			}
		} else {
			roofAngryFarSince = 0;
		}
		if (enderRoofPos == null) {
			if (igt < roofFailUntil || !p.onGround()) return null;
			boolean inWarped = lv.getBlockState(f.below()).is(Blocks.WARPED_NYLIUM);
			boolean fresh = roofAbandonedAt == null || igt - roofAbandonedIgt > 20 * 30 || roofAbandonedAt.distSqr(f) > 10 * 10;
			if (!fresh || nearest == null || !world.canSeeEntity(nearest)) return null; // build only with a visible Enderman to stare at
			if (lavaBelow(p) || throwaway() < 12 || !solidAt(f.below()) || !lv.getFluidState(f).isEmpty()
					|| !lv.getFluidState(f.below()).isEmpty()) return null;
			enderRoofPos = f;
			roofMoveTo = null;
			roofBuildStart = roofLastEnderIgt = roofProgressIgt = igt;
			roofAngryFarSince = 0;
			roofBuiltLogged = false;
			log.note(igt, "ender roof: building at " + World.pos(f) + (inWarped ? " (warped forest)" : "") + ", " + throwaway() + " blocks");
		}
		stopDelegatesIfExploring();
		if (angry != null && angry.distanceTo(p) <= 4.0) {
			status += ", enderman at the roof edge";
			PathingCommand fc = fighter.fight(angry, angry, false);
			if (fc != null) return fc;
		}
		BlockPos anchor = enderRoofPos;
		boolean roofComplete = roofDone(anchor);
		if (roofComplete) roofMoveTo = null;
		// Hard 8 s cap on the whole build, before any movement: bots stuck one block off the anchor stalled 47-66 s.
		if (!roofComplete && igt - roofBuildStart > 160) {
			log.note(igt, "ender roof: build timed out at " + World.pos(anchor) + " after " + (igt - roofBuildStart) + " ticks, blocks " + throwaway()
					+ ", at " + World.pos(f) + ", back to chasing");
			roofAbandonedAt = anchor;
			roofAbandonedIgt = igt;
			enderRoofPos = roofMoveTo = null;
			roofFailUntil = igt + 20 * 15;
			return null;
		}
		BlockPos stand = roofMoveTo != null ? roofMoveTo : anchor;
		if (!f.equals(stand)) {
			status += roofMoveTo != null ? ", to roof corner" : ", back under the ender roof";
			return goTo(stand);
		}
		if (!roofComplete) {
			// 5 s without placing a block aborts (obstructed base cells burned 30 s on w4).
			boolean stalled = igt - roofProgressIgt > 100;
			boolean placed = !stalled && placeRoofBlock(anchor);
			if (!placed && !stalled && roofMoveTo == null) {
				// A corner cell can't be reached from the centre (its cardinal neighbours' faces point away): stand right under it.
				for (int dx = -1; dx <= 1 && roofMoveTo == null; dx += 2)
					for (int dz = -1; dz <= 1; dz += 2) {
						BlockPos c = anchor.offset(dx, 2, dz);
						BlockPos under = anchor.offset(dx, 0, dz);
						if (!solidAt(c) && solidAt(under.below()) && !solidAt(under) && !solidAt(under.above())) {
							roofMoveTo = under;
							break;
						}
					}
				if (roofMoveTo != null) {
					roofProgressIgt = igt;
					log.note(igt, "ender roof: corner not placeable from the centre, walking under " + World.pos(roofMoveTo));
					return Crafter.pause();
				}
			}
			if (!placed) {
				f = anchor;
				StringBuilder why = new StringBuilder();
				for (int dx = -1; dx <= 1; dx++)
					for (int dz = -1; dz <= 1; dz++) {
						BlockPos c = f.offset(dx, 2, dz);
						if (!solidAt(c)) why.append(dx).append(',').append(dz).append('=')
								.append(BuiltInRegistries.BLOCK.getKey(lv.getBlockState(c).getBlock()).getPath()).append(' ');
					}
				StringBuilder bases = new StringBuilder();
				for (Direction d : Direction.Plane.HORIZONTAL) {
					BlockPos b = f.relative(d, 1);
					bases.append(d.getName()).append('=').append(BuiltInRegistries.BLOCK.getKey(lv.getBlockState(b).getBlock()).getPath())
							.append('/').append(BuiltInRegistries.BLOCK.getKey(lv.getBlockState(b.below()).getBlock()).getPath()).append(' ');
				}
				log.note(igt, "ender roof: build failed at " + World.pos(f) + " after " + (igt - roofBuildStart) + " ticks, missing roof cells "
						+ why + "| pillar base/ground " + bases + "| blocks " + throwaway() + ", back to chasing");
				roofAbandonedAt = anchor;
				roofAbandonedIgt = igt; // blacklist the spot: w2 retried one unbuildable ledge six times
				enderRoofPos = roofMoveTo = null;
				roofFailUntil = igt + 20 * 30;
				return null;
			}
			status += ", building ender roof";
			return Crafter.pause();
		}
		if (!roofBuiltLogged) {
			roofBuiltLogged = true;
			log.note(igt, "ender roof built at " + World.pos(f) + " after " + (igt - roofBuildStart) / 20 + "s");
		}
		Enderman look = angry != null ? angry : ctx.entitiesStream().filter(e -> e instanceof Enderman m && m.isAlive()
						&& e.distanceTo(p) < 32 && world.canSeeEntity(e))
				.map(e -> (Enderman) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p))).orElse(null);
		if (look != null) {
			status += angry != null ? ", enderman aggroed, waiting under the roof" : ", staring at enderman";
			world.face(look.getEyePosition());
		} else {
			status += ", waiting under the ender roof";
		}
		return Crafter.pause();
	}

	private BlockPos patrolTarget;
	private long patrolUntil;
	private int patrolIdx;

	/**
	 * Inside a warped forest with no Enderman in sight: hop between nylium spots 14-40 away instead of exploring off into other
	 * biomes (iteration 1: w1 spent 35 of 60 samples "exploring" and got 0 pearls where Endermen spawn most). Null = not in a forest.
	 */
	private PathingCommand forestPatrol(LocalPlayer p) {
		BlockPos here = p.blockPosition();
		if (patrolTarget != null && (igt > patrolUntil || here.distSqr(patrolTarget) <= 16)) patrolTarget = null;
		if (patrolTarget == null) {
			if (subTicks % 20 != 1) return null; // the nylium scan is not free
			List<BlockPos> nyl = world.scan(List.of(Blocks.WARPED_NYLIUM), 400, 4);
			if (nyl.size() < 30) return null; // a few blocks of nylium is no forest
			List<BlockPos> cands = nyl.stream().filter(b -> {
				double d = b.distSqr(here);
				return d >= 14 * 14 && d <= 40 * 40 && solidAt(b) && !solidAt(b.above()) && !solidAt(b.above(2));
			}).toList();
			if (cands.isEmpty()) return null;
			patrolTarget = cands.get(Math.floorMod(patrolIdx++ * 7 + (int) igt, cands.size())).above();
			patrolUntil = igt + 20 * 20;
		}
		stopDelegatesIfExploring();
		status += ", patrolling the warped forest";
		// No tunnelling on a patrol: w1 and w4 burned to death after Baritone dug through netherrack into lava pockets on the way to a waypoint.
		BaritoneAPI.getSettings().allowBreak.value = false;
		return near(patrolTarget, 3);
	}

	private BlockPos exploreAnchor, exploreWaypoint;
	private long exploreAnchorIgt, exploreWaypointUntil;
	private int exploreDirIdx;

	/** A standable block (solid floor, 2 air) in column x,z within -16..+8 of y, or null. */
	private BlockPos standableAt(int x, int z, int y) {
		Level lv = ctx.world();
		// Nearest to y first (0, +1, -1, +2, ...): scanning from the top picked hilltops 8-9 above the portal for w1's "approach from" cells.
		for (int k = 0; k <= 24 + 8; k++) {
			int dy = k <= 16 ? ((k & 1) == 1 ? (k + 1) / 2 : -(k / 2)) : -(k - 8);
			if (dy > 8 || dy < -16) continue;
			BlockPos b = new BlockPos(x, y + dy, z);
			if (solidAt(b.below()) && !solidAt(b) && !solidAt(b.above()) && lv.getFluidState(b).isEmpty()
					&& !lv.getBlockState(b.below()).is(Blocks.MAGMA_BLOCK)) return b;
		}
		return null;
	}

	/**
	 * Exploring with the 300-block GoalXZ left w2/w3 pinned to one cliff edge for 3 min. Within 6 blocks of the same spot for 15 s:
	 * stop exploring and walk to a fresh waypoint (warped nylium 24-64 away, else the next compass direction at 32-48), GoalNear 4.
	 */
	private PathingCommand unstickExplore(LocalPlayer p) {
		BlockPos here = p.blockPosition();
		if (exploreAnchor == null || exploreAnchor.distSqr(here) > 36) {
			exploreAnchor = here;
			exploreAnchorIgt = igt;
		}
		if (exploreWaypoint != null && (igt > exploreWaypointUntil || here.distSqr(exploreWaypoint) <= 25)) exploreWaypoint = null;
		if (exploreWaypoint == null && igt - exploreAnchorIgt > 300) {
			BlockPos stuck = exploreAnchor;
			exploreAnchorIgt = igt;
			Optional<BlockPos> warped = world.nearest(List.of(Blocks.WARPED_NYLIUM), 4, b -> {
				double d = b.distSqr(here);
				return d >= 24 * 24 && d <= 64 * 64 && b.distSqr(stuck) > 24 * 24;
			});
			if (warped.isPresent()) {
				exploreWaypoint = warped.get().above();
			} else {
				for (int i = 0; i < 8 && exploreWaypoint == null; i++) {
					int k = (exploreDirIdx + i) % 8;
					double ang = k * Math.PI / 4;
					double dist = 32 + 16 * (k % 2);
					BlockPos s = standableAt(here.getX() + (int) Math.round(Math.cos(ang) * dist), here.getZ() + (int) Math.round(Math.sin(ang) * dist), here.getY());
					if (s != null) {
						exploreWaypoint = s;
						exploreDirIdx = k + 3; // next time a clearly different direction
					}
				}
			}
			if (exploreWaypoint != null) {
				exploreWaypointUntil = igt + 20 * 25;
				log.note(igt, "explore stuck near " + World.pos(stuck) + " for 15 s: detour to " + World.pos(exploreWaypoint));
			}
		}
		if (exploreWaypoint == null) return null;
		stopDelegatesIfExploring();
		status += ", detouring to " + World.pos(exploreWaypoint);
		BaritoneAPI.getSettings().allowBreak.value = false; // see forestPatrol
		return near(exploreWaypoint, 4);
	}

	private PathingCommand pearls(LocalPlayer p) {
		if (dimension() != Level.NETHER) {
			// w4 stepped back through the spawn portal and wandered the Overworld for 5 min.
			Optional<BlockPos> portal = world.nearest(List.of(Blocks.NETHER_PORTAL), 4, b -> b.distSqr(p.blockPosition()) < 32 * 32);
			if (portal.isPresent()) {
				status = "PEARLS in the overworld: back to the portal " + World.pos(portal.get());
				if (subTicks % 100 == 1) log.note(igt, status);
				if (p.blockPosition().distSqr(portal.get()) > 9) return near(portal.get(), 1);
				return walkInto(portal.get());
			}
		}
		int pearls = c(Items.ENDER_PEARL) + c(Items.ENDER_EYE);
		status = pearls + "/" + PhaseRules.PEARL_TARGET + " pearls";
		PhaseRules.Decision d = PhaseRules.pearls(pearls, phaseSec(), c(Items.BLAZE_ROD) + c(Items.BLAZE_POWDER) / 2 >= PhaseRules.ROD_TARGET);
		if (d != null) {
			log.leftover(igt, "pearls_at_pearls_exit", pearls);
			transition(d.to(), d.reason(), d.exception());
			return null;
		}
		progress(pearls);
		Optional<ItemEntity> drop = world.droppedItem(s -> s.is(Items.ENDER_PEARL), 16);
		if (drop.isPresent() && !(enderRoofPos != null && angryEnderWithin(p, 5) != null)) return goTo(drop.get().blockPosition());
		Optional<Enderman> ender = ctx.entitiesStream().filter(e -> e instanceof Enderman m && m.isAlive() && e.distanceTo(p) < 48
						&& Math.abs(e.getY() - p.getY()) < 12 && enderSkip.getOrDefault(e.getUUID(), 0L) <= igt)
				.map(e -> (Enderman) e).min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)));
		// Never start a hunt on a ledge above the lava sea: knockback or a crit jump dropped the bot 30 blocks into lava (2 of 4 deaths, seen live).
		if (ender.isPresent() && lavaBelow(p)) {
			if (subTicks % 100 == 1) log.note(igt, "enderman hunt skipped: lava below the ledge");
			ender = Optional.empty();
		}
		PathingCommand roofCmd = enderRoof(p);
		if (roofCmd != null) return roofCmd;
		// Tried 19 in iteration 7: fewer fights, fewer pearls (0.5 avg), still a death. Back to 16; an angry target is always fought.
		if (ender.isPresent() && (p.getHealth() >= 16 || ender.get().getLastHurtByMob() == p || ender.get().getTarget() == p)) { // heal before picking a fight; one already angry is fought
			stopDelegatesIfExploring();
			status += ", hunting enderman";
			Enderman en = ender.get();
			// Runner technique: stare at its head, let it come, hit it when adjacent. Chasing a teleporting Enderman cost ~225 s of a
			// 300 s budget for 16 hits and 1 pearl (seen live). Staring gets up to 5 s per Enderman, then the old chase.
			if (stareId != en.getId()) {
				stareId = en.getId();
				stareStartIgt = igt;
			}
			// No contact (within 4 or a hit landed) for 10 s: skip this Enderman for 60 s (w2/w3 stood "hunting" one for 4+ min).
			if (en.distanceTo(p) < 4 || en.hurtTime > 0) stareStartIgt = igt;
			if (igt - stareStartIgt > 20 * 10) {
				enderSkip.put(en.getUUID(), igt + 20 * 60);
				log.note(igt, "enderman hunt: no contact for 10 s, skipping it for 60 s");
				stareId = -1;
				fighter.reset();
				en = null;
			}
			boolean angry = en != null && en.getTarget() == p;
			if (en != null && STARE_HUNT && !angry && en.distanceTo(p) > 3 && igt - stareStartIgt < 20 * 5 && world.canSeeEntity(en)) {
				status += " (staring)";
				world.face(en.getEyePosition());
				return Crafter.pause();
			}
			if (en != null) {
				fighter.noCrit = lavaBelow(p);
				PathingCommand f = fighter.fight(en, en, (!STARE_HUNT || !angry || en.distanceTo(p) > 6) && !lavaNear(p));
				if (f != null) return f;
			}
		}
		if (ender.isEmpty() && enderRoofPos == null) {
			PathingCommand un = unstickExplore(p);
			if (un != null) return un;
		}
		// Endermen spawn most in warped forests: head for one.
		if (subTicks % 100 == 1) {
			Optional<BlockPos> warped = world.nearest(List.of(Blocks.WARPED_NYLIUM), 8, b -> true);
			if (warped.isPresent() && (frameTarget == null || !frameTarget.equals(warped.get()))) {
				frameTarget = warped.get();
				log.note(igt, "warped forest at " + World.pos(frameTarget));
			}
		}
		if (frameTarget != null && p.blockPosition().distSqr(frameTarget) > 16 * 16) {
			stopDelegatesIfExploring();
			status += ", to warped forest";
			return near(frameTarget, 4);
		}
		PathingCommand patrol = forestPatrol(p);
		if (patrol != null) return patrol;
		status += ", exploring";
		if (!baritone.getExploreProcess().isActive()) {
			BlockPos c = p.blockPosition();
			baritone.getExploreProcess().explore(c.getX(), c.getZ());
		}
		return null;
	}

	private PathingCommand returnToOverworld(LocalPlayer p) {
		if (dimension() == Level.OVERWORLD) {
			releaseKeys();
			log.note(igt, "back in the overworld at " + World.pos(p.blockPosition()));
			frameTarget = null;
			advance();
			return null;
		}
		if (returnJumpHeld) { // the jump key is held one tick at a time while pillaring
			ctx.minecraft().options.keyJump.setDown(false);
			returnJumpHeld = false;
		}
		BlockPos home = netherArrival != null ? netherArrival : p.blockPosition();
		Optional<BlockPos> portal = world.nearest(List.of(Blocks.NETHER_PORTAL), 8, b -> b.distSqr(home) < 48 * 48);
		if (portal.isPresent()) {
			BlockPos pt = portal.get();
			relightSince = 0;
			returnHomeBest = -1;
			status = "to portal " + World.pos(pt);
			// Walk straight in only with a clear line: w3 stood 2 blocks beside the portal, behind the frame's end pillar, for 5 min.
			if (p.blockPosition().distSqr(pt) <= 9 && (world.blockerTo(pt) == null || p.blockPosition().distSqr(pt) <= 2)) return walkInto(pt);
			// No closer for 15 s while near it (w4 sat 5 blocks below the portal for 4-5 min, ctl=INACTIVE): climb or re-path.
			double dist = Math.sqrt(p.blockPosition().distSqr(pt));
			if (returnBest < 0 || dist < returnBest - 1 || !pt.equals(returnPortal)) {
				returnBest = dist;
				returnPortal = pt;
				returnProgressIgt = igt;
			}
			double horiz = Math.hypot(pt.getX() - p.getX(), pt.getZ() - p.getZ());
			if (igt - returnProgressIgt > 300 && horiz <= 16 && p.blockPosition().getY() - pt.getY() > 6) {
				// Far above the portal (w1 stood 20 blocks over it for 3.5 min, back on the same ledge after each recovery): aim a few blocks
				// down, first straight below, then widening sideways in a new direction each time. allowBreak is on, so Baritone digs if it must.
				if (returnDownTarget == null || igt > returnDownUntil || p.blockPosition().distSqr(returnDownTarget) <= 9) {
					int[][] dirs = {{1, 0}, {0, 1}, {-1, 0}, {0, -1}};
					int k = returnDownAttempt++;
					int off = k == 0 ? 0 : 12 * ((k - 1) / 4 + 1);
					int[] dd = k == 0 ? new int[] {0, 0} : dirs[(k - 1) % 4];
					returnDownTarget = new BlockPos(pt.getX() + dd[0] * off, Math.max(pt.getY(), p.blockPosition().getY() - 8), pt.getZ() + dd[1] * off);
					returnDownUntil = igt + 20 * 20;
					log.note(igt, "RETURN: " + (p.blockPosition().getY() - pt.getY()) + " blocks above the portal, stepping down via " + World.pos(returnDownTarget));
				}
				status = "to portal (stepping down)";
				return near(returnDownTarget, 2);
			}
			returnDownTarget = null;
			if (igt - returnProgressIgt > 300 && horiz <= 16) {
				if (pt.getY() > p.blockPosition().getY() + 1 && throwaway() >= 4) {
					status = "pillaring up to the portal";
					PathingCommand pc = pillarUp(p);
					if (pc != null) return pc;
				}
				// Still stuck (w3 sat 10 min on top of the frame, 3 above the portal): approach from a free cell beside the portal,
				// a different side each time, then walk in from there.
				if (returnFrontTarget == null || igt > returnFrontUntil || p.blockPosition().distSqr(returnFrontTarget) <= 2) {
					returnFrontTarget = null;
					for (int i = 0; i < 4 && returnFrontTarget == null; i++) {
						Direction d = Direction.Plane.HORIZONTAL.stream().toList().get(returnFrontIdx++ % 4);
						BlockPos t = standableAt(pt.getX() + d.getStepX() * 2, pt.getZ() + d.getStepZ() * 2, pt.getY());
						if (t != null) returnFrontTarget = t;
					}
					returnFrontUntil = igt + 20 * 15;
					if (returnFrontTarget != null) log.note(igt, "RETURN: stuck near the portal, approaching from " + World.pos(returnFrontTarget));
				}
				if (returnFrontTarget != null) {
					status = "to portal (from the side)";
					return near(returnFrontTarget, 1);
				}
				status = "to portal (re-pathing close)";
				return near(pt, 2);
			}
			return near(pt, 1);
		}
		returnBest = -1;
		// Portal gone (ghast?): walk to the obsidian frame (up to 48 blocks away) and relight it.
		Optional<BlockPos> base = world.nearest(List.of(Blocks.OBSIDIAN), 4, b -> b.distSqr(home) < 48 * 48
				&& (ctx.world().getBlockState(b.above()).isAir() || ctx.world().getBlockState(b.above()).canBeReplaced()));
		// The failure clock only starts near the arrival point (or once the walk back stops making progress): w2 failed at 34 s while
		// still 50+ blocks out, because no frame was loaded yet.
		double dHome = Math.sqrt(p.blockPosition().distSqr(home));
		if (base.isEmpty() && dHome > 16) {
			if (returnHomeBest < 0 || dHome < returnHomeBest - 1) {
				returnHomeBest = dHome;
				returnHomeProgressIgt = igt;
			}
			if (igt - returnHomeProgressIgt <= 20 * 20) {
				status = "to arrival point (portal not in view yet)";
				return near(home, 2);
			}
		}
		if (relightSince == 0) relightSince = igt;
		status = "relighting portal";
		if (igt - relightSince > 20 * 60) { // relight never worked (stalled 10 min live): fail cleanly instead
			fail("nether portal gone and relighting failed");
			return null;
		}
		if (!Inv.hold(ctx, s -> s.is(Items.FLINT_AND_STEEL))) {
			fail("nether portal gone and no flint and steel");
			return null;
		}
		if (base.isEmpty()) {
			if (p.blockPosition().distSqr(home) > 6 * 6) {
				status = "to arrival point (no obsidian frame in sight)";
				return near(home, 2);
			}
			List<BlockPos> anyObs = world.scan(List.of(Blocks.OBSIDIAN), 64, 4);
			log.note(igt, "RETURN diag: home " + World.pos(home) + ", at " + World.pos(p.blockPosition()) + ", obsidian seen " + anyObs.size()
					+ (anyObs.isEmpty() ? "" : ", nearest " + World.pos(anyObs.get(0)) + " above=" + ctx.world().getBlockState(anyObs.get(0).above()).getBlock()));
			fail("nether portal gone and no obsidian frame within 48 blocks");
			return null;
		}
		if (p.blockPosition().distSqr(base.get()) > 3 * 3 || !world.inReach(base.get())) {
			status = "to the portal frame " + World.pos(base.get());
			return near(base.get(), 2);
		}
		if (subTicks % 20 == 1) world.useOn(base.get(), Direction.UP);
		return Crafter.pause();
	}

	private BlockPos returnFrontTarget;
	private int returnFrontIdx;
	private long returnFrontUntil;
	private BlockPos returnDownTarget;
	private int returnDownAttempt;
	private long returnDownUntil;
	private long relightSince, returnHomeProgressIgt;
	private double returnHomeBest = -1;
	private boolean returnJumpHeld;
	private double returnBest = -1;
	private BlockPos returnPortal;
	private long returnProgressIgt;

	/** Jump-pillar one block: place the cell under us once we are above it (apex of the jump). Null when it can't. */
	private PathingCommand pillarUp(LocalPlayer p) {
		BlockPos under = p.blockPosition().below();
		if (solidAt(under) || p.getY() < under.getY() + 1.0) {
			if (p.onGround()) {
				ctx.minecraft().options.keyJump.setDown(true);
				returnJumpHeld = true;
			}
			return Crafter.pause();
		}
		if (world.aimToPlaceAt(under).isEmpty()) return null;
		Inv.hold(ctx, st -> st.is(Items.COBBLESTONE) || st.is(Items.NETHERRACK) || st.is(Items.DIRT));
		world.placeBlockAt(under);
		return Crafter.pause();
	}

	// ------------------------------------------------------------------ stronghold + end

	private PathingCommand eyes() {
		int pearls = c(Items.ENDER_PEARL);
		int eyes = c(Items.ENDER_EYE);
		if (sub == 0) {
			if (c(Items.BLAZE_ROD) * 2 + c(Items.BLAZE_POWDER) < pearls) log.note(igt, "fewer powder than pearls");
			crafter.request(new Crafter.Goal(Crafter.BLAZE_POWDER, Math.min(pearls, c(Items.BLAZE_ROD) * 2 + c(Items.BLAZE_POWDER))),
					new Crafter.Goal(Crafter.EYE, eyes + Math.min(pearls, c(Items.BLAZE_ROD) * 2 + c(Items.BLAZE_POWDER))));
			sub = 1;
		}
		status = "crafting eyes";
		PathingCommand cmd = crafter.tick();
		if (cmd != null) return cmd;
		log.note(igt, "eyes: " + c(Items.ENDER_EYE) + ", throwaway blocks: " + throwaway());
		if (c(Items.ENDER_EYE) == 0) {
			fail("no eyes crafted (" + crafter.failure() + ")");
			return null;
		}
		advance();
		return null;
	}

	private static final int S_THROW = 0, S_TRACK = 1, S_PICKUP = 2, S_TRAVEL = 3, S_FRAME = 4, S_DIG = 5, S_SEARCH = 6;
	private static final List<Block> STRONGHOLD_BLOCKS = List.of(Blocks.STONE_BRICKS, Blocks.MOSSY_STONE_BRICKS,
			Blocks.CRACKED_STONE_BRICKS, Blocks.CHISELED_STONE_BRICKS, Blocks.IRON_BARS);
	private final Set<Long> searched = new HashSet<>();
	private BlockPos searchGoal;
	private int searchGoalTick, searchDir;
	private long searchStartIgt;

	private static long cell(BlockPos b) {
		return BlockPos.asLong(b.getX() >> 3, b.getY() >> 3, b.getZ() >> 3);
	}

	private PathingCommand strongholdStage(LocalPlayer p) {
		if (dimension() != Level.OVERWORLD) {
			fail("not in the overworld");
			return null;
		}
		if (subTicks % 40 == 1 || frameTarget == null) {
			frameTarget = world.nearest(List.of(Blocks.END_PORTAL_FRAME), 12, b -> true).orElse(null);
			if (frameTarget != null && sub != S_FRAME) {
				log.note(igt, "portal room seen at " + World.pos(frameTarget) + " after " + throwsDone + " throws");
				sub = S_FRAME;
			} else if (sub <= S_TRAVEL && world.nearest(STRONGHOLD_BLOCKS, 3, b -> b.getY() < 50).isPresent()) {
				// Loaded chunks already show stronghold bricks underground: stop throwing and dig to them.
				log.note(igt, "stronghold bricks in loaded chunks after " + throwsDone + " throws; digging to them");
				sub = S_DIG;
				subTicks = 0;
				searchStartIgt = igt;
				searched.clear();
			}
		}
		switch (sub) {
			case S_THROW -> {
				if ((!p.onGround() && !p.isInWater()) || (throwsDone == 0 && subTicks < 10)) {
					status = "settling before the throw";
					return Crafter.pause();
				}
				if (throwsDone >= 10) {
					fail("10 throws without finding the stronghold");
					return null;
				}
				if (!Inv.hold(ctx, s -> s.is(Items.ENDER_EYE))) {
					fail("out of eyes while locating the stronghold");
					return null;
				}
				status = "throwing eye";
				knownEyes.clear();
				ctx.entitiesStream().filter(e -> e instanceof EyeOfEnder).forEach(e -> knownEyes.add(e.getId()));
				throwFrom = p.position();
				world.useAt(p.getEyePosition().add(p.getLookAngle().x, 0.3, p.getLookAngle().z));
				throwsDone++;
				eyeId = -1;
				eyeLast = null;
				sub = S_TRACK;
				subTicks = 0;
				return Crafter.pause();
			}
			case S_TRACK -> {
				status = "watching eye";
				Entity eye = ctx.entitiesStream().filter(e -> e instanceof EyeOfEnder && (eyeId == -1 ? !knownEyes.contains(e.getId()) : e.getId() == eyeId))
						.findFirst().orElse(null);
				if (eye != null) {
					eyeId = eye.getId();
					eyeLast = eye.position();
				}
				// The entity arrives a few ticks after the use packet: wait up to 2 s for the first sighting.
				boolean gone = eye == null && subTicks > (eyeLast == null ? 40 : 5);
				if ((gone || subTicks >= 30) && eyeLast != null) {
					stronghold.add(throwFrom, eyeLast);
					Stronghold.Ray r = stronghold.rays.get(stronghold.rays.size() - 1);
					double[] est = stronghold.estimate(cfg.ringDistance);
					// Far eyes climb; an eye below eye level after 1.5s headed down into a stronghold close by.
					boolean down = eyeLast.y < p.getEyeY() - 0.5;
					JsonObject d = new JsonObject();
					d.addProperty("from_x", throwFrom.x);
					d.addProperty("from_z", throwFrom.z);
					d.addProperty("angle", r.angleDeg());
					d.addProperty("est_x", est[0]);
					d.addProperty("est_z", est[1]);
					log.event(igt, "throw", String.format("#%d from %.0f,%.0f angle %.1f -> estimate %.0f,%.0f%s", throwsDone,
							throwFrom.x, throwFrom.z, r.angleDeg(), est[0], est[1], down ? " (eye dropped: stronghold close)" : ""), d);
					double dist = Math.hypot(est[0] - p.getX(), est[1] - p.getZ());
					log.note(igt, String.format("eye throw #%d: from %.0f,%.0f,%.0f ray %.1f deg, eye end %.0f,%.0f,%.0f dy %.1f%s, %d ray(s), estimate %.0f,%.0f (%.0f away)",
							throwsDone, throwFrom.x, throwFrom.y, throwFrom.z, r.angleDeg(), eyeLast.x, eyeLast.y, eyeLast.z,
							eyeLast.y - (throwFrom.y + p.getEyeHeight()), down ? " DOWN" : "", stronghold.rays.size(), est[0], est[1], dist));
					if (stronghold.rays.size() == 1 && dist > 150) {
						throwTarget = Stronghold.nextThrowPoint(r, dist); // short perpendicular baseline for the 2nd ray
					} else if (dist > 150) {
						// Step part of the way towards the estimate and throw again from closer: errors shrink with range.
						double f = Math.min(dist * 0.5, 400) / dist;
						throwTarget = new double[]{p.getX() + (est[0] - p.getX()) * f, p.getZ() + (est[1] - p.getZ()) * f};
					} else {
						throwTarget = est;
					}
					if (down) {
						log.note(igt, "eye dived: stronghold within ~12 blocks, digging down here");
						sub = S_DIG;
						subTicks = 0;
						searchStartIgt = igt;
						searched.clear();
						return Crafter.pause();
					}
					if (dist < 24) throwTarget = new double[]{p.getX(), p.getZ()};
					sub = S_PICKUP;
					subTicks = 0;
				} else if (gone) {
					log.note(igt, "lost track of the eye; throwing again");
					sub = S_THROW;
				}
				return Crafter.pause();
			}
			case S_PICKUP -> {
				status = "picking up eye";
				boolean flying = ctx.entitiesStream().anyMatch(e -> e.getId() == eyeId);
				if (flying && subTicks < 80) return Crafter.pause();
				Optional<ItemEntity> drop = world.droppedItem(s -> s.is(Items.ENDER_EYE), 16);
				if (drop.isPresent() && subTicks < 200) return goTo(drop.get().blockPosition());
				if (subTicks < 100 && !flying && drop.isEmpty() && subTicks < 20) return Crafter.pause();
				sub = S_TRAVEL;
				subTicks = 0;
				return Crafter.pause();
			}
			case S_TRAVEL -> {
				double dx = throwTarget[0] - p.getX(), dz = throwTarget[1] - p.getZ();
				double dist = Math.hypot(dx, dz);
				status = String.format("to %.0f,%.0f (%.0f blocks)", throwTarget[0], throwTarget[1], dist);
				if (dist < 16) {
					if (subTicks > 1 && Math.hypot(throwFrom.x - p.getX(), throwFrom.z - p.getZ()) < 24) {
						// Standing on the estimate and nothing seen yet: dig towards stronghold blocks.
						Optional<BlockPos> bricks = world.nearest(List.of(Blocks.STONE_BRICKS, Blocks.MOSSY_STONE_BRICKS, Blocks.CRACKED_STONE_BRICKS), 4, b -> true);
						if (bricks.isPresent()) return new PathingCommand(new GoalGetToBlock(bricks.get()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
					}
					sub = S_THROW;
					return Crafter.pause();
				}
				return new PathingCommand(new GoalXZ((int) throwTarget[0], (int) throwTarget[1]), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
			case S_DIG -> {
				status = "digging down to the stronghold";
				Optional<BlockPos> brick = world.nearest(STRONGHOLD_BLOCKS, 3, b -> b.getY() < 50);
				if (brick.isPresent() && p.blockPosition().distSqr(brick.get()) < 4 * 4) {
					log.note(igt, "reached stronghold blocks at " + World.pos(p.blockPosition()) + ", searching the portal room");
					sub = S_SEARCH;
					subTicks = 0;
					return Crafter.pause();
				}
				if (igt - searchStartIgt > 20 * 180) {
					fail("dig-down did not reach the stronghold in 180 s");
					return null;
				}
				if (brick.isPresent()) return new PathingCommand(new GoalNear(brick.get(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				if (p.getY() <= 32) { // deep enough and nothing seen: search around here
					sub = S_SEARCH;
					subTicks = 0;
					return Crafter.pause();
				}
				return new PathingCommand(new baritone.api.pathing.goals.GoalYLevel(30), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
			case S_SEARCH -> {
				status = "searching the stronghold for the portal room";
				if (igt - searchStartIgt > 20 * 420) {
					fail("portal room not found in 420 s of searching");
					return null;
				}
				if (subTicks % 20 == 0) searched.add(cell(p.blockPosition()));
				if (searchGoal != null) {
					if (p.blockPosition().distSqr(searchGoal) > 9 && subTicks - searchGoalTick < 200) return near(searchGoal, 1);
					searchGoal = null;
				}
				Level level = ctx.world();
				for (BlockPos b : world.scan(STRONGHOLD_BLOCKS, 600, 3)) {
					if (searched.contains(cell(b)) || b.getY() >= 50) continue;
					if (!level.getBlockState(b.above()).isAir() || !level.getBlockState(b.above(2)).isAir()) continue; // a floor to stand on
					searched.add(cell(b));
					searchGoal = b.above();
					searchGoalTick = subTicks;
					return near(searchGoal, 1);
				}
				// Nothing new in view: tunnel outward along 8 compass directions in turn.
				searchDir = (searchDir + 1) % 8;
				double ang = Math.PI / 4 * searchDir;
				searchGoal = BlockPos.containing(p.getX() + Math.cos(ang) * 24, p.getY(), p.getZ() + Math.sin(ang) * 24);
				searchGoalTick = subTicks;
				return near(searchGoal, 2);
			}
			default -> {
				status = "to portal room " + World.pos(frameTarget);
				if (p.blockPosition().distSqr(frameTarget) < 5 * 5) {
					advance();
					return null;
				}
				return near(frameTarget, 2);
			}
		}
	}

	/**
	 * Cells Baritone can actually stand on at or just above the portal's level, 2-3 blocks out on the four cardinal
	 * sides (the portal block itself is unpathable: it sits over lava). The cells above the cardinal frames are
	 * included too; unreachable ones cost nothing in a composite goal.
	 */
	private baritone.api.pathing.goals.Goal portalRimGoal(BlockPos center) {
		Level level = ctx.world();
		List<baritone.api.pathing.goals.Goal> goals = new java.util.ArrayList<>();
		for (Direction d : Direction.Plane.HORIZONTAL) {
			for (int dist = 2; dist <= 3; dist++) {
				for (int dy = 0; dy <= 1; dy++) {
					BlockPos cell = center.relative(d, dist).above(dy);
					boolean frame = level.getBlockState(cell.below()).is(Blocks.END_PORTAL_FRAME);
					boolean floor = level.getBlockState(cell.below()).isFaceSturdy(level, cell.below(), Direction.UP);
					if ((frame || floor) && level.getBlockState(cell).getCollisionShape(level, cell).isEmpty()
							&& level.getBlockState(cell.above()).getCollisionShape(level, cell.above()).isEmpty()) {
						goals.add(new GoalBlock(cell));
					}
				}
			}
		}
		if (goals.isEmpty()) return new GoalNear(center.above(), 3);
		return new baritone.api.pathing.goals.GoalComposite(goals.toArray(new baritone.api.pathing.goals.Goal[0]));
	}

	private PathingCommand fillPortal(LocalPlayer p) {
		if (dimension() == Level.END) {
			releaseKeys();
			advance();
			return null;
		}
		Level level = ctx.world();
		Optional<BlockPos> portal = world.nearest(List.of(Blocks.END_PORTAL), 2, b -> true);
		if (portal.isPresent()) {
			if (throwaway() < 40 && sub < 100) {
				status = "throwaway blocks for the end (" + throwaway() + ")";
				progress(throwaway());
				delegateMine(List.of(Blocks.STONE_BRICKS, Blocks.STONE, Blocks.COBBLESTONE));
				return null;
			}
			if (sub < 100) {
				stopDelegates();
				sub = 100;
			}
			// Centre portal block: stand on a frame edge and walk/jump in.
			status = "entering end portal";
			List<BlockPos> all = world.scan(List.of(Blocks.END_PORTAL), 9, 2);
			BlockPos center = portal.get();
			if (!all.isEmpty()) {
				double cx = 0, cy = 0, cz = 0;
				for (BlockPos b : all) {
					cx += b.getX();
					cy += b.getY();
					cz += b.getZ();
				}
				center = BlockPos.containing(cx / all.size(), cy / all.size(), cz / all.size());
			}
			// Walk in by hand only from the portal's level: from the y-1 ledge outside the rim the frame is a wall
			// (seen live: 103 s of jumping into it). Below it or farther out, Baritone climbs to the block above the portal.
			boolean atLevel = p.getY() >= center.getY() - 0.05 && Math.hypot(p.getX() - (center.getX() + 0.5), p.getZ() - (center.getZ() + 0.5)) <= 3.5;
			if (!atLevel) {
				portalWalkTicks = 0;
				releaseKeys();
				return new PathingCommand(portalRimGoal(center), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
			portalWalkTicks++;
			if (portalWalkTicks > 40) { // walking in did not work: let Baritone clear the lip or corner, then retry
				releaseKeys();
				if (portalWalkTicks > 100) portalWalkTicks = 0;
				return new PathingCommand(portalRimGoal(center), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
			// Hop continuously: from a corner of the room the diagonal squeeze between two frames blocked the walk (seen live, 69 s).
			hopIn = true;
			try {
				return walkInto(center);
			} finally {
				hopIn = false;
			}
		}
		List<BlockPos> frames = world.scan(List.of(Blocks.END_PORTAL_FRAME), 12, 2);
		Optional<BlockPos> empty = frames.stream().filter(f -> !level.getBlockState(f).getValue(EndPortalFrameBlock.HAS_EYE)).findFirst();
		long filled = frames.stream().filter(f -> level.getBlockState(f).getValue(EndPortalFrameBlock.HAS_EYE)).count();
		status = "portal " + filled + "/12 eyes, carrying " + c(Items.ENDER_EYE);
		if (empty.isEmpty()) return Crafter.pause();
		if (c(Items.ENDER_EYE) == 0) {
			fail("out of eyes: " + (12 - filled) + " frames empty (raise targetPearls)");
			return null;
		}
		BlockPos f = empty.get();
		if (!world.inReach(f)) return near(f, 2);
		Inv.hold(ctx, s -> s.is(Items.ENDER_EYE));
		if (subTicks % 6 == 0) world.useOn(f, Direction.UP);
		return Crafter.pause();
	}

	private PathingCommand dragon(LocalPlayer p) {
		Optional<EnderDragon> dragon = ctx.entitiesStream().filter(e -> e instanceof EnderDragon).map(e -> (EnderDragon) e).findFirst();
		if (dragon.isPresent()) {
			EnderDragon d = dragon.get();
			if (!dragonSeen) {
				dragonSeen = true;
				log.note(igt, "dragon in sight, hp " + d.getHealth());
			}
			if (d.isDeadOrDying() || d.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.DYING) {
				log.note(igt, "dragon dying; heading for the exit portal");
				advance();
				return null;
			}
		} else if (dragonSeen && subTicks > 200 && Math.hypot(p.getX(), p.getZ()) < 30) {
			log.note(igt, "dragon no longer present near the portal; counting as killed");
			advance();
			return null;
		}
		int bombsBefore = endFight.bombs();
		PathingCommand cmd = endFight.tick(p, dragon.orElse(null), log, igt);
		status = endFight.status;
		if (endFight.bombs() != bombsBefore) log.note(igt, "bed detonated (#" + endFight.bombs() + "), dragon hp "
				+ dragon.map(d -> String.valueOf(Math.round(d.getHealth()))).orElse("?") + ", own hp " + Math.round(p.getHealth()));
		return cmd;
	}

	private PathingCommand credits(LocalPlayer p) {
		Optional<BlockPos> portal = world.nearest(List.of(Blocks.END_PORTAL), 4, b -> Math.abs(b.getX()) < 8 && Math.abs(b.getZ()) < 8);
		if (portal.isEmpty()) {
			status = "waiting for the exit portal";
			return new PathingCommand(new GoalXZ(0, 5), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		status = "entering exit portal";
		if (p.blockPosition().distSqr(portal.get()) > 9) return near(portal.get(), 2);
		return walkInto(portal.get());
	}

	// ------------------------------------------------------------------ IBaritoneProcess

	@Override
	public boolean isActive() {
		return running && pending != null;
	}

	@Override
	public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
		if (calcFailed && running && log != null && subTicks % 100 == 0) log.note(igt, "path calc failed (" + status + ")");
		return pending != null ? pending : Crafter.pause();
	}

	@Override
	public boolean isTemporary() {
		return true;
	}

	@Override
	public void onLostControl() {
		if (selfCancel || !running) return;
		LocalPlayer p = ctx.player();
		if (p == null || ctx.world() == null || p.isDeadOrDying() || ctx.world().dimension() != lastDim
				|| igt - lastDimChange < 200) {
			return; // Baritone resets on world/dimension changes; not a user cancel
		}
		// The user ran #stop / #cancel: end the run.
		stop("cancelled by user");
	}

	@Override
	public double priority() {
		return 150;
	}

	@Override
	public String displayName0() {
		return "Speedrun: " + status();
	}

	private void chat(String msg) {
		Helper.HELPER.logDirect(msg);
	}

	void skip() {
		if (!running) return;
		log.note(igt, "stage " + stage + " skipped by user");
		advance();
	}
}
