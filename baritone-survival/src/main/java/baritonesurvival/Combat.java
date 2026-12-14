package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Picks hostile targets, chases and melees them, and flees when health is too low. */
final class Combat {
	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	private final Humanizer human;

	private LivingEntity target;
	/** Reaction time before the first swing at a new target. */
	private int reactTicks;
	private float swingAt = 0.95f;
	private int engagedTicks;
	private int ticksSinceHit;
	private boolean fleeing;
	private boolean blocking;
	private List<LivingEntity> threats = List.of();
	/** entity id -> tick count until which it is ignored (unreachable). */
	private final Map<Integer, Integer> ignored = new HashMap<>();

	Combat(IBaritone baritone, SurvivalConfig cfg, Humanizer human) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.human = human;
	}

	LivingEntity target() {
		return target;
	}

	boolean isFleeing() {
		return fleeing;
	}

	/** True when no threat is within {@code radius}. */
	boolean calm(double radius) {
		LocalPlayer p = ctx.player();
		return threats.stream().noneMatch(e -> e.distanceTo(p) <= radius);
	}

	/** Refresh threats and target. Returns true when combat should take control. */
	boolean update(boolean canHealByEating) {
		LocalPlayer p = ctx.player();
		threats = ctx.entitiesStream()
				.filter(e -> e instanceof LivingEntity)
				.map(e -> (LivingEntity) e)
				.filter(e -> isThreat(p, e))
				.toList();
		ignored.values().removeIf(until -> until < p.tickCount);

		if (!cfg.combat || threats.isEmpty()) {
			reset();
			return false;
		}
		fleeing = p.getHealth() <= cfg.fleeHealth && !canHealByEating;
		if (fleeing) return true;

		if (target == null || !isThreat(p, target)) {
			target = threats.stream()
					.filter(e -> !ignored.containsKey(e.getId()))
					.min((a, b) -> Double.compare(a.distanceToSqr(p), b.distanceToSqr(p)))
					.orElse(null);
			engagedTicks = 0;
			ticksSinceHit = 0;
			reactTicks = human.delay(3, 8);
			swingAt = human.attackThreshold();
		}
		return target != null || swellingCreeperNear(p) != null;
	}

	PathingCommand tick() {
		LocalPlayer p = ctx.player();
		if (fleeing) {
			stopBlocking();
			return runFrom(threats, 16);
		}

		Creeper creeper = swellingCreeperNear(p);
		if (creeper != null) {
			stopBlocking();
			return runFrom(List.of(creeper), 7);
		}
		if (target == null) return null;

		engagedTicks++;
		ticksSinceHit++;
		if (ticksSinceHit > cfg.chaseTimeoutTicks) {
			ignored.put(target.getId(), p.tickCount + 1200);
			target = null;
			return null;
		}

		Vec3 eye = p.getEyePosition();
		Vec3 aim = target.getBoundingBox().getCenter();
		if (reactTicks > 0) reactTicks--;
		if (distanceToBox(eye, target.getBoundingBox()) <= cfg.attackReach && p.hasLineOfSight(target)) {
			Rotation rot = RotationUtils.calcRotationFromVec3d(eye, aim, ctx.playerRotations());
			boolean aimed = human.look(rot, 45, aimTolerance(eye));
			equipWeapon();
			if (aimed && reactTicks <= 0 && p.getAttackStrengthScale(0.5f) >= swingAt) {
				stopBlocking(); // can't swing with the shield up
				if (!p.isUsingItem()) {
					ctx.minecraft().gameMode.attack(p, target);
					p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
					ticksSinceHit = 0;
					swingAt = human.attackThreshold();
				}
			} else {
				startBlocking();
			}
			return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
		}
		stopBlocking(); // blocking slows us down while chasing
		return new PathingCommand(new GoalNear(target.blockPosition(), 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	/** Raise the off-hand shield while waiting for the attack to recharge. */
	private void startBlocking() {
		LocalPlayer p = ctx.player();
		if (!cfg.useShield) return;
		Inv.equipShield(ctx);
		if (!Inv.isShield(p.getOffhandItem()) || p.getCooldowns().isOnCooldown(p.getOffhandItem())) {
			stopBlocking();
			return;
		}
		if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
		if (p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) {
			// Holding the use key stops vanilla from lowering the shield on the next tick.
			ctx.minecraft().options.keyUse.setDown(true);
			blocking = true;
		} else {
			stopBlocking();
		}
	}

	void stopBlocking() {
		if (!blocking) return;
		blocking = false;
		LocalPlayer p = ctx.player();
		ctx.minecraft().options.keyUse.setDown(false);
		if (p != null && p.isUsingItem() && p.getUsedItemHand() == InteractionHand.OFF_HAND) {
			ctx.minecraft().gameMode.releaseUsingItem(p);
		}
	}

	void reset() {
		stopBlocking();
		target = null;
		fleeing = false;
		engagedTicks = 0;
	}

	private boolean isThreat(LocalPlayer p, LivingEntity e) {
		if (e == p || !e.isAlive() || e.isRemoved() || e.distanceTo(p) > cfg.combatRange) return false;
		if (Math.abs(e.getY() - p.getY()) > 6) return false;
		if (cfg.ignoreMobs.contains(BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).toString())) return false;
		boolean attackedUs = e == p.getLastHurtByMob();
		if (e instanceof Player) return attackedUs && cfg.attackPlayers;
		// Neutral mobs (endermen, piglins, wolves...) only when they started it.
		if (e instanceof NeutralMob) return attackedUs;
		return e instanceof Enemy || attackedUs;
	}

	private Creeper swellingCreeperNear(LocalPlayer p) {
		for (LivingEntity e : threats) {
			if (e instanceof Creeper c && c.getSwellDir() > 0 && c.distanceTo(p) < 5) return c;
		}
		return null;
	}

	private PathingCommand runFrom(List<LivingEntity> from, double distance) {
		BlockPos[] positions = from.stream().map(Entity::blockPosition).toArray(BlockPos[]::new);
		return new PathingCommand(new GoalRunAway(distance, positions), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private void equipWeapon() {
		int idx = Inv.bestWeapon(ctx.player().getInventory());
		if (idx < 0) return;
		int hotbar = Inv.moveToHotbar(ctx, idx);
		if (ctx.player().getInventory().getSelectedSlot() != hotbar) Inv.select(ctx, hotbar);
	}

	/** Degrees off-centre that still land on the target's hitbox from here. */
	private float aimTolerance(Vec3 eye) {
		double half = target.getBbWidth() / 2.0;
		double dist = Math.max(0.5, eye.distanceTo(target.getBoundingBox().getCenter()));
		return (float) Math.toDegrees(Math.atan(half / dist)) * 0.8f;
	}

	private static double distanceToBox(Vec3 v, AABB box) {
		double dx = Math.max(Math.max(box.minX - v.x, 0), v.x - box.maxX);
		double dy = Math.max(Math.max(box.minY - v.y, 0), v.y - box.maxY);
		double dz = Math.max(Math.max(box.minZ - v.z, 0), v.z - box.maxZ);
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
