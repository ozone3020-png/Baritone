package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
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
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.CropBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Harvests fully grown wheat, carrots, potatoes and beetroots around the farm point, replants what it broke
 * (plus any bare farmland), and picks up the drops.
 */
final class Farmer implements Helper {
	private enum Type { HARVEST, PLANT, BONEMEAL, PICKUP }

	private record Task(Type type, BlockPos pos, ItemEntity item) {}

	static final Map<Block, Item> SEEDS = Map.of(Blocks.WHEAT, Items.WHEAT_SEEDS, Blocks.CARROTS, Items.CARROT,
			Blocks.POTATOES, Items.POTATO, Blocks.BEETROOTS, Items.BEETROOT_SEEDS);
	private static final Set<Item> DROPS = Set.of(Items.WHEAT, Items.WHEAT_SEEDS, Items.CARROT, Items.POTATO,
			Items.POISONOUS_POTATO, Items.BEETROOT, Items.BEETROOT_SEEDS);
	private static final double REACH = 4.3;

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	private final Humanizer human;

	private BlockPos center;
	/** Air above farmland -> seed to put there (null: whatever fits). */
	private final Map<BlockPos, Item> replant = new HashMap<>();
	private final Set<BlockPos> skipped = new HashSet<>();
	private final Set<Integer> skippedItems = new HashSet<>();
	private Task task;
	private int taskTicks, ticks, cooldown, harvested, planted, mealUsed;
	/** Bone meal growing crops this run (we're short on food and carry some). */
	private boolean useMeal;
	private boolean finished = true;

	Farmer(IBaritone baritone, SurvivalConfig cfg, Humanizer human) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.human = human;
	}

	boolean finished() {
		return finished;
	}

	String status() {
		return task == null ? "farming" : "farm " + task.type().name().toLowerCase();
	}

	/** Number of fully grown crops in the farm area. */
	int matureCrops(BlockPos center) {
		Level level = ctx.world();
		int n = 0;
		for (BlockPos pos : area(center)) if (isMature(level.getBlockState(pos))) n++;
		return n;
	}

	/** Crops still growing in the farm area. */
	int growingCrops(BlockPos center) {
		Level level = ctx.world();
		int n = 0;
		for (BlockPos pos : area(center)) if (isGrowing(level.getBlockState(pos))) n++;
		return n;
	}

	void start(BlockPos center, boolean useMeal) {
		this.center = center;
		this.useMeal = useMeal;
		mealUsed = 0;
		replant.clear();
		skipped.clear();
		skippedItems.clear();
		task = null;
		ticks = taskTicks = cooldown = harvested = planted = 0;
		finished = false;
		Level level = ctx.world();
		for (BlockPos pos : area(center)) {
			if (level.getBlockState(pos).isAir() && level.getBlockState(pos.below()).is(Blocks.FARMLAND)) {
				replant.put(pos.immutable(), null);
			}
		}
	}

	/** Combat or eating took over: re-plan when we get control back. */
	void interrupt() {
		task = null;
	}

	PathingCommand tick(boolean calcFailed) {
		if (finished) return null;
		LocalPlayer p = ctx.player();
		if (++ticks > cfg.farmMaxSeconds * 20 || Inv.emptyMainSlots(p.getInventory()) == 0) return finish();
		if (cooldown > 0) {
			cooldown--;
			return pause();
		}
		if (task == null || !valid(task)) {
			task = next();
			taskTicks = 0;
			if (task == null) return finish();
		}
		if (++taskTicks > 200 || (calcFailed && taskTicks > 5)) {
			skip(task);
			return pause();
		}
		return switch (task.type()) {
			case HARVEST -> harvest(p, task.pos());
			case PLANT -> plant(p, task.pos());
			case BONEMEAL -> bonemeal(p, task.pos());
			case PICKUP -> new PathingCommand(new GoalBlock(task.item().blockPosition()), PathingCommandType.SET_GOAL_AND_PATH);
		};
	}

	private PathingCommand harvest(LocalPlayer p, BlockPos pos) {
		var rot = RotationUtils.reachable(ctx, pos, REACH);
		if (rot.isEmpty()) return new PathingCommand(new GoalGetToBlock(pos), PathingCommandType.SET_GOAL_AND_PATH);
		if (!human.look(rot.get(), 35, 4)) return pause();
		Block crop = ctx.world().getBlockState(pos).getBlock();
		ctx.minecraft().gameMode.startDestroyBlock(pos, Direction.UP);
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		replant.put(pos.immutable(), SEEDS.get(crop));
		harvested++;
		task = null;
		cooldown = human.delay(1, 5);
		return pause();
	}

	private PathingCommand plant(LocalPlayer p, BlockPos pos) {
		BlockPos soil = pos.below();
		Vec3 top = Vec3.atCenterOf(soil).add(0, 0.5, 0);
		if (p.getEyePosition().distanceTo(top) > REACH) {
			return new PathingCommand(new GoalGetToBlock(pos), PathingCommandType.SET_GOAL_AND_PATH);
		}
		Item seed = seedFor(pos);
		int idx = seed == null ? -1 : Inv.find(p.getInventory(), s -> s.is(seed));
		if (idx < 0) {
			replant.remove(pos);
			task = null;
			return pause();
		}
		Rotation rot = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), top, ctx.playerRotations());
		if (!human.look(rot, 35, 4)) return pause();
		int hotbar = Inv.moveToHotbar(ctx, idx);
		if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(top, Direction.UP, soil, false));
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		replant.remove(pos);
		planted++;
		task = null;
		cooldown = human.delay(1, 4);
		return pause();
	}

	private PathingCommand bonemeal(LocalPlayer p, BlockPos pos) {
		Vec3 c = Vec3.atCenterOf(pos);
		if (p.getEyePosition().distanceTo(c) > REACH) {
			return new PathingCommand(new GoalGetToBlock(pos), PathingCommandType.SET_GOAL_AND_PATH);
		}
		int idx = Inv.find(p.getInventory(), s -> s.is(Items.BONE_MEAL));
		if (idx < 0) {
			useMeal = false;
			task = null;
			return pause();
		}
		Rotation rot = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), c, ctx.playerRotations());
		if (!human.look(rot, 35, 5)) return pause();
		int hotbar = Inv.moveToHotbar(ctx, idx);
		if (p.getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
		ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(c, Direction.UP, pos, false));
		p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		mealUsed++;
		task = null; // re-plan: it may be grown now (harvest) or need another dose
		cooldown = 3 + human.delay(0, 4);
		return pause();
	}

	private PathingCommand finish() {
		if (!finished && (harvested > 0 || planted > 0)) logDirect("Farm: harvested " + harvested + ", replanted " + planted);
		finished = true;
		task = null;
		return null;
	}

	private void skip(Task t) {
		if (t.type() == Type.PICKUP) skippedItems.add(t.item().getId());
		else skipped.add(t.pos());
		if (t.type() == Type.PLANT) replant.remove(t.pos());
		task = null;
	}

	private boolean valid(Task t) {
		Level level = ctx.world();
		return switch (t.type()) {
			case HARVEST -> isMature(level.getBlockState(t.pos()));
			case PLANT -> level.getBlockState(t.pos()).isAir() && level.getBlockState(t.pos().below()).is(Blocks.FARMLAND);
			case BONEMEAL -> isGrowing(level.getBlockState(t.pos()));
			case PICKUP -> t.item().isAlive() && !t.item().isRemoved();
		};
	}

	/** Nearest job: grown crop, empty plot we have a seed for, or a dropped crop item. */
	private Task next() {
		LocalPlayer p = ctx.player();
		Level level = ctx.world();
		BlockPos me = p.blockPosition();
		Comparator<BlockPos> near = Comparator.comparingDouble(pos -> pos.distSqr(me));
		Task best = null;
		double bestD = Double.MAX_VALUE;
		for (BlockPos pos : area(center)) {
			if (skipped.contains(pos) || !isMature(level.getBlockState(pos))) continue;
			double d = pos.distSqr(me);
			if (d < bestD) {
				bestD = d;
				best = new Task(Type.HARVEST, pos.immutable(), null);
			}
		}
		replant.keySet().removeIf(pos -> !(level.getBlockState(pos).isAir() && level.getBlockState(pos.below()).is(Blocks.FARMLAND)));
		Inventory inv = p.getInventory();
		BlockPos plot = replant.keySet().stream()
				.filter(pos -> !skipped.contains(pos) && seedFor(pos) != null && Inv.find(inv, s -> s.is(seedFor(pos))) >= 0)
				.min(near).orElse(null);
		if (plot != null && plot.distSqr(me) < bestD) {
			bestD = plot.distSqr(me);
			best = new Task(Type.PLANT, plot, null);
		}
		if (useMeal && mealUsed < cfg.boneMealPerFarm && Inv.find(inv, s -> s.is(Items.BONE_MEAL)) >= 0) {
			for (BlockPos pos : area(center)) {
				if (skipped.contains(pos) || !isGrowing(level.getBlockState(pos))) continue;
				double d = pos.distSqr(me) + 4; // harvesting/replanting nearby comes first
				if (d < bestD) {
					bestD = d;
					best = new Task(Type.BONEMEAL, pos.immutable(), null);
				}
			}
		}
		int r = cfg.farmRadius;
		AABB box = new AABB(center).inflate(r + 2, 4, r + 2);
		List<ItemEntity> drops = level.getEntitiesOfClass(ItemEntity.class, box,
				e -> !skippedItems.contains(e.getId()) && DROPS.contains(e.getItem().getItem()));
		for (ItemEntity e : drops) {
			double d = e.blockPosition().distSqr(me);
			if (d < bestD) {
				bestD = d;
				best = new Task(Type.PICKUP, e.blockPosition(), e);
			}
		}
		return best;
	}

	/** Seed to plant at {@code pos}: what grew there, else what the neighbours grow, else whatever we carry most of. */
	private Item seedFor(BlockPos pos) {
		Item want = replant.get(pos);
		Inventory inv = ctx.player().getInventory();
		if (want != null && Inv.find(inv, s -> s.is(want)) >= 0) return want;
		Level level = ctx.world();
		for (Direction d : Direction.Plane.HORIZONTAL) {
			Item n = SEEDS.get(level.getBlockState(pos.relative(d)).getBlock());
			if (n != null && Inv.find(inv, s -> s.is(n)) >= 0) return n;
		}
		Item best = null;
		int most = 0;
		for (Item seed : SEEDS.values()) {
			int c = Inv.count(inv, s -> s.is(seed));
			// Keep a few carrots/potatoes to eat: only plant those when we carry a good number.
			if (seed != Items.WHEAT_SEEDS && seed != Items.BEETROOT_SEEDS) c -= 8;
			if (c > most) {
				most = c;
				best = seed;
			}
		}
		return best;
	}

	private Iterable<BlockPos> area(BlockPos c) {
		int r = cfg.farmRadius;
		return BlockPos.betweenClosed(c.offset(-r, -3, -r), c.offset(r, 3, r));
	}

	static boolean isMature(BlockState s) {
		return s.getBlock() instanceof CropBlock crop && SEEDS.containsKey(s.getBlock()) && crop.isMaxAge(s);
	}

	static boolean isGrowing(BlockState s) {
		return s.getBlock() instanceof CropBlock crop && SEEDS.containsKey(s.getBlock()) && !crop.isMaxAge(s);
	}

	static boolean isSeed(ItemStack s) {
		return !s.isEmpty() && (s.is(Items.WHEAT_SEEDS) || s.is(Items.BEETROOT_SEEDS));
	}

	private static PathingCommand pause() {
		return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
	}
}
