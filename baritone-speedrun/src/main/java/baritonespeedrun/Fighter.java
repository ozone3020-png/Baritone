package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.NeutralMob;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.entity.monster.Ghast;
import net.minecraft.world.entity.monster.hoglin.Hoglin;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Melee with runner technique: full attack cooldown, jump-crits when the target is in reach,
 * flee from swelling creepers and when health is critical, give up on unreachable targets.
 */
final class Fighter {
	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SpeedrunConfig cfg;
	private final World world;
	private final Map<Integer, Integer> ignored = new HashMap<>();
	private Entity target;
	private int sinceHit, critWait;
	int kills, hits;

	Fighter(IBaritone baritone, SpeedrunConfig cfg, World world) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.world = world;
	}

	/** Hostile mob that is a real threat to us right now, if any. */
	Optional<LivingEntity> threat() {
		LocalPlayer p = ctx.player();
		ignored.values().removeIf(t -> t < p.tickCount);
		return ctx.entitiesStream().filter(e -> e instanceof LivingEntity).map(e -> (LivingEntity) e)
				.filter(e -> e != p && e.isAlive() && !ignored.containsKey(e.getId()))
				.filter(e -> e.distanceTo(p) <= cfg.combatRange && Math.abs(e.getY() - p.getY()) < 4)
				.filter(e -> isHostile(p, e))
				// Don't chase into water: swimming mobs (drowned, guardians) are fought only if they come to us.
				.filter(e -> !e.isInWater() || e.distanceTo(p) <= cfg.attackReach + 0.5)
				.min(Comparator.comparingDouble(e -> e.distanceToSqr(p)));
	}

	private static boolean isHostile(LocalPlayer p, LivingEntity e) {
		boolean attackedUs = e == p.getLastHurtByMob();
		if (e instanceof EnderDragon || e instanceof Ghast) return false;
		if (e instanceof net.minecraft.world.entity.animal.golem.IronGolem) return false; // GolemHunter / flee only
		if (e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute) return false; // never melee; SpeedrunProcess flees
		if (e instanceof Enderman) return attackedUs;
		// Piglins stay neutral while we wear gold: attacking one angers the whole bastion (bastion kit: piglin fights, deaths in 20 s).
		// A Brute never does; one that already turned on us (attackedUs) is fought.
		if (e instanceof net.minecraft.world.entity.monster.piglin.Piglin && !(e instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)) {
			boolean gold = false;
			for (var slot : new net.minecraft.world.entity.EquipmentSlot[]{net.minecraft.world.entity.EquipmentSlot.HEAD, net.minecraft.world.entity.EquipmentSlot.CHEST,
					net.minecraft.world.entity.EquipmentSlot.LEGS, net.minecraft.world.entity.EquipmentSlot.FEET}) {
				var it = p.getItemBySlot(slot);
				gold |= it.is(net.minecraft.world.item.Items.GOLDEN_HELMET) || it.is(net.minecraft.world.item.Items.GOLDEN_CHESTPLATE)
						|| it.is(net.minecraft.world.item.Items.GOLDEN_LEGGINGS) || it.is(net.minecraft.world.item.Items.GOLDEN_BOOTS);
			}
			// A piglin hit us (we broke gold, or it got angry): its neighbours turn too, so every regular piglin within 4 is fair game for 10 s.
			if (gold) return attackedUs || recentPiglinAttack(p) && e.distanceTo(p) < 4;
		}
		if (e instanceof NeutralMob) return attackedUs;
		return e instanceof Enemy;
	}

	/** A regular (non-Brute) piglin hurt the player within the last 10 s. */
	static boolean recentPiglinAttack(LocalPlayer p) {
		return p.getLastHurtByMob() instanceof net.minecraft.world.entity.monster.piglin.Piglin
				&& !(p.getLastHurtByMob() instanceof net.minecraft.world.entity.monster.piglin.PiglinBrute)
				&& p.tickCount - p.getLastHurtByMobTimestamp() < 200;
	}

	/** Hostiles within {@code r}: more than one at once is how runs die (dungeons, night mobs). */
	long threatCount(double r) {
		LocalPlayer p = ctx.player();
		return ctx.entitiesStream().filter(e -> e instanceof LivingEntity l && l != p && l.isAlive() && isHostile(p, l)
				&& l.distanceTo(p) <= r).count();
	}

	Creeper swellingCreeper() {
		LocalPlayer p = ctx.player();
		return ctx.entitiesStream().filter(e -> e instanceof Creeper c && c.getSwellDir() > 0 && c.distanceTo(p) < 5)
				.map(e -> (Creeper) e).findFirst().orElse(null);
	}

	PathingCommand flee(Entity from, double dist) {
		jump(false);
		return new PathingCommand(new GoalRunAway(dist, from.blockPosition()), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	void ignore(Entity e, int ticks) {
		ignored.put(e.getId(), ctx.player().tickCount + ticks);
	}

	/**
	 * Chase and hit {@code e}. {@code hitbox} is the entity actually attacked (a dragon part), usually {@code e}.
	 * Returns a command to keep fighting.
	 */
	PathingCommand fight(Entity e, Entity hitbox, boolean chase) {
		LocalPlayer p = ctx.player();
		if (target != e) {
			target = e;
			sinceHit = 0;
			critWait = 0;
		}
		if (++sinceHit > 20 * 15 && !(e instanceof EnderDragon)) {
			ignore(e, 20 * 60);
			target = null;
			return null;
		}
		equipWeapon();
		Vec3 eye = p.getEyePosition();
		AABB box = hitbox.getBoundingBox();
		Vec3 aim = box.getCenter();
		// Shield weaving vs Endermen / Hoglins: block while the sword recharges instead of trading raw hits (w4 went 20 -> 2 hp in 4 s).
		boolean shieldable = (e instanceof Enderman || e instanceof Hoglin) && p.getOffhandItem().is(Items.SHIELD);
		// Shield goes up the tick after the swing and stays up until the sword is ready again: its raise delay is 5 ticks, so raising it
		// only when hit logged "using shield (not blocking)" on almost every Enderman hit.
		if (shieldable && distanceToBox(eye, box) <= 4.5) {
			if (p.getAttackStrengthScale(0.5f) < 0.95f) {
				weave(p, true);
				world.face(aim);
			} else {
				weave(p, false);
			}
		} else {
			weave(p, false);
		}
		// 0.2 inside the reach: swings at the very edge counted as hits but didn't land (17 hits, 0 kills, seen live).
		if (distanceToBox(eye, box) <= cfg.attackReach - 0.2) {
			world.face(aim);
			boolean ready = p.getAttackStrengthScale(0.5f) >= 0.95f;
			// Crit: attack while falling from a jump. Don't wait forever for it.
			boolean falling = !p.onGround() && p.getDeltaMovement().y < 0 && !p.isInWater();
			boolean roof = !ctx.world().getBlockState(p.blockPosition().above(2)).getCollisionShape(ctx.world(), p.blockPosition().above(2)).isEmpty();
			if (ready && p.onGround() && critWait == 0 && !p.isInWater() && p.hurtTime == 0 && !roof && !noCrit) {
				jump(true);
				critWait = 1;
			} else {
				jump(false);
			}
			if (critWait > 0) critWait++;
			// Crits are worth a short wait, never while being hit or when there's no room to jump.
			boolean noJump = !ctx.world().getBlockState(p.blockPosition().above(2)).getCollisionShape(ctx.world(), p.blockPosition().above(2)).isEmpty();
			if (ready && (falling || critWait > 6 || p.isInWater() || p.hurtTime > 0 || noJump)) {
				ctx.minecraft().gameMode.attack(p, hitbox);
				p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
				sinceHit = 0;
				critWait = 0;
				hits++;
			}
			return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
		}
		jump(false);
		critWait = 0;
		if (!chase) return new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
		// Chase along the ground under flyers (blazes, the dragon's head) instead of pillaring up to them.
		BlockPos at = hitbox.blockPosition();
		if (at.getY() > p.getY() + 2) at = new BlockPos(at.getX(), (int) Math.floor(p.getY()), at.getZ());
		return new PathingCommand(new GoalNear(at, hitbox.getY() > p.getY() + 2 ? 2 : 1), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private boolean weaving;
	/** Set by the caller while a clear drop into lava is under us: no crit jumps then (a jump + knockback put w2 in the lava sea). */
	boolean noCrit;

	/** Called when nothing is being fought: never leave the use key down. */
	void releaseWeave() {
		if (weaving && ctx.player() != null) weave(ctx.player(), false);
	}

	/** Raise (or lower) the offhand shield for the weave; the use key is only ours while {@code weaving}. */
	private void weave(LocalPlayer p, boolean up) {
		if (up) {
			if (!p.isUsingItem()) ctx.minecraft().gameMode.useItem(p, InteractionHand.OFF_HAND);
			ctx.minecraft().options.keyUse.setDown(true);
			weaving = true;
		} else if (weaving) {
			ctx.minecraft().options.keyUse.setDown(false);
			if (p.isUsingItem()) ctx.minecraft().gameMode.releaseUsingItem(p);
			weaving = false;
		}
	}

	void onTargetGone(Entity e) {
		if (ctx.player() != null) weave(ctx.player(), false);
		if (target == e) {
			if (!e.isAlive()) kills++;
			target = null;
		}
		jump(false);
	}

	void reset() {
		if (ctx.player() != null) weave(ctx.player(), false);
		target = null;
		jump(false);
	}

	/** Vanilla jump key: while fighting we hold Baritone paused, so its input override isn't applied. */
	private void jump(boolean down) {
		if (down || jumpHeld) ctx.minecraft().options.keyJump.setDown(down);
		jumpHeld = down;
	}

	private boolean jumpHeld;

	private void equipWeapon() {
		int idx = Inv.bestWeapon(ctx.player().getInventory());
		if (idx >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, idx));
	}

	private static double distanceToBox(Vec3 v, AABB box) {
		double dx = Math.max(Math.max(box.minX - v.x, 0), v.x - box.maxX);
		double dy = Math.max(Math.max(box.minY - v.y, 0), v.y - box.maxY);
		double dz = Math.max(Math.max(box.minZ - v.z, 0), v.z - box.maxZ);
		return Math.sqrt(dx * dx + dy * dy + dz * dz);
	}
}
