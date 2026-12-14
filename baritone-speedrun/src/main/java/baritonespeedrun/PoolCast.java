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
import java.util.function.Predicate;

/**
 * Single-bucket lava-pool portal cast (docs/POOL_CAST.md, pictures docs/pool_cast/1..7.png): 6 mold blocks, one bucket.
 * Frame coordinates: x = 0..3 along the bank, y = 0 at the lava/bank surface, z = -1 the solid bank, z = 0 / 1 the first
 * two lava rows. The portal plane is z = 0: bottom row (1..2,-1,0), columns x = 0 and x = 3 (y 0..2), top row (1..2,3,0).
 */
final class PoolCast {
	private enum K { PLACE, BREAK, WATER, LAVA, SCOOP_LAVA, SCOOP_WATER, WAIT_CLEAR, LIGHT, PLANK, TRENCH_LAVA }

	private record Step(K kind, int x, int y, int z, int[] stand, String name) {}

	private static final int[] BANK = {1, 1, -1}; // feet cell on the bank, in front of the first lava row
	private static final int[] PAD = {1, 1, 1};   // feet cell on the obsidian pad (second lava row)
	private static final int[] IN = {1, 0, 0};   // inside the frame: from here the curtain water is in plain sight (the top obsidian row hides it from the pad)
	private static final int[] BACK = {1, 1, -3};  // on the bank, 2 blocks back from the wall: room to place and a clear view of the trench and the planks (no hopping)
	private static final int[] GAP = {2, 1, -1};  // the open bank cell between the mold blocks: the top row of obsidian hides the curtain water from the pad

	private final BlockPos origin;
	private final Direction right, forward;
	private final World world;
	private final IPlayerContext ctx;
	private final List<Step> steps = new ArrayList<>();
	int step, ticks, standTicks;
	String failure;
	boolean done;
	java.util.function.Consumer<String> onNote;
	private int lastUse = -100, stable, retries;
	private boolean woodChecked, woodMode;
	private int clearTicks;

	private PoolCast(IPlayerContext ctx, World world, BlockPos origin, Direction right, Direction forward) {
		this.ctx = ctx;
		this.world = world;
		this.origin = origin;
		this.right = right;
		this.forward = forward;
		buildSteps();
	}

	BlockPos c(int x, int y, int z) {
		return origin.relative(right, x).relative(forward, z).above(y);
	}

	/** Feet cell of the lit portal's lowest interior block. */
	BlockPos interior() {
		return c(1, 0, 0);
	}

	String stepName() {
		return step < steps.size() ? steps.get(step).name() : "done";
	}

	/** True while the bucket must hold water (the first pour). */
	boolean needsWaterBucket() {
		return step <= 1 && !done && !ctx.world().getFluidState(c(2, 0, 0)).is(net.minecraft.tags.FluidTags.WATER);
	}

	private void buildSteps() {
		// 1. base and bottom row, standing on the bank
		add(K.PLACE, 1, 0, 0, BANK, "temp block at (1,0,0)");
		add(K.WATER, 2, 0, 0, BANK, "water at (2,0,0)");
		add(K.BREAK, 1, 0, 0, BANK, "break temp block");
		add(K.BREAK, 1, -1, 0, BANK, "dig (1,-1,0)");
		add(K.SCOOP_LAVA, 0, 0, 0, BANK, "scoop lava");
		add(K.LAVA, 1, -1, 0, BANK, "lava into (1,-1,0)");
		add(K.BREAK, 2, -1, 0, BANK, "dig (2,-1,0)");
		add(K.SCOOP_LAVA, 0, 0, 0, BANK, "scoop lava");
		add(K.LAVA, 2, -1, 0, BANK, "lava into (2,-1,0)");
		add(K.SCOOP_WATER, 2, 0, 0, BANK, "pick up water (2,0,0)");
		// 2. the 6-block mold, standing on the obsidian pad
		add(K.PLACE, 3, 1, -1, PAD, "mold (3,1,-1)");
		add(K.PLACE, 3, 2, -1, PAD, "mold (3,2,-1)");
		add(K.PLACE, 3, 3, -1, PAD, "mold (3,3,-1)");
		add(K.PLACE, 3, 3, 0, PAD, "mold jut (3,3,0)");
		add(K.PLACE, 0, 1, -1, PAD, "mold (0,1,-1)");
		add(K.PLACE, 1, 1, -1, PAD, "mold (1,1,-1)");
		// 3. water curtain and six lava pours
		add(K.WATER, 2, 3, -1, PAD, "water curtain at (2,3,-1)");
		int[][] pours = {{3, 1, 0}, {3, 2, 0}, {2, 3, 0}, {1, 3, 0}, {0, 1, 0}, {0, 2, 0}};
		for (int[] t : pours) {
			add(K.SCOOP_LAVA, t[0], t[1], t[2], PAD, "scoop lava");
			add(K.LAVA, t[0], t[1], t[2], PAD, "pour lava (" + t[0] + "," + t[1] + "," + t[2] + ")");
		}
		add(K.SCOOP_WATER, 2, 3, -1, IN, "pick up curtain water");
		add(K.WAIT_CLEAR, 1, 0, 0, IN, "wait for the interior to clear");
		add(K.LIGHT, 1, 0, 0, PAD, "light the portal");
	}

	private void add(K k, int x, int y, int z, int[] stand, String name) {
		steps.add(new Step(k, x, y, z, stand, name));
	}

	private void note(String m) {
		if (onNote != null) onNote.accept(m);
	}

	// --- site search ---------------------------------------------------------------------------------------------

	/** A straight pool edge with the 4x2 lava patch, headroom for the mold and enough lava behind it, near {@code around}. */
	static PoolCast find(IPlayerContext ctx, World world, BlockPos around) {
		Level level = ctx.world();
		List<BlockPos> sources = world.scan(List.of(Blocks.LAVA), 256, 4).stream()
				.filter(b -> level.getFluidState(b).isSource() && level.getBlockState(b.above()).isAir())
				.filter(b -> b.distSqr(around) < 20 * 20).toList();
		PoolCast best = null;
		double bestD = Double.MAX_VALUE;
		java.util.Map<String, Integer> reasons = new java.util.TreeMap<>();
		for (BlockPos s : sources) {
			for (Direction f : Direction.Plane.HORIZONTAL) {
				for (int mirror = 0; mirror < 2; mirror++) {
					Direction r = mirror == 0 ? f.getClockWise() : f.getCounterClockWise();
					PoolCast pc = new PoolCast(ctx, world, s, r, f);
					String why = pc.why(level);
					if (why != null) {
						reasons.merge(why, 1, Integer::sum);
						continue;
					}
					double d = pc.c(1, 0, -1).distSqr(ctx.player().blockPosition());
					if (d < bestD) {
						bestD = d;
						best = pc;
					}
				}
			}
		}
		lastReport = sources.size() + " lava sources tried: " + reasons;
		return best;
	}

	private boolean lavaSource(Level level, BlockPos b) {
		return level.getFluidState(b).isSource() && level.getFluidState(b).is(net.minecraft.tags.FluidTags.LAVA);
	}

	/** Why this origin is not a usable pool edge, or null if it is. */
	private String why(Level level) {
		for (int x = 0; x <= 3; x++) {
			for (int z = 0; z <= 1; z++) if (!lavaSource(level, c(x, 0, z))) return "4x2 patch not all lava sources";
			var bank = level.getBlockState(c(x, 0, -1));
			if (!bank.isCollisionShapeFullBlock(level, c(x, 0, -1)) || !level.getFluidState(c(x, 0, -1)).isEmpty()) {
				String above = level.getBlockState(c(x, 1, -1)).isAir() ? "air" : "solid";
				String below = level.getBlockState(c(x, -1, -1)).isCollisionShapeFullBlock(level, c(x, -1, -1)) ? "solid" : "open";
				return "bank cell " + bank.getBlock().getName().getString() + " (above " + above + ", below " + below + ")";
			}
			for (int y = 1; y <= 3; y++) {
				// Mold cells (the x=3 and x=0 columns, the top of x=1) may already be solid rock: that is free mold.
				boolean mayBeSolid = x == 3 || x == 0 || (x == 1 && y == 3);
				if (!mayBeSolid && !level.getBlockState(c(x, y, -1)).getCollisionShape(level, c(x, y, -1)).isEmpty()) return "bank headroom blocked at x" + x + " y" + y;
				if (!level.getBlockState(c(x, y, 0)).getCollisionShape(level, c(x, y, 0)).isEmpty() || !level.getFluidState(c(x, y, 0)).isEmpty()) return "air above the lava blocked";
			}
		}
		for (int x = 1; x <= 2; x++) { // the bottom row is dug out of the floor under the pool
			if (!level.getBlockState(c(x, -1, 0)).isCollisionShapeFullBlock(level, c(x, -1, 0))) return "floor under the bottom row not solid";
			if (!level.getBlockState(c(x, 0, 2)).isAir() && !lavaSource(level, c(x, 0, 2))) return "third row neither lava nor air";
		}
		for (int y = 1; y <= 3; y++) for (int x = 1; x <= 2; x++) if (!level.getBlockState(c(x, y, 1)).isAir()) return "pad headroom blocked";
		int lava = 0;
		for (int x = -1; x <= 4; x++) for (int z = 2; z <= 5; z++) if (lavaSource(level, c(x, 0, z))) lava++;
		return lava >= 8 ? null : "fewer than 8 spare lava sources behind the edge (" + lava + ")";
	}

	private boolean valid(Level level) {
		return why(level) == null;
	}

	/** Reason counts from the last {@link #find}, for the log when no site fits. */
	static String lastReport = "";

	// --- execution -----------------------------------------------------------------------------------------------

	/** One tick. Returns a pathing command while working, null when finished (see {@link #done}) or failed ({@link #failure}). */
	PathingCommand tick(LocalPlayer p) {
		if (done || failure != null) return null;
		if (step >= steps.size()) {
			done = true;
			return null;
		}
		Level level = ctx.world();
		if (woodMode && level.getBlockState(interior()).is(Blocks.NETHER_PORTAL)) { // lit early by the wood fire: skip the remaining steps
			ctx.minecraft().options.keyJump.setDown(false);
			// The plank wall (z = -1) blocks the way in: take the planks out of column x=1 at y 1-2 (the bottom plank stays as the floor over the lava trench).
			BlockPos target = null;
			for (int y = 1; y <= 2 && target == null; y++) if (level.getBlockState(c(1, y, -1)).is(net.minecraft.tags.BlockTags.PLANKS)) target = c(1, y, -1);
			if (target == null || ++clearTicks > 20 * 20) {
				note("portal lit by the wood fire: planks cleared, entering");
				done = true;
				return null;
			}
			BlockPos back = c(BACK[0], BACK[1], BACK[2]);
			if (p.blockPosition().distSqr(back) > 2) return new PathingCommand(new GoalBlock(back), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			world.breakBlock(target);
			return Crafter.pause();
		}
		Step s = steps.get(step);
		BlockPos stand = c(s.stand()[0], s.stand()[1], s.stand()[2]);
		BlockPos hc = c(s.x(), s.y(), s.z());
		boolean highStep = s.kind() == K.PLACE && hc.getY() >= stand.getY() + 2; // jump-placed: airborne on the stand column is fine
		boolean atStand;
		atStand = highStep ? p.getBlockX() == stand.getX() && p.getBlockZ() == stand.getZ() && p.getY() < stand.getY() + 2.0
				: p.blockPosition().equals(stand) && (p.onGround() || p.isInWater());
		// Picking a water source up needs no particular spot: if it is in sight from where we stand (look left from the pad), take it now.
		if (!atStand && s.kind() == K.SCOOP_WATER && p.onGround() && world.aimAtSource(hc).isPresent()) atStand = true;
		if (atStand) ctx.minecraft().options.keyUp.setDown(false);
		if (!atStand && s.stand() == IN && p.blockPosition().distSqr(c(IN[0], IN[1], IN[2])) <= 9) {
			// One step from the pad into the frame: Baritone won't path into the flowing water, so walk it with the keys.
			world.face(Vec3.atBottomCenterOf(c(IN[0], IN[1], IN[2])).add(0, p.getEyeHeight(), 0));
			ctx.minecraft().options.keyUp.setDown(true);
			if (++standTicks > 20 * 8) {
				ctx.minecraft().options.keyUp.setDown(false);
				failure = "can't step into the frame from " + World.pos(p.blockPosition());
				return null;
			}
			return Crafter.pause();
		}
		if (!atStand) {
			if (++standTicks > 20 * 20) {
				failure = "can't reach the stand " + World.pos(stand) + " for '" + s.name() + "' from " + World.pos(p.blockPosition());
				return null;
			}
			return new PathingCommand(new GoalBlock(stand), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		standTicks = 0;
		BlockPos cell = c(s.x(), s.y(), s.z());
		if (s.kind() == K.LIGHT && !woodChecked) {
			woodChecked = true;
			if (Inv.find(ctx.player().getInventory(), st -> st.is(Items.FLINT_AND_STEEL) || st.is(Items.FIRE_CHARGE)) < 0) {
				// Flintless: planks beside the interior (z = -1, never inside it), the pool's own lava ignites them and the fire inside the frame lights the portal.
				woodMode = true;
				// User's layout (screenshots 8-9): a trench behind the frame (z = -1, down to the bottom row's level, y = -1) holds the lava, a 2x3 wall of
				// planks (z = -1, y 0..2) sits right above it and the 2x3 interior (z = 0) stays empty air: the lava's ignition zone covers the interior's
				// bottom cells, which touch the planks. The bot waits well back (burning made it pour its water bucket on the fire before).
				java.util.List<Step> w = new ArrayList<>();
				w.add(new Step(K.BREAK, 1, 1, -1, BACK, "swap mold (1,1,-1)"));
				w.add(new Step(K.BREAK, 1, 0, -1, BACK, "trench (1,0,-1)"));
				w.add(new Step(K.BREAK, 2, 0, -1, BACK, "trench (2,0,-1)"));
				w.add(new Step(K.BREAK, 1, -1, -1, BACK, "trench (1,-1,-1)"));
				w.add(new Step(K.BREAK, 2, -1, -1, BACK, "trench (2,-1,-1)"));
				w.add(new Step(K.WATER, 1, 0, 2, PAD, "empty the bucket onto spare lava (1,0,2)"));
				w.add(new Step(K.SCOOP_LAVA, 1, 0, 3, PAD, "scoop lava"));
				w.add(new Step(K.TRENCH_LAVA, 1, -1, -1, BACK, "lava into the trench (1,-1,-1)"));
				for (int y = 0; y <= 2; y++) for (int x = 1; x <= 2; x++) w.add(new Step(K.PLANK, x, y, -1, BACK, "plank (" + x + "," + y + ",-1)"));
				steps.addAll(step, w);
				steps.set(step + w.size(), new Step(K.LIGHT, 1, 0, 0, new int[]{1, 1, -5}, "wait for the wood fire"));
				note("pool cast: no flint and steel: lighting with wood and pool lava");
				return Crafter.pause();
			}
		}
		if (++ticks > (s.kind() == K.LIGHT && woodMode ? 20 * 90 : 20 * 14)) {
			failure = "step '" + s.name() + "' timed out at " + World.pos(cell) + " (block " + level.getBlockState(cell).getBlock() + ")";
			return null;
		}
		boolean still = ticks > 12 || p.getDeltaMovement().horizontalDistanceSqr() < 0.0025;
		switch (s.kind()) {
			case PLACE -> {
				if (!level.getBlockState(cell).canBeReplaced()) return next(s);
				if (!Inv.hold(ctx, GolemHunter.PILLAR)) return fail("out of mold blocks");
				// The 3rd block of the L is above eye level from the ground (the top face below it is above the eye): hop and place on the way up/at the apex.
				boolean high = cell.getY() >= stand.getY() + 2;
				if (high) {
					if (p.onGround()) ctx.minecraft().options.keyJump.setDown(true);
					else world.placeBlockAt(cell);
				} else if (ticks % 4 == 1 && still) {
					world.placeBlockAt(cell);
				}
			}
			case BREAK -> {
				var st = level.getBlockState(cell);
				if (st.isAir() || st.canBeReplaced()) return next(s);
				world.breakBlock(cell);
			}
			case WATER -> {
				if (level.getFluidState(cell).isSource() && level.getFluidState(cell).is(net.minecraft.tags.FluidTags.WATER)) return next(s);
				if (!Inv.hold(ctx, st -> st.is(Items.WATER_BUCKET))) {
					if (ticks < 20) return Crafter.pause();
					if (step > 0 && steps.get(step - 1).kind() == K.SCOOP_WATER && ++retries <= 6) {
						step--;
						ticks = 0;
						stable = 0;
						return Crafter.pause();
					}
					return fail("no water bucket for '" + s.name() + "'");
				}
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) return ticks > 40 ? fail("can't aim water at " + World.pos(cell)) : Crafter.pause();
				world.face(aim.get());
				if (still && ticks - lastUse >= 6) {
					world.useAt(aim.get());
					lastUse = ticks;
				}
			}
			case LAVA -> {
				if (level.getBlockState(cell).is(Blocks.OBSIDIAN)) return next(s);
				if (!Inv.hold(ctx, st -> st.is(Items.LAVA_BUCKET))) {
					if (ticks < 20) return Crafter.pause();
					if (step > 0 && steps.get(step - 1).kind() == K.SCOOP_LAVA && ++retries <= 6) { // the scoop did not stick: redo it
						step--;
						ticks = 0;
						stable = 0;
						return Crafter.pause();
					}
					return fail("no lava bucket for '" + s.name() + "'");
				}
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) {
					if (ticks <= 40) return Crafter.pause();
					StringBuilder nb = new StringBuilder();
					for (Direction d : Direction.values()) nb.append(d.getName().charAt(0)).append('=').append(level.getBlockState(cell.relative(d)).getBlock().getName().getString()).append(' ');
					return fail("can't aim lava at " + World.pos(cell) + " from " + World.pos(p.blockPosition()) + " eye " + String.format("%.2f", p.getEyeY())
							+ " cell " + level.getBlockState(cell).getBlock().getName().getString() + " fluid " + level.getFluidState(cell).getType() + " neighbours " + nb);
				}
				world.face(aim.get());
				if (lavaSource(level, cell) && ticks - lastUse < 10) return Crafter.pause(); // obsidian is on its way
				if (still && ticks - lastUse >= 6 && !level.getBlockState(cell).is(Blocks.OBSIDIAN)) {
					world.useAt(aim.get());
					lastUse = ticks;
				}
			}
			case SCOOP_LAVA -> {
				if (Inv.count(p.getInventory(), Items.LAVA_BUCKET) > 0) {
					if (++stable >= 4) return next(s); // the client predicts the filled bucket before the server confirms it
					return Crafter.pause();
				}
				stable = 0;
				if (!Inv.hold(ctx, st -> st.is(Items.BUCKET))) return ticks > 30 ? fail("no empty bucket to scoop lava (inventory " + inv() + ")") : Crafter.pause(); // the client inventory lags the server by a few ticks
				Optional<BlockPos> src = nextLava(p, level);
				if (src.isEmpty()) return fail("no reachable lava source to scoop");
				Optional<Vec3> aim = world.aimAtSource(src.get());
				if (aim.isPresent()) {
					world.face(aim.get());
					if (still && ticks - lastUse >= 5) {
						world.useAt(aim.get());
						lastUse = ticks;
					}
				}
			}
			case SCOOP_WATER -> {
				if (Inv.count(p.getInventory(), Items.WATER_BUCKET) > 0) {
					if (++stable >= 4) return next(s);
					return Crafter.pause();
				}
				stable = 0;
				if (!Inv.hold(ctx, st -> st.is(Items.BUCKET))) return ticks > 30 ? fail("no empty bucket to pick the water up (inventory " + inv() + ")") : Crafter.pause();
				Optional<Vec3> aim = world.aimAtSource(cell);
				if (aim.isEmpty()) return ticks > 60 ? fail("can't reach the water at " + World.pos(cell)) : Crafter.pause();
				world.face(aim.get());
				if (still && ticks - lastUse >= 5) {
					world.useAt(aim.get());
					lastUse = ticks;
				}
			}
			case WAIT_CLEAR -> {
				boolean clear = true;
				for (int x = 1; x <= 2; x++) for (int y = 0; y <= 2; y++) if (level.getFluidState(c(x, y, 0)).is(net.minecraft.tags.FluidTags.WATER)) clear = false;
				if (clear || ticks > 100) return next(s);
			}
			case TRENCH_LAVA -> {
				if (lavaSource(level, cell)) return next(s);
				if (!Inv.hold(ctx, st -> st.is(Items.LAVA_BUCKET))) return ticks > 30 ? fail("no lava bucket for the trench") : Crafter.pause();
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) return ticks > 40 ? fail("can't aim lava at the trench " + World.pos(cell)) : Crafter.pause();
				world.face(aim.get());
				if (still && ticks - lastUse >= 6) {
					world.useAt(aim.get());
					lastUse = ticks;
				}
			}
			case PLANK -> {
				if (level.getBlockState(cell).is(net.minecraft.tags.BlockTags.PLANKS)) return next(s);
				if (!Inv.hold(ctx, Crafter.PLANK)) return fail("no planks for the wood light");
				if (cell.getY() >= stand.getY() + 2) { // the top face of the plank below is above eye level from the floor: hop and place at the apex
					if (p.onGround()) ctx.minecraft().options.keyJump.setDown(true);
					else world.placeBlockAt(cell);
				} else if (ticks % 4 == 1 && still) world.placeBlockAt(cell);
			}
			case LIGHT -> {
				if (level.getBlockState(cell).is(Blocks.NETHER_PORTAL)) {
					note("portal lit");
					done = true;
					return null;
				}
				if (woodMode) { // wait for the lava to set a plank-side air cell of the interior on fire
					if (ticks % 100 == 1) note("pool cast: waiting for the wood to catch fire (" + ticks / 20 + "s)");
					return Crafter.pause();
				}
				if (!Inv.hold(ctx, st -> st.is(Items.FLINT_AND_STEEL))) return fail("no flint and steel");
				Optional<Vec3> aim = world.aimToPlaceAt(cell);
				if (aim.isEmpty()) return ticks > 40 ? fail("can't aim flint and steel at " + World.pos(cell)) : Crafter.pause();
				if (ticks % 10 == 1) world.clickAt(aim.get());
			}
		}
		return Crafter.pause();
	}

	private PathingCommand next(Step s) {
		ctx.minecraft().options.keyJump.setDown(false);
		ctx.minecraft().options.keyUp.setDown(false);
		var inv = ctx.player().getInventory();
		note("pool cast: " + s.name() + " ok (" + (step + 1) + "/" + steps.size() + ") buckets " + Inv.count(inv, Items.BUCKET) + "/"
				+ Inv.count(inv, Items.WATER_BUCKET) + "w/" + Inv.count(inv, Items.LAVA_BUCKET) + "l, hand " + ctx.player().getMainHandItem().getItem());
		step++;
		ticks = 0;
		stable = 0;
		lastUse = -100;
		return Crafter.pause();
	}

	private String inv() {
		var i = ctx.player().getInventory();
		return Inv.count(i, Items.BUCKET) + "/" + Inv.count(i, Items.WATER_BUCKET) + "w/" + Inv.count(i, Items.LAVA_BUCKET) + "l, hand " + ctx.player().getMainHandItem().getItem();
	}

	private PathingCommand fail(String why) {
		ctx.minecraft().options.keyJump.setDown(false);
		ctx.minecraft().options.keyUp.setDown(false);
		failure = why;
		note("pool cast failed at step " + step + " '" + stepName() + "': " + why);
		return null;
	}

	/** A lava source we can reach from here that is not part of the frame, nearest first. */
	private Optional<BlockPos> nextLava(LocalPlayer p, Level level) {
		List<BlockPos> frame = new ArrayList<>();
		for (int x = 0; x <= 3; x++) for (int z = 0; z <= 1; z++) frame.add(c(x, 0, z));
		return world.scan(List.of(Blocks.LAVA), 64, 2).stream()
				.filter(b -> lavaSource(level, b) && !frame.contains(b) && world.aimAtSource(b).isPresent())
				.findFirst();
	}
}
