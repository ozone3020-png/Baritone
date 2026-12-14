package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.process.PathingCommand;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Keeps the bot from drowning and from fighting in water, like a runner would:
 * <ul>
 * <li>underwater with half the air gone, or hurt, or a mob close: swim (sprint-swim) to the nearest open surface</li>
 * <li>in water with a hostile near: swim to dry land and fight there instead</li>
 * </ul>
 * Swimming uses the vanilla keys while Baritone is paused, aiming at a target found by a short flood fill.
 */
final class WaterSafety {
	enum Goal { SURFACE, LAND }

	private final IPlayerContext ctx;
	private final World world;
	private Goal active;
	private BlockPos target;
	private int ticks;
	private boolean keys;
	int surfacings, escapes;
	private int lastNote = -1000;

	/** Swimming, not just standing in shallow water (fighting there is fine). */
	private boolean deep(LocalPlayer p) {
		if (!p.isInWater()) return false;
		BlockPos feet = p.blockPosition();
		return !p.onGround() && !ctx.world().getFluidState(feet.below()).isEmpty() || p.isUnderWater();
	}

	WaterSafety(IBaritone baritone, World world) {
		this.ctx = baritone.getPlayerContext();
		this.world = world;
	}

	boolean active() {
		return active != null;
	}

	String status() {
		return active == Goal.SURFACE ? "surfacing for air" : "swimming to land";
	}

	/** Air left as a fraction of max. */
	double air(LocalPlayer p) {
		return p.getAirSupply() / (double) Math.max(1, p.getMaxAirSupply());
	}

	/**
	 * Returns a command while it has to steer, else null. {@code threat} = a hostile within a few blocks.
	 * {@code why} receives the reason when a new escape starts (for the log).
	 */
	private int lavaTicks;
	int lavaEscapes;
	/** Set by the process: keep the water bucket even in lava (falling through the lit end portal). */
	boolean noPour;

	/**
	 * In lava: pour the water bucket at our feet (puts the fire out and turns the lava around us), and get to
	 * dry ground. Runs before anything else, including eating.
	 */
	PathingCommand lava(LocalPlayer p, java.util.function.Consumer<String> why) {
		boolean in = p.isInLava();
		if (!in && lavaTicks == 0) return null;
		if (!in) {
			lavaTicks = Math.max(0, lavaTicks - 1);
			if (lavaTicks > 0 && p.isOnFire() && !(p.level().dimension() == net.minecraft.world.level.Level.NETHER) && Inv.find(p.getInventory(), s -> s.is(net.minecraft.world.item.Items.WATER_BUCKET)) >= 0 && lavaTicks % 10 == 0) {
				pour(p);
			}
			if (lavaTicks == 0) stop();
			return lavaTicks > 10 ? Crafter.pause() : null;
		}
		if (lavaTicks == 0) {
			lavaEscapes++;
			why.accept(String.format("in lava at %s (hp %.0f): water bucket + escape", World.pos(p.blockPosition()), p.getHealth()));
		}
		lavaTicks = 30;
		// Water evaporates in the nether: pouring there wasted the escape (seen live, died).
		if (!(p.level().dimension() == net.minecraft.world.level.Level.NETHER) && Inv.find(p.getInventory(), s -> s.is(net.minecraft.world.item.Items.WATER_BUCKET)) >= 0) pour(p);
		BlockPos land = find(p, Goal.LAND).orElse(null);
		swimTowards(p, land);
		return Crafter.pause();
	}

	java.util.function.Consumer<String> onNote;

	private void pour(LocalPlayer p) {
		if (noPour) return;
		Inv.hold(ctx, s -> s.is(net.minecraft.world.item.Items.WATER_BUCKET));
		world.useAt(new Vec3(p.getX(), p.getY() - 0.2, p.getZ()));
		boolean used = Inv.find(p.getInventory(), s -> s.is(net.minecraft.world.item.Items.WATER_BUCKET)) < 0;
		if (onNote != null) onNote.accept("lava: water pour " + (used ? "placed" : "did not place (aim/target)") + " at y " + String.format("%.1f", p.getY()));
	}

	PathingCommand tick(LocalPlayer p, boolean threat, java.util.function.Consumer<String> why) {
		boolean under = p.isUnderWater();
		if (active == Goal.SURFACE && !under && air(p) > 0.95) stop();
		// Escape to land runs until we're out of deep water (or 10s), not until the threat flag flickers off.
		if (active == Goal.LAND && (!deep(p) || ticks > 200)) stop();
		if (active == null) {
			// Surfacing is about air; a mob while swimming is the LAND escape's job (full-air surfacing looped).
			if (under && air(p) < 0.5) {
				start(Goal.SURFACE);
				surfacings++;
				why.accept(String.format("surfacing: air %.0f%%, hp %.0f%s", air(p) * 100, p.getHealth(), threat ? ", mob close" : ""));
			} else if (deep(p) && threat) {
				start(Goal.LAND);
				escapes++;
				if (p.tickCount - lastNote > 200) {
					lastNote = p.tickCount;
					why.accept("hostile while swimming: heading to land to fight there");
				}
			}
		}
		if (active == null) return null;
		if (++ticks % 20 == 1 || target == null) target = find(p, active).orElse(null);
		// Runner trick: deep down with the surface far away, a door placed in the water is an air pocket.
		if (active == Goal.SURFACE && (pocket != null || air(p) < 0.35 && (target == null || target.distSqr(p.blockPosition()) > 36))) {
			PathingCommand d = doorPocket(p, why);
			if (d != null) return d;
		}
		swimTowards(p, target);
		return Crafter.pause();
	}

	private BlockPos pocket;
	private int pocketTicks;
	int doorPockets;

	/** Place a door next to us on a solid floor, step into it and breathe until the air bar is full. */
	private PathingCommand doorPocket(LocalPlayer p, java.util.function.Consumer<String> why) {
		var level = ctx.world();
		if (pocket == null) {
			if (Inv.find(p.getInventory(), st -> st.is(net.minecraft.tags.ItemTags.WOODEN_DOORS)) < 0) return null;
			for (Direction d : Direction.Plane.HORIZONTAL) {
				BlockPos c = p.blockPosition().relative(d);
				if (!level.getFluidState(c).isEmpty() && !level.getFluidState(c.above()).isEmpty()
						&& level.getBlockState(c).canBeReplaced() && level.getBlockState(c.above()).canBeReplaced()
						&& level.getBlockState(c.below()).isFaceSturdy(level, c.below(), Direction.UP) && world.inReach(c.below())) {
					Inv.hold(ctx, st -> st.is(net.minecraft.tags.ItemTags.WOODEN_DOORS));
					world.useOn(c.below(), Direction.UP);
					pocket = c;
					pocketTicks = 0;
					doorPockets++;
					why.accept(String.format("air %.0f%%, surface far: door air pocket at %s", air(p) * 100, World.pos(c)));
					break;
				}
			}
			if (pocket == null) return null;
		}
		Minecraft mc = ctx.minecraft();
		keys = true;
		mc.options.keyJump.setDown(false);
		if (++pocketTicks > 20 * 20 || air(p) > 0.95 && pocketTicks > 20 || !(level.getBlockState(pocket).getBlock() instanceof net.minecraft.world.level.block.DoorBlock)) {
			pocket = null;
			mc.options.keyUp.setDown(false);
			return null;
		}
		// Head into the door's cell: the door pushed the water out of it.
		Vec3 c = Vec3.atCenterOf(pocket.above());
		world.face(c);
		mc.options.keyUp.setDown(p.getEyePosition().distanceTo(c) > 0.5);
		return Crafter.pause();
	}

	private boolean diving;

	/** Sprint-swim straight at {@code t} (looking at it, so the swim pose carries us along the line, down or up): faster than Baritone's level-look swim. */
	void dive(LocalPlayer p, Vec3 t) {
		dive(p, t, false);
	}

	/** {@code surface}: a long way to go, so stay on top of the water (head up, air full) and sprint-swim level toward {@code t}. */
	void dive(LocalPlayer p, Vec3 t, boolean surface) {
		Minecraft mc = ctx.minecraft();
		diving = true;
		keys = true;
		world.face(surface ? new Vec3(t.x, p.getEyeY(), t.z) : t);
		mc.options.keyJump.setDown(surface);
		mc.options.keyUp.setDown(true);
		mc.options.keySprint.setDown(true);
	}

	/** Release the keys {@link #dive} held. */
	void endDive() {
		if (!diving) return;
		diving = false;
		if (active == null) stop();
	}

	void stop() {
		pocket = null;
		active = null;
		target = null;
		if (keys) {
			Minecraft mc = ctx.minecraft();
			mc.options.keyUp.setDown(false);
			mc.options.keyJump.setDown(false);
			mc.options.keySprint.setDown(false);
			keys = false;
		}
	}

	private void start(Goal g) {
		active = g;
		ticks = 0;
		target = null;
	}

	private void swimTowards(LocalPlayer p, BlockPos t) {
		Minecraft mc = ctx.minecraft();
		keys = true;
		mc.options.keyJump.setDown(true); // always rise
		if (t == null) {
			mc.options.keyUp.setDown(false);
			world.face(p.getEyePosition().add(0, 5, 0));
			return;
		}
		Vec3 c = Vec3.atBottomCenterOf(t);
		double horiz = Math.hypot(c.x - p.getX(), c.z - p.getZ());
		// Look along the way up so sprint-swimming carries us there fast.
		world.face(new Vec3(c.x, Math.max(c.y + 0.5, p.getEyeY()), c.z));
		mc.options.keyUp.setDown(horiz > 0.4);
		mc.options.keySprint.setDown(horiz > 2);
	}

	/**
	 * Flood fill through water/open cells from the head: SURFACE = a cell with open air above the water,
	 * LAND = a dry cell with a solid floor and headroom.
	 */
	private Optional<BlockPos> find(LocalPlayer p, Goal goal) {
		Level level = ctx.world();
		BlockPos start = BlockPos.containing(p.getEyePosition());
		ArrayDeque<BlockPos> q = new ArrayDeque<>();
		Set<BlockPos> seen = new HashSet<>();
		q.add(start);
		seen.add(start);
		while (!q.isEmpty() && seen.size() < 1500) {
			BlockPos c = q.poll();
			if (goal == Goal.SURFACE && open(level, c) && level.getFluidState(c).isEmpty() && c.getY() > start.getY() - 1) return Optional.of(c);
			if (goal == Goal.LAND && dryStand(level, c)) return Optional.of(c);
			for (Direction d : new Direction[]{Direction.UP, Direction.NORTH, Direction.SOUTH, Direction.EAST, Direction.WEST, Direction.DOWN}) {
				BlockPos n = c.relative(d);
				if (Math.abs(n.getX() - start.getX()) > 16 || Math.abs(n.getZ() - start.getZ()) > 16 || Math.abs(n.getY() - start.getY()) > 16) continue;
				if (seen.add(n) && open(level, n)) q.add(n);
			}
		}
		return Optional.empty();
	}

	private static boolean open(Level level, BlockPos b) {
		return level.getBlockState(b).getCollisionShape(level, b).isEmpty();
	}

	private static boolean dryStand(Level level, BlockPos b) {
		return level.getFluidState(b).isEmpty() && level.getFluidState(b.above()).isEmpty() && open(level, b) && open(level, b.above())
				&& level.getBlockState(b.below()).isFaceSturdy(level, b.below(), Direction.UP);
	}

	/** Water blocks stacked above {@code pos} (how deep a dive to reach it is). */
	static int waterAbove(Level level, BlockPos pos) {
		int n = 0;
		BlockPos c = pos.above();
		while (n < 64 && !level.getFluidState(c).isEmpty()) {
			n++;
			c = c.above();
		}
		return n;
	}

	/** True if {@code pos} or any neighbour holds water: mining there is 5x slower and drags the bot in. */
	static boolean wet(Level level, BlockPos pos) {
		if (!level.getFluidState(pos).isEmpty()) return true;
		for (Direction d : Direction.values()) if (!level.getFluidState(pos.relative(d)).isEmpty()) return true;
		return false;
	}
}
