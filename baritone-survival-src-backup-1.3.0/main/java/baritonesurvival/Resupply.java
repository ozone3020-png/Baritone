package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Helper;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.AbstractFurnaceMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.BlastFurnaceBlock;
import net.minecraft.world.level.block.Block;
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
import java.util.function.Predicate;

/**
 * Trips home. The home chest is the inbox; chests and barrels around it are storage that gets sorted like a
 * copper golem would: an item goes to a storage chest that already holds that item, anything without a match
 * stays in the home chest. Supplies (food, tools, torches, shield, armor, crafting materials) are pulled from
 * any of them, missing tools/torches/bread are crafted at a nearby table and raw food is cooked in a furnace.
 */
final class Resupply implements Helper {
	private enum Kind { CHEST, TABLE, FURNACE }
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
		DELIVER
	}

	private enum Stage { DROP_OFF, HOME, SEARCH, CRAFT, COOK, HOME_FINAL, DELIVER, DONE }

	private interface Work {
		/** Do some clicks; return true when finished. */
		boolean step(AbstractContainerMenu menu);
	}

	private final class Visit {
		final BlockPos pos;
		final Kind kind;
		final Role role;
		final Work work;
		Phase phase = Phase.GO;
		int ticks;

		Visit(BlockPos pos, Kind kind, Role role, Work work) {
			this.pos = pos;
			this.kind = kind;
			this.role = role;
			this.work = work;
		}
	}

	/** Last seen contents of a container: items present, items it has room for, items that can be sorted out. */
	private record ChestInfo(Set<Item> items, Set<Item> accepts, Set<Item> sortable) {}

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;

	private Visit current;
	private Stage stage = Stage.DONE;
	private final Set<BlockPos> visited = new HashSet<>();
	private final Set<BlockPos> delivered = new HashSet<>();
	private final Map<BlockPos, ChestInfo> index = new HashMap<>();
	private List<BlockPos> storage = List.of();
	private BlockPos table, furnace;
	private boolean crafted, cooked;
	private int visits;
	private long cooldownUntil;
	private boolean forceNext;

	Resupply(IBaritone baritone, SurvivalConfig cfg) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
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
		String what = v.role != null ? v.role.name() : v.kind.name();
		return what.toLowerCase() + " " + v.phase.name().toLowerCase();
	}

	int knownStorage() {
		return storage.size();
	}

	void requestNext() {
		forceNext = true;
	}

	/** Why we should go home now, or null. Cheap enough to call every second. */
	String needReason(LocalPlayer p) {
		SurvivalConfig.Home home = cfg.home();
		if (!cfg.resupply || home == null || !home.dimension.equals(dimension(p.level()))) return null;
		if (forceNext) return "requested";
		if (System.currentTimeMillis() < cooldownUntil) return null;
		Inventory inv = p.getInventory();
		if (Inv.count(inv, Inv::isGoodFood) < cfg.minFoodItems) return "low on food";
		Set<Inv.ToolType> missing = missingTools(inv);
		if (!missing.isEmpty()) return "need " + missing.toString().toLowerCase();
		if (cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.minTorches) return "low on torches";
		if (cfg.depositWhenFull && Inv.emptyMainSlots(inv) == 0) return "inventory full";
		return null;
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
		visits = 0;
		logDirect("Heading home: " + reason);
		advance();
	}

	/** Combat or eating needs control: close any container and redo the current visit's approach. */
	void interrupt() {
		if (current == null) return;
		closeIfOpen();
		current.phase = Phase.GO;
		current.ticks = 0;
	}

	void abort(String message) {
		closeIfOpen();
		current = null;
		stage = Stage.DONE;
		cooldownUntil = System.currentTimeMillis() + cfg.resupplyCooldownSeconds * 1000L;
		if (message != null) logDirect(message);
	}

	PathingCommand tick(boolean calcFailed) {
		Visit v = current;
		if (v == null) return null;
		LocalPlayer p = ctx.player();
		v.ticks++;
		switch (v.phase) {
			case GO -> {
				if (!stationStillThere(v)) return skip(v, v.kind.name().toLowerCase() + " at " + v.pos.toShortString() + " is gone");
				if (calcFailed && v.ticks > 5) return skip(v, "Can't path to " + v.kind.name().toLowerCase() + " at " + v.pos.toShortString());
				GoalGetToBlock goal = new GoalGetToBlock(v.pos);
				boolean close = p.getEyePosition().distanceTo(Vec3.atCenterOf(v.pos)) <= 4.0;
				if (reachRotation(v.pos).isPresent() || (close && goal.isInGoal(ctx.playerFeet()))) {
					v.phase = Phase.OPEN;
					v.ticks = 0;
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
				baritone.getLookBehavior().updateTarget(rot, true);
				if (v.ticks % 10 == 3) {
					BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(v.pos), Direction.UP, v.pos, false);
					ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
				}
				if (v.ticks > 60) return skip(v, "Couldn't open " + v.kind.name().toLowerCase() + " at " + v.pos.toShortString());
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
				if (v.ticks == 6 && v.kind == Kind.CHEST) record(v.pos, menu);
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
		if (h == null || ++visits > 64) return null;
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
							&& (!index.containsKey(pos) || (needs && hasNeeded(index.get(pos)))));
					if (c != null) {
						visited.add(c);
						return chest(c, Role.SEARCH);
					}
					stage = Stage.CRAFT;
				}
				case CRAFT -> {
					stage = Stage.COOK;
					if (table != null && needCraft()) {
						crafted = true;
						return new Visit(table, Kind.TABLE, null, new CraftWork());
					}
				}
				case COOK -> {
					stage = Stage.HOME_FINAL;
					if (furnace != null) {
						cooked = true;
						return new Visit(furnace, Kind.FURNACE, null, new FurnaceWork());
					}
				}
				case HOME_FINAL -> {
					stage = Stage.DELIVER;
					if (crafted || cooked || homeHasCargo()) return chest(home, Role.HOME_FINAL);
				}
				case DELIVER -> {
					BlockPos c = nearestStorage(pos -> !delivered.contains(pos) && acceptsCarried(pos));
					if (c != null) {
						delivered.add(c);
						return chest(c, Role.DELIVER);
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
		if (v.kind == Kind.CHEST && p.containerMenu != p.inventoryMenu) record(v.pos, p.containerMenu);
		closeIfOpen();
		equipArmor();
		toolsToHotbar();
		if (cfg.useShield) Inv.equipShield(ctx);
		if (v.role == Role.HOME) scanStations(v.pos);
		advance();
	}

	private void complete() {
		cooldownUntil = System.currentTimeMillis() + cfg.resupplyCooldownSeconds * 1000L;
		Inventory inv = ctx.player().getInventory();
		Set<Inv.ToolType> missing = missingTools(inv);
		int food = Inv.count(inv, Inv::isGoodFood);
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
		Level level = ctx.world();
		int r = cfg.stationRadius;
		double bestTable = Double.MAX_VALUE, bestFurnace = Double.MAX_VALUE;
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
			} else if (b instanceof AbstractFurnaceBlock && !(b instanceof BlastFurnaceBlock) && d < bestFurnace) {
				bestFurnace = d;
				furnace = pos.immutable();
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
		};
	}

	private static boolean menuMatches(Kind kind, AbstractContainerMenu menu) {
		return switch (kind) {
			case TABLE -> menu instanceof CraftingMenu;
			case FURNACE -> menu instanceof AbstractFurnaceMenu;
			case CHEST -> !(menu instanceof CraftingMenu) && !(menu instanceof AbstractFurnaceMenu) && Inv.containerSlots(menu) > 0;
		};
	}

	// ---------------------------------------------------------------- storage index

	private void record(BlockPos pos, AbstractContainerMenu menu) {
		Set<Item> items = new HashSet<>(), accepts = new HashSet<>(), sortable = new HashSet<>();
		boolean free = false;
		for (int i = 0; i < Inv.containerSlots(menu); i++) {
			ItemStack s = menu.getSlot(i).getItem();
			if (s.isEmpty()) {
				free = true;
				continue;
			}
			items.add(s.getItem());
			if (s.getCount() < s.getMaxStackSize()) accepts.add(s.getItem());
			if (!keep(s) && !Inv.isTorch(s)) sortable.add(s.getItem());
		}
		if (free) accepts.addAll(items);
		index.put(pos, new ChestInfo(items, accepts, sortable));
	}

	private BlockPos nearestStorage(Predicate<BlockPos> filter) {
		if (!cfg.useStorageChests) return null;
		BlockPos me = ctx.player().blockPosition();
		return storage.stream().filter(filter).min(Comparator.comparingDouble(pos -> pos.distSqr(me))).orElse(null);
	}

	/** A storage chest (not home) that has room for this item and already holds it. */
	private boolean hasDestination(Item item) {
		if (!cfg.useStorageChests) return false;
		for (BlockPos pos : storage) {
			ChestInfo info = index.get(pos);
			if (info != null && info.accepts().contains(item)) return true;
		}
		return false;
	}

	private boolean acceptsCarried(BlockPos pos) {
		ChestInfo info = index.get(pos);
		if (info == null) return false;
		Inventory inv = ctx.player().getInventory();
		for (int i : depositable(inv)) if (info.accepts().contains(inv.getItem(i).getItem())) return true;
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
				|| (cfg.useShield && !Inv.isShield(p.getOffhandItem()) && Inv.find(inv, Inv::isShield) < 0);
	}

	private boolean hasNeeded(ChestInfo info) {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		boolean foodShort = Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems / 2;
		boolean torchShort = cfg.autoTorch && Inv.count(inv, Inv::isTorch) < cfg.minTorches;
		boolean shieldMissing = cfg.useShield && !Inv.isShield(p.getOffhandItem()) && Inv.find(inv, Inv::isShield) < 0;
		Set<Inv.ToolType> missing = missingTools(inv);
		boolean canCraft = table != null;
		for (Item item : info.items()) {
			ItemStack s = item.getDefaultInstance();
			if (foodShort && (Inv.isGoodFood(s) || (canCraft && s.is(Items.WHEAT)))) return true;
			if (missing.contains(Inv.toolType(s))) return true;
			if (torchShort && (Inv.isTorch(s) || (canCraft && Inv.isFuel(s)))) return true;
			if (shieldMissing && Inv.isShield(s)) return true;
			if (canCraft && !missing.isEmpty() && (s.is(Items.STICK) || s.is(ItemTags.PLANKS) || s.is(ItemTags.LOGS)
					|| Inv.MATERIAL_TIERS.stream().anyMatch(s::is))) return true;
		}
		return false;
	}

	private boolean needCraft() {
		Inventory inv = ctx.player().getInventory();
		return !missingTools(inv).isEmpty()
				|| (Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) >= 3)
				|| (needTorches(inv) && Inv.count(inv, Inv::isFuel) > 0);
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
		return s.isDamageableItem() || Inv.isGoodFood(s) || Inv.isEmergencyFood(s)
				|| Inv.armorSlot(s) != null || Inv.isKeepListed(s, cfg);
	}

	/** Inventory indices we're willing to unload (keeps a couple of throwaway stacks for Baritone). */
	private List<Integer> depositable(Inventory inv) {
		List<Integer> out = new ArrayList<>();
		int throwawayKept = 0;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty() || keep(s)) continue;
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
				stage = 1;
			}
			if (stage == 1) {
				if (drain(menu, queue)) return false;
				stage = 2;
				return false; // give the server a tick before planning withdrawals
			}
			if (stage == 2) {
				queue = withdrawSlots(menu);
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
				int best = Inv.bestTool(inv, t, 0);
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
					case HOME_FINAL -> !hasDestination(item);
					case DROP, DELIVER -> here.contains(item);
					case SEARCH -> false;
				};
				if (put) out.add(Inv.menuSlot(menu, i));
			}
			return out;
		}

		private Deque<Integer> withdrawSlots(AbstractContainerMenu menu) {
			Deque<Integer> out = new ArrayDeque<>();
			if (role == Role.DELIVER) return out;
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

			if (role == Role.HOME_FINAL) {
				// Pick up items from the inbox that belong in a sorted storage chest, keeping two slots spare.
				for (int i = 0; i < n && free[0] > 2; i++) {
					ItemStack s = menu.getSlot(i).getItem();
					if (!s.isEmpty() && !keep(s) && !Inv.isTorch(s) && hasDestination(s.getItem())) take.test(i);
				}
				return out;
			}

			Set<Inv.ToolType> missing = missingTools(inv);
			for (Inv.ToolType type : Inv.ToolType.values()) {
				int carried = Inv.bestTool(inv, type, cfg.minToolDurability);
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

			boolean craftingPossible = table != null;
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
				if (Inv.count(inv, Inv::isFuel) == 0) takeFirst(menu, n, Inv::isFuel, take);
				if (Inv.count(inv, s -> s.is(Items.STICK)) == 0) {
					takeFirst(menu, n, s -> s.is(Items.STICK), take);
					takeFirst(menu, n, s -> s.is(ItemTags.PLANKS), take);
				}
			}
			if (craftingPossible && food < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) < 3) {
				for (int k = 0; k < 2; k++) takeFirst(menu, n, s -> s.is(Items.WHEAT), take);
			}
			if (furnace != null && role == Role.HOME) {
				for (int i = 0; i < n; i++) if (Inv.isRawFood(menu.getSlot(i).getItem())) take.test(i);
				if (Inv.count(inv, Inv::isFuel) < 8) takeFirst(menu, n, Inv::isFuel, take);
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

		private void takeFirst(AbstractContainerMenu menu, int n, Predicate<ItemStack> p, Predicate<Integer> take) {
			for (int i = 0; i < n; i++) {
				ItemStack s = menu.getSlot(i).getItem();
				if (!s.isEmpty() && p.test(s) && take.test(i)) return;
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

	private final class CraftWork implements Work {
		private final Set<String> failed = new HashSet<>();
		private Recipe current;
		private int wait;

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
			Recipe r = next(ctx.player().getInventory());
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
			if (Inv.count(inv, Inv::isGoodFood) < cfg.targetFoodItems && Inv.count(inv, s -> s.is(Items.WHEAT)) >= 3
					&& !failed.contains(BREAD.name())) return BREAD;
			return null;
		}

		/** Put one matching item in each grid cell the recipe uses. */
		private boolean place(AbstractContainerMenu menu, Recipe r) {
			Inventory inv = ctx.player().getInventory();
			for (int k = 0; k < 9; k++) {
				Predicate<ItemStack> want = r.grid().get(k);
				if (want == null) continue;
				int idx = Inv.find(inv, want);
				if (idx < 0) return false;
				int src = Inv.menuSlot(menu, idx);
				Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);   // pick up stack
				Inv.click(ctx, menu, 1 + k, 1, ContainerInput.PICKUP); // drop one into the grid
				Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);   // put the rest back
			}
			return true;
		}

		private void clearGrid(AbstractContainerMenu menu) {
			for (int k = 1; k <= 9; k++) {
				if (menu.getSlot(k).hasItem()) Inv.click(ctx, menu, k, 0, ContainerInput.QUICK_MOVE);
			}
		}
	}

	// ---------------------------------------------------------------- furnace

	private final class FurnaceWork implements Work {
		private Deque<Integer> queue;

		@Override
		public boolean step(AbstractContainerMenu menu) {
			if (queue == null) {
				queue = new ArrayDeque<>();
				queue.add(2); // collect cooked output first
				Inventory inv = ctx.player().getInventory();
				for (int i = 0; i < Inv.MAIN_SIZE; i++) {
					if (Inv.isRawFood(inv.getItem(i))) queue.add(Inv.menuSlot(menu, i));
				}
				ItemStack fuelSlot = menu.getSlot(1).getItem();
				if (fuelSlot.isEmpty() || fuelSlot.getCount() < fuelSlot.getMaxStackSize()) {
					int fuel = Inv.find(inv, Inv::isFuel);
					if (fuel >= 0) queue.add(Inv.menuSlot(menu, fuel));
				}
			}
			return !drain(menu, queue);
		}
	}
}
