package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.pathing.goals.GoalNear;
import baritone.api.pathing.goals.GoalRunAway;
import baritone.api.pathing.goals.GoalXZ;
import baritone.api.pathing.goals.GoalYLevel;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.AreaEffectCloud;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.entity.monster.Enderman;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * The End fight: arrival (dig out / bridge off the obsidian platform / walk to the fountain), waiting out the flying
 * dragon, and bed-bombing it when it perches. End crystals are not touched (v1).
 *
 * <p>Bed-bomb geometry (podium at 0,y0,0): the bedrock rim ring sits at y0 around the portal hole. We stand on the
 * end stone outside it at S = 5 blocks out along an axis; the rim cell next to us (S+d) is the blast shield; the bed
 * foot is S+2d and the head S+3d, over the hole's bedrock floor, right under the perched dragon. The explosion is
 * computed before blocks break, so the shield takes the hit and our feet are covered.
 */
final class EndFight {
	private static final List<net.minecraft.world.item.Item> BLOCKS = List.of(Items.COBBLESTONE, Items.COBBLED_DEEPSLATE,
			Items.NETHERRACK, Items.DIRT, Items.STONE, Items.END_STONE);
	private static final Predicate<ItemStack> BLOCK_ITEM = s -> BLOCKS.contains(s.getItem());
	private static final int[][] DIRS = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}}; // inward direction d at stand cell S = -5d

	private final IBaritone baritone;
	private final IPlayerContext ctx;
	private final SpeedrunConfig cfg;
	private final World world;
	private final Fighter fighter;

	String status = "";
	private boolean arrivalDone, bridging, keysHeld;
	private int bridgeDx, bridgeDz;
	private double bridgeStartY;
	private long lastBridgeLog;
	private int podiumY = Integer.MIN_VALUE;
	private int dodgeUntil, lastEnderTick = -1000;
	private BlockPos waterAt;
	private boolean detPending;
	private float detHpBefore;
	private long failedUntil = -1;
	private long bombLogIgt = -1, lastDetIgt = -1000, perchStart = -1, lastSwitchIgt = -1000;
	private int standIdx = -1;
	private int placeTries, pedTries, wallTries, bombs;
	private long lastLog = -1000;

	EndFight(IBaritone baritone, SpeedrunConfig cfg, World world, Fighter fighter) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.world = world;
		this.fighter = fighter;
	}

	void reset() {
		release();
		arrivalDone = bridging = false;
		dodgeUntil = 0;
		waterAt = null;
		detPending = false;
		failedUntil = -1;
		podiumY = Integer.MIN_VALUE;
		standIdx = -1;
		Arrays.fill(standYs, Integer.MIN_VALUE);
		bombLogIgt = -1;
		lastDetIgt = -1000;
		perchStart = -1;
		placeTries = pedTries = wallTries = bombs = 0;
	}

	/** Pitch ~30 degrees down along the current yaw so we never stare at an Enderman while standing still. */
	private void lookDown(LocalPlayer p) {
		double yaw = Math.toRadians(p.getYRot());
		world.face(new Vec3(p.getX() - Math.sin(yaw) * 0.5, p.getEyeY() - 1.4, p.getZ() + Math.cos(yaw) * 0.5)); // ~70 degrees down
	}

	/** Let go of the keys we hold (bridging sneak/forward). */
	void release() {
		if (!keysHeld) return;
		Minecraft mc = ctx.minecraft();
		mc.options.keyUp.setDown(false);
		mc.options.keyShift.setDown(false);
		mc.options.keyJump.setDown(false);
		mc.options.keySprint.setDown(false);
		keysHeld = false;
	}

	int bombs() {
		return bombs;
	}

	/** One tick of the fight; {@code dragon} may be null (not spawned / not loaded yet). */
	PathingCommand tick(LocalPlayer p, EnderDragon dragon, RunLog log, long igt) {
		Level level = ctx.world();
		BlockPos feet = p.blockPosition();

		// --- arrival: three spawn cases, decided once we stand still on something
		if (!arrivalDone) {
			PathingCommand a = arrival(p, level, feet, log, igt);
			if (a != null) return a;
			if (!arrivalDone) return Crafter.pause();
		}

		// --- survival, always first
		if (extinguishNear(level, p)) {
			status = "extinguishing fire at our feet";
			return Crafter.pause();
		}
		// Hysteresis: start dodging inside radius+2, keep clear (hold still, no approach) until radius+5.
		List<AreaEffectCloud> clouds = ctx.entitiesStream().filter(e -> e instanceof AreaEffectCloud).map(e -> (AreaEffectCloud) e).toList();
		boolean tooClose = false, nearby = false;
		double maxRadius = 0;
		var ph = dragon == null ? null : dragon.getPhaseManager().getCurrentPhase();
		boolean livePerch = ph != null && standIdx >= 0 && podiumY != Integer.MIN_VALUE && (ph.isSitting() || ph.getPhase() == EnderDragonPhase.LANDING)
				&& Math.hypot(p.getX() - (stand(standIdx).getX() + 0.5), p.getZ() - (stand(standIdx).getZ() + 0.5)) < 1.5;
		double margin = livePerch ? 0 : 3; // on a live perch only leave when actually inside the cloud
		for (AreaEffectCloud c : clouds) {
			if (Math.abs(c.getY() - p.getY()) > 4) continue;
			// Breath clouds grow to radius 7 within seconds: judge every cloud by its final size, not today's radius
			// (a paused bot 3 blocks outside a fresh cloud was swallowed by it).
			double d = Math.hypot(c.getX() - p.getX(), c.getZ() - p.getZ()) - (livePerch ? c.getRadius() + 0.5 : Math.max(c.getRadius(), CLOUD_R));
			if (d < margin) {
				tooClose = true;
				maxRadius = Math.max(maxRadius, c.getRadius());
			}
			if (d < 5) nearby = true;
		}
		// Physically inside a cloud: Baritone's run-away goal went INACTIVE in there and the bot stood in it for -6 per second
		// (died in 3 s twice, runs 193911 and 202302). Skip pathing: face away from the cloud centre and sprint straight out.
		AreaEffectCloud inside = null;
		for (AreaEffectCloud c : clouds) {
			if (Math.abs(c.getY() - p.getY()) > 4) continue;
			double dc = Math.hypot(c.getX() - p.getX(), c.getZ() - p.getZ());
			if (dc < c.getRadius() + 0.8 && (inside == null || dc < Math.hypot(inside.getX() - p.getX(), inside.getZ() - p.getZ()))) inside = c;
		}
		if (inside != null) {
			Minecraft mc = ctx.minecraft();
			double ax = p.getX() - inside.getX(), az = p.getZ() - inside.getZ();
			double len = Math.hypot(ax, az);
			// Cloud on top of us (the dragon breathes onto the perch): go OUT, away from the fountain. The stand is a notch
			// with end stone / the blast wall towards the fountain (runs 203042/203152 pressed into it and died in place).
			if (len < 2.0) { ax = p.getX(); az = p.getZ(); len = Math.max(0.3, Math.hypot(ax, az)); }
			status = "escaping the breath cloud";
			fighter.reset();
			world.face(new Vec3(p.getX() + ax / len * 4, p.getEyeY() - 3.5, p.getZ() + az / len * 4)); // ~40 degrees down: never stare at an Enderman while running (4 Enderman deaths, batches 9-10)
			mc.options.keyUp.setDown(true);
			mc.options.keySprint.setDown(true);
			mc.options.keyJump.setDown(true); // the stand sits in a 1-block notch / dug pit: walking into its rim never got out (runs 203727, 203745)
			keysHeld = true;
			dodgeUntil = p.tickCount + 30;
			return Crafter.pause();
		}
		if (keysHeld) release(); // out of the cloud: hand the keys back (later branches re-press what they need)
		if (tooClose) {
			status = "dodging dragon breath";
			// GoalRunAway is satisfied once we are `dist` from the cloud centre (then ctl goes INACTIVE). Flat and
			// stable (a per-tick changing radius made the goal churn): clears the grown radius + trigger margin.
			double dist = 14;
			BlockPos[] from = clouds.stream().filter(c -> Math.abs(c.getY() - p.getY()) <= 4 && c.distanceTo(p) < 20)
					.map(Entity::blockPosition).toArray(BlockPos[]::new);
			fighter.reset();
			dodgeUntil = p.tickCount + 30;
			return new PathingCommand(new GoalRunAway(dist, from), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		// An Enderman that is angry with us (or hurt us) is fought, even while dodging/holding.
		Optional<Enderman> ender = ctx.entitiesStream().filter(e -> e instanceof Enderman m && m.isAlive() && e.distanceTo(p) < 6
				&& (m.isCreepy() || p.getLastHurtByMob() == m)).map(e -> (Enderman) e).findFirst();
		if (ender.isPresent()) {
			lastEnderTick = p.tickCount;
			// Water makes an Enderman teleport away (and is two blocks under the bed, behind the wall): stand in it.
			if (waterAt == null && ender.get().distanceTo(p) < 4.5 && Inv.find(p.getInventory(), s -> s.is(Items.WATER_BUCKET)) >= 0 && Inv.hold(ctx, s -> s.is(Items.WATER_BUCKET))) {
				Optional<Vec3> aim = world.aimToPlaceAt(feet);
				if (aim.isPresent()) {
					status = "water against an Enderman";
					world.useAt(aim.get());
					waterAt = feet;
					log.note(igt, "end: water bucket at " + World.pos(feet) + " vs Enderman d=" + Math.round(ender.get().distanceTo(p)));
					return Crafter.pause();
				}
			}
			boolean inWater = waterAt != null && p.distanceToSqr(Vec3.atCenterOf(waterAt)) < 4;
			if (inWater && !livePerch) {
				status = "holding the water against an Enderman";
				lookDown(p);
				return Crafter.pause();
			}
			// On a live perch the puddle protects us: fall through to the bombing instead of freezing.
			if (!(inWater && livePerch)) {
				// Never chase it off a live perch stand (the dragon hit us for -10 there); swing only if in reach.
				status = "fighting an Enderman";
				PathingCommand f = fighter.fight(ender.get(), ender.get(), !livePerch);
				if (f != null) return f;
			}
		}
		// Pick the water back up once no angry Enderman has been near for 2 s.
		if (waterAt != null) {
			if (!level.getFluidState(waterAt).isSource()) waterAt = null;
			else if (p.tickCount - lastEnderTick > 15 && !livePerch && p.distanceToSqr(Vec3.atCenterOf(waterAt)) < 16 && Inv.hold(ctx, s -> s.is(Items.BUCKET))) {
				status = "scooping the water back up";
				world.useAt(Vec3.atCenterOf(waterAt));
				return Crafter.pause();
			} else if (p.distanceToSqr(Vec3.atCenterOf(waterAt)) >= 36) waterAt = null; // left it well behind
		}
		// Short settle after a dodge (no ping-pong), then carry on; hold longer only if a cloud covers the bed-bomb stand.
		boolean standBlocked = false;
		if (podiumY != Integer.MIN_VALUE && standIdx >= 0) { // hold only if EVERY side is covered; otherwise we switch side below
			standBlocked = true;
			for (int i = 0; i < DIRS.length; i++) if (!cloudBlocks(i, clouds)) standBlocked = false;
		}
		if (p.tickCount < dodgeUntil || (nearby && standBlocked)) {
			status = standBlocked ? "waiting for breath to clear the stand" : "settling after breath";
			lookDown(p);
			return Crafter.pause();
		}
		// A dragon pass does 10 (seen twice, killing us from 14 and 20 HP within 15 s): at 14 HP or less keep clear of a flying dragon.
		if (dragon != null && !livePerch && !hitWindow(dragon) && p.getHealth() <= 17 && dragon.distanceTo(p) < 16) {
			status = "retreating from dragon";
			return fighter.flee(dragon, 18);
		}
		if (dragon != null && p.getHealth() <= cfg.fleeHealth && dragon.distanceTo(p) < 10) {
			status = "retreating from dragon";
			return fighter.flee(dragon, 14);
		}
		double fromCenter = Math.hypot(p.getX(), p.getZ());
		// Void-edge guard and flight-path guard: the dragon circles 30-50 out at y 60-70 and its passes did the 10-damage hits
		// at (1,62,49), (-30,61,19) etc.; stay within 25 of the fountain (the stand is 5 out).
		if (fromCenter > 25) {
			status = "back from the island edge (" + Math.round(fromCenter) + " out)";
			return new PathingCommand(new GoalXZ(0, 5), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}

		// --- geometry
		if (podiumY == Integer.MIN_VALUE) {
			podiumY = findPodiumY(level, feet.getY());
			if (podiumY != Integer.MIN_VALUE) log.note(igt, "end: podium rim y=" + podiumY + "\n" + podiumLayout(level, podiumY));
			else if (igt - lastLog > 100) {
				lastLog = igt;
				log.note(igt, "end: podium NOT found; bedrock tops near center: " + bedrockColumns(level));
			}
		}
		if (podiumY == Integer.MIN_VALUE) {
			status = "to the fountain (podium not loaded)";
			return new PathingCommand(new GoalXZ(0, 5), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		boolean perchLive = dragon != null && hitWindow(dragon);
		if (!perchLive) perchStart = -1;
		else if (perchStart < 0) perchStart = igt;
		// Never abandon the stand when the dragon is landing/perched/leaving or near the fountain: the prepared bed is
		// where its head turns to (seen live). Re-pick only between perches; a cloud only moves us while it is far.
		boolean dragonFar = dragon == null || dragon.head.position().distanceTo(new Vec3(0, podiumY + 3, 0)) > 20;
		if (standIdx < 0 || (!perchLive && (!standOk(level, standIdx) || (dragonFar && cloudBlocks(standIdx, clouds))))) {
			int prev = standIdx;
			standIdx = chooseStand(level, p, clouds);
			if (standIdx >= 0 && standIdx != prev) log.note(igt, "end: bed-bomb stand " + World.pos(stand(standIdx)) + " bed foot " + World.pos(foot(standIdx))
					+ " head " + World.pos(head(standIdx)) + " shield " + World.pos(shield(standIdx, 0)) + "+" + World.pos(shield(standIdx, 1)));
			else if (standIdx < 0 && igt - lastLog > 100) {
				lastLog = igt;
				log.note(igt, "end: NO usable stand; standOk per dir (podiumY=" + podiumY + ")");
			}
		}
		if (standIdx < 0) {
			PathingCommand dig = digStand(p, level, log, igt);
			if (dig != null) return dig;
			return melee(p, dragon, "no usable bed-bomb stand");
		}
		if (bombLogIgt >= 0 && igt - bombLogIgt >= 10 && dragon != null) {
			log.note(igt, "end: after bomb #" + bombs + " dragon hp " + Math.round(dragon.getHealth()) + " (ours " + Math.round(p.getHealth()) + ")");
			bombLogIgt = -1;
		}

		var phase = dragon == null ? null : dragon.getPhaseManager().getCurrentPhase();
		boolean perched = dragon != null && hitWindow(dragon); // LANDING, sitting, TAKEOFF: bombs may go off
		boolean landing = phase != null && phase.getPhase() == EnderDragonPhase.LANDING_APPROACH; // prepare only
		int beds = Inv.count(p.getInventory(), s -> s.is(ItemTags.BEDS));
		// Out of beds (and none placed): no point walking to the stand, fight the dragon directly.
		if (beds == 0 && bedAt(level, foot(standIdx)).isEmpty()) return melee(p, dragon, "out of beds");
		BlockPos stand = stand(standIdx);
		// Exactly at the stand's height and centred behind the 1-wide wall: standing a block higher on a ledge, or
		// peeking round the wall's side, exposed us to the raised bed (one-shot from 20 HP, seen live).
		int[] sd = DIRS[standIdx];
		double ox = p.getX() - (stand.getX() + 0.5), oz = p.getZ() - (stand.getZ() + 0.5);
		double along = ox * sd[0] + oz * sd[1];         // + = towards the wall / bed
		double perp = Math.abs(ox * sd[1] - oz * sd[0]); // sideways offset
		boolean levelOk = Math.abs(p.getY() - stand.getY()) < 0.3;
		// Our hitbox (+-0.3) must stay clear of the wall cell, or the wall can never be placed.
		BlockPos wall = shield(standIdx, 0);
		boolean inWall = p.getX() + 0.3 > wall.getX() && p.getX() - 0.3 < wall.getX() + 1
				&& p.getZ() + 0.3 > wall.getZ() && p.getZ() - 0.3 < wall.getZ() + 1;
		boolean onStand = levelOk && perp <= 0.35 && along >= -1.2 && along <= 0.2 && !inWall;
		boolean closeish = levelOk && perp < 1.0 && along > -1.3 && along < 1.3;
		if (closeish && inWall) { // back off to the outer side of the stand cell
			status = "backing off the blast wall";
			return new PathingCommand(new GoalNear(stand.offset(-sd[0], 0, -sd[1]), 0), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		if (closeish && !onStand) { // in the cell but off-centre: creep to the centre (sneak = slow, no edge falls)
			status = "centering on the stand";
			world.face(Vec3.atCenterOf(stand).add(0, -0.5, 0));
			Minecraft mc = ctx.minecraft();
			mc.options.keyUp.setDown(true);
			mc.options.keyShift.setDown(true);
			keysHeld = true;
			return Crafter.pause();
		}

		if (!onStand) {
			// Never walk through a cloud on the way: hold if any one lies near the straight line to the stand.
			for (AreaEffectCloud c : clouds) {
				if (Math.abs(c.getY() - p.getY()) > 4) continue;
				if (distToSegment(c.getX(), c.getZ(), p.getX(), p.getZ(), stand.getX() + 0.5, stand.getZ() + 0.5) < Math.max(c.getRadius(), CLOUD_R) + 3) {
					status = "waiting for breath to clear the path to the stand";
					lookDown(p);
					return Crafter.pause();
				}
			}
			status = "to bed-bomb stand " + World.pos(stand);
			return new PathingCommand(new GoalNear(stand, 0), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		release();
		fighter.reset();

		if ((perched || landing) && dragon != null) {
			if (beds == 0 && !bedAt(level, foot(standIdx)).isPresent()) return melee(p, dragon, "out of beds");
			return bomb(p, dragon, level, beds, perched, log, igt);
		}
		placeTries = 0;
		// Waiting for the perch: swing at whatever part flies into reach, otherwise look at the ground (Endermen).
		if (dragon != null) {
			for (Entity part : dragon.getSubEntities()) {
				if (part.distanceTo(p) < cfg.attackReach + 1) {
					PathingCommand f = fighter.fight(dragon, part, false);
					if (f != null) {
						status = "swinging at dragon part";
						return f;
					}
				}
			}
		}
		fighter.reset();
		world.face(Vec3.atCenterOf(stand.below()));
		status = "waiting for the perch (" + (igt / 20) + "s) " + (dragon == null ? "no dragon" : "hp " + Math.round(dragon.getHealth()));
		return Crafter.pause();
	}

	// ---------------------------------------------------------------- bed bombing

	private static final double CLOUD_R = 7; // dragon breath / fireball clouds grow to this radius

	private static double distToSegment(double px, double pz, double ax, double az, double bx, double bz) {
		double dx = bx - ax, dz = bz - az, len2 = dx * dx + dz * dz;
		double t = len2 == 0 ? 0 : Math.max(0, Math.min(1, ((px - ax) * dx + (pz - az) * dz) / len2));
		return Math.hypot(px - (ax + t * dx), pz - (az + t * dz));
	}

	/** Phases in which the dragon can be bombed: landing (before the 50-HP sitting cap counts), sitting, taking off. */
	private static boolean hitWindow(EnderDragon dragon) {
		var ph = dragon.getPhaseManager().getCurrentPhase();
		return ph.isSitting() || ph.getPhase() == EnderDragonPhase.LANDING || ph.getPhase() == EnderDragonPhase.TAKEOFF;
	}

	/** Left-click fire out of {@code pos} if there is any (fire is instant-break); true if we punched one. */
	private boolean extinguish(Level level, BlockPos pos) {
		BlockState s = level.getBlockState(pos);
		if (!s.is(Blocks.FIRE) && !s.is(Blocks.SOUL_FIRE)) return false;
		world.face(Vec3.atCenterOf(pos));
		ctx.minecraft().gameMode.startDestroyBlock(pos, Direction.UP);
		ctx.player().swing(net.minecraft.world.InteractionHand.MAIN_HAND,net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
		return true;
	}

	/** Punch out fire in any block touching the player's hitbox (a 3x2x3 box around the feet, 0.15 slack). */
	private boolean extinguishNear(Level level, LocalPlayer p) {
		var box = p.getBoundingBox().inflate(0.15);
		BlockPos f = p.blockPosition();
		for (int dy = 0; dy <= 1; dy++) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					BlockPos c = f.offset(dx, dy, dz);
					if (box.intersects(c.getX(), c.getY(), c.getZ(), c.getX() + 1, c.getY() + 1, c.getZ() + 1) && extinguish(level, c)) return true;
				}
			}
		}
		return false;
	}

	private PathingCommand bomb(LocalPlayer p, EnderDragon dragon, Level level, int beds, boolean perched, RunLog log, long igt) {
		BlockPos foot = foot(standIdx);
		int[] d = DIRS[standIdx];
		Minecraft mc = ctx.minecraft();
		mc.options.keyShift.setDown(false);
		if (igt - lastDetIgt < 5) { // the blast needs a few ticks to remove the bed; never click it twice
			status = "bomb cooldown";
			return Crafter.pause();
		}

		// 0. fire left by earlier blasts (on us, the bed cells, the pedestal or the wall) blocks placing: punch it out
		BlockPos ped = foot.below();
		if (extinguishNear(level, p)) {
			status = "extinguishing fire at our feet";
			return Crafter.pause();
		}
		for (BlockPos c : new BlockPos[] {foot, head(standIdx), ped.above(), shield(standIdx, 0),
				shield(standIdx, 1)}) {
			if (extinguish(level, c)) {
				status = "extinguishing fire at " + World.pos(c);
				return Crafter.pause();
			}
		}
		// 1. pedestal on the rim (lifts the bed towards the head), then the two-high blast wall, then the bed.
		// The wall goes up before any bed exists and is placed by clicking the top of the block below each cell,
		// so a right-click can never land on a bed (that detonated beds in the End).
		if (!solid(level, ped)) {
			if (pedTries > 6) return melee(p, dragon, "pedestal will not place");
			status = "placing bed pedestal";
			if (!Inv.hold(ctx, BLOCK_ITEM)) return melee(p, dragon, "no pedestal block");
			pedTries++;
			world.useOn(ped.below(), Direction.UP);
			return Crafter.pause();
		}
		pedTries = 0;
		for (int up = 0; up <= 1; up++) {
			BlockPos shield = shield(standIdx, up);
			if (solid(level, shield)) continue;
			if (wallTries > 12) return melee(p, dragon, "blast wall will not place");
			status = "placing blast shield";
			if (!Inv.hold(ctx, BLOCK_ITEM)) return melee(p, dragon, "no shield block");
			wallTries++;
			world.useOn(shield.below(), Direction.UP);
			return Crafter.pause();
		}
		wallTries = 0;
		// A sitting dragon takes off after >50 damage and live crystals heal it back: while any crystal stands, only
		// bomb a Landing pass, or a sitting dragon already softened to <= 95 HP (finishers).
		boolean crystalsAlive = ctx.entitiesStream().anyMatch(e -> e instanceof net.minecraft.world.entity.boss.enderdragon.EndCrystal);
		boolean landingNow = dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.LANDING;
		// Sitting perches are bombed too (crystal healing is slow next to ~40 per bed); only keep a last pair for Landing.
		if (crystalsAlive && !landingNow && dragon.getHealth() > 95) { // Sitting bombs healed back to 200 in 2 min (crystals): only Landing kills
			status = String.format("saving beds for Landing (phase=%s hp=%.0f)", dragon.getPhaseManager().getCurrentPhase().getPhase(), dragon.getHealth());
			lookDown(p);
			return Crafter.pause();
		}
		// Judge the previous detonation: no damage to the dragon means the bed was broken, not blown (cooldown).
		if (detPending && igt - lastDetIgt >= 5) {
			detPending = false;
			if (dragon.getHealth() >= detHpBefore && dragon.hurtTime == 0) {
				failedUntil = igt + 20;
				log.note(igt, "end: bed #" + bombs + " did no damage (broken/blocked), cooling down 20 ticks");
			}
		}
		Optional<BlockState> bed = bedAt(level, foot);
		if (bed.isEmpty()) {
			if (beds == 0) return melee(p, dragon, "out of beds");
			if (placeTries > 6) return melee(p, dragon, "bed will not place");
			// Keep the bed in the inventory until the head is close: a placed bed was swept away by the dragon's body.
			double headNow = dragon.head.position().distanceTo(Vec3.atCenterOf(head(standIdx)));
			if (!perched || headNow > 7.0) {
				status = String.format("pedestal and wall ready, holding the bed (perched=%b headDist=%.1f)", perched, headNow);
				lookDown(p);
				return Crafter.pause();
			}
			if (igt < failedUntil) {
				status = "cooling down after a failed bed";
				lookDown(p);
				return Crafter.pause();
			}
			// The dragon's hitboxes break a bed placed into them on the spot (5 beds lost in 1.7 s).
			var cellA = new net.minecraft.world.phys.AABB(foot).inflate(0.25);
			var cellB = new net.minecraft.world.phys.AABB(head(standIdx)).inflate(0.25);
			for (Entity part : dragon.getSubEntities()) {
				if (part.getBoundingBox().intersects(cellA) || part.getBoundingBox().intersects(cellB)) {
					status = "dragon overlapping bed cell, waiting";
					lookDown(p);
					return Crafter.pause();
				}
			}
			status = "placing bed";
			Vec3 aim = Vec3.atCenterOf(foot.below()).add(0, 0.5, 0);
			Inv.hold(ctx, s -> s.is(ItemTags.BEDS));
			double want = Math.toDegrees(Math.atan2(-d[0], d[1])); // yaw looking along d
			double diff = Math.abs(net.minecraft.util.Mth.wrapDegrees(p.getYRot() - want));
			if (diff > 8) { // let the server learn the yaw first: the bed faces where we looked
				world.face(new Vec3(p.getX() + d[0] * 3, aim.y, p.getZ() + d[1] * 3));
				return Crafter.pause();
			}
			placeTries++;
			log.note(igt, "end: placing bed at " + World.pos(foot) + " (try " + placeTries + ")");
			world.useOn(foot.below(), Direction.UP);
			return Crafter.pause();
		}
		placeTries = 0;
		// 3. detonate only when the dragon is perched, in blast range, and not in its invulnerability frames
		// Only the head takes full explosion damage (body parts are quartered): wait for it to be close, but do not
		// sit out the whole perch (fall back to the loose range after 3 s).
		// Clicking either half explodes at the bed HEAD cell (BedBlock moves to the head part), so measure from that.
		// Measured: <=4.6 blocks = 14-40 dmg, 5.5-5.8 = 7-16. Landing hits are free of the 50-HP sitting cap: be pickier.
		double headD = dragon.head.position().distanceTo(Vec3.atCenterOf(head(standIdx)));
		double footD = dragon.head.position().distanceTo(Vec3.atCenterOf(foot));
		boolean landingPhase = dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.LANDING;
		boolean inRange = headD <= (landingPhase ? 4.1 : 5.2); // 4.2 on Landing only grazed (15-20); sitting finishers must not miss by 0.05
		// Hard safety: feet >= 1.7 below the bed, behind the solid wall, centred. Never detonate otherwise.
		boolean safe = p.getY() <= foot.getY() - 1.7 && solid(level, shield(standIdx, 1)) && solid(level, shield(standIdx, 0));
		if (!safe) {
			status = "unsafe position, not detonating (y=" + Math.round(p.getY() * 10) / 10.0 + ")";
			return Crafter.pause();
		}
		if (!perched || !inRange || dragon.hurtTime != 0 || p.getHealth() < 8) {
			status = String.format("bed ready, waiting (perched=%b range=%b headDist=%.1f phase=%s hurt=%d hp=%.0f)", perched, inRange, headD,
					dragon.getPhaseManager().getCurrentPhase().getPhase(), dragon.hurtTime, p.getHealth());
			world.face(Vec3.atCenterOf(foot));
			return Crafter.pause();
		}
		status = "detonating bed #" + (bombs + 1) + ", dragon hp " + Math.round(dragon.getHealth());
		world.useOn(foot, Direction.UP);
		bombs++;
		bombLogIgt = igt;
		lastDetIgt = igt;
		detPending = true;
		detHpBefore = dragon.getHealth();
		log.note(igt, "end: detonated bed #" + bombs + " dragon hp before " + Math.round(dragon.getHealth()) + " phase "
				+ dragon.getPhaseManager().getCurrentPhase().getPhase() + " headPos " + World.pos(dragon.head.blockPosition())
				+ String.format(" headDist(bedHead)=%.1f headDist(foot)=%.1f", headD, footD));
		return Crafter.pause();
	}

	private PathingCommand melee(LocalPlayer p, EnderDragon dragon, String why) {
		status = "melee fallback (" + why + ")";
		if (dragon == null) return new PathingCommand(new GoalXZ(0, 5), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		var phase = dragon.getPhaseManager().getCurrentPhase();
		if (phase.isSitting()) {
			PathingCommand f = fighter.fight(dragon, dragon.head, true);
			if (f != null) return f;
		}
		for (Entity part : dragon.getSubEntities()) {
			if (part.distanceTo(p) < cfg.attackReach + 1) {
				PathingCommand f = fighter.fight(dragon, part, false);
				if (f != null) return f;
			}
		}
		fighter.reset();
		return new PathingCommand(new GoalXZ(0, 5), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
	}

	private Optional<BlockState> bedAt(Level level, BlockPos pos) {
		BlockState s = level.getBlockState(pos);
		return s.is(net.minecraft.tags.BlockTags.BEDS) ? Optional.of(s) : Optional.empty();
	}

	// ---------------------------------------------------------------- podium geometry

	/** y of the rim ring: the top bedrock at (4,*,0). */
	private int findPodiumY(Level level, int fromY) {
		// The old check wanted bedrock at (4,y,0), but the real rim is at |axis| = 3 (bedrock seen at z=3, x=-1..1).
		// Take the highest bedrock with air above in the ring 2.5..5 from the centre (skips the torch pillar at 0,0).
		for (int y = Math.min(fromY + 30, 120); y > 20; y--) {
			for (int dx = -5; dx <= 5; dx++) {
				for (int dz = -5; dz <= 5; dz++) {
					double d = Math.hypot(dx, dz);
					if (d < 2.5 || d > 5) continue;
					if (level.getBlockState(new BlockPos(dx, y, dz)).is(Blocks.BEDROCK)
							&& level.getBlockState(new BlockPos(dx, y + 1, dz)).isAir()) return y;
				}
			}
		}
		return Integer.MIN_VALUE;
	}

	/** Top-down map of blocks at y (and y-1 in brackets-free second grid) for verifying the podium geometry in the log. */
	private String podiumLayout(Level level, int y) {
		StringBuilder sb = new StringBuilder();
		for (int yy = y; yy >= y - 1; yy--) {
			sb.append("  y=").append(yy).append(" (z rows -5..5, x cols -5..5; B bedrock, # other solid, . air)\n");
			for (int z = -5; z <= 5; z++) {
				sb.append("  ");
				for (int x = -5; x <= 5; x++) {
					BlockState s = level.getBlockState(new BlockPos(x, yy, z));
					sb.append(s.is(Blocks.BEDROCK) ? 'B' : s.isAir() ? '.' : '#');
				}
				sb.append('\n');
			}
		}
		return sb.toString();
	}

	private String bedrockColumns(Level level) {
		StringBuilder sb = new StringBuilder();
		for (int[] c : new int[][] {{0, 0}, {3, 0}, {-3, 0}, {0, 3}, {0, -3}, {4, 0}, {0, 4}}) {
			sb.append(Arrays.toString(c)).append("=");
			for (int y = 120; y > 20; y--) {
				if (level.getBlockState(new BlockPos(c[0], y, c[1])).is(Blocks.BEDROCK)) { sb.append(y); break; }
			}
			sb.append(' ');
		}
		return sb.toString();
	}

	// Real podium: bedrock rim ring at distance 3 on the axes (y = podiumY), hole floor one lower. Outside ground is
	// podiumY-1 or podiumY on different sides, so we stand at distance 5 on y = podiumY or podiumY+1 (whichever is
	// walkable). The bed sits ON the rim (foot at distance 3, head at 2, y = podiumY+1); a two-high wall at distance 4
	// (y = podiumY, podiumY+1) is the blast shield, placed after the bed.
	private final int[] standYs = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};

	private BlockPos stand(int i) {
		return new BlockPos(-5 * DIRS[i][0], standYs[i], -5 * DIRS[i][1]);
	}

	private BlockPos foot(int i) {
		return new BlockPos(-3 * DIRS[i][0], podiumY + 2, -3 * DIRS[i][1]); // on a pedestal block on the rim
	}

	private BlockPos head(int i) {
		return new BlockPos(-2 * DIRS[i][0], podiumY + 2, -2 * DIRS[i][1]);
	}

	private BlockPos shield(int i, int up) {
		return new BlockPos(-4 * DIRS[i][0], podiumY + up, -4 * DIRS[i][1]);
	}

	private boolean standOk(Level level, int i) {
		// Only stands at y = podiumY (two full blocks under the bed, proven -1 self-damage). A side whose ground is
		// podiumY would put us at podiumY+1, a block closer to the blast: not used.
		for (int sy : new int[] {podiumY}) {
			standYs[i] = sy;
			if (standOkAt(level, i)) return true;
		}
		standYs[i] = Integer.MIN_VALUE;
		return false;
	}

	private boolean standOkAt(Level level, int i) {
		BlockPos s = stand(i), f = foot(i), h = head(i);
		if (!(solid(level, s.below()) && !solid(level, s) && !solid(level, s.above())
				&& solid(level, f.below().below()) && (solid(level, f.below()) || clear(level.getBlockState(f.below())))
				&& bedOrAir(level, f) && bedOrAir(level, h))) return false;
		for (int up = 0; up <= 1; up++) {
			BlockPos w = shield(i, up);
			if (!solid(level, w) && !clear(level.getBlockState(w))) return false;
		}
		return true;
	}

	private static boolean solid(Level level, BlockPos pos) {
		return !level.getBlockState(pos).getCollisionShape(level, pos).isEmpty();
	}

	/** Air or anything a block/bed can replace (fire from bed blasts, snow...). */
	private static boolean clear(BlockState s) {
		return s.isAir() || s.canBeReplaced() || s.is(Blocks.FIRE) || s.is(Blocks.SOUL_FIRE);
	}

	private static boolean bedOrAir(Level level, BlockPos pos) {
		BlockState s = level.getBlockState(pos);
		return clear(s) || s.is(net.minecraft.tags.BlockTags.BEDS);
	}

	/** Does a (fully grown) breath cloud cover stand {@code i}? Only x/z of the stand matter. */
	private boolean cloudBlocks(int i, List<AreaEffectCloud> clouds) {
		BlockPos s = stand(i);
		for (AreaEffectCloud c : clouds) {
			if (Math.hypot(c.getX() - (s.getX() + 0.5), c.getZ() - (s.getZ() + 0.5)) < Math.max(c.getRadius(), CLOUD_R) + 2) return true;
		}
		return false;
	}

	/** Distance from the dragon's head to the nearer cell of stand i's bed. */
	private double headDist(int i, EnderDragon dragon) {
		Vec3 h = dragon.head.position();
		return Math.min(h.distanceTo(Vec3.atCenterOf(foot(i))), h.distanceTo(Vec3.atCenterOf(head(i))));
	}

	/**
	 * Seeds whose island surface is flush with the rim leave all four stand cells buried in end stone (seed 7: "NO usable
	 * stand", died in melee). Dig the two cells of the nearest side whose only defect is solid end stone there.
	 */
	private PathingCommand digStand(LocalPlayer p, Level level, RunLog log, long igt) {
		int best = -1;
		double bestD = Double.MAX_VALUE;
		for (int i = 0; i < DIRS.length; i++) {
			standYs[i] = podiumY;
			BlockPos s = stand(i), f = foot(i);
			boolean diggable = !level.getBlockState(s).is(Blocks.BEDROCK) && !level.getBlockState(s.above()).is(Blocks.BEDROCK)
					&& (solid(level, s) || solid(level, s.above()))
					&& solid(level, s.below()) && solid(level, f.below().below())
					&& (solid(level, f.below()) || clear(level.getBlockState(f.below()))) && bedOrAir(level, f) && bedOrAir(level, head(i));
			for (int up = 0; up <= 1 && diggable; up++) {
				BlockPos w = shield(i, up);
				if (!solid(level, w) && !clear(level.getBlockState(w))) diggable = false;
			}
			standYs[i] = Integer.MIN_VALUE;
			if (!diggable) continue;
			double dd = s.distSqr(p.blockPosition());
			if (dd < bestD) {
				bestD = dd;
				best = i;
			}
		}
		if (best < 0) return null;
		standYs[best] = podiumY;
		BlockPos s = stand(best);
		standYs[best] = Integer.MIN_VALUE;
		if (igt - lastLog > 100) {
			lastLog = igt;
			log.note(igt, "end: digging out bed-bomb stand " + World.pos(s));
		}
		if (p.distanceToSqr(Vec3.atCenterOf(s)) > 16) {
			status = "to the buried stand " + World.pos(s);
			return new PathingCommand(new GoalNear(s.above(), 2), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		status = "digging out the stand " + World.pos(s);
		// Also cut a one-block step on the outer side so the pit can be left by jumping (seed 123: a 2-deep sealed pit
		// trapped the bot inside a breath cloud, runs 203745/204435/204517).
		BlockPos step = s.offset(-DIRS[standIdxFor(s)][0], 1, -DIRS[standIdxFor(s)][1]);
		for (BlockPos c : new BlockPos[] {step.above(), step, s.above(), s}) {
			if (solid(level, c)) {
				if (!world.breakBlock(c)) return Crafter.pause();
			}
		}
		return Crafter.pause();
	}

	/** Index of the stand side whose stand cell lies on the axis through {@code s} (x/z only). */
	private static int standIdxFor(BlockPos s) {
		for (int i = 0; i < DIRS.length; i++) if (s.getX() == -5 * DIRS[i][0] && s.getZ() == -5 * DIRS[i][1]) return i;
		return 0;
	}

	private int chooseStand(Level level, LocalPlayer p, List<AreaEffectCloud> clouds) {
		int best = -1;
		double bestD = Double.MAX_VALUE;
		for (int i = 0; i < DIRS.length; i++) {
			if (!standOk(level, i)) continue; // also fixes standYs[i]
			double dd = stand(i).distSqr(p.blockPosition()) + (cloudBlocks(i, clouds) ? 1e6 : 0); // clear sides first
			if (dd < bestD) {
				bestD = dd;
				best = i;
			}
		}
		return best;
	}

	// ---------------------------------------------------------------- arrival

	private PathingCommand arrival(LocalPlayer p, Level level, BlockPos feet, RunLog log, long igt) {
		if (bridging) return bridge(p, level, feet, log, igt);
		if (!p.onGround()) return Crafter.pause(); // still falling in: decide when we land
		boolean onObsidian = level.getBlockState(feet.below()).is(Blocks.OBSIDIAN);
		double fromCenter = Math.hypot(p.getX(), p.getZ());
		int top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, feet.getX(), feet.getZ());
		if (onObsidian && fromCenter > 40) {
			bridging = true;
			bridgeStartY = p.getY();
			if (Math.abs(p.getX()) >= Math.abs(p.getZ())) {
				bridgeDx = p.getX() > 0 ? -1 : 1;
				bridgeDz = 0;
			} else {
				bridgeDx = 0;
				bridgeDz = p.getZ() > 0 ? -1 : 1;
			}
			log.note(igt, "end: obsidian platform at " + World.pos(feet) + ", bridging " + (bridgeDx != 0 ? "x" : "z") + (bridgeDx + bridgeDz > 0 ? "+" : "-") + " to the island");
			return bridge(p, level, feet, log, igt);
		}
		if (top > feet.getY() + 2 && fromCenter < 90) {
			status = "encased in end stone: digging up to y" + top;
			if (igt - lastLog > 100) {
				lastLog = igt;
				log.note(igt, "end: encased at " + World.pos(feet) + ", digging up");
			}
			return new PathingCommand(new GoalYLevel(top), PathingCommandType.REVALIDATE_GOAL_AND_PATH);
		}
		arrivalDone = true;
		log.note(igt, "end: arrived at " + World.pos(feet) + ", walking to the fountain");
		return null;
	}

	/** Sneak-bridge in a straight line toward the island with throwaway blocks; hand over to Baritone at solid ground. */
	private PathingCommand bridge(LocalPlayer p, Level level, BlockPos feet, RunLog log, long igt) {
		Minecraft mc = ctx.minecraft();
		BlockPos ahead = feet.offset(bridgeDx, 0, bridgeDz);
		// Hanging over the edge (sneak lets the centre pass the last block): fill the cell under our own feet first,
		// else the target is two cells out with no neighbour to click (seen live: placed=false for 60 s at x=97.71).
		BlockPos under = feet.below();
		BlockPos next = level.getBlockState(under).isAir() ? under : ahead.below();
		if (p.getY() < bridgeStartY - 3) { // fell off: nothing left to do here
			bridging = false;
			arrivalDone = true;
			release();
			log.note(igt, "end: fell off the bridge at " + World.pos(feet));
			return null;
		}
		boolean reachedIsland = solid(level, ahead) || level.getBlockState(next).is(Blocks.END_STONE);
		if (reachedIsland) {
			bridging = false;
			arrivalDone = true;
			release();
			log.note(igt, "end: bridge reached the island at " + World.pos(feet));
			return null;
		}
		status = "bridging to the island, " + Math.round(Math.hypot(p.getX(), p.getZ())) + " out";
		mc.options.keyShift.setDown(true);
		keysHeld = true;
		if (level.getBlockState(next).isAir() || !level.getFluidState(next).isEmpty()) {
			mc.options.keyUp.setDown(false);
			if (!Inv.hold(ctx, BLOCK_ITEM)) {
				bridging = false;
				arrivalDone = true;
				release();
				log.note(igt, "end: no blocks to bridge with at " + World.pos(feet));
				return null;
			}
			// No face of the platform edge is reachable from the eye (standing back from the edge, seen live: 60 s
			// stuck at 98,49,0): creep forward while sneaking, which holds us on the edge, until a placement works.
			boolean placed = world.placeBlockAt(next);
			if (igt - lastBridgeLog >= 40) { // diagnostics for the 60 s stall at the platform edge
				lastBridgeLog = igt;
				log.note(igt, String.format("end: bridge pos %.2f,%.2f,%.2f eyeY %.2f yaw %.0f pitch %.0f next %s placed=%s held=%s",
						p.getX(), p.getY(), p.getZ(), p.getEyeY(), p.getYRot(), p.getXRot(), World.pos(next), placed,
						p.getMainHandItem().getItem()));
			}
			if (!placed) {
				world.face(new Vec3(ahead.getX() + 0.5, p.getEyeY(), ahead.getZ() + 0.5));
				mc.options.keyUp.setDown(true);
			}
		} else {
			world.face(Vec3.atCenterOf(next).add(bridgeDx * 0.5, 0.5, bridgeDz * 0.5));
			mc.options.keyUp.setDown(true);
		}
		return Crafter.pause();
	}
}
