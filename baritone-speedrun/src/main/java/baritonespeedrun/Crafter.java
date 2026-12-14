package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.CraftingMenu;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * Crafts a queue of goals ("have at least N of item X"), auto-crafting planks and sticks on the way.
 * 2x2 recipes use the inventory grid; 3x3 recipes use a crafting table within 24 blocks, or one placed on the spot.
 */
final class Crafter {
	record Recipe(String name, Item output, int yield, List<Predicate<ItemStack>> grid) {
		boolean small() {
			for (int k = 0; k < 9; k++) if (grid.get(k) != null && (k / 3 == 2 || k % 3 == 2)) return false;
			return true;
		}
	}

	private static Recipe recipe(String name, Item out, int yield, Map<Character, Predicate<ItemStack>> key, String... rows) {
		List<Predicate<ItemStack>> grid = new ArrayList<>();
		for (int r = 0; r < 3; r++) {
			String row = r < rows.length ? rows[r] : "";
			for (int c = 0; c < 3; c++) grid.add(c < row.length() ? key.get(row.charAt(c)) : null);
		}
		return new Recipe(name, out, yield, grid);
	}

	static final Predicate<ItemStack> LOG = s -> s.is(ItemTags.LOGS);
	static final Predicate<ItemStack> PLANK = s -> s.is(ItemTags.PLANKS);
	static final Predicate<ItemStack> STICK = s -> s.is(Items.STICK);
	static final Predicate<ItemStack> STONE = s -> s.is(ItemTags.STONE_TOOL_MATERIALS);
	static final Predicate<ItemStack> FURNACE_STONE = s -> s.is(ItemTags.STONE_CRAFTING_MATERIALS);
	static final Predicate<ItemStack> IRON = s -> s.is(Items.IRON_INGOT);
	static final Predicate<ItemStack> DIAMOND = s -> s.is(Items.DIAMOND);

	static final Recipe PLANKS = recipe("planks", Items.OAK_PLANKS, 4, Map.of('L', LOG), "L");
	static final Recipe STICKS = recipe("sticks", Items.STICK, 4, Map.of('P', PLANK), "P", "P");
	static final Recipe TABLE = recipe("crafting_table", Items.CRAFTING_TABLE, 1, Map.of('P', PLANK), "PP", "PP");
	static final Recipe WOOD_PICK = recipe("wooden_pickaxe", Items.WOODEN_PICKAXE, 1, Map.of('M', PLANK, 'S', STICK), "MMM", " S ", " S ");
	static final Recipe STONE_PICK = recipe("stone_pickaxe", Items.STONE_PICKAXE, 1, Map.of('M', STONE, 'S', STICK), "MMM", " S ", " S ");
	static final Recipe STONE_SWORD = recipe("stone_sword", Items.STONE_SWORD, 1, Map.of('M', STONE, 'S', STICK), "M", "M", "S");
	static final Recipe STONE_AXE = recipe("stone_axe", Items.STONE_AXE, 1, Map.of('M', STONE, 'S', STICK), "MM", "MS", " S");
	static final Recipe STONE_SHOVEL = recipe("stone_shovel", Items.STONE_SHOVEL, 1, Map.of('M', STONE, 'S', STICK), "M", "S", "S");
	static final Recipe FURNACE = recipe("furnace", Items.FURNACE, 1, Map.of('M', FURNACE_STONE), "MMM", "M M", "MMM");
	static final Recipe IRON_PICK = recipe("iron_pickaxe", Items.IRON_PICKAXE, 1, Map.of('M', IRON, 'S', STICK), "MMM", " S ", " S ");
	static final Recipe IRON_SWORD = recipe("iron_sword", Items.IRON_SWORD, 1, Map.of('M', IRON, 'S', STICK), "M", "M", "S");
	/** Doors make air pockets underwater (ravines, shipwrecks, buried treasure). */
	static final Recipe DOORS = recipe("oak_door", Items.OAK_DOOR, 3, Map.of('P', PLANK), "PP", "PP", "PP");

	/** Doors need 6 planks of one wood type (mixed acacia/oak gave no result, seen live). Null if none has 6. */
	static Recipe doorsFrom(Inventory inv) {
		Map<Item, Integer> counts = new java.util.HashMap<>();
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack st = inv.getItem(i);
			if (PLANK.test(st)) counts.merge(st.getItem(), st.getCount(), Integer::sum);
		}
		return counts.entrySet().stream().filter(e -> e.getValue() >= 6).findFirst()
				.map(e -> recipe("door", Items.OAK_DOOR, 3, Map.of('P', st -> st.is(e.getKey())), "PP", "PP", "PP"))
				.orElse(null);
	}
	/** Village hay: 1 bale = 9 wheat = 3 bread, the runners' food. */
	static final Recipe WHEAT = recipe("wheat", Items.WHEAT, 9, Map.of('H', s -> s.is(Items.HAY_BLOCK)), "H");
	static final Recipe BREAD = recipe("bread", Items.BREAD, 1, Map.of('W', s -> s.is(Items.WHEAT)), "WWW");
	static final Recipe NUGGETS_TO_INGOT = recipe("iron_ingot", Items.IRON_INGOT, 1,
			Map.of('N', s -> s.is(Items.IRON_NUGGET)), "NNN", "NNN", "NNN");
	static final Recipe BUCKET = recipe("bucket", Items.BUCKET, 1, Map.of('M', IRON), "M M", " M ");
	/** Blocks blaze fireballs and arrows from the front; runners carry one into the fortress (user request). */
	/** 9 nuggets -> 1 ingot (3x3: needs a crafting table). */
	static final Recipe GOLD_INGOTS_FROM_NUGGETS = recipe("gold_ingot_from_nuggets", Items.GOLD_INGOT, 1, Map.of('N', s -> s.is(Items.GOLD_NUGGET)), "NNN", "NNN", "NNN");
	static final Recipe GOLD_INGOTS =recipe("gold_ingot", Items.GOLD_INGOT, 9, Map.of('B', s -> s.is(Items.GOLD_BLOCK)), "B");
	/** One gold piece keeps piglins neutral (guide 26.3 §3.1). Boots: the cheapest (4 ingots). */
	static final Recipe GOLD_BOOTS = recipe("golden_boots", Items.GOLDEN_BOOTS, 1, Map.of('G', s -> s.is(Items.GOLD_INGOT)), "G G", "G G");
	static final Recipe SHIELD = recipe("shield", Items.SHIELD, 1, Map.of('W', PLANK, 'I', IRON), "WIW", "WWW", " W ");
	static final Recipe FLINT_STEEL = recipe("flint_and_steel", Items.FLINT_AND_STEEL, 1,
			Map.of('I', IRON, 'F', s -> s.is(Items.FLINT)), "IF");
	static final Recipe DIAMOND_PICK = recipe("diamond_pickaxe", Items.DIAMOND_PICKAXE, 1, Map.of('M', DIAMOND, 'S', STICK), "MMM", " S ", " S ");
	static final Recipe BLAZE_POWDER = recipe("blaze_powder", Items.BLAZE_POWDER, 2, Map.of('R', s -> s.is(Items.BLAZE_ROD)), "R");
	static final Recipe EYE = recipe("ender_eye", Items.ENDER_EYE, 1,
			Map.of('P', s -> s.is(Items.ENDER_PEARL), 'B', s -> s.is(Items.BLAZE_POWDER)), "PB");

	record Goal(Recipe recipe, int want) {}

	private final IPlayerContext ctx;
	private final World world;
	private final Deque<Goal> goals = new ArrayDeque<>();
	private Recipe current;
	private int wait, openTicks, totalTicks;
	private BlockPos table, placedTable;
	private int reclaimTicks, tablesBefore, noRoomTicks;
	private String failure;

	Crafter(IBaritone baritone, World world) {
		this.ctx = baritone.getPlayerContext();
		this.world = world;
	}

	void request(Goal... list) {
		goals.clear();
		goals.addAll(List.of(list));
		current = null;
		failure = null;
		totalTicks = 0;
		noRoomTicks = 0;
	}

	boolean done() {
		return goals.isEmpty() && failure == null;
	}

	String failure() {
		return failure;
	}

	private static int have(Inventory inv, Item item) {
		if (item == Items.OAK_PLANKS) return Inv.count(inv, PLANK);
		if (item == Items.OAK_DOOR) return Inv.count(inv, st -> st.is(ItemTags.WOODEN_DOORS));
		return Inv.count(inv, item);
	}

	/** One tick of crafting. Returns a pathing command while working, null once done or failed. */
	PathingCommand tick() {
		LocalPlayer p = ctx.player();
		Inventory inv = p.getInventory();
		Inv.returnCarried(ctx, p.containerMenu);
		if (++totalTicks > 20 * 60) return fail("crafting took over 60s");
		while (!goals.isEmpty() && have(inv, goals.peek().recipe().output()) >= goals.peek().want()) goals.poll();
		if (goals.isEmpty() && current == null) {
			close();
			return null;
		}
		AbstractContainerMenu menu = p.containerMenu;

		if (current != null) {
			if (menu.getSlot(0).hasItem()) {
				Inv.click(ctx, menu, 0, 0, ContainerInput.QUICK_MOVE);
				clearGrid(menu);
				current = null;
			} else if (++wait > 20) {
				StringBuilder grid = new StringBuilder();
				int n = menu instanceof InventoryMenu ? 4 : 9;
				for (int k = 1; k <= n; k++) {
					var st = menu.getSlot(k).getItem();
					grid.append(st.isEmpty() ? "-" : net.minecraft.core.registries.BuiltInRegistries.ITEM.getKey(st.getItem()).getPath()).append(k % 3 == 0 && n == 9 ? " | " : " ");
				}
				String why = "no result for " + current.name() + " in " + menu.getClass().getSimpleName() + " [" + grid.toString().trim() + "]";
				clearGrid(menu);
				return fail(why);
			}
			return pause();
		}

		Recipe r = resolve(inv, goals.peek().recipe());
		if (r == null) return fail("missing ingredients for " + goals.peek().recipe().name() + " (" + missing(inv, goals.peek().recipe()) + ")");
		boolean big = !r.small();
		if (big && !(menu instanceof CraftingMenu)) return openTable(inv);
		if (!big && !(menu instanceof CraftingMenu) && menu != p.inventoryMenu) close();
		menu = p.containerMenu;
		if (!place(menu, r, menu instanceof InventoryMenu)) {
			clearGrid(menu);
			return fail("could not lay out " + r.name());
		}
		current = r;
		wait = 0;
		return pause();
	}

	/** The recipe to craft now: the goal itself, or the planks/sticks it is missing. */
	private Recipe resolve(Inventory inv, Recipe goal) {
		if (has(inv, goal)) return goal;
		int sticksNeeded = (int) goal.grid().stream().filter(g -> g == STICK).count();
		int planksNeeded = (int) goal.grid().stream().filter(g -> g == PLANK).count();
		if (sticksNeeded > Inv.count(inv, Items.STICK)) {
			if (Inv.count(inv, PLANK) >= 2) return STICKS;
			if (Inv.count(inv, LOG) > 0) return PLANKS;
			return null;
		}
		if (planksNeeded > Inv.count(inv, PLANK) && Inv.count(inv, LOG) > 0) return PLANKS;
		return null;
	}

	private static boolean has(Inventory inv, Recipe r) {
		Map<Predicate<ItemStack>, Integer> need = new java.util.IdentityHashMap<>();
		for (Predicate<ItemStack> g : r.grid()) if (g != null) need.merge(g, 1, Integer::sum);
		for (var e : need.entrySet()) if (Inv.count(inv, e.getKey()) < e.getValue()) return false;
		return true;
	}

	private static String missing(Inventory inv, Recipe r) {
		StringBuilder sb = new StringBuilder();
		for (Predicate<ItemStack> g : r.grid()) if (g != null && Inv.count(inv, g) == 0) {
			sb.append(g == LOG ? "logs" : g == PLANK ? "planks" : g == STICK ? "sticks" : g == STONE ? "cobble" : g == IRON ? "iron" : "item").append(' ');
		}
		return sb.toString().trim();
	}

	private PathingCommand openTable(Inventory inv) {
		LocalPlayer p = ctx.player();
		if (table == null || !ctx.world().getBlockState(table).is(Blocks.CRAFTING_TABLE)) {
			// Runners carry the table: only reuse one within a few blocks, never walk (and scaffold) back to it.
			table = world.nearest(List.of(Blocks.CRAFTING_TABLE), 1, b -> b.distSqr(p.blockPosition()) < 5 * 5 && world.inReach(b)).orElse(null);
		}
		if (table == null) {
			if (Inv.count(inv, Items.CRAFTING_TABLE) == 0) {
				if (Inv.count(inv, PLANK) >= 4) return craftInline(TABLE);
				if (Inv.count(inv, LOG) > 0) return craftInline(PLANKS);
				return fail("no crafting table and no wood");
			}
			var spot = world.placeSpot(false);
			if (spot.isEmpty() && noRoomTicks > 10) {
				// Shaft / 1-wide tunnel: dig a niche in the wall for the table instead of giving up.
				var wall = world.nicheWall();
				if (wall.isPresent()) {
					world.breakBlock(wall.get());
					noRoomTicks++;
					return pause();
				}
			}
			if (spot.isEmpty()) {
				// Standing in a tree / on a ledge: step away and look again before giving up.
				if (++noRoomTicks > 20 * 6) return fail("no room to place a crafting table at " + World.pos(p.blockPosition()) + " standing on " + ctx.world().getBlockState(p.blockPosition().below()).getBlock().getName().getString() + ", wall niche " + world.nicheWall().isPresent());
				return new PathingCommand(new baritone.api.pathing.goals.GoalRunAway(4, p.blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
			}
			noRoomTicks = 0;
			Inv.hold(ctx, s -> s.is(Items.CRAFTING_TABLE));
			world.useOn(spot.get().below(), Direction.UP);
			table = spot.get();
			placedTable = table;
			openTicks = 0;
			return pause();
		}
		if (!world.inReach(table)) return new PathingCommand(new GoalGetToBlock(table), PathingCommandType.SET_GOAL_AND_PATH);
		if (openTicks++ % 10 == 0) world.useOn(table, Direction.UP);
		if (openTicks > 60) {
			table = null;
			return fail("crafting table would not open");
		}
		return pause();
	}

	/** Craft a single 2x2 recipe right away (used to make the table itself). */
	private PathingCommand craftInline(Recipe r) {
		LocalPlayer p = ctx.player();
		if (p.containerMenu != p.inventoryMenu) close();
		if (!place(p.inventoryMenu, r, true)) return fail("could not lay out " + r.name());
		current = r;
		wait = 0;
		return pause();
	}

	private PathingCommand fail(String why) {
		failure = why;
		goals.clear();
		current = null;
		close();
		return null;
	}

	/**
	 * Pick the table we placed back up (axe if we have one) so the next craft needs no wood and no walk.
	 * Returns a command while working, null when done.
	 */
	PathingCommand reclaim() {
		if (placedTable == null) return null;
		LocalPlayer p = ctx.player();
		close();
		if (reclaimTicks++ == 0) tablesBefore = Inv.count(p.getInventory(), Items.CRAFTING_TABLE);
		if (reclaimTicks > 20 * 12 || Inv.count(p.getInventory(), Items.CRAFTING_TABLE) > tablesBefore) {
			placedTable = null;
			reclaimTicks = 0;
			return null;
		}
		if (ctx.world().getBlockState(placedTable).is(Blocks.CRAFTING_TABLE)) {
			if (!world.inReach(placedTable)) return new PathingCommand(new GoalGetToBlock(placedTable), PathingCommandType.SET_GOAL_AND_PATH);
			world.breakBlock(placedTable);
			return pause();
		}
		var drop = world.droppedItem(st -> st.is(Items.CRAFTING_TABLE), 8);
		if (drop.isPresent()) return new PathingCommand(new baritone.api.pathing.goals.GoalBlock(drop.get().blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
		return pause();
	}

	void close() {
		LocalPlayer p = ctx.player();
		if (p == null) return;
		Inv.returnCarried(ctx, p.containerMenu);
		if (p.containerMenu != p.inventoryMenu) p.closeContainer();
		Inv.returnCarried(ctx, p.inventoryMenu);
		// The 2x2 grid is never "closed": an interrupted craft left items (an iron ingot!) stranded there.
		for (int k = 1; k <= 4; k++) {
			if (p.inventoryMenu.getSlot(k).hasItem()) Inv.click(ctx, p.inventoryMenu, k, 0, ContainerInput.QUICK_MOVE);
		}
		if (p.inventoryMenu.getSlot(0).hasItem() && current != null) Inv.click(ctx, p.inventoryMenu, 0, 0, ContainerInput.QUICK_MOVE);
		current = null;
	}

	private boolean place(AbstractContainerMenu menu, Recipe r, boolean hand) {
		Inventory inv = ctx.player().getInventory();
		for (int k = 0; k < 9; k++) {
			Predicate<ItemStack> want = r.grid().get(k);
			if (want == null) continue;
			int dst = hand ? (k / 3 < 2 && k % 3 < 2 ? InventoryMenu.CRAFT_SLOT_START + (k / 3) * 2 + k % 3 : -1) : 1 + k;
			int idx = Inv.find(inv, want);
			if (idx < 0 || dst < 0) return false;
			int src = Inv.menuSlot(menu, idx);
			Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);
			Inv.click(ctx, menu, dst, 1, ContainerInput.PICKUP);
			Inv.click(ctx, menu, src, 0, ContainerInput.PICKUP);
		}
		return true;
	}

	private void clearGrid(AbstractContainerMenu menu) {
		int n = menu instanceof InventoryMenu ? 4 : 9;
		for (int k = 1; k <= n; k++) if (menu.getSlot(k).hasItem()) Inv.click(ctx, menu, k, 0, ContainerInput.QUICK_MOVE);
	}

	static PathingCommand pause() {
		return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
	}
}
