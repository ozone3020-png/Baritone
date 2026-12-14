package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Helper;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.BlastFurnaceMenu;
import net.minecraft.world.inventory.SmokerMenu;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.FurnaceMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractCauldronBlock;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BlastFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Trips home. The home chest is the inbox; chests and barrels around it are storage that gets sorted like a
 * copper golem would: an item goes to a storage chest that already holds that item, anything without a match
 * stays in the home chest. Supplies (food, tools, torches, shield, armor, crafting materials) are pulled from
 * any of them, missing tools/torches/bread/shield are crafted at a nearby table, raw ore and logs are smelted
 * into ingots and charcoal when a recipe needs them, raw food is cooked, crops around the farm point are
 * harvested and replanted, and a crafting table and furnace are built next to the home chest if missing.
 */
final class Resupply implements Helper {
	private enum Kind { CHEST, TABLE, FURNACE, ANVIL, CAULDRON, FARM, TREES, HAND, PLACE }
	private enum Phase { GO, OPEN, WORK }

	/** What a chest visit does. */
	private enum Role {
		/** Home chest, first visit: unload everything, take supplies. */
		HOME,
		/** Home chest after crafting/cooking: unload unsortable leftovers, top up food, pick up items to sort. */
		HOME_FINAL,
		/** Storage chest before home: drop loot that belongs here, take supplies. */
		DROP,
		/** Storage chest: only look for supplies (and learn its contents). */
		SEARCH,
		/** Storage chest after home: drop items that belong here. */
		DELIVER,
		/** Empty storage chest (usually one we just built): take leftovers the full home chest couldn't. */
		OVERFLOW,
		/** #home sort: pull items that belong in another chest, plus raw ore and raw food to smelt. */
		SORT
	}

	private enum Stage { DROP_OFF, HOME, SEARCH, SORT, STATIONS, MEAL, FARM, TREES, LAVA, SMELT, REPAIR, CRAFT, COOK, KILN, FUEL, HOME_FINAL, DELIVER, EXPAND, DONE }

	private interface Work {
		/** Do some clicks; return true when finished. */
		boolean step(AbstractContainerMenu menu);
	}

	private final class Visit {
		final BlockPos pos;
		final Kind kind;
		final Role role;
		final Work work;
		/** Block item to place (PLACE visits). */
		Item item;
		Phase phase = Phase.GO;
		int ticks;
		int lastUse = -100;
		int workDelay;

		Visit(BlockPos pos, Kind kind, Role role, Work work) {
			this.pos = pos;
			this.kind = kind;
			this.role = role;
			this.work = work;
		}
	}

	/** Last seen contents of a container: items present, items it has room for, items that can be sorted out. */
	private record ChestInfo(Set<Item> items, Set<Item> accepts, Set<Item> sortable, Map<Item, Integer> counts, boolean free, String category) {}

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	private final Humanizer human;
	private final Farmer farmer;
	private final TreeFarmer trees;

	private Visit current;
	private Stage stage = Stage.DONE;
	private final Set<BlockPos> visited = new HashSet<>();
	private final Set<BlockPos> delivered = new HashSet<>();
	private final Map<BlockPos, ChestInfo> index = new HashMap<>();
	private List<BlockPos> storage = List.of();
	/** table: crafting table; furnace: furnace or smoker for food; smelter: plain furnace for ore and charcoal. */
	private BlockPos table, furnace, smelter, anvil;
	/** Cauldrons near home; the lava ones refill from dripstone. */
	private List<BlockPos> cauldrons = List.of();
	/** Every furnace, smoker and blast furnace near home: kept topped up with lava. */
	private List<BlockPos> furnaces = List.of();
	private final Set<BlockPos> fuelChecked = new HashSet<>();
	/** A furnace found with an empty fuel slot while we had no lava bucket. */
	private BlockPos fuelPending;
	private int fuelSteps;
	private boolean crafted, cooked, farmed, repaired;
	private int visits, stationSteps, expandSteps, chestsBuilt, lavaSteps;
	private boolean lavaWarned;
	private long cooldownUntil;
	private boolean forceNext, forceFarm;
	/** #home sort trip: consolidate storage, smelt raw items, expand when full. */
	private boolean sorting;
	/** #home smelt trip: gather raw ore/food from every chest into the furnaces, lava-fuelled. */
	private boolean smeltAll;
	/** Couldn't make a new chest this trip: unsorted leftovers stay in the home chest. */
	private boolean expandFailed;
	/** Category the OVERFLOW chest being filled is for (sort trips). */
	private String expandCat;
	private int sortRound, bucketFetches;
	private final Set<BlockPos> sortPulled = new HashSet<>(), kilned = new HashSet<>();
	/** Last trip couldn't fix a worn tool: don't bypass the cooldown again for it. */
	private boolean wornUnfixed;
	/** Last trip couldn't make or find torches: don't bypass the cooldown again for them. */
	private boolean torchesUnfixed;

	Resupply(IBaritone baritone, SurvivalConfig cfg, Humanizer human, TreeFarmer trees) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.human = human;
		this.farmer = new Farmer(baritone, cfg, human);
		this.trees = trees;
		trees.setStorageOutOfWood(this::storageOutOfWood);
	}

	boolean active() {
		return current != null;
	}

	boolean inContainer() {
		return current != null && current.phase == Phase.WORK;
	}

	String status() {
		Visit v = current;
		if (v == null) return "idle";
		if (v.kind == Kind.FARM) return farmer.status();
		if (v.kind == Kind.TREES) return trees.status();
		String what = v.role != null ? v.role.name() : v.kind.name();
		return what.toLowerCase() + " " + v.phase.name().toLowerCase();
	}

	int knownStorage() {
		return storage.size();
	}

	/** Seconds until an automatic trip home is allowed again. */
	int cooldownSeconds() {
		return (int) Math.max(0, (cooldownUntil - System.currentTimeMillis() + 999) / 1000);
	}

	void requestNext() {
		forceNext = true;
	}

	/** Go home now and farm whatever is grown, regardless of thresholds. */
	void requestSort() {
		forceNext = true;
		sorting = true;
	}

	void requestSmelt() {
		forceNext = true;
		smeltAll = true;
	}

	private boolean gathering() {
		return sorting || smeltAll;
	}

	void requestFarm() {
		forceNext = true;
		forceFarm = true;
	}

	/** Why we should go home now, or null. Cheap enough to call every second. */
	String needReason(LocalPlayer p) {
		SurvivalConfig.Home home = cfg.home();
		if (!cfg.resupply || home == null || !home.dimension.equals(dimension(p.level()))) return null;
		if (forceNext) return sorting ? "sorting storage" : smeltAll ? "smelting raw items" : forceFarm ? "farming" : "requested";
		Inventory inv = p.getInventory();
		Set<Inv.ToolType> missing = missingTools(inv);
		List<String> worn = new ArrayList<>(), none = new ArrayList<>();
		for (Inv.ToolType t : missing) (Inv.bestTool(inv, t, 0) >= 0 ? worn : none).add(t.name().toLowerCase());
		// A tool about to break overrides the trip cooldown: losing an enchanted pickaxe is worse than an extra trip.
		String wornMsg = worn + " about to break" + (none.isEmpty() ? "" : ", need " + none);
		if (!worn.isEmpty() && !wornUnfixed) return wornMsg;
		// Out of torches in the dark is dangerous: skip the cooldown (once, until a trip fails to fix it).
		if (cfg.autoTorch && !torchesUnfixed && Inv.count(inv, Inv::isTorch) == 0 && TreeFarmer.underground(p)) return "out of torches";
		if (System.currentTimeMillis() < cooldownUntil) return null;
		if (!worn.isEmpty()) return wornMsg;
		if (Inv.count(inv, Inv::isGoodFood) < cfg.minFoodItems) return "low on food";
		if (!none.isEmpty()) return "need " + none;
		if (table != null && !upgrades(inv, Inv.count(inv, Resupply::isDiamond)).isEmpty()) return "diamond tool upgrade";
		if (cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.minTorches) return "low on torches";
		if (cfg.depositWhenFull && Inv.emptyMainSlots(inv) == 0) return "inventory full";
		return null;
	}

	/** Every chat message from a trip also goes to the trip log. */
	@Override
	public void logDirect(String message) {
		Trace.log("chat", message);
		Helper.super.logDirect(message);
	}

	void start(String reason) {
		if (cfg.home() == null) {
			logDirect("No home chest set. Look at a chest and run #home set");
			return;
		}
		forceNext = false;
		stage = Stage.DROP_OFF;
		visited.clear();
		delivered.clear();
		crafted = false;
		cooked = false;
		farmed = false;
		repaired = false;
		visits = 0;
		stationSteps = 0;
		expandSteps = 0;
		chestsBuilt = 0;
		lavaSteps = 0;
		sortRound = 0;
		bucketFetches = 0;
		expandFailed = false;
		expandCat = null;
		sortPulled.clear();
		kilned.clear();
		fuelSteps = 0;
		fuelChecked.clear();
		fuelPending = null;
		lavaWarned = false;
		Trace.log("TRIP", "==== start: " + reason + (sorting ? " [sort]" : "") + (smeltAll ? " [smelt]" : "")
				+ " home=" + Trace.pos(cfg.home().pos()) + " storage=" + storage.size() + " furnaces=" + furnaces.size());
		traceInventory("start");
		logDirect("Heading home: " + reason);
		advance();
	}

	/** Combat or eating needs control: close any container and redo the current visit's approach. */
	void interrupt() {
		if (current == null) return;
		closeIfOpen();
		farmer.interrupt();
		current.phase = Phase.GO;
		current.ticks = 0;
	}

	void abort(String message) {
		closeIfOpen();
		current = null;
		stage = Stage.DONE;
		forceFarm = false;
		sorting = false;
		smeltAll = false;
		cooldownUntil = System.currentTimeMillis() + cfg.resupplyCooldownSeconds * 1000L;
		if (message != null) logDirect(message);
	}

	PathingCommand tick(boolean calcFailed) {
		Visit v = current;
		if (v == null) return null;
		LocalPlayer p = ctx.player();
		v.ticks++;
		switch (v.kind) {
			case FARM -> {
				PathingCommand c = farmer.tick(calcFailed);
				if (farmer.finished()) {
					finishVisit(v);
					return pause();
				}
				return c != null ? c : pause();
			}
			case TREES -> {
				PathingCommand c = trees.tick(calcFailed);
				if (!trees.active()) {
					finishVisit(v);
					return pause();
				}
				return c != null ? c : pause();
			}
			case HAND -> {
				if (v.ticks > 2 && v.work.step(p.inventoryMenu)) finishVisit(v);
				return pause();
			}
			case PLACE -> {
				return placeTick(v, calcFailed);
			}
			case CAULDRON -> {
				return cauldronTick(v, calcFailed);
			}
			default -> {}
		}
		switch (v.phase) {
			case GO -> {
				if (!stationStillThere(v)) return skip(v, v.kind.name().toLowerCase() + " at " + v.pos.toShortString() + " is gone");
				if (calcFailed && v.ticks > 5) return skip(v, "Can't path to " + v.kind.name().toLowerCase() + " at " + v.pos.toShortString());
				GoalGetToBlock goal = new GoalGetToBlock(v.pos);
				boolean close = p.getEyePosition().distanceTo(Vec3.atCenterOf(v.pos)) <= 4.0;
				if (reachRotation(v.pos).isPresent() || (close && goal.isInGoal(ctx.playerFeet()))) {
					v.phase = Phase.OPEN;
					v.ticks = 0;
					v.lastUse = -100;
				} else {
					return new PathingCommand(goal, PathingCommandType.SET_GOAL_AND_PATH);
				}
			}
			case OPEN -> {
				AbstractContainerMenu menu = p.containerMenu;
				if (menu != p.inventoryMenu) {
					if (!menuMatches(v.kind, menu)) {
						p.closeContainer();
						return pause();
					}
					v.phase = Phase.WORK;
					v.ticks = 0;
					return pause();
				}
				if (p.getEyePosition().distanceTo(Vec3.atCenterOf(v.pos)) > 5.0) {
					v.phase = Phase.GO;
					return pause();
				}
				Rotation rot = reachRotation(v.pos).orElseGet(() ->
						RotationUtils.calcRotationFromVec3d(p.getEyePosition(), Vec3.atCenterOf(v.pos), ctx.playerRotations()));
				boolean aimed = human.look(rot, 30, 5);
				if (aimed && v.ticks >= 3 && v.ticks - v.lastUse >= 10) {
					v.lastUse = v.ticks;
					BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(v.pos), Direction.UP, v.pos, false);
					ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
				}
				if (v.ticks > 80) return skip(v, "Couldn't open " + v.kind.name().toLowerCase() + " at " + v.pos.toShortString());
				return pause();
			}
			case WORK -> {
				AbstractContainerMenu menu = p.containerMenu;
				if (menu == p.inventoryMenu) {
					v.phase = Phase.OPEN;
					v.ticks = 0;
					return pause();
				}
				if (v.ticks < 6) return pause(); // let the server send the container contents
				if (v.ticks == 6) {
					if (v.kind == Kind.CHEST) record(v.pos, menu);
					v.workDelay = human.delay(0, 6); // a short, varying look before clicking
				}
				if (v.workDelay > 0) {
					v.workDelay--;
					return pause();
				}
				if (v.work.step(menu)) finishVisit(v);
				return pause();
			}
		}
		return pause();
	}

	// ---------------------------------------------------------------- planning

	private Visit chest(BlockPos pos, Role role) {
		return new Visit(pos, Kind.CHEST, role, new ChestWork(role));
	}

	private void advance() {
		current = nextVisit();
		if (current == null) {
			stage = Stage.DONE;
			complete();
		}
	}

	private Visit nextVisit() {
		SurvivalConfig.Home h = cfg.home();
		if (h == null || ++visits > (gathering() ? 200 : 64)) return null;
		BlockPos home = h.pos();
		while (true) {
			switch (stage) {
				case DROP_OFF -> {
					BlockPos c = nearestStorage(pos -> !visited.contains(pos) && acceptsCarried(pos));
					if (c != null) {
						visited.add(c);
						return chest(c, Role.DROP);
					}
					stage = Stage.HOME;
				}
				case HOME -> {
					stage = Stage.SEARCH;
					return chest(home, Role.HOME);
				}
				case SEARCH -> {
					// Learn unknown chests once; revisit known ones only if they hold something we still need.
					boolean needs = stillNeeds();
					BlockPos c = nearestStorage(pos -> !visited.contains(pos)
							&& (sorting || !index.containsKey(pos) || (needs && hasNeeded(index.get(pos)))));
					if (c != null) {
						visited.add(c);
						return chest(c, Role.SEARCH);
					}
					stage = Stage.SORT;
				}
				case SORT -> {
					if (gathering() && Inv.emptyMainSlots(ctx.player().getInventory()) > 4) {
						BlockPos c = nearestStorage(pos -> !sortPulled.contains(pos) && needsSorting(pos));
						if (c != null) {
							sortPulled.add(c);
							Trace.log("SORT", "round " + sortRound + ": pulling from " + Trace.pos(c) + " (main=" + index.get(c).category() + ")");
							return chest(c, Role.SORT);
						}
					}
					stage = sortRound > 0 ? Stage.KILN : Stage.STATIONS;
				}
				case STATIONS -> {
					Visit s = stationVisit();
					if (s != null) return s;
					stage = Stage.MEAL;
				}
				case MEAL -> {
					stage = Stage.FARM;
					if (needMeal(ctx.player().getInventory())) {
						// One shapeless item, so the 2x2 inventory grid is enough.
						return new Visit(ctx.playerFeet(), Kind.HAND, null, new CraftWork(true, i -> {
							if (!needMeal(i)) return null;
							if (Inv.count(i, s -> s.is(Items.BONE)) > 0) return BONE_MEAL;
							return Inv.count(i, s -> s.is(Items.BONE_BLOCK)) > 0 ? BONE_MEAL_BLOCK : null;
						}));
					}
				}
				case FARM -> {
					stage = Stage.TREES;
					BlockPos farm = h.farmPos();
					if (shouldFarm(farm)) {
						forceFarm = false;
						farmed = true;
						farmer.start(farm, cfg.useBoneMeal && hungry());
						return new Visit(farm, Kind.FARM, null, null);
					}
				}
				case TREES -> {
					stage = Stage.LAVA;
					// Chop any grown tree by home; out of wood (carried and stored) also bone-meal saplings to grow now.
					boolean low = needWood();
					if (cfg.treeFarm && trees.startAt(h.pos(), Math.max(cfg.stationRadius, cfg.farmRadius), low)) {
						farmed = true;
						logDirect(low ? "Out of wood: tending the trees by home" : "Chopping the grown trees by home");
						return new Visit(h.pos(), Kind.TREES, null, null);
					}
				}
				case LAVA -> {
					Visit lv = lavaVisit();
					if (lv != null) return lv;
					stage = Stage.SMELT;
				}
				case SMELT -> {
					stage = Stage.REPAIR;
					SmeltJob job = smelter == null ? null : planSmelt(ctx.player().getInventory());
					if (job != null) return new Visit(smelter, Kind.FURNACE, null, new SmeltWork(job));
				}
				case REPAIR -> {
					stage = Stage.CRAFT;
					if (anvil != null && !repairable(ctx.player().getInventory(), true).isEmpty()) {
						repaired = true;
						return new Visit(anvil, Kind.ANVIL, null, new RepairWork());
					}
				}
				case CRAFT -> {
					stage = Stage.COOK;
					if (table != null && needCraft()) {
						crafted = true;
						return new Visit(table, Kind.TABLE, null, new CraftWork());
					}
				}
				case COOK -> {
					stage = Stage.KILN;
					if (furnace != null) {
						cooked = true;
						return new Visit(furnace, Kind.FURNACE, null, new FurnaceWork());
					}
				}
				case KILN -> {
					BlockPos k = gathering() ? kilnTarget() : null;
					if (k != null) {
						kilned.add(k);
						cooked = true;
						return new Visit(k, Kind.FURNACE, null, new KilnWork());
					}
					stage = Stage.FUEL;
				}
				case FUEL -> {
					Visit fv = fuelVisit();
					if (fv != null) return fv;
					stage = Stage.HOME_FINAL;
				}
				case HOME_FINAL -> {
					stage = Stage.DELIVER;
					if (gathering() || crafted || cooked || farmed || repaired || homeHasCargo()) return chest(home, Role.HOME_FINAL);
				}
				case DELIVER -> {
					BlockPos c = nearestStorage(pos -> !delivered.contains(pos) && acceptsCarried(pos));
					if (c != null) {
						delivered.add(c);
						return chest(c, Role.DELIVER);
					}
					stage = Stage.EXPAND;
				}
				case EXPAND -> {
					Visit e = expandVisit();
					if (e != null) return e;
					if (sorting && !expandFailed && leftovers(ctx.player().getInventory()) > 0) {
						// Couldn't place everything in its own chest: the rest goes back in the inbox.
						expandFailed = true;
						return chest(home, Role.HOME_FINAL);
					}
					// Another round while chests still hold strays (we may have run out of inventory room).
					if (sorting && ++sortRound < 4 && storage.stream().anyMatch(this::needsSorting)) {
						sortPulled.clear();
						delivered.clear();
						stage = Stage.SORT;
						continue;
					}
					stage = Stage.DONE;
				}
				case DONE -> {
					return null;
				}
			}
		}
	}

	private void finishVisit(Visit v) {
		LocalPlayer p = ctx.player();
		Trace.log("VISIT", v.kind + (v.role != null ? "/" + v.role : "") + " " + Trace.pos(v.pos) + " done after " + v.ticks + " ticks");
		if (v.kind == Kind.CHEST && p.containerMenu != p.inventoryMenu) record(v.pos, p.containerMenu);
		closeIfOpen();
		equipArmor();
		toolsToHotbar();
		if (cfg.useShield) Inv.equipShield(ctx);
		if (v.role == Role.HOME) scanStations(v.pos);
		if (v.kind == Kind.PLACE) {
			Block b = ctx.world().getBlockState(v.pos).getBlock();
			if (b == Blocks.CRAFTING_TABLE) table = v.pos;
			if (b == Blocks.FURNACE) {
				smelter = v.pos;
				if (furnace == null) furnace = v.pos;
			}
			if (b instanceof AnvilBlock) anvil = v.pos;
			if (b instanceof ChestBlock && !storage.contains(v.pos)) {
				List<BlockPos> grown = new ArrayList<>(storage);
				grown.add(v.pos);
				storage = List.copyOf(grown);
				index.put(v.pos, new ChestInfo(Set.of(), Set.of(), Set.of(), Map.of(), true, null));
				chestsBuilt++;
				logDirect("Built a new storage chest at " + v.pos.toShortString());
			}
		}
		advance();
	}

	private void complete() {
		forceFarm = false;
		if (sorting) logDirect("Sorting done");
		if (smeltAll) logDirect("Raw items loaded into " + kilned.size() + " furnace(s); collect with #home smelt or #home sort later");
		sorting = false;
		smeltAll = false;
		cooldownUntil = System.currentTimeMillis() + cfg.resupplyCooldownSeconds * 1000L;
		Inventory inv = ctx.player().getInventory();
		Set<Inv.ToolType> missing = missingTools(inv);
		int food = Inv.count(inv, Inv::isGoodFood);
		int torches = Inv.count(inv, Inv::isTorch);
		torchesUnfixed = cfg.autoTorch && torches < cfg.minTorches;
		if (torchesUnfixed) logDirect("Still short on torches: need coal or charcoal (logs) and sticks (planks) at home");
		wornUnfixed = false;
		for (Inv.ToolType t : missing) if (Inv.bestTool(inv, t, 0) >= 0) wornUnfixed = true;
		traceInventory("end");
		for (BlockPos pos : storage) {
			ChestInfo info = index.get(pos);
			if (info == null) {
				Trace.log("SNAP", Trace.pos(pos) + " never opened");
				continue;
			}
			List<String> strays = new ArrayList<>();
			for (Item item : info.items()) if (isStray(pos, item)) strays.add(Trace.id(item) + "->" + Trace.pos(dest(item)));
			Trace.log("SNAP", Trace.pos(pos) + " main=" + info.category() + " free=" + info.free() + " kinds=" + info.items().size()
					+ (strays.isEmpty() ? "" : " STRAYS " + strays));
		}
		Trace.log("TRIP", "==== end");
		StringBuilder msg = new StringBuilder("Resupply done: " + food + " food");
		if (!missing.isEmpty()) msg.append(", still missing ").append(missing.toString().toLowerCase());
		logDirect(msg.toString());
	}

	private PathingCommand skip(Visit v, String why) {
		logDirect(why);
		if (v.role == Role.HOME) {
			abort("Resupply aborted.");
			return null;
		}
		closeIfOpen();
		advance();
		return pause();
	}

	private void scanStations(BlockPos home) {
		table = null;
		furnace = null;
		smelter = null;
		anvil = null;
		List<BlockPos> foundCauldrons = new ArrayList<>(), foundFurnaces = new ArrayList<>();
		Level level = ctx.world();
		int r = cfg.stationRadius;
		double bestTable = Double.MAX_VALUE, bestFurnace = Double.MAX_VALUE, bestSmelter = Double.MAX_VALUE,
				bestAnvil = Double.MAX_VALUE;
		List<BlockPos> found = new ArrayList<>();
		Set<BlockPos> covered = new HashSet<>();
		covered.add(home);
		BlockPos homePartner = chestPartner(level, home);
		if (homePartner != null) covered.add(homePartner);
		for (BlockPos pos : BlockPos.betweenClosed(home.offset(-r, -r, -r), home.offset(r, r, r))) {
			Block b = level.getBlockState(pos).getBlock();
			double d = pos.distSqr(home);
			if (b instanceof CraftingTableBlock && d < bestTable) {
				bestTable = d;
				table = pos.immutable();
			} else if (b instanceof AbstractCauldronBlock) {
				foundCauldrons.add(pos.immutable());
			} else if (b instanceof AnvilBlock) {
				if (d < bestAnvil) {
					bestAnvil = d;
					anvil = pos.immutable();
				}
			} else if (b instanceof AbstractFurnaceBlock) {
				foundFurnaces.add(pos.immutable());
				if (b instanceof BlastFurnaceBlock) continue;
				if (d < bestFurnace) {
					bestFurnace = d;
					furnace = pos.immutable();
				}
				if (b == Blocks.FURNACE && d < bestSmelter) {
					bestSmelter = d;
					smelter = pos.immutable();
				}
			} else if ((b instanceof ChestBlock || b instanceof BarrelBlock) && !covered.contains(pos)
					&& level.getBlockEntity(pos) instanceof Container) {
				BlockPos im = pos.immutable();
				found.add(im);
				covered.add(im);
				BlockPos partner = chestPartner(level, im);
				if (partner != null) covered.add(partner);
			}
		}
		storage = List.copyOf(found);
		cauldrons = List.copyOf(foundCauldrons);
		furnaces = List.copyOf(foundFurnaces);
		index.keySet().removeIf(pos -> !pos.equals(home) && !found.contains(pos));
	}

	/** The other half of a double chest, or null. */
	private static BlockPos chestPartner(Level level, BlockPos pos) {
		BlockState state = level.getBlockState(pos);
		if (!(state.getBlock() instanceof ChestBlock) || !state.hasProperty(ChestBlock.TYPE)
				|| state.getValue(ChestBlock.TYPE) == ChestType.SINGLE) return null;
		return pos.relative(ChestBlock.getConnectedDirection(state));
	}

	private boolean stationStillThere(Visit v) {
		Level level = ctx.world();
		if (!level.isLoaded(v.pos)) return true; // can't tell until we're closer
		Block b = level.getBlockState(v.pos).getBlock();
		return switch (v.kind) {
			case CHEST -> level.getBlockEntity(v.pos) instanceof Container;
			case TABLE -> b instanceof CraftingTableBlock;
			case FURNACE -> b instanceof AbstractFurnaceBlock;
			case ANVIL -> b instanceof AnvilBlock;
			case CAULDRON -> b instanceof AbstractCauldronBlock;
			case FARM, TREES, HAND, PLACE -> true;
		};
	}

	private static boolean menuMatches(Kind kind, AbstractContainerMenu menu) {
		return switch (kind) {
			case TABLE -> menu instanceof CraftingMenu;
			case FURNACE -> menu instanceof AbstractFurnaceMenu;
			case ANVIL -> menu instanceof AnvilMenu;
			case CHEST -> !(menu instanceof CraftingMenu) && !(menu instanceof AbstractFurnaceMenu)
					&& !(menu instanceof AnvilMenu) && Inv.containerSlots(menu) > 0;
			case CAULDRON, FARM, TREES, HAND, PLACE -> false;
		};
	}

	// ---------------------------------------------------------------- storage index

	private void record(BlockPos pos, AbstractContainerMenu menu) {
		Set<Item> items = new HashSet<>(), accepts = new HashSet<>(), sortable = new HashSet<>();
		Map<Item, Integer> counts = new HashMap<>();
		boolean free = false;
		for (int i = 0; i < Inv.containerSlots(menu); i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (s.isEmpty()) {
				free = true;
				continue;
			}
			items.add(s.getItem());
			counts.merge(s.getItem(), s.getCount(), Integer::sum);
			if (s.getCount() < s.getMaxStackSize()) accepts.add(s.getItem());
			if (!keep(s) && !Inv.isTorch(s)) sortable.add(s.getItem());
		}
		if (free) accepts.addAll(items);
		Map<String, Integer> cats = new HashMap<>();
		counts.forEach((item, c) -> cats.merge(ItemCategory.of(item), c, Integer::sum));
		String category = cats.entrySet().stream().max(Map.Entry.comparingByValue()).map(Map.Entry::getKey).orElse(null);
		index.put(pos, new ChestInfo(items, accepts, sortable, counts, free, category));
		Trace.log("CHEST", Trace.pos(pos) + (cfg.home() != null && pos.equals(cfg.home().pos()) ? " (home)" : "")
				+ " main=" + category + " free=" + free + " | " + Trace.counts(counts));
	}

	private BlockPos nearestStorage(Predicate<BlockPos> filter) {
		if (!cfg.useStorageChests) return null;
		BlockPos me = ctx.player().blockPosition();
		return storage.stream().filter(filter).min(Comparator.comparingDouble(pos -> pos.distSqr(me))).orElse(null);
	}

	/**
	 * Where this item is stored: a chest of the same kind of items (by category) that already holds it, else any
	 * chest of that category with room, else a chest that already holds it. Empty chests are left for new
	 * categories. Null when nothing fits (the item stays in the home chest, or a sort trip builds a chest).
	 */
	private BlockPos dest(Item item) {
		if (!cfg.useStorageChests) return null;
		String cat = ItemCategory.of(item);
		BlockPos best = null;
		long bestScore = 0;
		for (BlockPos pos : storage) {
			ChestInfo info = index.get(pos);
			if (info == null || info.items().isEmpty()) continue;
			if (!info.accepts().contains(item) && !info.free()) continue;
			int holds = info.counts().getOrDefault(item, 0);
			boolean match = cat.equals(info.category());
			if (!match && (sorting || holds == 0)) continue; // sort trips: only chests of the item's category
			long score = (match ? 2_000_000L : 0) + (holds > 0 ? 1_000_000L : 0) + holds;
			if (score > bestScore) {
				bestScore = score;
				best = pos;
			}
		}
		return best;
	}

	/** In the wrong chest: a different category from the chest's, or a same-category chest holds more of it. */
	private boolean isStray(BlockPos pos, Item item) {
		ChestInfo info = index.get(pos);
		if (sorting && info != null && !ItemCategory.of(item).equals(info.category())) return true;
		BlockPos d = dest(item);
		return d != null && !d.equals(pos);
	}

	private static boolean isOreInput(ItemStack s) {
		if (s.isEmpty()) return false;
		String id = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
		return isRawOre(s) || id.endsWith("_ore") || id.equals("ancient_debris");
	}

	private boolean smeltable(ItemStack s) {
		return !furnaces.isEmpty() && (isOreInput(s) || Inv.isRawFood(s));
	}

	/** A storage chest with items whose sorted chest is elsewhere (sort trips), or raw items to smelt. */
	private boolean needsSorting(BlockPos pos) {
		ChestInfo info = index.get(pos);
		if (info == null) return false;
		for (Item item : sorting ? info.items() : info.sortable()) {
			if (Inv.isTorch(item.getDefaultInstance()) && !sorting) continue;
			if ((sorting && isStray(pos, item)) || smeltable(item.getDefaultInstance())) return true;
		}
		return false;
	}

	/** Next furnace to load while sorting: all of them get visited once (outputs collected). */
	private BlockPos kilnTarget() {
		BlockPos me = ctx.playerFeet();
		return furnaces.stream().filter(f -> !kilned.contains(f) && ctx.world().getBlockState(f).getBlock() instanceof AbstractFurnaceBlock)
				.min(Comparator.comparingDouble(f -> f.distSqr(me))).orElse(null);
	}

	/**
	 * Collect a furnace's output and fill its input with raw ore (furnace/blast) or raw food (furnace/smoker),
	 * sharing what we carry evenly over the furnaces still to visit.
	 */
	private final class KilnWork implements Work {
		private int phase, target = -1, loaded;

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (!(menu instanceof AbstractFurnaceMenu)) return true;
			if (phase++ == 0) {
				if (menu.getSlot(2).hasItem()) Inv.click(ctx, menu, 2, 0, ContainerInput.QUICK_MOVE);
				return false;
			}
			Inventory inv = ctx.player().getInventory();
			boolean ore = !(menu instanceof SmokerMenu), food = !(menu instanceof BlastFurnaceMenu);
			ItemStack in = menu.getSlot(0).getItem();
			int room = in.isEmpty() ? 64 : in.getMaxStackSize() - in.getCount();
			for (int i = 0; i < Inv.MAIN_SIZE && room > 0; i++) {
				ItemStack s = inv.getItem(i);
				if (s.isEmpty() || !((ore && isOreInput(s)) || (food && Inv.isRawFood(s)))) continue;
				if (!in.isEmpty() && !ItemStack.isSameItemSameComponents(in, s)) continue;
				if (target < 0) {
					int total = Inv.count(inv, x -> ItemStack.isSameItemSameComponents(x, s));
					int left = Math.max(1, furnaces.size() - kilned.size() + 1);
					target = Math.max(Math.min(total, 8), (total + left - 1) / left);
				}
				int n = Math.min(Math.min(room, s.getCount()), target - loaded);
				if (n <= 0) return true;
				moveCount(menu, Inv.menuSlot(menu, i), 0, n);
				loaded += n;
				return false; // one move per tick; re-read the slot next step
			}
			return true;
		}
	}

	/** A storage chest (not home) where this item is sorted to. */
	private boolean hasDestination(Item item) {
		return dest(item) != null;
	}

	private boolean acceptsCarried(BlockPos pos) {
		if (!index.containsKey(pos)) return false;
		Inventory inv = ctx.player().getInventory();
		for (int i : depositable(inv)) if (pos.equals(dest(inv.getItem(i).getItem()))) return true;
		return false;
	}

	private boolean homeHasCargo() {
		SurvivalConfig.Home h = cfg.home();
		ChestInfo info = h == null ? null : index.get(h.pos());
		if (info == null) return false;
		for (Item item : info.sortable()) if (hasDestination(item)) return true;
		return false;
	}

	private boolean stillNeeds() {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		return Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems / 2
				|| !missingTools(inv).isEmpty()
				|| (cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.minTorches)
				|| shieldMissing()
				|| !upgrades(inv, Integer.MAX_VALUE).isEmpty()
				|| mealShort(inv)
				|| bucketless(inv)
				|| (anvil != null && !repairable(inv, false).isEmpty() && repairable(inv, true).isEmpty());
	}

	private boolean hasNeeded(ChestInfo info) {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		boolean foodShort = Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems / 2;
		boolean torchShort = cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.minTorches;
		boolean shieldMissing = cfg.useShield && !Inv.isShield(p.getOffhandItem()) && Inv.find(inv, Inv::isShield) < 0;
		Set<Inv.ToolType> missing = missingTools(inv);
		boolean canCraft = table != null || cfg.buildStations;
		boolean upgrade = canCraft && !upgrades(inv, Integer.MAX_VALUE).isEmpty();
		boolean mealShort = mealShort(inv);
		boolean lavaShort = bucketless(inv);
		boolean bucketStored = lavaShort && knownBucket() != null;
		for (Item item : info.items()) {
			ItemStack s = item.getDefaultInstance();
			if (foodShort && (Inv.isGoodFood(s) || (canCraft && s.is(Items.WHEAT)))) return true;
			if (missing.contains(Inv.toolType(s))) return true;
			if (torchShort && (Inv.isTorch(s) || (canCraft && Inv.isFuel(s)))) return true;
			if (shieldMissing && Inv.isShield(s)) return true;
			if (canCraft && !missing.isEmpty() && (s.is(Items.STICK) || s.is(ItemTags.PLANKS) || s.is(ItemTags.LOGS)
					|| s.is(Items.RAW_IRON) || Inv.MATERIAL_TIERS.stream().anyMatch(s::is))) return true;
			if (canCraft && shieldMissing && cfg.craftShield && (s.is(Items.IRON_INGOT) || s.is(Items.RAW_IRON))) return true;
			if (upgrade && isDiamond(s)) return true;
			if (lavaShort && (s.is(Items.BUCKET) || s.is(Items.LAVA_BUCKET))) return true;
			if (lavaShort && !bucketStored && (s.is(Items.IRON_INGOT) || s.is(Items.RAW_IRON))) return true;
			if (mealShort && (s.is(Items.BONE_MEAL) || s.is(Items.BONE) || s.is(Items.BONE_BLOCK))) return true;
			if (anvil != null && isRepairMaterialFor(repairable(inv, false), s)) return true;
		}
		return false;
	}

	private boolean needCraft() {
		Inventory inv = ctx.player().getInventory();
		return !missingTools(inv).isEmpty()
				|| !upgrades(inv, Inv.count(inv, Resupply::isDiamond)).isEmpty()
				|| (Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) >= 3)
				|| (needTorches(inv) && Inv.count(inv, Inv::isFuel) > 0)
				|| (shieldMissing() && cfg.craftShield && Inv.count(inv, s -> s.is(Items.IRON_INGOT)) > 0);
	}

	private static boolean isDiamond(ItemStack s) {
		return !s.isEmpty() && s.is(ItemTags.DIAMOND_TOOL_MATERIALS);
	}

	/**
	 * Required tools (in config order) whose best carried copy is below diamond and that the given number of
	 * diamonds can pay for, after the reserve.
	 */
	Set<Inv.ToolType> upgrades(Inventory inv, int diamonds) {
		Set<Inv.ToolType> out = EnumSet.noneOf(Inv.ToolType.class);
		if (!cfg.upgradeToDiamond) return out;
		long budget = diamonds == Integer.MAX_VALUE ? Long.MAX_VALUE : (long) diamonds - cfg.diamondReserve;
		for (String name : cfg.requiredTools) {
			Inv.ToolType t = Inv.ToolType.parse(name);
			if (t == null || out.contains(t)) continue;
			int idx = Inv.bestTool(inv, t, cfg.minToolDurability);
			if (idx >= 0 && Inv.tier(inv.getItem(idx)) >= 5) continue; // already diamond or netherite
			if (budget >= t.materials) {
				out.add(t);
				budget -= t.materials;
			}
		}
		return out;
	}

	/**
	 * Inventory indices of carried tools below {@code repairBelow}; with {@code withMaterial}, only those we also
	 * carry repair material for and have XP to pay with.
	 */
	List<Integer> repairable(Inventory inv, boolean withMaterial) {
		List<Integer> out = new ArrayList<>();
		LocalPlayer p = ctx.player();
		if (!cfg.repairTools || (withMaterial && p.experienceLevel < 1 && !p.hasInfiniteMaterials())) return out;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (Inv.toolType(s) == null || !s.isDamageableItem() || Inv.durability(s) >= cfg.repairBelow) continue;
			if (withMaterial && Inv.find(inv, s::isValidRepairItem) < 0) continue;
			out.add(i);
		}
		return out;
	}

	private static boolean isRepairMaterialFor(List<Integer> tools, ItemStack material) {
		Inventory inv = Minecraft.getInstance().player.getInventory();
		for (int i : tools) if (inv.getItem(i).isValidRepairItem(material)) return true;
		return false;
	}

	private boolean shieldMissing() {
		LocalPlayer p = ctx.player();
		return cfg.useShield && !Inv.isShield(p.getOffhandItem()) && Inv.find(p.getInventory(), Inv::isShield) < 0;
	}

	private boolean shouldFarm(BlockPos farm) {
		if (!cfg.farm) return false;
		SurvivalConfig.Home h = cfg.home();
		if (h == null || !h.dimension.equals(dimension(ctx.world())) || !ctx.world().isLoaded(farm)) return false;
		int mature = farmer.matureCrops(farm);
		// Short on food with bone meal in hand: growing crops are as good as grown ones.
		boolean canGrow = cfg.useBoneMeal && hungry() && Inv.count(ctx.player().getInventory(), s -> s.is(Items.BONE_MEAL)) > 0
				&& farmer.growingCrops(farm) > 0;
		if (forceFarm) return mature > 0 || canGrow;
		return mature >= cfg.farmMinMature || (hungry() && mature > 0) || canGrow;
	}

	private boolean mealShort(Inventory inv) {
		return cfg.useBoneMeal && (cfg.farm || cfg.treeFarm) && Inv.count(inv, s -> s.is(Items.BONE_MEAL)) < cfg.boneMealTarget / 4;
	}

	/** No logs or planks in any chest around home that we know of. */
	private boolean storageOutOfWood() {
		if (index.isEmpty()) return false; // storage not seen yet this session: don't assume it's empty
		for (ChestInfo info : index.values()) {
			for (Item item : info.items()) {
				ItemStack s = item.getDefaultInstance();
				if (s.is(ItemTags.LOGS) || s.is(ItemTags.PLANKS)) return false;
			}
		}
		return true;
	}

	/** Little wood carried and none in any chest we know of. */
	private boolean needWood() {
		if (TreeFarmer.wood(ctx.player().getInventory()) >= cfg.minWood) return false;
		for (ChestInfo info : index.values()) {
			for (Item item : info.items()) {
				ItemStack s = item.getDefaultInstance();
				if (s.is(ItemTags.LOGS) || s.is(ItemTags.PLANKS)) return false;
			}
		}
		return true;
	}

	private boolean hungry() {
		return Inv.count(ctx.player().getInventory(), Inv::isGoodFood) < cfg.targetFoodItems;
	}

	/** Below the bone meal target and carrying bones or bone blocks to make more. */
	private boolean needMeal(Inventory inv) {
		return cfg.useBoneMeal && (cfg.farm || cfg.treeFarm)
				&& Inv.count(inv, s -> s.is(Items.BONE_MEAL)) < cfg.boneMealTarget
				&& (Inv.count(inv, s -> s.is(Items.BONE)) > 0 || Inv.count(inv, s -> s.is(Items.BONE_BLOCK)) > 0);
	}

	// ---------------------------------------------------------------- inventory rules

	Set<Inv.ToolType> missingTools(Inventory inv) {
		Set<Inv.ToolType> out = EnumSet.noneOf(Inv.ToolType.class);
		for (String name : cfg.requiredTools) {
			Inv.ToolType t = Inv.ToolType.parse(name);
			if (t != null && Inv.bestTool(inv, t, cfg.minToolDurability) < 0) out.add(t);
		}
		return out;
	}

	private boolean needTorches(Inventory inv) {
		return cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.targetTorches;
	}

	/** Score used to compare tools of one type: material first, then remaining durability. */
	private static double toolScore(ItemStack s) {
		return Inv.tier(s) * 10 + Inv.durability(s);
	}

	private boolean keep(ItemStack s) {
		return s.isDamageableItem() || Inv.isGoodFood(s)
				|| (cfg.lavaFuelOnly && (s.is(Items.BUCKET) || s.is(Items.LAVA_BUCKET))) || Inv.isEmergencyFood(s)
				|| Inv.armorSlot(s) != null || Inv.isKeepListed(s, cfg)
				|| (cfg.treeFarm && TreeFarmer.isSapling(s))
				|| (cfg.useBoneMeal && (cfg.farm || cfg.treeFarm) && s.is(Items.BONE_MEAL));
	}

	/**
	 * Kept items we carry more of than we use, so sort trips can file them away: spare and worse tools, armour
	 * not worn, extra shields and other gear, food beyond the target, extra sapling stacks.
	 */
	private Set<Integer> surplusKept(Inventory inv) {
		Set<Integer> out = new HashSet<>();
		Set<Integer> bestTools = new HashSet<>();
		for (Inv.ToolType t : Inv.ToolType.values()) {
			int best = Inv.bestTool(inv, t, cfg.minToolDurability);
			if (best < 0) best = Inv.bestTool(inv, t, 0);
			if (best >= 0) bestTools.add(best);
		}
		Set<Item> gearSeen = new HashSet<>();
		int food = 0;
		boolean emergency = false, sapling = false;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty() || Inv.isKeepListed(s, cfg) || i == inv.getSelectedSlot()) continue;
			if (Inv.toolType(s) != null) {
				if (!bestTools.contains(i)) out.add(i);
			} else if (Inv.armorSlot(s) != null) {
				out.add(i); // anything better was already equipped
			} else if (s.isDamageableItem()) {
				if (!gearSeen.add(s.getItem()) || (Inv.isShield(s) && Inv.isShield(ctx.player().getOffhandItem()))) out.add(i);
			} else if (Inv.isEmergencyFood(s)) {
				if (emergency) out.add(i);
				emergency = true;
			} else if (Inv.isGoodFood(s)) {
				if (food >= cfg.targetFoodItems) out.add(i);
				food += s.getCount();
			} else if (TreeFarmer.isSapling(s)) {
				if (sapling) out.add(i);
				sapling = true;
			}
		}
		return out;
	}

	/** Inventory indices we're willing to unload (keeps a couple of throwaway stacks for Baritone). */
	private List<Integer> depositable(Inventory inv) {
		List<Integer> out = new ArrayList<>();
		int throwawayKept = 0;
		Set<Integer> surplus = sorting ? surplusKept(inv) : Set.of();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty()) continue;
			if (keep(s) && !surplus.contains(i)) continue;
			if (Inv.isThrowaway(s) && throwawayKept < cfg.keepThrowawayStacks) {
				throwawayKept++;
				continue;
			}
			out.add(i);
		}
		return out;
	}

	private void equipArmor() {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			EquipmentSlot slot = Inv.armorSlot(inv.getItem(i));
			if (slot != null && p.getItemBySlot(slot).isEmpty()) {
				Inv.click(ctx, p.inventoryMenu, Inv.menuSlot(p.inventoryMenu, i), 0, ContainerInput.QUICK_MOVE);
			}
		}
	}

	/** Baritone only uses hotbar tools unless allowInventory is on. */
	private void toolsToHotbar() {
		Inventory inv = ctx.player().getInventory();
		for (Inv.ToolType t : Inv.ToolType.values()) {
			int idx = Inv.bestTool(inv, t, 0);
			if (idx >= 9) Inv.moveToHotbar(ctx, idx);
		}
	}

	// ---------------------------------------------------------------- helpers

	private Optional<Rotation> reachRotation(BlockPos pos) {
		return RotationUtils.reachable(ctx, pos, ctx.playerController().getBlockReachDistance());
	}

	private void closeIfOpen() {
		LocalPlayer p = ctx.player();
		if (p != null && p.containerMenu != p.inventoryMenu) p.closeContainer();
	}

	private static PathingCommand pause() {
		return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
	}

	private static String dimension(Level level) {
		return level.dimension().identifier().toString();
	}

	/** Shift-clicks queued menu slots a few per tick. Returns true while work remains. */
	private boolean drain(AbstractContainerMenu menu, Deque<Integer> queue) {
		for (int i = 0; i < Math.max(1, cfg.clicksPerTick) && !queue.isEmpty(); i++) {
			int slot = queue.poll();
			if (menu.getSlot(slot).hasItem()) Inv.click(ctx, menu, slot, 0, ContainerInput.QUICK_MOVE);
		}
		return !queue.isEmpty();
	}

	private void traceInventory(String when) {
		if (!cfg.tripLog) return;
		Inventory inv = ctx.player().getInventory();
		Set<Integer> dep = new HashSet<>(depositable(inv));
		StringBuilder sb = new StringBuilder("inventory at " + when + ":");
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty()) continue;
			sb.append(' ').append(Trace.stack(s)).append(dep.contains(i) ? "" : "(kept)");
		}
		Trace.log("INV", sb.toString());
	}

	/** Log what a chest visit plans to move, with each item's category and sorted destination. */
	private void traceQueue(String what, Role role, AbstractContainerMenu menu, Deque<Integer> queue) {
		if (!cfg.tripLog || current == null) return;
		StringBuilder sb = new StringBuilder(role + " " + Trace.pos(current.pos) + ":");
		if (queue.isEmpty()) sb.append(" nothing");
		for (int slot : queue) {
			ItemStack s = menu.getSlot(slot).getItem();
			if (s.isEmpty()) continue;
			sb.append(' ').append(Trace.stack(s)).append('[').append(ItemCategory.of(s.getItem()))
					.append("->").append(Trace.pos(dest(s.getItem()))).append(']');
		}
		Trace.log(what, sb.toString());
		if (what.equals("PUT") && (role == Role.DELIVER || role == Role.HOME_FINAL || role == Role.OVERFLOW)) {
			// Carried items not put here, and where they're headed instead.
			Set<Integer> planned = new HashSet<>(queue);
			StringBuilder kept = new StringBuilder();
			Inventory inv = ctx.player().getInventory();
			for (int i : depositable(inv)) {
				if (planned.contains(Inv.menuSlot(menu, i))) continue;
				ItemStack s = inv.getItem(i);
				kept.append(' ').append(Trace.stack(s)).append("->").append(Trace.pos(dest(s.getItem())));
			}
			if (!kept.isEmpty()) Trace.log("HOLD", Trace.pos(current.pos) + ":" + kept);
		}
	}

	// ---------------------------------------------------------------- chest

	private final class ChestWork implements Work {
		private final Role role;
		private Deque<Integer> queue;
		private int stage;

		ChestWork(Role role) {
			this.role = role;
		}

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (stage == 0) {
				queue = depositSlots(menu);
				traceQueue("PUT", role, menu, queue);
				stage = 1;
			}
			if (stage == 1) {
				if (drain(menu, queue)) return false;
				stage = 2;
				return false; // give the server a tick before planning withdrawals
			}
			if (stage == 2) {
				queue = withdrawSlots(menu);
				traceQueue("TAKE", role, menu, queue);
				stage = 3;
			}
			if (stage == 3) {
				if (drain(menu, queue)) return false;
				stage = 4;
				return false;
			}
			if (stage == 4) {
				queue = role == Role.HOME || role == Role.HOME_FINAL ? supersededTools(menu) : new ArrayDeque<>();
				stage = 5;
			}
			return !drain(menu, queue);
		}

		/** Older tools of a type we now carry a better one of go back in the home chest. */
		private Deque<Integer> supersededTools(AbstractContainerMenu menu) {
			Deque<Integer> out = new ArrayDeque<>();
			Inventory inv = ctx.player().getInventory();
			for (Inv.ToolType t : Inv.ToolType.values()) {
				int best = Inv.bestTool(inv, t, cfg.minToolDurability);
				if (best < 0) best = Inv.bestTool(inv, t, 0); // only worn ones: keep the best of them
				if (best < 0) continue;
				for (int i = 0; i < Inv.MAIN_SIZE; i++) {
					if (i != best && Inv.toolType(inv.getItem(i)) == t) out.add(Inv.menuSlot(menu, i));
				}
			}
			return out;
		}

		private Deque<Integer> depositSlots(AbstractContainerMenu menu) {
			Deque<Integer> out = new ArrayDeque<>();
			if (role == Role.SEARCH) return out;
			Inventory inv = ctx.player().getInventory();
			Set<Item> here = new HashSet<>();
			for (int i = 0; i < Inv.containerSlots(menu); i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (!s.isEmpty()) here.add(s.getItem());
			}
			for (int i : depositable(inv)) {
				Item item = inv.getItem(i).getItem();
				boolean put = switch (role) {
					case HOME -> true;
					// Leftovers with a sorted home elsewhere are delivered there instead.
					// Sort trips keep unsorted items to start a chest for their category (unless that failed).
					case HOME_FINAL -> !hasDestination(item) && !(sorting && cfg.buildChests && !expandFailed);
					case OVERFLOW -> !hasDestination(item) && (expandCat == null || expandCat.equals(ItemCategory.of(item)));
					case DROP, DELIVER -> current != null && current.pos.equals(dest(item));
					case SEARCH, SORT -> false;
				};
				if (put) out.add(Inv.menuSlot(menu, i));
			}
			return out;
		}

		private Deque<Integer> withdrawSlots(AbstractContainerMenu menu) {
			Deque<Integer> out = new ArrayDeque<>();
			if (role == Role.DELIVER || role == Role.OVERFLOW) return out;
			LocalPlayer p = ctx.player();
			Inventory inv = p.getInventory();
			int n = Inv.containerSlots(menu);
			Set<Integer> taken = new HashSet<>();
			int[] free = {Inv.emptyMainSlots(inv)};
			Predicate<Integer> take = i -> {
				if (free[0] <= 0 || taken.contains(i)) return false;
				taken.add(i);
				out.add(i);
				free[0]--;
				return true;
			};

			int food = Inv.count(inv, Inv::isGoodFood);
			for (int i = 0; i < n && food < cfg.targetFoodItems; i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (Inv.isGoodFood(s) && take.test(i)) food += s.getCount();
			}
			if (Inv.count(inv, Inv::isEmergencyFood) == 0) {
				for (int i = 0; i < n; i++) if (Inv.isEmergencyFood(menu.getSlot(i).getItem()) && take.test(i)) break;
			}

			if (role == Role.SORT) {
				BlockPos here = current == null ? null : current.pos;
				for (int i = 0; i < n && free[0] > 2; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (s.isEmpty() || (!sorting && keep(s))) continue;
					if ((sorting && here != null && isStray(here, s.getItem())) || smeltable(s)) take.test(i);
				}
				return out;
			}
			if (gathering() && role == Role.HOME) {
				for (int i = 0; i < n && free[0] > 4; i++) if (smeltable(menu.getSlot(i).getItem())) take.test(i);
				// A lava bucket for every furnace we'll load.
				int lava = Inv.count(inv, s -> s.is(Items.LAVA_BUCKET));
				for (int i = 0; i < n && lava < furnaces.size(); i++) {
					if (menu.getSlot(i).getItem().is(Items.LAVA_BUCKET) && take.test(i)) lava++;
				}
			}
			if (role == Role.HOME_FINAL) {
				// Pick up items from the inbox that belong in a sorted storage chest, keeping two slots spare.
				for (int i = 0; i < n && free[0] > 2; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (s.isEmpty() || (!sorting && (keep(s) || Inv.isTorch(s)))) continue;
					if (hasDestination(s.getItem()) || (sorting && cfg.buildChests && !expandFailed)) take.test(i);
				}
				return out;
			}

			Set<Inv.ToolType> missing = missingTools(inv);
			for (Inv.ToolType type : Inv.ToolType.values()) {
				int carried = Inv.bestTool(inv, type, cfg.minToolDurability);
				if (carried < 0) {
					// Repair comes first: a worn tool we can fix only gets swapped for a better material.
					int worn = Inv.bestTool(inv, type, 0);
					if (worn >= 0 && repairViable(inv.getItem(worn), menu, n)) carried = worn;
				}
				int carriedTier = carried < 0 ? -1 : Inv.tier(inv.getItem(carried));
				int best = -1;
				double bestScore = -1;
				for (int i = 0; i < n; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (Inv.toolType(s) != type || Inv.durability(s) < cfg.minToolDurability || taken.contains(i)) continue;
					if (toolScore(s) > bestScore) {
						bestScore = toolScore(s);
						best = i;
					}
				}
				// Take it if we have none of this type (or only a worn one), or it is a better material.
				if (best >= 0 && Inv.tier(menu.getSlot(best).getItem()) > carriedTier && take.test(best)) missing.remove(type);
			}

			if (cfg.useShield && !Inv.isShield(p.getOffhandItem()) && Inv.find(inv, Inv::isShield) < 0) {
				takeFirst(menu, n, Inv::isShield, take);
			}

			int torches = Inv.count(inv, Inv::isTorch);
			for (int i = 0; i < n && cfg.autoTorch && torches < cfg.targetTorches; i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (Inv.isTorch(s) && take.test(i)) torches += s.getCount();
			}

			for (EquipmentSlot slot : List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
				if (!p.getItemBySlot(slot).isEmpty() || Inv.find(inv, s -> Inv.armorSlot(s) == slot) >= 0) continue;
				int best = -1;
				int bestTier = -1;
				for (int i = 0; i < n; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (Inv.armorSlot(s) == slot && Inv.tier(s) > bestTier) {
						bestTier = Inv.tier(s);
						best = i;
					}
				}
				if (best >= 0) take.test(best);
			}

			boolean craftingPossible = table != null || cfg.buildStations;
			// Every chest around home is a supply source, not only the home chest.
			boolean supply = role == Role.HOME || role == Role.SEARCH || role == Role.DROP;
			if (craftingPossible && cfg.buildStations && supply) {
				if (table == null && Inv.find(inv, s -> s.is(Items.CRAFTING_TABLE)) < 0) {
					if (!takeFirst(menu, n, s -> s.is(Items.CRAFTING_TABLE), take)
							&& Inv.count(inv, s -> s.is(ItemTags.PLANKS)) < 4 && Inv.count(inv, s -> s.is(ItemTags.LOGS)) == 0) {
						if (!takeFirst(menu, n, s -> s.is(ItemTags.LOGS), take)) takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
					}
				}
				if (smelter == null && Inv.find(inv, s -> s.is(Items.FURNACE)) < 0
						&& !takeFirst(menu, n, s -> s.is(Items.FURNACE), take)
						&& Inv.count(inv, s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS)) < 8) {
					takeFirst(menu, n, s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS), take);
				}
			}
			boolean smelting = smelter != null || cfg.buildStations;
			if (smelting && supply && (!missing.isEmpty() || (shieldMissing() && cfg.craftShield))
					&& Inv.count(inv, s -> s.is(ItemTags.DIAMOND_TOOL_MATERIALS)) < 3) {
				// Raw ore gets smelted for better tools or a shield; fuel comes with the furnace pass below.
				if (!takeFirst(menu, n, s -> s.is(Items.RAW_IRON), take) && missing.size() > 0) {
					takeFirst(menu, n, s -> s.is(Items.RAW_COPPER), take);
				}
				takeFuel(menu, n, inv, take);
			}
			if (craftingPossible && shieldMissing() && cfg.craftShield && supply) {
				if (Inv.count(inv, s -> s.is(Items.IRON_INGOT)) == 0) takeFirst(menu, n, s -> s.is(Items.IRON_INGOT), take);
				if (Inv.count(inv, s -> s.is(ItemTags.PLANKS)) < 6 && Inv.count(inv, s -> s.is(ItemTags.LOGS)) < 2) {
					if (!takeFirst(menu, n, s -> s.is(ItemTags.LOGS), take)) takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
				}
			}
			if (role == Role.HOME && cfg.buildChests && cfg.useStorageChests && leftovers(inv) > 0
					&& Inv.find(inv, s -> s.is(Items.CHEST)) < 0 && Inv.count(inv, s -> s.is(ItemTags.PLANKS)) < 8) {
				boolean full = true;
				for (int i = 0; i < n && full; i++) if (!menu.getSlot(i).hasItem()) full = false;
				if (full && !takeFirst(menu, n, s -> s.is(Items.CHEST), take)
						&& !takeFirst(menu, n, s -> s.is(ItemTags.LOGS), take)) takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
			}
			if (cfg.treeFarm && supply) {
				if (Inv.count(inv, TreeFarmer::isSapling) < 4) takeFirst(menu, n, TreeFarmer::isSapling, take);
				if (Inv.count(inv, s -> s.is(Items.DIRT)) == 0) takeFirst(menu, n, s -> s.is(Items.DIRT), take);
			}
			if (anvil == null && cfg.buildAnvil && cfg.buildStations && supply && !repairable(inv, false).isEmpty()
					&& ironEquivalent(inv) + countIn(menu, n, s -> s.is(Items.IRON_INGOT)) + 9 * countIn(menu, n, s -> s.is(Items.IRON_BLOCK)) >= 31) {
				for (int k = 0; k < 2 && ironEquivalent(inv) < 31; k++) takeFirst(menu, n, s -> s.is(Items.IRON_BLOCK), take);
				for (int k = 0; k < 2; k++) takeFirst(menu, n, s -> s.is(Items.IRON_INGOT), take);
			}
			if (cfg.useBoneMeal && (cfg.farm || cfg.treeFarm) && role != Role.HOME_FINAL
					&& Inv.count(inv, s -> s.is(Items.BONE_MEAL)) < cfg.boneMealTarget) {
				// Bone meal first, then bones/bone blocks to craft it from.
				if (!takeFirst(menu, n, s -> s.is(Items.BONE_MEAL), take)
						&& Inv.count(inv, s -> s.is(Items.BONE)) == 0 && !takeFirst(menu, n, s -> s.is(Items.BONE), take)) {
					takeFirst(menu, n, s -> s.is(Items.BONE_BLOCK), take);
				}
			}
			if (cfg.farm && supply && Inv.count(inv, Farmer::isSeed) == 0) {
				takeFirst(menu, n, s -> s.is(Items.WHEAT_SEEDS), take);
				takeFirst(menu, n, s -> s.is(Items.BEETROOT_SEEDS), take);
			}
			if (anvil != null && role != Role.HOME_FINAL) {
				for (int toolIdx : repairable(inv, false)) {
					ItemStack tool = inv.getItem(toolIdx);
					if (Inv.find(inv, tool::isValidRepairItem) < 0) takeFirst(menu, n, tool::isValidRepairItem, take);
				}
			}
			if (craftingPossible && (role == Role.HOME || role == Role.SEARCH || role == Role.DROP)
					&& !upgrades(inv, Inv.count(inv, Resupply::isDiamond) + countIn(menu, n, Resupply::isDiamond)).isEmpty()) {
				int carried = Inv.count(inv, Resupply::isDiamond);
				for (int i = 0; i < n && carried < 3 * cfg.requiredTools.size() + cfg.diamondReserve; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (isDiamond(s) && take.test(i)) carried += s.getCount();
				}
				if (Inv.count(inv, s -> s.is(Items.STICK)) < 4) {
					if (!takeFirst(menu, n, s -> s.is(Items.STICK), take)
							&& !takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take)) takeFirst(menu, n, s -> s.is(ItemTags.LOGS), take);
				}
			}
			if (!missing.isEmpty() && craftingPossible) {
				// One stack of the best usable material per tier, plus wood for sticks.
				List<TagKey<Item>> wanted = new ArrayList<>();
				for (Inv.ToolType type : missing) {
					for (TagKey<Item> tier : Inv.MATERIAL_TIERS) {
						int have = Inv.count(inv, s -> s.is(tier)) + countIn(menu, n, s -> s.is(tier));
						if (have >= type.materials) {
							if (!wanted.contains(tier)) wanted.add(tier);
							break;
						}
					}
				}
				for (TagKey<Item> tier : wanted) takeFirst(menu, n, s -> s.is(tier), take);
				if (Inv.count(inv, s -> s.is(Items.STICK)) < 2) {
					takeFirst(menu, n, s -> s.is(Items.STICK), take);
					takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
					takeFirst(menu, n, s -> s.is(ItemTags.LOGS), take);
				}
			}
			if (craftingPossible && cfg.autoTorch && torches < cfg.targetTorches) {
				if (Inv.count(inv, Inv::isFuel) == 0 && !takeFirst(menu, n, Inv::isFuel, take) && smelting) {
					takeFirst(menu, n, s -> s.is(ItemTags.LOGS_THAT_BURN), take); // for charcoal
				}
				if (Inv.count(inv, s -> s.is(Items.STICK)) == 0) {
					takeFirst(menu, n, s -> s.is(Items.STICK), take);
					takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
				}
			}
			if (craftingPossible && food < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) < 3) {
				for (int k = 0; k < 2; k++) takeFirst(menu, n, s -> s.is(Items.WHEAT), take);
			}
			if (furnace != null && supply) {
				for (int i = 0; i < n; i++) if (Inv.isRawFood(menu.getSlot(i).getItem())) take.test(i);
				takeFuel(menu, n, inv, take);
			}
			if (supply && bucketless(inv)) {
				// Lava fuel needs a bucket: take one, else iron to craft one (raw iron gets smelted first).
				if (!takeFirst(menu, n, s -> s.is(Items.LAVA_BUCKET) || s.is(Items.BUCKET), take) && (knownBucket() == null || (current != null && current.pos.equals(knownBucket())))) {
					for (int k = 0; k < 3 && Inv.count(inv, s -> s.is(Items.IRON_INGOT)) < 3; k++)
						if (!takeFirst(menu, n, s -> s.is(Items.IRON_INGOT), take)) break;
					if (Inv.count(inv, s -> s.is(Items.IRON_INGOT)) < 3) {
						takeFirst(menu, n, s -> s.is(Items.RAW_IRON), take);
						if (Inv.count(inv, s -> s.is(Items.COAL) || s.is(Items.CHARCOAL)) == 0)
							takeFirst(menu, n, s -> s.is(Items.COAL) || s.is(Items.CHARCOAL), take);
					}
				}
			}
			return out;
		}

		private int countIn(AbstractContainerMenu menu, int n, Predicate<ItemStack> p) {
			int c = 0;
			for (int i = 0; i < n; i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (!s.isEmpty() && p.test(s)) c += s.getCount();
			}
			return c;
		}

		/** Lava mode: a lava bucket, else an empty bucket to fill. Otherwise coal. */
		private void takeFuel(AbstractContainerMenu menu, int n, Inventory inv, Predicate<Integer> take) {
			if (cfg.lavaFuelOnly) {
				if (Inv.count(inv, s -> s.is(Items.LAVA_BUCKET)) == 0 && !takeFirst(menu, n, s -> s.is(Items.LAVA_BUCKET), take)
						&& Inv.count(inv, s -> s.is(Items.BUCKET)) == 0) takeFirst(menu, n, s -> s.is(Items.BUCKET), take);
			} else if (Inv.count(inv, Inv::isFuel) < 8) {
				takeFirst(menu, n, Inv::isFuel, take);
			}
		}

		/** Anvil known, XP to pay, and repair material carried or in this chest. */
		private boolean repairViable(ItemStack tool, AbstractContainerMenu menu, int n) {
			LocalPlayer p = ctx.player();
			if (anvil == null || !cfg.repairTools || (p.experienceLevel < 1 && !p.hasInfiniteMaterials())) return false;
			return Inv.find(p.getInventory(), tool::isValidRepairItem) >= 0 || countIn(menu, n, tool::isValidRepairItem) > 0;
		}

		private boolean takeFirst(AbstractContainerMenu menu, int n, Predicate<ItemStack> p, Predicate<Integer> take) {
			for (int i = 0; i < n; i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (!s.isEmpty() && p.test(s) && take.test(i)) return true;
			}
			return false;
		}
	}

	// ---------------------------------------------------------------- stations

	/** Next step toward having a crafting table and a furnace by the home chest, or null. */
	private Visit stationVisit() {
		if (!cfg.buildStations || stationSteps >= 6) return null;
		Inventory inv = ctx.player().getInventory();
		if (table == null) {
			if (Inv.find(inv, s -> s.is(Items.CRAFTING_TABLE)) >= 0) return placeVisit(Items.CRAFTING_TABLE);
			if (Inv.count(inv, s -> s.is(ItemTags.PLANKS)) >= 4 || Inv.count(inv, s -> s.is(ItemTags.LOGS)) > 0) {
				stationSteps++;
				return new Visit(ctx.playerFeet(), Kind.HAND, null, new CraftWork(true, i -> {
					if (Inv.find(i, s -> s.is(Items.CRAFTING_TABLE)) >= 0) return null;
					if (Inv.count(i, s -> s.is(ItemTags.PLANKS)) >= 4) return TABLE;
					return Inv.count(i, s -> s.is(ItemTags.LOGS)) > 0 ? PLANKS : null;
				}));
			}
			return null;
		}
		if (anvil == null && cfg.buildAnvil && !repairable(inv, false).isEmpty()) {
			if (Inv.find(inv, s -> s.is(Items.ANVIL)) >= 0) return placeVisit(Items.ANVIL);
			if (ironEquivalent(inv) >= 31 && stationSteps < 5) {
				stationSteps++;
				return new Visit(table, Kind.TABLE, null, new CraftWork(false, i -> {
					if (Inv.find(i, s -> s.is(Items.ANVIL)) >= 0) return null;
					int blocks = Inv.count(i, s -> s.is(Items.IRON_BLOCK)), ingots = Inv.count(i, s -> s.is(Items.IRON_INGOT));
					if (blocks >= 3) return ingots >= 4 ? ANVIL : null;
					return ingots >= 9 ? IRON_BLOCK : null;
				}));
			}
		}
		if (smelter == null) {
			if (Inv.find(inv, s -> s.is(Items.FURNACE)) >= 0) return placeVisit(Items.FURNACE);
			if (Inv.count(inv, s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS)) >= 8) {
				stationSteps++;
				return new Visit(table, Kind.TABLE, null, new CraftWork(false, i -> {
					if (Inv.find(i, s -> s.is(Items.FURNACE)) >= 0) return null;
					return Inv.count(i, s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS)) >= 8 ? FURNACE : null;
				}));
			}
		}
		return null;
	}

	/** Depositable items with no sorted chest to go to (what stays behind when the home chest is full). */
	private int leftovers(Inventory inv) {
		int n = 0;
		for (int i : depositable(inv)) if (!hasDestination(inv.getItem(i).getItem())) n++;
		return n;
	}

	/** Home chest full: fill an empty storage chest, or craft and place a new one. */
	private Visit expandVisit() {
		int maxChests = sorting ? Math.max(cfg.maxChestsPerTrip, 8) : cfg.maxChestsPerTrip;
		if (!cfg.buildChests || !cfg.useStorageChests || chestsBuilt > maxChests || expandSteps >= (sorting ? 40 : 10)) return null;
		Inventory inv = ctx.player().getInventory();
		if (leftovers(inv) == 0) return null;
		expandSteps++;
		expandCat = null;
		if (sorting) {
			// One chest per category: the first unsorted item decides which.
			for (int i : depositable(inv)) {
				if (!hasDestination(inv.getItem(i).getItem())) {
					expandCat = ItemCategory.of(inv.getItem(i).getItem());
					break;
				}
			}
		}
		BlockPos empty = nearestStorage(pos -> !delivered.contains(pos) && index.containsKey(pos) && index.get(pos).items().isEmpty());
		Trace.log("EXPAND", "leftovers=" + leftovers(inv) + " cat=" + expandCat + " emptyChest=" + Trace.pos(empty)
				+ " built=" + chestsBuilt + "/" + maxChests);
		if (empty != null) {
			delivered.add(empty);
			if (expandCat != null) logDirect("New " + expandCat + " chest at " + empty.toShortString());
			return chest(empty, Role.OVERFLOW);
		}
		if (chestsBuilt >= maxChests) return null;
		if (Inv.find(inv, s -> s.is(Items.CHEST)) >= 0) return placeVisit(Items.CHEST);
		if (table != null && (Inv.count(inv, s -> s.is(ItemTags.PLANKS)) >= 8 || Inv.count(inv, s -> s.is(ItemTags.LOGS)) >= 2)) {
			return new Visit(table, Kind.TABLE, null, new CraftWork(false, i -> {
				if (Inv.find(i, s -> s.is(Items.CHEST)) >= 0) return null;
				if (Inv.count(i, s -> s.is(ItemTags.PLANKS)) >= 8) return CHEST;
				return Inv.count(i, s -> s.is(ItemTags.LOGS)) > 0 ? PLANKS : null;
			}));
		}
		logDirect("Storage is full and there's no wood (8 planks / 2 logs) or crafting table to make a chest");
		return null;
	}

	private static int ironEquivalent(Inventory inv) {
		return Inv.count(inv, s -> s.is(Items.IRON_INGOT)) + 9 * Inv.count(inv, s -> s.is(Items.IRON_BLOCK));
	}

	private Visit placeVisit(Item item) {
		boolean chest = item == Items.CHEST;
		BlockPos spot = findSpot(chest);
		if (spot == null) {
			logDirect("No free spot next to the home chest for a " + item.getName(item.getDefaultInstance()).getString());
			if (chest) expandSteps = Integer.MAX_VALUE / 2;
			else stationSteps = Integer.MAX_VALUE / 2;
			return null;
		}
		if (!chest) stationSteps++;
		Visit v = new Visit(spot, Kind.PLACE, null, null);
		v.item = item;
		return v;
	}

	/**
	 * Air with a solid, non-interactive floor near the home chest, closest first. Chests also avoid touching
	 * another chest so they never merge into an existing one.
	 */
	private BlockPos findSpot(boolean chest) {
		SurvivalConfig.Home h = cfg.home();
		if (h == null) return null;
		Level level = ctx.world();
		BlockPos home = h.pos();
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		int r = Math.max(2, Math.min(chest ? 5 : 3, cfg.stationRadius));
		for (BlockPos pos : BlockPos.betweenClosed(home.offset(-r, -1, -r), home.offset(r, 1, r))) {
			BlockPos below = pos.below();
			BlockState floor = level.getBlockState(below);
			if (!level.getBlockState(pos).isAir() || !floor.isFaceSturdy(level, below, Direction.UP)
					|| floor.hasBlockEntity() || floor.is(Blocks.FARMLAND) || floor.getBlock() instanceof CraftingTableBlock) continue;
			// Keep a walkable gap: don't wall in the chest's front or the spot we stand on.
			if (pos.equals(home.above()) || !level.getBlockState(pos.above()).isAir()) continue;
			if (chest && touchesChest(level, pos)) continue;
			double d = pos.distSqr(home);
			if (d < 2 || d >= bestD) continue;
			bestD = d;
			best = pos.immutable();
		}
		return best;
	}

	private static boolean touchesChest(Level level, BlockPos pos) {
		for (Direction d : Direction.Plane.HORIZONTAL) {
			if (level.getBlockState(pos.relative(d)).getBlock() instanceof ChestBlock) return true;
		}
		return false;
	}

	private PathingCommand placeTick(Visit v, boolean calcFailed) {
		LocalPlayer p = ctx.player();
		Level level = ctx.world();
		BlockState at = level.getBlockState(v.pos);
		if (at.is(Blocks.CRAFTING_TABLE) || at.is(Blocks.FURNACE) || at.getBlock() instanceof ChestBlock
				|| at.getBlock() instanceof AnvilBlock) {
			finishVisit(v);
			return pause();
		}
		if (!at.isAir() || v.ticks > 200 || (calcFailed && v.ticks > 5)) return skip(v, "Couldn't place a block at " + v.pos.toShortString());
		int idx = Inv.find(p.getInventory(), s -> s.is(v.item));
		if (idx < 0) return skip(v, "Lost the block to place");
		if (p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(v.pos))) {
			return new PathingCommand(new GoalRunAway(2, v.pos), PathingCommandType.SET_GOAL_AND_PATH);
		}
		BlockPos below = v.pos.below();
		Vec3 top = Vec3.atCenterOf(below).add(0, 0.5, 0);
		if (p.getEyePosition().distanceTo(top) > 4.2) {
			return new PathingCommand(new GoalNear(v.pos, 2), PathingCommandType.SET_GOAL_AND_PATH);
		}
		Rotation rot = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), top, ctx.playerRotations());
		if (!human.look(rot, 30, 4) || v.ticks - v.lastUse < 10) return pause();
		v.lastUse = v.ticks;
		int hotbar = Inv.moveToHotbar(ctx, idx);
		if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(top, Direction.UP, below, false));
		return pause();
	}

	// ---------------------------------------------------------------- anvil repair

	/** Tool in the left slot, up to four units of its material in the right, take the result if we can pay. */
	private final class RepairWork implements Work {
		private final Set<Item> failed = new HashSet<>();
		private int phase, wait, tries;

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (!(menu instanceof AnvilMenu anvilMenu)) return true;
			LocalPlayer p = ctx.player();
			Inventory inv = p.getInventory();
			switch (phase) {
				case 0 -> {
					if (tries >= 6) return true;
					int toolIdx = -1;
					for (int i : repairable(inv, true)) {
						if (!failed.contains(inv.getItem(i).getItem())) {
							toolIdx = i;
							break;
						}
					}
					if (toolIdx < 0) return true;
					tries++;
					ItemStack tool = inv.getItem(toolIdx);
					int mat = Inv.find(inv, tool::isValidRepairItem);
					int quarter = Math.max(1, tool.getMaxDamage() / 4);
					int units = Math.min(4, (tool.getDamageValue() + quarter - 1) / quarter);
					failed.add(tool.getItem()); // one attempt per tool kind per visit
					int toolSlot = Inv.menuSlot(menu, toolIdx);
					Inv.click(ctx, menu, toolSlot, 0, ContainerInput.PICKUP);
					Inv.click(ctx, menu, AnvilMenu.INPUT_SLOT, 0, ContainerInput.PICKUP);
					moveCount(menu, Inv.menuSlot(menu, mat), AnvilMenu.ADDITIONAL_SLOT, units);
					phase = 1;
					wait = 0;
					return false;
				}
				case 1 -> {
					ItemStack result = menu.getSlot(AnvilMenu.RESULT_SLOT).getItem();
					int cost = anvilMenu.getCost();
					if (result.isEmpty() || cost <= 0) {
						if (++wait > 20) {
							logDirect("Anvil wouldn't repair " + menu.getSlot(AnvilMenu.INPUT_SLOT).getItem().getHoverName().getString());
							phase = 2;
						}
						return false;
					}
					if (cost >= 40 || (cost > p.experienceLevel && !p.hasInfiniteMaterials())) {
						logDirect("Can't repair " + result.getHoverName().getString() + ": costs " + cost
								+ " levels" + (cost >= 40 ? " (too expensive)" : ", have " + p.experienceLevel));
						phase = 2;
						return false;
					}
					Inv.click(ctx, menu, AnvilMenu.RESULT_SLOT, 0, ContainerInput.QUICK_MOVE);
					logDirect("Repaired " + result.getHoverName().getString() + " for " + cost + " levels");
					phase = 2;
					return false;
				}
				default -> {
					// Return whatever is left in the anvil (unrepaired tool, spare material).
					for (int slot : new int[]{AnvilMenu.INPUT_SLOT, AnvilMenu.ADDITIONAL_SLOT}) {
						if (menu.getSlot(slot).hasItem()) Inv.click(ctx, menu, slot, 0, ContainerInput.QUICK_MOVE);
					}
					phase = 0;
					return false;
				}
			}
		}
	}

	// ---------------------------------------------------------------- lava fuel

	/** A chest around home (home chest included) last seen holding a bucket or lava bucket. */
	private BlockPos knownBucket() {
		BlockPos me = ctx.playerFeet();
		BlockPos best = null;
		for (Map.Entry<BlockPos, ChestInfo> e : index.entrySet()) {
			Set<Item> items = e.getValue().items();
			if (!items.contains(Items.BUCKET) && !items.contains(Items.LAVA_BUCKET)) continue;
			if (best == null || e.getKey().distSqr(me) < best.distSqr(me)) best = e.getKey();
		}
		return best;
	}

	/** Lava mode with furnaces by home, but no bucket (empty or full) carried. */
	private boolean bucketless(Inventory inv) {
		return cfg.lavaFuelOnly && (!furnaces.isEmpty() || furnace != null || smelter != null)
				&& Inv.count(inv, s -> s.is(Items.BUCKET) || s.is(Items.LAVA_BUCKET)) == 0;
	}

	/** Furnace work is coming up (ore/charcoal to smelt or raw food to cook). */
	private boolean furnaceWorkAhead(Inventory inv) {
		return (smelter != null && planSmelt(inv) != null)
				|| (furnace != null && (Inv.count(inv, Inv::isRawFood) > 0 || Inv.count(inv, Resupply::isRawOre) > 0));
	}

	/** Get a lava bucket for the furnace: fill a bucket at a lava cauldron, crafting the bucket if needed. */
	private Visit lavaVisit() {
		if (!cfg.lavaFuelOnly || lavaSteps >= 4) return null;
		Inventory inv = ctx.player().getInventory();
		if (Inv.count(inv, s -> s.is(Items.LAVA_BUCKET)) > 0 || !furnaceWorkAhead(inv)) return null;
		lavaSteps++;
		return cauldronVisit(inv);
	}

	/**
	 * Top up every furnace by home with lava: open each one once per trip; an empty (or spent-bucket) fuel slot
	 * gets a lava bucket, fetching one from a lava cauldron first when we have none.
	 */
	private Visit fuelVisit() {
		if (!cfg.lavaFuelOnly || fuelSteps >= 16) return null;
		Inventory inv = ctx.player().getInventory();
		boolean lava = Inv.count(inv, s -> s.is(Items.LAVA_BUCKET)) > 0;
		if (bucketless(inv) && fuelSteps == 0) {
			fuelSteps++;
			Visit craft = cauldronVisit(inv); // no bucket: crafts one from 3 iron ingots, or warns
			if (craft != null) return craft;
		}
		if (fuelPending != null) {
			BlockPos f = fuelPending;
			if (!(ctx.world().getBlockState(f).getBlock() instanceof AbstractFurnaceBlock)) {
				fuelPending = null;
			} else if (lava) {
				fuelSteps++;
				fuelPending = null;
				return new Visit(f, Kind.FURNACE, null, new FuelWork());
			} else {
				Visit cv = cauldronVisit(inv);
				fuelPending = null; // one attempt; if the cauldron fails we move on
				if (cv != null) {
					fuelSteps++;
					fuelPending = f;
					return cv;
				}
			}
		}
		BlockPos me = ctx.playerFeet();
		BlockPos next = furnaces.stream().filter(f -> !fuelChecked.contains(f)
						&& ctx.world().getBlockState(f).getBlock() instanceof AbstractFurnaceBlock)
				.min(Comparator.comparingDouble(f -> f.distSqr(me))).orElse(null);
		if (next == null) return null;
		fuelChecked.add(next);
		fuelSteps++;
		return new Visit(next, Kind.FURNACE, null, new FuelWork());
	}

	/** A full lava cauldron to fill our bucket at, crafting a bucket first if needed; null (with a warning) if none. */
	private Visit cauldronVisit(Inventory inv) {
		if (Inv.count(inv, s -> s.is(Items.BUCKET)) == 0) {
			BlockPos stored = knownBucket();
			if (stored != null && bucketFetches++ < 2) return chest(stored, Role.SEARCH); // use a stored bucket first
			if (table != null && Inv.count(inv, s -> s.is(Items.IRON_INGOT)) >= 3) {
				return new Visit(table, Kind.TABLE, null, new CraftWork(false, i ->
						Inv.count(i, s -> s.is(Items.BUCKET) || s.is(Items.LAVA_BUCKET)) == 0
								&& Inv.count(i, s -> s.is(Items.IRON_INGOT)) >= 3 ? BUCKET : null));
			}
			warnLava("No bucket for lava fuel (put one in the home chest, or 3 iron ingots to craft one)");
			return null;
		}
		Level level = ctx.world();
		BlockPos me = ctx.playerFeet();
		BlockPos full = cauldrons.stream().filter(pos -> level.getBlockState(pos).is(Blocks.LAVA_CAULDRON))
				.min(Comparator.comparingDouble(pos -> pos.distSqr(me))).orElse(null);
		if (full == null) {
			warnLava(cauldrons.isEmpty() ? "No cauldrons within " + cfg.stationRadius + " blocks of home for lava fuel"
					: "Lava cauldrons are still refilling; furnace fuel skipped this trip");
			return null;
		}
		return new Visit(full, Kind.CAULDRON, null, null);
	}

	/** Swap a spent bucket out of the fuel slot and a lava bucket in; remember the furnace if we have none. */
	private final class FuelWork implements Work {
		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (!(menu instanceof AbstractFurnaceMenu)) return true;
			ItemStack f = menu.getSlot(1).getItem();
			if (f.is(Items.BUCKET)) {
				Inv.click(ctx, menu, 1, 0, ContainerInput.QUICK_MOVE);
				return false;
			}
			if (!f.isEmpty()) return true;
			int lava = Inv.find(ctx.player().getInventory(), s -> s.is(Items.LAVA_BUCKET));
			if (lava >= 0) {
				moveCount(menu, Inv.menuSlot(menu, lava), 1, 1);
				logDirect("Fuelled a furnace with lava");
			} else if (current != null) {
				fuelPending = current.pos;
			}
			return true;
		}
	}

	private void warnLava(String msg) {
		if (!lavaWarned) logDirect(msg);
		lavaWarned = true;
	}

	private PathingCommand cauldronTick(Visit v, boolean calcFailed) {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		if (Inv.count(inv, s -> s.is(Items.LAVA_BUCKET)) > 0) {
			finishVisit(v);
			return pause();
		}
		if (!ctx.world().getBlockState(v.pos).is(Blocks.LAVA_CAULDRON)) return skip(v, "Cauldron at " + v.pos.toShortString() + " is empty");
		if (v.ticks > 200 || (calcFailed && v.ticks > 5)) return skip(v, "Couldn't reach the lava cauldron at " + v.pos.toShortString());
		int bucket = Inv.find(inv, s -> s.is(Items.BUCKET));
		if (bucket < 0) return skip(v, "Lost the bucket");
		Optional<Rotation> rot = reachRotation(v.pos);
		if (rot.isEmpty()) return new PathingCommand(new GoalGetToBlock(v.pos), PathingCommandType.SET_GOAL_AND_PATH);
		if (!human.look(rot.get(), 30, 5) || v.ticks - v.lastUse < 10) return pause();
		v.lastUse = v.ticks;
		int hotbar = Inv.moveToHotbar(ctx, bucket);
		if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(v.pos).add(0, 0.4, 0), Direction.UP, v.pos, false);
		ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
		return pause();
	}

	/**
	 * Load the furnace fuel slot for about {@code items} smelts. Lava mode swaps the spent bucket out and a
	 * lava bucket in (100 items each); otherwise coal, then planks. Logs are never burned.
	 */
	private void loadFuel(AbstractContainerMenu menu, int items) {
		Inventory inv = ctx.player().getInventory();
		ItemStack f = menu.getSlot(1).getItem();
		if (cfg.lavaFuelOnly) {
			if (f.is(Items.BUCKET)) {
				Inv.click(ctx, menu, 1, 0, ContainerInput.QUICK_MOVE); // take the spent bucket home
				f = ItemStack.EMPTY;
			}
			if (!f.isEmpty()) return;
			if (menu instanceof AbstractFurnaceMenu fm && fm.isLit() && fm.getLitProgress() * 100 >= items) return;
			int lava = Inv.find(inv, s -> s.is(Items.LAVA_BUCKET));
			if (lava >= 0) {
				moveCount(menu, Inv.menuSlot(menu, lava), 1, 1);
				return;
			}
			// Bootstrap only: no bucket at all yet, so burn coal/charcoal (never logs) to smelt the iron for one.
			int coal = bucketless(inv) ? Inv.find(inv, s -> s.is(Items.COAL) || s.is(Items.CHARCOAL)) : -1;
			if (coal >= 0) moveCount(menu, Inv.menuSlot(menu, coal), 1, (items + 7) / 8);
			return;
		}
		if (!f.isEmpty()) return;
		int coal = Inv.find(inv, Inv::isFuel);
		if (coal >= 0) {
			moveCount(menu, Inv.menuSlot(menu, coal), 1, (items + 7) / 8);
			return;
		}
		int planks = Inv.find(inv, s -> s.is(ItemTags.PLANKS));
		if (planks >= 0) moveCount(menu, Inv.menuSlot(menu, planks), 1, (items * 2 + 2) / 3);
	}

	// ---------------------------------------------------------------- smelting

	/** Smelt {@code count} of {@code input}; done once we carry {@code want} of {@code output}. */
	private record SmeltJob(Predicate<ItemStack> input, int count, Item output, int want) {}

	private static boolean isRawOre(ItemStack s) {
		return !s.isEmpty() && (s.is(Items.RAW_IRON) || s.is(Items.RAW_COPPER) || s.is(Items.RAW_GOLD));
	}

	/** Ingots for missing tools / a shield, or charcoal for torches when there is no coal. */
	private SmeltJob planSmelt(Inventory inv) {
		int ironNeed = 0, copperNeed = 0;
		for (Inv.ToolType type : missingTools(inv)) {
			if (Inv.count(inv, s -> s.is(ItemTags.DIAMOND_TOOL_MATERIALS)) >= type.materials) continue;
			ironNeed += type.materials;
			if (Inv.count(inv, s -> s.is(ItemTags.IRON_TOOL_MATERIALS)) < type.materials) copperNeed += type.materials;
		}
		if (cfg.craftShield && shieldMissing()) ironNeed += 1;
		if (bucketless(inv)) ironNeed += 3;
		int iron = Inv.count(inv, s -> s.is(Items.IRON_INGOT));
		int rawIron = Inv.count(inv, s -> s.is(Items.RAW_IRON));
		if (ironNeed > iron && rawIron > 0) {
			int n = Math.min(rawIron, ironNeed - iron);
			return new SmeltJob(s -> s.is(Items.RAW_IRON), n, Items.IRON_INGOT, iron + n);
		}
		int copper = Inv.count(inv, s -> s.is(Items.COPPER_INGOT));
		int rawCopper = Inv.count(inv, s -> s.is(Items.RAW_COPPER));
		if (rawIron == 0 && iron < ironNeed && copperNeed > copper && rawCopper > 0) {
			int n = Math.min(rawCopper, copperNeed - copper);
			return new SmeltJob(s -> s.is(Items.RAW_COPPER), n, Items.COPPER_INGOT, copper + n);
		}
		int logs = Inv.count(inv, s -> s.is(ItemTags.LOGS_THAT_BURN));
		if (needTorches(inv) && Inv.count(inv, Inv::isFuel) == 0 && logs > 0) {
			int torches = Inv.count(inv, Inv::isTorch);
			int wanted = (int) Math.ceil((cfg.targetTorches - torches) / 4.0);
			// Keep some logs for sticks (and planks as furnace fuel).
			int n = Math.max(1, Math.min(Math.min(wanted, 16), logs / 2));
			return new SmeltJob(s -> s.is(ItemTags.LOGS_THAT_BURN), n, Items.CHARCOAL, n);
		}
		return null;
	}

	/** Move {@code n} items from menu slot {@code src} to {@code dst} with right clicks. */
	private void moveCount(AbstractContainerMenu menu, int src, int dst, int n) {
		int have = menu.getSlot(src).getItem().getCount();
		Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);
		if (n >= have) {
			Inv.click(ctx, menu, dst, 0, ContainerInput.PICKUP);
		} else {
			for (int i = 0; i < n; i++) Inv.click(ctx, menu, dst, 1, ContainerInput.PICKUP);
		}
		Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP); // put back whatever is left on the cursor
	}

	private final class SmeltWork implements Work {
		private static final int IN = 0, FUEL = 1, OUT = 2;
		private final SmeltJob job;
		private int phase, waited;

		SmeltWork(SmeltJob job) {
			this.job = job;
		}

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (!(menu instanceof AbstractFurnaceMenu furnaceMenu)) return true;
			Inventory inv = ctx.player().getInventory();
			switch (phase) {
				case 0 -> {
					if (menu.getSlot(OUT).hasItem()) Inv.click(ctx, menu, OUT, 0, ContainerInput.QUICK_MOVE);
					phase = 1;
					return false;
				}
				case 1 -> {
					ItemStack in = menu.getSlot(IN).getItem();
					if (!in.isEmpty() && !job.input().test(in)) {
						Inv.click(ctx, menu, IN, 0, ContainerInput.QUICK_MOVE); // make room; food goes back in later
						return false;
					}
					int need = job.count() - in.getCount();
					int idx = Inv.find(inv, job.input());
					if (need > 0 && idx >= 0) moveCount(menu, Inv.menuSlot(menu, idx), IN, need);
					phase = 2;
					return false;
				}
				case 2 -> {
					phase = 3;
					loadFuel(menu, Math.max(1, menu.getSlot(IN).getItem().getCount()));
					return false;
				}
				default -> {
					waited++;
					if (menu.getSlot(OUT).hasItem() && waited % 10 == 0) Inv.click(ctx, menu, OUT, 0, ContainerInput.QUICK_MOVE);
					boolean have = Inv.count(inv, s -> s.is(job.output())) >= job.want();
					boolean empty = !menu.getSlot(IN).hasItem() && !menu.getSlot(OUT).hasItem();
					boolean stalled = !furnaceMenu.isLit() && waited > 60;
					if (have || empty || stalled || waited > cfg.smeltWaitSeconds * 20) {
						if (menu.getSlot(OUT).hasItem()) Inv.click(ctx, menu, OUT, 0, ContainerInput.QUICK_MOVE);
						if (stalled && !have) logDirect("Furnace ran out of fuel");
						return true;
					}
					return false;
				}
			}
		}
	}

	// ---------------------------------------------------------------- crafting

	private record Recipe(String name, List<Predicate<ItemStack>> grid) {}

	private static Recipe recipe(String name, Predicate<ItemStack> m, Predicate<ItemStack> s, String... rows) {
		List<Predicate<ItemStack>> grid = new ArrayList<>();
		for (String row : rows) {
			for (char c : row.toCharArray()) grid.add(c == 'M' ? m : c == 'S' ? s : null);
		}
		return new Recipe(name, grid);
	}

	private static Recipe toolRecipe(Inv.ToolType type, TagKey<Item> tier) {
		Predicate<ItemStack> m = s -> s.is(tier);
		Predicate<ItemStack> stick = s -> s.is(Items.STICK);
		String name = type.name();
		return switch (type) {
			case PICKAXE -> recipe(name, m, stick, "MMM", " S ", " S ");
			case AXE -> recipe(name, m, stick, "MM ", "MS ", " S ");
			case SHOVEL -> recipe(name, m, stick, " M ", " S ", " S ");
			case SWORD -> recipe(name, m, stick, " M ", " M ", " S ");
		};
	}

	private static final Recipe PLANKS = recipe("PLANKS", s -> s.is(ItemTags.LOGS), null, "M  ", "   ", "   ");
	private static final Recipe STICKS = recipe("STICKS", s -> s.is(ItemTags.PLANKS), null, "M  ", "M  ", "   ");
	private static final Recipe TORCHES = recipe("TORCHES", Inv::isFuel, s -> s.is(Items.STICK), "M  ", "S  ", "   ");
	private static final Recipe BREAD = recipe("BREAD", s -> s.is(Items.WHEAT), null, "MMM", "   ", "   ");
	private static final Recipe SHIELD = recipe("SHIELD", s -> s.is(ItemTags.PLANKS), s -> s.is(Items.IRON_INGOT),
			"MSM", "MMM", " M ");
	private static final Recipe TABLE = recipe("TABLE", s -> s.is(ItemTags.PLANKS), null, "MM ", "MM ", "   ");
	private static final Recipe BONE_MEAL = recipe("BONE_MEAL", s -> s.is(Items.BONE), null, "M  ", "   ", "   ");
	private static final Recipe BONE_MEAL_BLOCK = recipe("BONE_MEAL_BLOCK", s -> s.is(Items.BONE_BLOCK), null, "M  ", "   ", "   ");
	private static final Recipe BUCKET = recipe("BUCKET", s -> s.is(Items.IRON_INGOT), null, "M M", " M ", "   ");
	private static final Recipe IRON_BLOCK = recipe("IRON_BLOCK", s -> s.is(Items.IRON_INGOT), null, "MMM", "MMM", "MMM");
	private static final Recipe ANVIL = recipe("ANVIL", s -> s.is(Items.IRON_BLOCK), s -> s.is(Items.IRON_INGOT),
			"MMM", " S ", "SSS");
	private static final Recipe CHEST = recipe("CHEST", s -> s.is(ItemTags.PLANKS), null, "MMM", "M M", "MMM");
	private static final Recipe FURNACE = recipe("FURNACE", s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS), null,
			"MMM", "M M", "MMM");

	private final class CraftWork implements Work {
		private final Set<String> failed = new HashSet<>();
		/** 2x2 grid in the player inventory instead of a crafting table. */
		private final boolean hand;
		private final Function<Inventory, Recipe> planner;
		private Recipe current;
		private int wait;

		CraftWork() {
			this(false, null);
		}

		CraftWork(boolean hand, Function<Inventory, Recipe> planner) {
			this.hand = hand;
			this.planner = planner;
		}

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (current != null) {
				if (menu.getSlot(CraftingMenu.RESULT_SLOT).hasItem()) {
					Inv.click(ctx, menu, CraftingMenu.RESULT_SLOT, 0, ContainerInput.QUICK_MOVE);
					clearGrid(menu);
					current = null;
				} else if (++wait > 20) {
					clearGrid(menu);
					failed.add(current.name());
					current = null;
				}
				return false;
			}
			if (failed.size() >= 4) return true;
			Inventory inv = ctx.player().getInventory();
			Recipe r = planner != null ? planner.apply(inv) : next(inv);
			if (r != null && failed.contains(r.name())) r = null;
			if (r == null) return true;
			if (!place(menu, r)) {
				clearGrid(menu);
				failed.add(r.name());
				return false;
			}
			current = r;
			wait = 0;
			return false;
		}

		private Recipe next(Inventory inv) {
			int logs = Inv.count(inv, s -> s.is(ItemTags.LOGS));
			int planks = Inv.count(inv, s -> s.is(ItemTags.PLANKS));
			int sticks = Inv.count(inv, s -> s.is(Items.STICK));
			for (Inv.ToolType type : upgrades(inv, Inv.count(inv, Resupply::isDiamond))) {
				Recipe base = toolRecipe(type, ItemTags.DIAMOND_TOOL_MATERIALS);
				Recipe tool = new Recipe("DIAMOND_" + base.name(), base.grid());
				if (failed.contains(tool.name())) continue;
				if (sticks < type.sticks) {
					if (planks >= 2 && !failed.contains(STICKS.name())) return STICKS;
					if (logs > 0 && !failed.contains(PLANKS.name())) return PLANKS;
					continue;
				}
				return tool;
			}
			for (Inv.ToolType type : missingTools(inv)) {
				TagKey<Item> tier = null;
				for (TagKey<Item> t : Inv.MATERIAL_TIERS) {
					if (Inv.count(inv, s -> s.is(t)) >= type.materials) {
						tier = t;
						break;
					}
				}
				Recipe tool = tier == null ? null : toolRecipe(type, tier);
				if (tool != null && failed.contains(tool.name())) continue;
				if (tier == null) {
					if (logs > 0 && !failed.contains(PLANKS.name())) return PLANKS;
					continue;
				}
				if (sticks < type.sticks) {
					int reserve = tier == ItemTags.WOODEN_TOOL_MATERIALS ? type.materials : 0;
					if (planks - reserve >= 2 && !failed.contains(STICKS.name())) return STICKS;
					if (logs > 0 && !failed.contains(PLANKS.name())) return PLANKS;
					continue;
				}
				return tool;
			}
			if (needTorches(inv) && Inv.count(inv, Inv::isFuel) > 0 && !failed.contains(TORCHES.name())) {
				if (sticks > 0) return TORCHES;
				if (planks >= 2 && !failed.contains(STICKS.name())) return STICKS;
				if (logs > 0 && !failed.contains(PLANKS.name())) return PLANKS;
			}
			if (cfg.craftShield && shieldMissing() && Inv.count(inv, s -> s.is(Items.IRON_INGOT)) > 0
					&& !failed.contains(SHIELD.name())) {
				if (planks >= 6) return SHIELD;
				if (logs > 0 && !failed.contains(PLANKS.name())) return PLANKS;
			}
			if (Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) >= 3
					&& !failed.contains(BREAD.name())) return BREAD;
			return null;
		}

		private int gridSlot(int k) {
			if (!hand) return 1 + k;
			int row = k / 3, col = k % 3;
			return row < 2 && col < 2 ? InventoryMenu.CRAFT_SLOT_START + row * 2 + col : -1;
		}

		/** Put one matching item in each grid cell the recipe uses. */
		private boolean place(AbstractContainerMenu menu, Recipe r) {
			Inventory inv = ctx.player().getInventory();
			for (int k = 0; k < 9; k++) {
				Predicate<ItemStack> want = r.grid().get(k);
				if (want == null) continue;
				int idx = Inv.find(inv, want);
				int dst = gridSlot(k);
				if (idx < 0 || dst < 0) return false;
				int src = Inv.menuSlot(menu, idx);
				Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);   // pick up stack
				Inv.click(ctx, menu, dst, 1, ContainerInput.PICKUP);   // drop one into the grid
				Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);   // put the rest back
			}
			return true;
		}

		private void clearGrid(AbstractContainerMenu menu) {
			for (int k = 1; k <= (hand ? 4 : 9); k++) {
				if (menu.getSlot(k).hasItem()) Inv.click(ctx, menu, k, 0, ContainerInput.QUICK_MOVE);
			}
		}
	}

	// ---------------------------------------------------------------- furnace

	private final class FurnaceWork implements Work {
		private Deque<Integer> queue;
		private boolean fueled;

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (queue == null) {
				queue = new ArrayDeque<>();
				queue.add(2); // collect cooked output first
				Inventory inv = ctx.player().getInventory();
				for (int i = 0; i < Inv.MAIN_SIZE; i++) {
					if (Inv.isRawFood(inv.getItem(i))) queue.add(Inv.menuSlot(menu, i));
				}
				if (menu instanceof FurnaceMenu && (!menu.getSlot(0).hasItem() || isRawOre(menu.getSlot(0).getItem()))) {
					// Spare raw ore smelts while we're away (only fits if no food went in).
					for (int i = 0; i < Inv.MAIN_SIZE; i++) {
						if (isRawOre(inv.getItem(i))) queue.add(Inv.menuSlot(menu, i));
					}
				}
			}
			if (drain(menu, queue)) return false;
			if (!fueled) {
				fueled = true;
				loadFuel(menu, Math.max(1, menu.getSlot(0).getItem().getCount()));
				return false;
			}
			return true;
		}
	}
}
