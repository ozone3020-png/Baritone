package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalGetToBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.Helper;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.SaplingBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Underground tree farm. When wood runs low in a cave, the bot plants saplings where there is a tall enough air
 * column (placing dirt on stone and a torch for light if needed), bone-meals them, chops the grown trunks,
 * replants and collects logs/saplings/apples. Plots are remembered per world so it comes back to them.
 */
final class TreeFarmer implements Helper {
	private enum Type { DIRT, TORCH, PLANT, BONEMEAL, CHOP, PICKUP, CIRCLE }

	private record Task(Type type, BlockPos pos, ItemEntity item) {}

	/** Saplings that grow from a single block (dark/pale oak need 2x2). */
	private static final Set<Item> SAPLINGS = Set.of(Items.OAK_SAPLING, Items.BIRCH_SAPLING, Items.SPRUCE_SAPLING,
			Items.JUNGLE_SAPLING, Items.ACACIA_SAPLING, Items.CHERRY_SAPLING);
	private static final Set<Item> DROPS = Set.of(Items.APPLE, Items.STICK);
	private static final int TRUNK = 7, REACH_SQ = 18;
	private static final double REACH = 4.4;

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	private final Humanizer human;

	private boolean active;
	private Task task;
	private int ticks, taskTicks, wait, chopped, planted;
	private long cooldownUntil;
	private final Set<BlockPos> skipped = new HashSet<>();
	private final Set<Integer> skippedItems = new HashSet<>();
	/** Plots whose tree we cut this job: wait around them for a sapling before leaving. */
	private final Set<BlockPos> cleared = new HashSet<>();
	private int circleTicks, waypoint;
	/** Job started on a trip home because wood is short: bone-meal regardless of what we carry. */
	private boolean forceLow;
	/** False when the chests around home hold logs or planks (set by Resupply); then carried wood doesn't matter. */
	private BooleanSupplier storageOutOfWood = () -> true;
	private static final int[][] AROUND = {{3, 0}, {2, 2}, {0, 3}, {-2, 2}, {-3, 0}, {-2, -2}, {0, -3}, {2, -2}};

	TreeFarmer(IBaritone baritone, SurvivalConfig cfg, Humanizer human) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.human = human;
	}

	boolean active() {
		return active;
	}

	String status() {
		return task == null ? "tree farm" : "trees: " + task.type().name().toLowerCase();
	}

	static boolean isSapling(ItemStack s) {
		return !s.isEmpty() && SAPLINGS.contains(s.getItem());
	}

	void setStorageOutOfWood(BooleanSupplier s) {
		storageOutOfWood = s;
	}

	/** Short on wood: little carried and none stored at home. */
	private boolean woodLow(Inventory inv) {
		return wood(inv) < cfg.minWood && storageOutOfWood.getAsBoolean();
	}

	static int wood(Inventory inv) {
		return Inv.count(inv, s -> s.is(ItemTags.LOGS)) + Inv.count(inv, s -> s.is(ItemTags.PLANKS)) / 4;
	}

	/** Known plots in this world and dimension within treeRange. */
	List<BlockPos> plotsNear(LocalPlayer p) {
		List<BlockPos> out = new ArrayList<>();
		String world = SurvivalConfig.worldKey(), dim = p.level().dimension().identifier().toString();
		double r2 = (double) cfg.treeRange * cfg.treeRange;
		for (SurvivalConfig.TreePlot t : cfg.trees) {
			if (world.equals(t.world) && dim.equals(t.dimension) && t.pos().distSqr(p.blockPosition()) <= r2) out.add(t.pos());
		}
		return out;
	}

	/** Called about every two seconds while the bot is otherwise idle. Returns true when a job starts. */
	boolean wants(LocalPlayer p) {
		if (!cfg.treeFarm || active || System.currentTimeMillis() < cooldownUntil) return false;
		Level level = p.level();
		Inventory inv = p.getInventory();
		boolean low = woodLow(inv);
		List<BlockPos> plots = plotsNear(p);
		forgetBroken(level, plots);
		boolean grown = false, nearGrown = false, needsCare = false;
		for (BlockPos pos : plots) {
			BlockState s = level.getBlockState(pos);
			if (s.is(BlockTags.LOGS)) {
				grown = true;
				if (pos.distSqr(p.blockPosition()) < 100) nearGrown = true;
			} else if (s.isAir() && Inv.find(inv, TreeFarmer::isSapling) >= 0) {
				needsCare = true;
			} else if (s.getBlock() instanceof SaplingBlock && low && Inv.find(inv, x -> x.is(Items.BONE_MEAL)) >= 0) {
				needsCare = true;
			}
		}
		boolean expand = low && underground(p) && plots.size() < cfg.treePlots && Inv.find(inv, TreeFarmer::isSapling) >= 0;
		if (expand) {
			int added = claimNewPlots(p, cfg.treePlots - plots.size());
			if (added > 0) logDirect("Low on wood: planting " + added + " tree" + (added > 1 ? "s" : "") + " here");
			expand = added > 0;
		}
		if ((low && (grown || needsCare)) || nearGrown || expand) {
			active = true;
			task = null;
			ticks = taskTicks = wait = chopped = planted = 0;
			skipped.clear();
			skippedItems.clear();
			cleared.clear();
			circleTicks = 0;
			return true;
		}
		cooldownUntil = System.currentTimeMillis() + 10_000;
		return false;
	}

	/**
	 * On a trip home: adopt saplings and grown trees around {@code center} as plots, then tend them. A grown tree
	 * is always chopped (and its stump replanted); with {@code lowWood} saplings are also bone-mealed to grow
	 * now. Returns true when there is something to do.
	 */
	boolean startAt(BlockPos center, int radius, boolean lowWood) {
		if (!cfg.treeFarm) return false;
		LocalPlayer p = ctx.player();
		Level level = p.level();
		String world = SurvivalConfig.worldKey(), dim = level.dimension().identifier().toString();
		List<BlockPos> known = plotsNear(p);
		boolean added = false;
		for (BlockPos pos : BlockPos.betweenClosed(center.offset(-radius, -4, -radius), center.offset(radius, 4, radius))) {
			BlockState s = level.getBlockState(pos);
			boolean sapling = s.getBlock() instanceof SaplingBlock && SAPLINGS.contains(s.getBlock().asItem());
			if (!sapling && !isTrunkBase(level, pos)) continue;
			BlockPos im = pos.immutable();
			if (known.contains(im)) continue;
			cfg.trees.add(new SurvivalConfig.TreePlot(world, dim, im));
			known.add(im);
			added = true;
		}
		if (added) cfg.save();
		boolean work = false;
		for (BlockPos pos : known) {
			if (pos.distSqr(center) > (double) (radius + 2) * (radius + 2)) continue;
			BlockState s = level.getBlockState(pos);
			boolean grown = s.is(BlockTags.LOGS) || logAbove(level, pos) != null;
			if (grown || (lowWood && (s.getBlock() instanceof SaplingBlock || s.isAir()))) work = true;
		}
		if (!work) return false;
		active = true;
		forceLow = lowWood;
		task = null;
		ticks = taskTicks = wait = chopped = planted = 0;
		skipped.clear();
		skippedItems.clear();
		cleared.clear();
		circleTicks = 0;
		return true;
	}

	void interrupt() {
		task = null;
		stopBreaking();
	}

	void stop() {
		if (!active) return;
		stopBreaking();
		active = false;
		forceLow = false;
		task = null;
		if (chopped > 0 || planted > 0) logDirect("Trees: chopped " + chopped + " logs, planted " + planted);
		cooldownUntil = System.currentTimeMillis() + 30_000;
	}

	PathingCommand tick(boolean calcFailed) {
		if (!active) return null;
		LocalPlayer p = ctx.player();
		if (++ticks > cfg.treeMaxSeconds * 20 || Inv.emptyMainSlots(p.getInventory()) == 0) {
			stop();
			return null;
		}
		if (wait > 0) {
			wait--;
			return pause();
		}
		if (task == null || !valid(task)) {
			stopBreaking();
			task = next(p);
			taskTicks = 0;
			if (task == null) {
				stop();
				return null;
			}
		}
		boolean circling = task.type() == Type.CIRCLE;
		if (!circling && (++taskTicks > 300 || (calcFailed && taskTicks > 5))) {
			if (task.type() == Type.PICKUP) skippedItems.add(task.item().getId());
			else skipped.add(task.pos());
			stopBreaking();
			task = null;
			return pause();
		}
		return switch (task.type()) {
			case DIRT -> place(p, task.pos(), s -> s.is(Items.DIRT) || s.is(Items.GRASS_BLOCK) || s.is(Items.MOSS_BLOCK), Type.DIRT);
			case TORCH -> place(p, task.pos(), Inv::isTorch, Type.TORCH);
			case PLANT -> place(p, task.pos(), TreeFarmer::isSapling, Type.PLANT);
			case BONEMEAL -> bonemeal(p, task.pos());
			case CHOP -> chop(p, task.pos());
			case PICKUP -> new PathingCommand(new GoalBlock(task.item().blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
			case CIRCLE -> circle(p, task.pos(), calcFailed);
		};
	}

	// ---------------------------------------------------------------- planning

	private Task next(LocalPlayer p) {
		Level level = p.level();
		Inventory inv = p.getInventory();
		BlockPos me = p.blockPosition();
		boolean low = forceLow || woodLow(inv);
		boolean hasSapling = Inv.find(inv, TreeFarmer::isSapling) >= 0;
		boolean hasDirt = Inv.find(inv, s -> s.is(Items.DIRT) || s.is(Items.GRASS_BLOCK) || s.is(Items.MOSS_BLOCK)) >= 0;
		boolean hasTorch = Inv.find(inv, Inv::isTorch) >= 0;
		boolean hasMeal = Inv.find(inv, s -> s.is(Items.BONE_MEAL)) >= 0;
		List<Task> options = new ArrayList<>();
		List<BlockPos> plots = plotsNear(p);
		for (BlockPos plot : plots) {
			if (skipped.contains(plot)) continue;
			BlockState at = level.getBlockState(plot);
			BlockState under = level.getBlockState(plot.below());
			if (at.is(BlockTags.LOGS) || logAbove(level, plot) != null) {
				BlockPos log = logAbove(level, plot);
				if (log != null && !skipped.contains(log)) options.add(new Task(Type.CHOP, log, null));
				continue;
			}
			if (at.getBlock() instanceof SaplingBlock) {
				if (low && hasMeal) options.add(new Task(Type.BONEMEAL, plot, null));
				continue;
			}
			if (!at.isAir() && !at.canBeReplaced()) continue;
			if (under.isAir() && hasDirt) {
				options.add(new Task(Type.DIRT, plot.below(), null));
				continue;
			}
			if (!hasSapling || !Blocks.OAK_SAPLING.defaultBlockState().canSurvive(level, plot)) continue;
			BlockPos torch = level.getLightEngine().getLayerListener(LightLayer.BLOCK).getLightValue(plot) < 9 && hasTorch ? torchSpot(level, plot) : null;
			options.add(torch != null ? new Task(Type.TORCH, torch, null) : new Task(Type.PLANT, plot, null));
		}
		if (!plots.isEmpty()) {
			AABB box = new AABB(me).inflate(12, 6, 12);
			for (ItemEntity e : level.getEntitiesOfClass(ItemEntity.class, box, e -> !skippedItems.contains(e.getId()))) {
				ItemStack s = e.getItem();
				if (!(isSapling(s) || s.is(ItemTags.LOGS) || DROPS.contains(s.getItem()))) continue;
				if (plots.stream().anyMatch(pl -> pl.distSqr(e.blockPosition()) < 64)) options.add(new Task(Type.PICKUP, e.blockPosition(), e));
			}
		}
		// Nothing else to do and no sapling for a tree we just cut: hang around it until one drops.
		if (options.isEmpty() && !hasSapling) {
			for (BlockPos plot : cleared) {
				if (!skipped.contains(plot) && level.getBlockState(plot).isAir()) return new Task(Type.CIRCLE, plot, null);
			}
		}
		Task best = null;
		double bestD = Double.MAX_VALUE;
		for (Task t : options) {
			// Finish chopping before wandering off; otherwise nearest first.
			double d = t.pos().distSqr(me) - (t.type() == Type.CHOP ? 50 : 0);
			if (d < bestD) {
				bestD = d;
				best = t;
			}
		}
		return best;
	}

	/** Bottom of a natural trunk: a log on soil with at least two more logs above and leaves near the top. */
	private static boolean isTrunkBase(Level level, BlockPos pos) {
		if (!level.getBlockState(pos).is(BlockTags.LOGS) || !level.getBlockState(pos.below()).is(BlockTags.DIRT)) return false;
		if (!level.getBlockState(pos.above()).is(BlockTags.LOGS) || !level.getBlockState(pos.above(2)).is(BlockTags.LOGS)) return false;
		for (BlockPos q : BlockPos.betweenClosed(pos.offset(-2, 2, -2), pos.offset(2, TRUNK + 2, 2))) {
			if (level.getBlockState(q).is(BlockTags.LEAVES)) return true;
		}
		return false;
	}

	/** Lowest log in the trunk column above the plot (including the plot), or null. */
	private static BlockPos logAbove(Level level, BlockPos plot) {
		for (int dy = 0; dy <= TRUNK + 1; dy++) {
			BlockPos pos = plot.above(dy);
			if (level.getBlockState(pos).is(BlockTags.LOGS)) return pos;
		}
		return null;
	}

	private boolean valid(Task t) {
		Level level = ctx.world();
		BlockState s = level.getBlockState(t.pos());
		return switch (t.type()) {
			case DIRT, TORCH, PLANT -> s.isAir() || s.canBeReplaced();
			case BONEMEAL -> s.getBlock() instanceof SaplingBlock;
			case CHOP -> s.is(BlockTags.LOGS);
			case PICKUP -> t.item().isAlive() && !t.item().isRemoved();
			// Re-planned every couple of seconds so a dropped sapling nearby gets picked up first.
			case CIRCLE -> Inv.find(ctx.player().getInventory(), TreeFarmer::isSapling) < 0 && circleTicks % 40 != 39;
		};
	}

	/** Pick up to {@code want} new plots near the player: 7+ tall air column, a floor, 3 blocks from other plots. */
	private int claimNewPlots(LocalPlayer p, int want) {
		Level level = p.level();
		Inventory inv = p.getInventory();
		boolean hasDirt = Inv.find(inv, s -> s.is(Items.DIRT) || s.is(Items.GRASS_BLOCK) || s.is(Items.MOSS_BLOCK)) >= 0;
		List<BlockPos> taken = new ArrayList<>(plotsNear(p));
		BlockPos me = p.blockPosition();
		List<BlockPos> candidates = new ArrayList<>();
		for (BlockPos pos : BlockPos.betweenClosed(me.offset(-8, -3, -8), me.offset(8, 3, 8))) {
			BlockState at = level.getBlockState(pos);
			BlockPos below = pos.below();
			if (!at.isAir() || level.getBlockState(below).isAir()) continue;
			BlockPos plot;
			if (Blocks.OAK_SAPLING.defaultBlockState().canSurvive(level, pos)) {
				plot = pos.immutable();
			} else if (hasDirt && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)
					&& !level.getBlockState(below).hasBlockEntity()) {
				plot = pos.above().immutable(); // dirt goes at pos, sapling on top
			} else {
				continue;
			}
			if (!airColumn(level, plot)) continue;
			candidates.add(plot);
		}
		candidates.sort((a, b) -> Double.compare(a.distSqr(me), b.distSqr(me)));
		int added = 0;
		String world = SurvivalConfig.worldKey(), dim = level.dimension().identifier().toString();
		for (BlockPos c : candidates) {
			if (added >= want) break;
			if (c.closerThan(me, 1.5)) continue; // not where we stand
			boolean spaced = taken.stream().noneMatch(t -> Math.abs(t.getX() - c.getX()) < 3 && Math.abs(t.getZ() - c.getZ()) < 3
					&& Math.abs(t.getY() - c.getY()) < TRUNK);
			if (!spaced) continue;
			taken.add(c);
			cfg.trees.add(new SurvivalConfig.TreePlot(world, dim, c));
			added++;
		}
		if (added > 0) cfg.save();
		return added;
	}

	private static boolean airColumn(Level level, BlockPos plot) {
		for (int dy = 0; dy < TRUNK; dy++) if (!level.getBlockState(plot.above(dy)).isAir()) return false;
		return true;
	}

	/** Drop plots that were mined out or built over (anything that isn't sapling/log/air/soil). */
	private void forgetBroken(Level level, List<BlockPos> plots) {
		boolean changed = false;
		for (BlockPos pos : plots) {
			if (!level.isLoaded(pos)) continue;
			BlockState s = level.getBlockState(pos);
			boolean ok = s.isAir() || s.canBeReplaced() || s.is(BlockTags.LOGS) || s.getBlock() instanceof SaplingBlock;
			if (!ok) {
				cfg.trees.removeIf(t -> t.pos().equals(pos));
				changed = true;
			}
		}
		if (changed) cfg.save();
	}

	private static BlockPos torchSpot(Level level, BlockPos plot) {
		for (Direction d : Direction.Plane.HORIZONTAL) {
			for (int dist = 1; dist <= 2; dist++) {
				BlockPos pos = plot.relative(d, dist);
				BlockPos below = pos.below();
				if (level.getBlockState(pos).isAir() && level.getBlockState(below).isFaceSturdy(level, below, Direction.UP)
						&& !level.getBlockState(below).hasBlockEntity()) return pos;
			}
		}
		return null;
	}

	static boolean underground(LocalPlayer p) {
		return p.level().getLightEngine().getLayerListener(LightLayer.SKY).getLightValue(p.blockPosition()) < 4;
	}

	// ---------------------------------------------------------------- actions

	/** Place an item on top of the block below {@code pos}. */
	private PathingCommand place(LocalPlayer p, BlockPos pos, java.util.function.Predicate<ItemStack> item, Type type) {
		BlockPos below = pos.below();
		Vec3 top = Vec3.atCenterOf(below).add(0, 0.5, 0);
		if (p.getEyePosition().distanceToSqr(top) > REACH_SQ) {
			return new PathingCommand(new GoalNear(pos, 2), PathingCommandType.SET_GOAL_AND_PATH);
		}
		if (type == Type.DIRT && p.getBoundingBox().intersects(new AABB(pos))) {
			return new PathingCommand(new GoalNear(pos.above(3), 3), PathingCommandType.SET_GOAL_AND_PATH);
		}
		int idx = Inv.find(p.getInventory(), item);
		if (idx < 0) {
			skipped.add(pos);
			task = null;
			return pause();
		}
		Rotation rot = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), top, ctx.playerRotations());
		if (!human.look(rot, 30, 4)) return pause();
		use(p, idx, new BlockHitResult(top, Direction.UP, below, false));
		if (type == Type.PLANT) planted++;
		task = null;
		wait = 4 + human.delay(0, 4); // let the block show up before re-planning
		return pause();
	}

	private PathingCommand bonemeal(LocalPlayer p, BlockPos pos) {
		Vec3 c = Vec3.atCenterOf(pos);
		if (p.getEyePosition().distanceToSqr(c) > REACH_SQ) {
			return new PathingCommand(new GoalNear(pos, 2), PathingCommandType.SET_GOAL_AND_PATH);
		}
		int idx = Inv.find(p.getInventory(), s -> s.is(Items.BONE_MEAL));
		if (idx < 0) {
			task = null;
			return pause();
		}
		Rotation rot = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), c, ctx.playerRotations());
		if (!human.look(rot, 30, 5)) return pause();
		use(p, idx, new BlockHitResult(c, Direction.UP, pos, false));
		wait = 3 + human.delay(0, 5);
		return pause();
	}

	private PathingCommand chop(LocalPlayer p, BlockPos log) {
		var rot = RotationUtils.reachable(ctx, log, REACH);
		if (rot.isEmpty()) {
			// Stand in the trunk's footprint once the bottom log is gone; that reaches the top of most trees.
			BlockPos base = log;
			while (ctx.world().getBlockState(base.below()).is(BlockTags.LOGS)) base = base.below();
			BlockPos plot = base;
			for (BlockPos pl : plotsNear(p)) if (pl.getX() == log.getX() && pl.getZ() == log.getZ()) plot = pl;
			if (ctx.world().getBlockState(plot).isAir() && ctx.playerFeet().equals(plot)) {
				skipped.add(log); // out of reach even from the trunk spot
				task = null;
				return pause();
			}
			return new PathingCommand(ctx.world().getBlockState(plot).isAir() ? new GoalBlock(plot) : new GoalGetToBlock(log),
					PathingCommandType.SET_GOAL_AND_PATH);
		}
		if (!human.look(rot.get(), 35, 5)) return pause();
		int axe = Inv.bestTool(p.getInventory(), Inv.ToolType.AXE, 0);
		if (axe >= 0) {
			int hotbar = Inv.moveToHotbar(ctx, axe);
			if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		}
		ctx.minecraft().gameMode.continueDestroyBlock(log, Direction.UP);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		if (ctx.world().getBlockState(log).isAir()) {
			chopped++;
			for (BlockPos pl : plotsNear(p)) if (pl.getX() == log.getX() && pl.getZ() == log.getZ()) cleared.add(pl);
			task = null;
		}
		return pause();
	}

	/**
	 * Walk around the stump breaking reachable leaves (they drop saplings) until a sapling is in the inventory,
	 * or give up after saplingWaitSeconds.
	 */
	private PathingCommand circle(LocalPlayer p, BlockPos plot, boolean calcFailed) {
		if (++circleTicks > cfg.saplingWaitSeconds * 20) {
			logDirect("No sapling dropped at " + plot.toShortString() + "; moving on");
			skipped.add(plot);
			stopBreaking();
			task = null;
			return pause();
		}
		Level level = ctx.world();
		BlockPos leaf = null;
		double best = Double.MAX_VALUE;
		for (BlockPos pos : BlockPos.betweenClosed(plot.offset(-3, 0, -3), plot.offset(3, TRUNK + 1, 3))) {
			if (!level.getBlockState(pos).is(BlockTags.LEAVES)) continue;
			double d = p.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos));
			if (d < best && d <= REACH_SQ) {
				best = d;
				leaf = pos.immutable();
			}
		}
		if (leaf != null) {
			var rot = RotationUtils.reachable(ctx, leaf, REACH);
			if (rot.isPresent()) {
				if (!human.look(rot.get(), 35, 6)) return pause();
				// Bare hand: don't burn tool durability on leaves.
				Inventory inv = p.getInventory();
				for (int i = 0; i < 9; i++) {
					if (!inv.getItem(i).isDamageableItem()) {
						if (inv.getSelectedSlot() != i) Inv.select(ctx, i);
						break;
					}
				}
				ctx.minecraft().gameMode.continueDestroyBlock(leaf, Direction.UP);
				p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
				return pause();
			}
		}
		stopBreaking();
		int[] off = AROUND[waypoint % AROUND.length];
		BlockPos target = plot.offset(off[0], 0, off[1]);
		if (calcFailed || ctx.playerFeet().closerThan(target, 1.5)) waypoint++;
		return new PathingCommand(new GoalNear(target, 1), PathingCommandType.SET_GOAL_AND_PATH);
	}

	private void use(LocalPlayer p, int idx, BlockHitResult hit) {
		int hotbar = Inv.moveToHotbar(ctx, idx);
		if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
	}

	private void stopBreaking() {
		if (ctx.minecraft().gameMode != null && ctx.minecraft().gameMode.isDestroying()) ctx.minecraft().gameMode.stopDestroyBlock();
	}

	private static PathingCommand pause() {
		return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
	}
}
