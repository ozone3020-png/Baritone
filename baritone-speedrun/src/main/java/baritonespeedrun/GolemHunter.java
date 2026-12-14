package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalBlock;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * Iron golems the runner way: walk up to it (it is passive until hit), pillar 3 blocks so our feet are above the
 * golem's 2.7-block hitbox (its attack box only grows sideways, so it can't reach us), crit it from above,
 * then mine the pillar back down and collect the 3-5 ingots.
 */
final class GolemHunter {
	enum Phase { APPROACH, PILLAR, FIGHT, DESCEND, COLLECT }

	private final IPlayerContext ctx;
	private final World world;
	private final SpeedrunConfig cfg;
	private IronGolem golem;
	private Phase phase;
	private BlockPos base, spot;
	private int height, ticks, outOfReach, takeoffY;
	private boolean jumpHeld;
	int kills, attempts;
	java.util.function.Consumer<String> onNote;
	Runnable onShot;

	private void note(String msg) {
		if (onNote != null) onNote.accept(msg);
	}
	String lastResult = "";

	static final Predicate<ItemStack> PILLAR = s -> s.is(Items.COBBLESTONE) || s.is(Items.COBBLED_DEEPSLATE) || s.is(Items.DIRT)
			|| s.is(Items.NETHERRACK) || s.is(Items.ANDESITE) || s.is(Items.DIORITE) || s.is(Items.GRANITE);

	GolemHunter(IBaritone baritone, SpeedrunConfig cfg, World world) {
		this.ctx = baritone.getPlayerContext();
		this.world = world;
		this.cfg = cfg;
	}

	boolean active() {
		return phase != null;
	}

	String status() {
		return phase == null ? "" : "iron golem: " + phase.name().toLowerCase() + (golem != null ? String.format(" (golem %.0f hp)", golem.getHealth()) : "");
	}

	IronGolem target() {
		return golem;
	}

	/** Start on a golem if it is worth it and safe. */
	boolean consider(IronGolem g, LocalPlayer p) {
		if (phase != null) return true;
		if (g == null || p.getHealth() < 16 || Inv.count(p.getInventory(), PILLAR) < 6 || p.isInWater()) return false;
		golem = g;
		spot = null;
		pillars = 0;
		bridged = 0;
		phase = Phase.APPROACH;
		ticks = 0;
		attempts++;
		return true;
	}

	/** A golem we left angry, and when: walking past it on the way to a chest killed the bot (19.5 hit, seen live). */
	IronGolem leftAngry;
	long leftAngryTick;

	void abort(String why) {
		if (ctx.minecraft() != null) ctx.minecraft().options.keyShift.setDown(false);
		// Any abort that leaves a hurt golem alive (pillar failed, fight timed out, ...) leaves an angry one behind: keep away from it.
		if (golem != null && golem.isAlive() && (why.contains("angry") || golem.getHealth() < golem.getMaxHealth())) {
			leftAngry = golem;
			leftAngryTick = ctx.player() == null ? 0 : ctx.player().tickCount;
		}
		if (phase != null) note("golem hunt over: " + why);
		stopWalking();
		lastResult = why;
		phase = null;
		golem = null;
		jump(false);
	}

	/** Returns a command while hunting; null when finished (see {@link #lastResult}). */
	PathingCommand tick() {
		LocalPlayer p = ctx.player();
		if (phase != Phase.PILLAR) stopWalking();
		ticks++;
		switch (phase) {
			case APPROACH -> {
				if (!golem.isAlive()) {
					abort("golem gone");
					return null;
				}
				boolean angry = golem.getHealth() < golem.getMaxHealth();
				if (angry && golem.distanceTo(p) < 5 && p.onGround()) {
					// It's angry and close: going up right here beats walking to a nicer spot.
					spot = p.blockPosition();
				} else if (angry && golem.distanceTo(p) >= 5) {
					abort("golem angry and away from us: not approaching it on foot");
					return null;
				}
				// Close in first, then pick the column right where we are: walking to a spot chosen from afar
				// gave the wandering golem seconds to stroll out of reach.
				if (!angry && golem.distanceTo(p) > 3.5) {
					spot = null;
					if (ticks > 20 * 30) {
						abort("couldn't get next to the golem");
						return null;
					}
					return new PathingCommand(new GoalNear(golem.blockPosition(), 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
				if (spot == null || !angry && spot.distSqr(golem.blockPosition()) > 6) spot = pillarSpot(p);
				if (spot == null) {
					if (ticks > 20 * 10) {
						abort("no open spot to pillar next to the golem");
						return null;
					}
					return new PathingCommand(new GoalNear(golem.blockPosition(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
				if (p.blockPosition().equals(spot) && p.onGround() && !p.isInWater()) {
					base = p.blockPosition();
					// One more block if the golem can stand a block higher anywhere next to the pillar: it stepped onto
					// one, reached the 3-high pillar, hit for 12.5 and knocked the bot off (seen live, died).
					// 4 only when the golem itself stands higher: 4 above a level golem is out of reach, and the
					// "higher ground nearby" rule left the bot swinging at air (seen live). Step-ups re-pillar below.
					height = golem.getY() > base.getY() + 0.5 ? 5 : 4; // 3 high (feet 0.3 over its head) was hit for 11-18 in 14 of 59 fights, 4 leaves 1.3
					if (++pillars > 4) {
						abort("4 pillars without a kill");
						return null;
					}
					if (Inv.count(p.getInventory(), PILLAR) < height + 2) { // 2 spare: a step-up mid-pillar needs 1-2 more (death at 4.2 of 4 with 0 left)
						abort("not enough pillar blocks (" + Inv.count(p.getInventory(), PILLAR) + " < " + height + ")");
						return null;
					}
					note(String.format("pillaring %d at %s, golem dy %+.1f", height, World.pos(base), golem.getY() - base.getY()));
					phase = Phase.PILLAR;
					bestY = p.getY();
					lastProgress = 0;
					ticks = 0;
					return Crafter.pause();
				}
				if (ticks > 20 * 30) {
					abort("couldn't get next to the golem");
					return null;
				}
				return new PathingCommand(new GoalBlock(spot), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
			}
			case PILLAR -> {
				// Select the block EVERY tick: selecting it on the apex tick and placing in the same tick used the old slot (axe/shovel) server-side.
				if (!Inv.hold(ctx, PILLAR)) {
					abort("out of pillar blocks at " + String.format("%.1f", p.getY() - base.getY()) + " of " + height);
					return null;
				}
				if (p.getY() > bestY + 0.2) {
					bestY = p.getY();
					lastProgress = ticks;
				} else if (ticks - lastProgress > 40 && ticks % 20 == 0) {
					BlockPos cell = new BlockPos(base.getX(), takeoffY, base.getZ());
					net.minecraft.world.phys.AABB box = new net.minecraft.world.phys.AABB(cell);
					note(String.format("pillar stall %.1fs: holding %s, onGround %s, y %.2f, cell %s (%s), place -> %s, golem box hits cell %s, player box hits cell %s, blocks %d",
							(ticks - lastProgress) / 20.0, p.getMainHandItem().getItem(), p.onGround(), p.getY(), World.pos(cell),
							ctx.world().getBlockState(cell).getBlock(), lastPlace, golem.getBoundingBox().intersects(box), p.getBoundingBox().intersects(box),
							Inv.count(p.getInventory(), PILLAR)));
				}
				// The golem moved or stands higher than when we chose the height: one more block, not a 12 s timeout
				// ("pillar failed at 4.2 of 4 blocks" with safeHeight still false).
				if (p.onGround() && p.getY() >= base.getY() + height - 0.01 && !safeHeight(p) && height < 6 && Inv.count(p.getInventory(), PILLAR) >= 2) height++;
				if (p.onGround() && p.getY() >= base.getY() + height - 0.01 && (safeHeight(p) || height >= 6)) {
					jump(false);
					stopWalking(); // a held walk key from centring walked the bot straight off the pillar
					note(String.format("on pillar after %.1fs, feet %.1f above golem feet (golem top %.1f)", ticks / 20.0,
							p.getY() - golem.getY(), golem.getBoundingBox().maxY - golem.getY()));
					phase = Phase.FIGHT;
					ticks = 0;
					return Crafter.pause();
				}
				if (ticks > 20 * 12) {
					jump(false);
					if (onShot != null) onShot.run();
					var below = ctx.world().getBlockState(p.blockPosition().below());
					var above = ctx.world().getBlockState(p.blockPosition().above(2));
					note("pillar stuck: standing on " + below.getBlock() + ", above head " + above.getBlock()
							+ ", holding " + p.getMainHandItem().getItem() + ", pillar blocks " + Inv.count(p.getInventory(), PILLAR));
					abort(String.format("pillar failed at %.1f of %d blocks (off-centre %.2f)", p.getY() - base.getY(), height,
							Math.hypot(p.getX() - base.getX() - 0.5, p.getZ() - base.getZ() - 0.5)));
					return null;
				}
				pillarStep(p);
				return Crafter.pause();
			}
			case FIGHT -> {
				if (!golem.isAlive() || golem.isRemoved()) {
					kills++;
					jump(false);
					phase = Phase.DESCEND;
					ticks = 0;
					return Crafter.pause();
				}
				// The golem walks around: if it stepped up and our feet are no longer above its hitbox, stop
				// swinging (that's what made it hit back) and stack another block first.
				double horiz = Math.hypot(golem.getX() - p.getX(), golem.getZ() - p.getZ());
				// Only matters when it's close enough to swing at us.
				if (p.onGround() && horiz < 3.5 && !safeHeight(p)) {
					// Knocked off the pillar, stepped off it, or the golem climbed terrain: re-anchor where we stand now and
					// stack the blocks that put our feet 1.2 over its head (a stale base/height left the bot on the ground, seen live).
					base = p.blockPosition();
					height = Math.max(1, Math.min(6, (int) Math.ceil(golem.getBoundingBox().maxY + 1.2 - base.getY())));
					if (Inv.count(p.getInventory(), PILLAR) < height - (int) (p.getY() - base.getY()) + 2) {
						abort("not enough pillar blocks to re-pillar (" + Inv.count(p.getInventory(), PILLAR) + " < " + height + ")");
						return null;
					}
					bestY = p.getY();
					lastProgress = 0;
					note(String.format("golem stepped up (feet only %+.1f above it): re-anchoring, pillaring %d", p.getY() - golem.getY(), height));
					phase = Phase.PILLAR;
					ticks = 0;
					jump(false);
					return Crafter.pause();
				}
				Vec3 aim = new Vec3(golem.getX(), golem.getBoundingBox().maxY - 0.3, golem.getZ());
				boolean reach = distanceToBox(p.getEyePosition(), golem.getBoundingBox()) <= cfg.attackReach + 0.5; // 4 high: eye is 2.9 over its head, the server allows ~1 block over the 3.0 client reach
				if (!reach) {
					jump(false);
					ctx.minecraft().options.keyShift.setDown(false);
					// Passive golems wander; once hit, it stays at the pillar trying to reach us. Before the first
					// hit, wait a while for it to stroll back into reach.
					boolean angry = golem.getHealth() < golem.getMaxHealth();
					// An angry golem that can't path to the pillar just stands there: close the gap by bridging at pillar height (it can't reach us up here).
					// Overshot the pillar (feet 4.5-5 over its feet put the eyes 3.9 over its head, out of reach even right beside it): drop one block.
					if (horiz < 3.5 && p.onGround() && p.getEyeY() - golem.getBoundingBox().maxY > cfg.attackReach - 0.2 && p.getY() - 1 >= golem.getBoundingBox().maxY + 1.05) {
						world.breakBlock(p.blockPosition().below());
						return Crafter.pause();
					}
					if (angry && horiz < 8 && horiz > 2.6 && p.onGround() && ++outOfReach > 10 && bridged < 4 && bridgeToward(p)) return Crafter.pause();
					// An angry golem comes back to the pillar; a passive one just wanders off, so follow it quickly.
					int patience = angry ? 20 * 30 : 20 * 2;
					if (++outOfReach > patience) {
						if (angry) {
							// Safe up here; on the ground it outruns us (walking off got the bot killed twice, seen live).
							// Only leave once it has wandered off.
							if (horiz < 10) {
								outOfReach = patience / 2;
								return Crafter.pause();
							}
							abort("angry golem wandered off (" + Math.round(horiz) + " away): leaving it");
							return null;
						}
						note(String.format("golem out of reach for %ds (%.1f away): climbing down to follow it", patience / 20, horiz));
						outOfReach = 0;
						phase = Phase.DESCEND;
						ticks = 0;
					}
					return Crafter.pause();
				}
				outOfReach = 0;
				if (breakObstruction(p, aim)) return Crafter.pause(); // a block between us and the golem eats the swing: mine it
				if (p.onGround()) ctx.minecraft().options.keyShift.setDown(true); // sneak on the pillar: a hit or a jump can't walk us off the edge
				equipWeapon(p);
				world.face(aim);
				boolean ready = p.getAttackStrengthScale(0.5f) >= 0.95f;
				if (ticks % 100 == 0) note(String.format("fight state: ready %s (%.2f), onGround %b, horiz %.1f, golem %.0f hp, using %s, holding %s",
						ready, p.getAttackStrengthScale(0.5f), p.onGround(), horiz, golem.getHealth(), p.isUsingItem(), p.getMainHandItem().getItem()));
				boolean falling = !p.onGround() && p.getDeltaMovement().y < 0;
				// Jump in place on the pillar for crits.
				jump(ready && p.onGround());
				if (ready && (falling || ticks % 30 == 0)) {
					ctx.minecraft().gameMode.attack(p, golem);
					p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
					note(String.format("hit%s, golem %.0f hp, feet %+.1f vs golem, %.1f away", falling ? " (crit)" : "",
							golem.getHealth(), p.getY() - golem.getY(), Math.hypot(golem.getX() - p.getX(), golem.getZ() - p.getZ())));
				}
				if (ticks > 20 * 90) {
					abort("fight took over 90s");
					return null;
				}
				return Crafter.pause();
			}
			case DESCEND -> {
				jump(false);
				ctx.minecraft().options.keyShift.setDown(false);
				if (golem.isAlive() && golem.distanceTo(p) < 6 && p.getY() > base.getY() + 0.5) {
					phase = Phase.FIGHT; // still dangerous below: keep fighting
					return Crafter.pause();
				}
				if (p.getY() <= base.getY() + 0.1 || ticks > 20 * 15) {
					if (golem.isAlive()) {
						spot = null;
						phase = Phase.APPROACH; // it walked away: follow and pillar again
						ticks = 0;
						return Crafter.pause();
					}
					phase = Phase.COLLECT;
					ticks = 0;
					return Crafter.pause();
				}
				if (golem.isAlive() && golem.getHealth() >= golem.getMaxHealth() && p.getY() - base.getY() <= 5.5 && horiz(p) > 6) { // never land next to it: it hit a bot on the ground for 8.5 and killed it
					// Passive golem wandered off: step off the pillar toward it (4-5 block fall = 1-2 hp) instead of
					// mining 4-5 blocks back down.
					world.face(new Vec3(golem.getX(), p.getEyeY(), golem.getZ()));
					ctx.minecraft().options.keyUp.setDown(true);
					walking = true;
					return Crafter.pause();
				}
				world.breakBlock(p.blockPosition().below());
				return Crafter.pause();
			}
			default -> {
				Optional<ItemEntity> iron = world.droppedItem(s -> s.is(Items.IRON_INGOT) || s.is(Items.POPPY), 12);
				if (iron.isPresent() && ticks < 20 * 10) {
					return new PathingCommand(new GoalBlock(iron.get().blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
				}
				abort("killed");
				return null;
			}
		}
	}

	/**
	 * A standing cell 1-2 blocks from the golem with a solid floor and open air for the whole pillar plus our
	 * height (roofs, leaves and doorways made earlier pillars fail).
	 */
	private BlockPos pillarSpot(LocalPlayer p) {
		var level = ctx.world();
		BlockPos g = golem.blockPosition();
		BlockPos best = null;
		double bestD = Double.MAX_VALUE;
		for (int dy = -1; dy <= 1; dy++) {
			for (int dx = -2; dx <= 2; dx++) {
				for (int dz = -2; dz <= 2; dz++) {
					BlockPos c = g.offset(dx, dy, dz);
					double h = Math.hypot(c.getX() + 0.5 - golem.getX(), c.getZ() + 0.5 - golem.getZ());
					if (h < 1.0 || h > 2.2) continue; // beside it: in reach the moment we're up
					if (!level.getBlockState(c.below()).isFaceSturdy(level, c.below(), Direction.UP) || !level.getFluidState(c).isEmpty()) continue;
					int need = (golem.getY() > c.getY() + 0.5 ? 4 : 3) + 2;
					boolean clear = true;
					for (int k = 0; k <= need && clear; k++) clear = level.getBlockState(c.above(k)).getCollisionShape(level, c.above(k)).isEmpty();
					if (!clear) continue;
					double d = 4 * c.distSqr(p.blockPosition()) + h; // pillar where we stand if it's valid: no walk
					if (d < bestD) {
						bestD = d;
						best = c;
					}
				}
			}
		}
		return best;
	}

	/**
	 * Pillar on the fixed column {@code base}: stay centred on it (drifting off the top made the next block go
	 * under air), jump, and once the feet clear the next cell place a block under them looking straight down.
	 */
	private void pillarStep(LocalPlayer p) {
		Minecraft mc = ctx.minecraft();
		double cx = base.getX() + 0.5, cz = base.getZ() + 0.5;
		double off = Math.hypot(p.getX() - cx, p.getZ() - cz);
		if (p.onGround()) {
			if (off > 0.3) {
				// Sneak-step to the centre: a full-speed nudge overshot back and forth and never got there.
				jump(false);
				world.face(new Vec3(cx, p.getEyeY(), cz));
				mc.options.keyUp.setDown(true);
				mc.options.keyShift.setDown(true);
				walking = true;
				return;
			}
			stopWalking();
			// Feet cell, rounding up: on a dirt path (15/16 tall) blockPosition() is the path block itself and the
			// pillar tried to place into it forever.
			takeoffY = (int) Math.ceil(p.getY() - 1e-3);
			jump(true);
			return;
		}
		stopWalking();
		BlockPos cell = new BlockPos(base.getX(), takeoffY, base.getZ());
		// Replaceable, not just air: village grass and flowers made the bot jump on the spot forever.
		if (p.getY() > takeoffY + 1.05 && ctx.world().getBlockState(cell).canBeReplaced()) {
			if (!Inv.hold(ctx, PILLAR)) return;
			BlockPos below = cell.below();
			Vec3 top = Vec3.atCenterOf(below).add(0, 0.5, 0);
			world.face(top);
			lastPlace = String.valueOf(ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(top, Direction.UP, below, false)));
			p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		}
	}

	private int bridged;

	/** Mine the first solid block on the line from our eyes to {@code aim} (never the pillar we stand on). */
	private boolean breakObstruction(LocalPlayer p, Vec3 aim) {
		Vec3 eye = p.getEyePosition();
		var hit = ctx.world().clip(new net.minecraft.world.level.ClipContext(eye, aim, net.minecraft.world.level.ClipContext.Block.COLLIDER,
				net.minecraft.world.level.ClipContext.Fluid.NONE, p));
		if (hit.getType() != net.minecraft.world.phys.HitResult.Type.BLOCK || hit.getLocation().distanceTo(eye) > eye.distanceTo(aim) - 0.3) return false;
		BlockPos b = hit.getBlockPos();
		if (b.getY() < p.getBlockY()) return false; // never our own pillar or bridge
		if (b.getX() == p.getBlockX() && b.getZ() == p.getBlockZ() && b.getY() < p.getBlockY()) return false;
		if (ctx.world().getBlockState(b).getDestroySpeed(ctx.world(), b) < 0) return false; // bedrock etc.
		jump(false);
		world.breakBlock(b);
		note("golem fight: mining " + ctx.world().getBlockState(b).getBlock().getName().getString() + " in the way at " + World.pos(b));
		return true;
	}

	/** Extend the pillar top one block toward the golem (placing on the side of the block under us), or step onto the new block. */
	private boolean bridgeToward(LocalPlayer p) {
		if (!Inv.hold(ctx, PILLAR)) return false;
		Direction d = Direction.getApproximateNearest(golem.getX() - p.getX(), 0, golem.getZ() - p.getZ());
		BlockPos under = p.blockPosition().below();
		BlockPos front = under.relative(d);
		if (ctx.world().getBlockState(front).canBeReplaced()) {
			stopWalking();
			Vec3 hit = Vec3.atCenterOf(under).add(d.getStepX() * 0.5, 0, d.getStepZ() * 0.5);
			world.face(hit);
			ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(hit, d, under, false));
			p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
			bridged++;
			note("bridging toward the golem (" + bridged + ")");
			return true;
		}
		for (int k = 1; k <= 2; k++) {
			BlockPos ahead = front.above(k);
			if (!ctx.world().getBlockState(ahead).getCollisionShape(ctx.world(), ahead).isEmpty()) {
				stopWalking();
				world.breakBlock(ahead);
				return true;
			}
		}
		world.face(Vec3.atBottomCenterOf(front).add(0, p.getEyeHeight() + 1, 0));
		ctx.minecraft().options.keyUp.setDown(true);
		ctx.minecraft().options.keyShift.setDown(true);
		walking = true;
		return true;
	}

	private double horiz(LocalPlayer p) {
		return Math.hypot(golem.getX() - p.getX(), golem.getZ() - p.getZ());
	}

	private double bestY;
	private int lastProgress;
	private String lastPlace = "none";
	private boolean walking;
	private int pillars;

	private void stopWalking() {
		if (walking) {
			ctx.minecraft().options.keyUp.setDown(false);
			ctx.minecraft().options.keyShift.setDown(false);
			walking = false;
		}
	}

	/** A spot within 2 blocks of {@code base} where a golem could stand one block above base level. */
	private boolean higherGroundNear(BlockPos base) {
		var level = ctx.world();
		for (BlockPos b : BlockPos.betweenClosed(base.offset(-2, 0, -2), base.offset(2, 0, 2))) {
			if (b.getX() == base.getX() && b.getZ() == base.getZ()) continue;
			if (level.getBlockState(b).isCollisionShapeFullBlock(level, b) || level.getBlockState(b).getCollisionShape(level, b).max(net.minecraft.core.Direction.Axis.Y) > 0.5) {
				BlockPos up = b.above();
				if (level.getBlockState(up).getCollisionShape(level, up).isEmpty() && level.getBlockState(up.above()).getCollisionShape(level, up.above()).isEmpty()) return true;
			}
		}
		return false;
	}

	/** Feet above the golem's hitbox: its attack box only grows sideways, so it can't reach us. */
	private boolean safeHeight(LocalPlayer p) {
		return p.getY() >= golem.getBoundingBox().maxY + 1.0; // hit at +0.3..0.7 above its head in live runs
	}

	private void jump(boolean down) {
		Minecraft mc = ctx.minecraft();
		if (down || jumpHeld) mc.options.keyJump.setDown(down);
		jumpHeld = down;
	}

	private void equipWeapon(LocalPlayer p) {
		int idx = Inv.bestWeapon(p.getInventory());
		if (idx >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, idx));
	}

	private static double distanceToBox(Vec3 v, AABB box) {
		double dx = Math.max(Math.max(box.minX - v.x, 0), v.x - box.maxX);
		double dy = Math.max(Math.max(box.minY - v.y, 0), v.y - box.maxY);
		double dz = Math.max(Math.max(box.minZ - v.z, 0), v.z - box.maxZ);
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
