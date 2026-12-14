package baritonespeedrun;

import baritone.api.pathing.goals.GoalBlock;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Direct nether-portal builder from 10 obsidian in the inventory (blacksmith loot, ruined portals, return portals): the 4x5 frame
 * without corners, lit with flint and steel. Throwaway blocks scaffold it (corner supports, an interior pillar) and are removed again.
 * Frame coordinates: x = 0..3 along {@code right}, y = 0 at the ground (feet) level, z = 0 the portal plane, z = -1 the side we build from.
 * Obsidian: bottom row (1..2,0), columns x = 0 and x = 3 at y 1..3, top row (1..2,4). Interior (1..2,1..3).
 */
final class ObsidianFrame {
	private enum K { PLACE_T, PLACE_O, RISE, FALL, BREAK, LIGHT, PLANK, LAVA }

	private record Step(K kind, int x, int y, int z, int[] stand, String name) {}

	private static final int[] FRONT = {1, 0, -1}; // in front of the bottom row
	private static final int[] IN = {1, 1, 0};     // on the bottom row, inside the frame
	private static final int[] FRONT2 = {1, 0, -2}; // two cells in front of the bottom row: wood light and lava pit are worked from here
	private boolean woodChecked, woodMode;
	private int clearTicks;

	private final BlockPos origin;
	private final Direction right, forward;
	private final World world;
	private final IPlayerContext ctx;
	private final List<Step> steps = new ArrayList<>();
	int step, ticks, standTicks;
	String failure;
	boolean done;
	java.util.function.Consumer<String> onNote;
	private int takeoffY;
	private boolean jumpHeld;

	private ObsidianFrame(IPlayerContext ctx, World world, BlockPos origin, Direction right, Direction forward, boolean ruined) {
		this.ctx = ctx;
		this.world = world;
		this.origin = origin;
		this.right = right;
		this.forward = forward;
		this.woodChecked = true; // ruined frames are lit with flint and steel / a fire charge only
	}

	private ObsidianFrame(IPlayerContext ctx, World world, BlockPos origin, Direction right, Direction forward) {
		this.ctx = ctx;
		this.world = world;
		this.origin = origin;
		this.right = right;
		this.forward = forward;
		add(K.PLACE_T, 0, 0, 0, FRONT, "support (0,0)");
		add(K.PLACE_T, 3, 0, 0, FRONT, "support (3,0)");
		add(K.PLACE_O, 1, 0, 0, FRONT, "bottom (1,0)");
		add(K.PLACE_O, 2, 0, 0, FRONT, "bottom (2,0)");
		add(K.PLACE_O, 0, 1, 0, IN, "left (0,1)");
		add(K.PLACE_O, 0, 2, 0, IN, "left (0,2)");
		add(K.PLACE_O, 3, 1, 0, IN, "right (3,1)");
		add(K.PLACE_O, 3, 2, 0, IN, "right (3,2)");
		add(K.RISE, 1, 2, 0, IN, "pillar to y2");
		add(K.PLACE_O, 0, 3, 0, IN, "left (0,3)");
		add(K.PLACE_O, 3, 3, 0, IN, "right (3,3)");
		add(K.RISE, 1, 3, 0, IN, "pillar to y3");
		add(K.PLACE_T, 0, 4, 0, IN, "support (0,4)");
		add(K.PLACE_T, 3, 4, 0, IN, "support (3,4)"); // (2,4) is placed against its west face: from x=1 the east face of (1,4) is not visible
		add(K.FALL, 1, 2, 0, IN, "pillar down to y2"); // the head would sit in the top row's cell at y3
		add(K.PLACE_O, 1, 4, 0, IN, "top (1,4)");
		add(K.PLACE_O, 2, 4, 0, IN, "top (2,4)");
		add(K.FALL, 1, 1, 0, IN, "pillar down to y1");
		add(K.BREAK, 0, 4, 0, IN, "remove support (0,4)");
		add(K.BREAK, 3, 4, 0, IN, "remove support (3,4)");
		add(K.BREAK, 0, 0, 0, IN, "remove support (0,0)");
		add(K.BREAK, 3, 0, 0, IN, "remove support (3,0)");
		add(K.LIGHT, 1, 1, 0, FRONT, "light the portal");
	}

	/** Completes a ruined portal in place: clears what is in the way, places only the missing obsidian (bottom up), lights it. Cells are worked from wherever the bot can reach them. */
	static ObsidianFrame ruined(IPlayerContext ctx, World world, RuinedPortal.Fit fit) {
		ObsidianFrame f = new ObsidianFrame(ctx, world, fit.origin(), fit.right(), fit.forward(), true);
		java.util.function.Function<BlockPos, int[]> local = b -> {
			for (int x = 0; x <= 3; x++) for (int y = 0; y <= 4; y++) if (f.c(x, y, 0).equals(b)) return new int[]{x, y};
			return new int[]{0, 0};
		};
		for (BlockPos b : fit.obstructions()) {
			int[] l = local.apply(b);
			f.add(K.BREAK, l[0], l[1], 0, null, "clear (" + l[0] + "," + l[1] + ")");
		}
		// The standard build order (supports, bottom row, columns from an interior pillar, top row) skips every cell that is already obsidian.
		ObsidianFrame std = new ObsidianFrame(ctx, world, fit.origin(), fit.right(), fit.forward());
		for (Step st : std.steps.subList(0, std.steps.size() - 1)) if (!st.name().startsWith("remove support")) f.steps.add(st); // corners are optional: leave the supports in
		f.add(K.LIGHT, 1, 1, 0, null, "light the portal");
		return f;
	}

	private void add(K k, int x, int y, int z, int[] stand, String name) {
		steps.add(new Step(k, x, y, z, stand, name));
	}

	BlockPos c(int x, int y, int z) {
		return origin.relative(right, x).relative(forward, z).above(y);
	}

	/** Feet cell of the lit portal's lowest interior block. */
	BlockPos interior() {
		return c(1, 1, 0);
	}

	String stepName() {
		return step < steps.size() ? steps.get(step).name() : "done";
	}

	private void note(String m) {
		if (onNote != null) onNote.accept(m);
	}

	/** A flat spot for the frame near {@code around}: solid floor under the whole width, open air for the frame and the standing room. */
	static ObsidianFrame find(IPlayerContext ctx, World world, BlockPos around) {
		Level level = ctx.world();
		ObsidianFrame best = null;
		double bestD = Double.MAX_VALUE;
		for (int dx = -10; dx <= 10; dx++) {
			for (int dz = -10; dz <= 10; dz++) {
				for (int dy = -2; dy <= 2; dy++) {
					BlockPos o = around.offset(dx, dy, dz);
					for (Direction r : new Direction[]{Direction.EAST, Direction.SOUTH}) {
						for (int mirror = 0; mirror < 2; mirror++) {
							Direction f = mirror == 0 ? r.getClockWise() : r.getCounterClockWise();
							ObsidianFrame fr = new ObsidianFrame(ctx, world, o, r, f);
							double d = fr.c(1, 0, -1).distSqr(around);
							if (d < bestD && fr.valid(level)) {
								bestD = d;
								best = fr;
							}
						}
					}
				}
			}
		}
		return best;
	}

	private boolean valid(Level level) {
		for (int x = 0; x <= 3; x++) {
			if (!level.getBlockState(c(x, -1, 0)).isCollisionShapeFullBlock(level, c(x, -1, 0)) || !level.getFluidState(c(x, -1, 0)).isEmpty()) return false;
			for (int y = 0; y <= 4; y++) {
				if (x == 3 && y == 4) continue;
				BlockPos b = c(x, y, 0);
				if (!level.getBlockState(b).canBeReplaced() || !level.getFluidState(b).isEmpty()) return false;
			}
		}
		for (int x = 0; x <= 3; x++) for (int y = 0; y <= 3; y++) { // room to stand and see the front
			BlockPos b = c(x, y, -1);
			if (!level.getBlockState(b).getCollisionShape(level, b).isEmpty() || !level.getFluidState(b).isEmpty()) return false;
		}
		for (int y = 0; y <= 1; y++) { // standing room two cells out (wood light) and a diggable cell for the lava pit
			BlockPos b = c(1, y, -2);
			if (!level.getBlockState(b).getCollisionShape(level, b).isEmpty() || !level.getFluidState(b).isEmpty()) return false;
		}
		if (!level.getBlockState(c(1, -1, -2)).isCollisionShapeFullBlock(level, c(1, -1, -2))) return false;
		if (!level.getBlockState(c(0, -1, -1)).isCollisionShapeFullBlock(level, c(0, -1, -1))) return false;
		BlockPos stand = c(FRONT[0], -1, FRONT[2]);
		return level.getBlockState(stand).isCollisionShapeFullBlock(level, stand);
	}

	/** One tick: a pathing command while working, null when finished ({@link #done}) or failed ({@link #failure}). */
	PathingCommand tick(LocalPlayer p) {
		if (done || failure != null) return null;
		if (step >= steps.size()) {
			done = true;
			return null;
		}
		Level level = ctx.world();
		Step s = steps.get(step);
		BlockPos cell = c(s.x(), s.y(), s.z());
		var mc = ctx.minecraft();
		if (woodMode && level.getBlockState(interior()).is(Blocks.NETHER_PORTAL)) { // lit by the wood fire: take the planks out of the way (the base plank stays as floor over the lava pit)
			BlockPos target = null;
			for (int y = 1; y <= 2 && target == null; y++) if (level.getBlockState(c(1, y, -1)).is(net.minecraft.tags.BlockTags.PLANKS)) target = c(1, y, -1);
			if (target != null && ++clearTicks <= 20 * 20) {
				BlockPos back = c(1, 0, -3);
				if (p.blockPosition().distSqr(back) > 2) return new PathingCommand(new GoalBlock(back), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				world.breakBlock(target);
				return Crafter.pause();
			}
			note("obsidian portal lit by the wood fire");
			done = true;
			return null;
		}
		if (s.kind() == K.LIGHT && level.getBlockState(interior()).is(Blocks.NETHER_PORTAL)) {
			note("obsidian portal lit");
			done = true;
			return null;
		}
		boolean pillarKind = s.kind() == K.RISE || s.kind() == K.FALL;
		boolean free = s.stand() == null; // ruined portal: any spot within reach of the cell
		BlockPos stand = free ? c(Math.max(1, Math.min(2, s.x())), 0, -1) : c(s.stand()[0], s.stand()[1], s.stand()[2]);
		// IN steps run anywhere on the bottom row's column: the feet cell may be higher than 1 while pillaring.
		boolean atStand = free ? p.getEyePosition().distanceToSqr(Vec3.atCenterOf(cell)) <= (s.kind() == K.PLACE_O ? 3.6 * 3.6 : 4.2 * 4.2)
				: s.stand() == IN
				? p.getBlockX() == stand.getX() && p.getBlockZ() == stand.getZ() && p.getBlockY() >= stand.getY() && p.getBlockY() <= stand.getY() + 2
				: p.blockPosition().equals(stand) && p.onGround();
		if (!atStand) {
			setJump(false);
			if (++standTicks > 20 * 20) {
				failure = "can't reach the stand " + World.pos(stand) + " for '" + s.name() + "' from " + World.pos(p.blockPosition());
				return null;
			}
			return new PathingCommand(free ? new baritone.api.pathing.goals.GoalNear(stand, 1) : new GoalBlock(stand), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		standTicks = 0;
		if (s.kind() == K.LIGHT && !woodChecked) {
			woodChecked = true;
			var inv = ctx.player().getInventory();
			if (Inv.find(inv, st -> st.is(Items.FLINT_AND_STEEL) || st.is(Items.FIRE_CHARGE)) < 0) {
				if (Inv.find(inv, st -> st.is(Items.LAVA_BUCKET)) < 0) {
					failure = "no flint and steel, no fire charge and no lava bucket for a wood light";
					return null;
				}
				// Flintless: planks directly in front of the interior (z = -1, never inside it), a lava pit beside them; fire spreads from the pit's
				// air cell through the planks into the interior's air cells and lights the portal.
				woodMode = true;
				steps.set(step, new Step(K.LIGHT, 1, 1, 0, new int[]{1, 0, -6}, "wait for the wood fire")); // well away from the flames (water-bucket reflex)
				steps.add(step, new Step(K.PLANK, 1, 0, -1, FRONT2, "plank (1,0,-1)"));
				steps.add(step + 1, new Step(K.PLANK, 2, 0, -1, FRONT2, "plank (2,0,-1)"));
				steps.add(step + 2, new Step(K.PLANK, 1, 1, -1, FRONT2, "plank (1,1,-1)"));
				steps.add(step + 3, new Step(K.PLANK, 2, 1, -1, FRONT2, "plank (2,1,-1)"));
				steps.add(step + 4, new Step(K.BREAK, 0, -1, -1, FRONT2, "dig the lava pit"));
				steps.add(step + 5, new Step(K.LAVA, 0, -1, -1, FRONT2, "lava into the pit"));
				note("obsidian frame: no flint and steel: lighting with wood and lava");
				return Crafter.pause();
			}
		}
		if (++ticks > (s.kind() == K.LIGHT && woodMode ? 20 * 90 : 20 * 14)) {
			failure = "step '" + s.name() + "' timed out at " + World.pos(cell) + " (block " + level.getBlockState(cell).getBlock() + ")";
			return null;
		}
		switch (s.kind()) {
			case PLACE_T, PLACE_O -> {
				boolean obs = s.kind() == K.PLACE_O;
				if (obs ? level.getBlockState(cell).is(Blocks.OBSIDIAN) : !level.getBlockState(cell).canBeReplaced()) return next();
				if (!Inv.hold(ctx, obs ? st -> st.is(Items.OBSIDIAN) : GolemHunter.PILLAR)) {
					failure = obs ? "out of obsidian" : "out of throwaway blocks";
					return null;
				}
				if (!level.getBlockState(cell).canBeReplaced()) {
					world.breakBlock(cell); // something in the way
					return Crafter.pause();
				}
				boolean high = cell.getY() >= p.getBlockY() + 2;
				if (high && p.onGround() && !world.canPlaceFrom(cell, p.getEyePosition())) setJump(true);
				else setJump(false);
				if (ticks % 3 == 1 || !p.onGround()) world.placeBlockAt(cell);
			}
			case RISE -> {
				if (p.getBlockY() >= stand.getY() + (s.y() - 1) && p.onGround() && p.getBlockY() >= c(0, s.y(), 0).getY()) return next();
				pillarStep(p);
			}
			case FALL -> {
				setJump(false);
				mc.options.keyShift.setDown(false);
				if (p.getBlockY() <= c(0, s.y(), 0).getY() && p.onGround()) return next();
				world.breakBlock(p.blockPosition().below());
			}
			case BREAK -> {
				setJump(false);
				if (level.getBlockState(cell).isAir() || level.getBlockState(cell).canBeReplaced()) return next();
				world.breakBlock(cell);
			}
			case PLANK -> {
				setJump(false);
				if (level.getBlockState(cell).is(net.minecraft.tags.BlockTags.PLANKS)) return next();
				if (!Inv.hold(ctx, Crafter.PLANK)) {
					failure = "no planks for the wood light";
					return null;
				}
				if (ticks % 4 == 1) world.placeBlockAt(cell);
			}
			case LAVA -> {
				setJump(false);
				if (level.getFluidState(cell).is(net.minecraft.tags.FluidTags.LAVA)) return next();
				if (!Inv.hold(ctx, st -> st.is(Items.LAVA_BUCKET))) {
					failure = "no lava bucket";
					return null;
				}
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) {
					if (ticks > 40) {
						failure = "can't aim the lava at " + World.pos(cell);
						return null;
					}
					return Crafter.pause();
				}
				if (ticks % 10 == 1) world.useAt(aim.get());
			}
			case LIGHT -> {
				setJump(false);
				if (woodMode) {
					if (ticks % 100 == 1) note("obsidian frame: waiting for the wood fire (" + ticks / 20 + "s)");
					return Crafter.pause();
				}
				if (!Inv.hold(ctx, st -> st.is(Items.FLINT_AND_STEEL) || st.is(Items.FIRE_CHARGE))) {
					failure = "no flint and steel";
					return null;
				}
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) {
					if (ticks > 40) {
						failure = "can't aim flint and steel at " + World.pos(cell);
						return null;
					}
					return Crafter.pause();
				}
				if (ticks % 10 == 1) world.clickAt(aim.get());
			}
		}
		if (pillarKind) return Crafter.pause();
		return Crafter.pause();
	}

	/** Jump on the interior column and put a throwaway block under the feet at the top of the jump (GolemHunter's pillar). */
	private void pillarStep(LocalPlayer p) {
		var mc = ctx.minecraft();
		double cx = c(1, 0, 0).getX() + 0.5, cz = c(1, 0, 0).getZ() + 0.5;
		double off = Math.hypot(p.getX() - cx, p.getZ() - cz);
		if (!Inv.hold(ctx, GolemHunter.PILLAR)) {
			failure = "out of throwaway blocks";
			return;
		}
		if (p.onGround()) {
			if (off > 0.3) {
				setJump(false);
				world.face(new Vec3(cx, p.getEyeY(), cz));
				mc.options.keyUp.setDown(true);
				mc.options.keyShift.setDown(true);
				return;
			}
			mc.options.keyUp.setDown(false);
			mc.options.keyShift.setDown(false);
			takeoffY = (int) Math.ceil(p.getY() - 1e-3);
			setJump(true);
			return;
		}
		mc.options.keyUp.setDown(false);
		BlockPos cell = new BlockPos(c(1, 0, 0).getX(), takeoffY, c(1, 0, 0).getZ());
		if (p.getY() > takeoffY + 1.05 && ctx.world().getBlockState(cell).canBeReplaced()) {
			BlockPos below = cell.below();
			Vec3 top = Vec3.atCenterOf(below).add(0, 0.5, 0);
			world.face(top);
			mc.gameMode.useItemOn(p, net.minecraft.world.InteractionHand.MAIN_HAND, new net.minecraft.world.phys.BlockHitResult(top, Direction.UP, below, false));
			p.swing(net.minecraft.world.InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
		}
	}

	private void setJump(boolean down) {
		var mc = ctx.minecraft();
		if (down || jumpHeld) mc.options.keyJump.setDown(down);
		jumpHeld = down;
	}

	private PathingCommand next() {
		var mc = ctx.minecraft();
		setJump(false);
		mc.options.keyUp.setDown(false);
		mc.options.keyShift.setDown(false);
		note("obsidian frame: " + steps.get(step).name() + " ok (" + (step + 1) + "/" + steps.size() + ")");
		step++;
		ticks = 0;
		return Crafter.pause();
	}
}
