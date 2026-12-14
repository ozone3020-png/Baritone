package baritonespeedrun;

import baritone.api.BaritoneAPI;
import baritone.api.IBaritone;
import baritone.api.utils.IPlayerContext;
import baritone.api.utils.Rotation;
import baritone.api.utils.RotationUtils;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

/** Block scanning, aiming and block/item interaction helpers. */
final class World {
	private final IBaritone baritone;
	private final IPlayerContext ctx;

	World(IBaritone baritone) {
		this.baritone = baritone;
		this.ctx = baritone.getPlayerContext();
	}

	/** Known positions of any of {@code blocks} in loaded chunks, nearest first. */
	/**
	 * Blocks within a height band, from the client's loaded chunks, nearest first. Baritone's scanner caps results and
	 * deep lava lakes (y < -50) filled the cap, so the near-spawn pool never showed up (seen live).
	 */
	List<BlockPos> scanBand(java.util.function.Predicate<net.minecraft.world.level.block.state.BlockState> want, int radiusChunks, int yMin, int yMax) {
		Level level = ctx.world();
		BlockPos feet = ctx.playerFeet();
		List<BlockPos> out = new java.util.ArrayList<>();
		int fcx = feet.getX() >> 4, fcz = feet.getZ() >> 4;
		for (int cx = fcx - radiusChunks; cx <= fcx + radiusChunks; cx++) {
			for (int cz = fcz - radiusChunks; cz <= fcz + radiusChunks; cz++) {
				if (!level.hasChunk(cx, cz)) continue;
				var chunk = level.getChunk(cx, cz);
				var sections = chunk.getSections();
				for (int i = 0; i < sections.length; i++) {
					var sec = sections[i];
					int sy = chunk.getSectionYFromSectionIndex(i) << 4;
					if (sec.hasOnlyAir() || sy + 15 < yMin || sy > yMax || !sec.getStates().maybeHas(want)) continue;
					for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
						if (sy + y < yMin || sy + y > yMax) continue;
						if (want.test(sec.getBlockState(x, y, z))) out.add(new BlockPos((cx << 4) + x, sy + y, (cz << 4) + z));
					}
				}
			}
		}
		out.sort(Comparator.comparingDouble(b -> b.distSqr(feet)));
		return out;
	}

	List<BlockPos> scan(List<Block> blocks, int max, int radiusChunks) {
		BlockPos feet = ctx.playerFeet();
		List<BlockPos> found = new java.util.ArrayList<>(BaritoneAPI.getProvider().getWorldScanner()
				.scanChunkRadius(ctx, blocks, max, -1, radiusChunks));
		found.sort(Comparator.comparingDouble(p -> p.distSqr(feet)));
		return found;
	}

	Optional<BlockPos> nearest(List<Block> blocks, int radiusChunks, Predicate<BlockPos> filter) {
		return scan(blocks, 256, radiusChunks).stream().filter(filter).findFirst();
	}

	/** Snap the camera (and the rotation sent with the next use packet) to look at {@code point}. */
	void face(Vec3 point) {
		LocalPlayer p = ctx.player();
		Rotation r = RotationUtils.calcRotationFromVec3d(p.getEyePosition(), point, ctx.playerRotations());
		p.setYRot(r.getYaw());
		p.setXRot(r.getPitch());
		baritone.getLookBehavior().updateTarget(r, true);
	}

	double eyeDist(Vec3 v) {
		return ctx.player().getEyePosition().distanceTo(v);
	}

	boolean inReach(BlockPos pos) {
		return eyeDist(Vec3.atCenterOf(pos)) <= ctx.playerController().getBlockReachDistance() - 0.3;
	}

	/** Right-click a face of {@code pos} with the held item. */
	void useOn(BlockPos pos, Direction face) {
		Vec3 hit = Vec3.atCenterOf(pos).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
		face(hit);
		ctx.minecraft().gameMode.useItemOn(ctx.player(), InteractionHand.MAIN_HAND, new BlockHitResult(hit, face, pos, false));
	}

	/** Right-click the held item in the air while looking at {@code point} (buckets, eyes). */
	void useAt(Vec3 point) {
		face(point);
		ctx.minecraft().gameMode.useItem(ctx.player(), InteractionHand.MAIN_HAND);
	}

	/**
	 * An aim point that makes a block-placing ray (fluids ignored) hit a face whose neighbour is {@code target},
	 * so a bucket or block lands exactly there. Checked with a client raycast, as the server will do.
	 */
	Optional<Vec3> aimToPlaceAt(BlockPos target) {
		return placeHit(target).map(BlockHitResult::getLocation);
	}

	/**
	 * Place the held block at {@code target} by clicking the face that borders it. useAt only "uses" the item,
	 * which empties a bucket but never places a block (the hand-built mold placed nothing, seen live).
	 */
	boolean placeBlockAt(BlockPos target) {
		Optional<BlockHitResult> hit = placeHit(target);
		if (hit.isEmpty()) return false;
		face(hit.get().getLocation());
		ctx.minecraft().gameMode.useItemOn(ctx.player(), InteractionHand.MAIN_HAND, hit.get());
		ctx.player().swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
		return true;
	}

	private Optional<BlockHitResult> placeHit(BlockPos target) {
		return placeHit(target, ctx.player().getEyePosition());
	}

	/** Could a block/bucket be placed at {@code target} from an eye at {@code eye}? (Standing-spot search.) */
	boolean canPlaceFrom(BlockPos target, Vec3 eye) {
		return placeHit(target, eye, true).isPresent(); // the target may still be solid (not broken yet): rays into it count
	}

	private Optional<BlockHitResult> placeHit(BlockPos target, Vec3 eye) {
		return placeHit(target, eye, false);
	}

	private Optional<BlockHitResult> placeHit(BlockPos target, Vec3 eye, boolean throughTarget) {
		Level level = ctx.world();
		double reach = ctx.playerController().getBlockReachDistance();
		double[] offs = {0.5, 0.25, 0.75, 0.1, 0.9};
		for (Direction toTarget : Direction.values()) {
			BlockPos n = target.relative(toTarget.getOpposite());
			if (level.getBlockState(n).isAir() || !level.getFluidState(n).isEmpty() && level.getBlockState(n).getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) continue;
			for (double a : offs) {
				for (double b : offs) {
					Vec3 pt = facePoint(n, toTarget, a, b);
					if (eye.distanceTo(pt) > reach - 0.45) continue; // margin: the server casts from its own idea of our eye; 4.4 of 4.5 missed (seen live)
					BlockHitResult hit = clip(eye, pt, net.minecraft.world.level.ClipContext.Fluid.NONE);
					if (hit != null && (hit.getBlockPos().equals(n) && hit.getDirection() == toTarget
							|| throughTarget && hit.getBlockPos().equals(target))) return Optional.of(hit);
				}
			}
		}
		return Optional.empty();
	}

	/** Right-click the block face the camera ray hits at {@code pt} (flint and steel, eyes, blocks). */
	void clickAt(Vec3 pt) {
		face(pt);
		BlockHitResult hit = clip(ctx.player().getEyePosition(), pt, net.minecraft.world.level.ClipContext.Fluid.NONE);
		if (hit != null && hit.getType() == net.minecraft.world.phys.HitResult.Type.BLOCK) {
			ctx.minecraft().gameMode.useItemOn(ctx.player(), InteractionHand.MAIN_HAND, hit);
		}
	}

	/** An aim point whose source-fluid ray hits {@code fluidPos} (filling a bucket from it). */
	Optional<Vec3> aimAtSource(BlockPos fluidPos) {
		Vec3 eye = ctx.player().getEyePosition();
		double reach = ctx.playerController().getBlockReachDistance();
		double[] ys = {0.85, 0.5, 0.2};
		double[] xz = {0.5, 0.2, 0.8};
		for (double y : ys) for (double x : xz) for (double z : xz) {
			Vec3 pt = new Vec3(fluidPos.getX() + x, fluidPos.getY() + y, fluidPos.getZ() + z);
			if (eye.distanceTo(pt) > reach - 0.45) continue; // margin: the server casts from its own idea of our eye; 4.4 of 4.5 missed (seen live)
			BlockHitResult hit = clip(eye, pt, net.minecraft.world.level.ClipContext.Fluid.SOURCE_ONLY);
			if (hit != null && hit.getBlockPos().equals(fluidPos)) return Optional.of(pt);
		}
		return Optional.empty();
	}

	private BlockHitResult clip(Vec3 eye, Vec3 pt, net.minecraft.world.level.ClipContext.Fluid fluid) {
		Vec3 to = eye.add(pt.subtract(eye).normalize().scale(eye.distanceTo(pt) + 0.3));
		return ctx.world().clip(new net.minecraft.world.level.ClipContext(eye, to,
				net.minecraft.world.level.ClipContext.Block.OUTLINE, fluid, ctx.player()));
	}

	/** Point on face {@code face} of block {@code n}; {@code a}, {@code b} in [0,1] across the face. */
	private static Vec3 facePoint(BlockPos n, Direction face, double a, double b) {
		double x = n.getX(), y = n.getY(), z = n.getZ();
		return switch (face.getAxis()) {
			case X -> new Vec3(x + (face.getStepX() > 0 ? 1 : 0), y + a, z + b);
			case Y -> new Vec3(x + a, y + (face.getStepY() > 0 ? 1 : 0), z + b);
			case Z -> new Vec3(x + a, y + b, z + (face.getStepZ() > 0 ? 1 : 0));
		};
	}

	/** The first block between the eye and {@code pos}'s centre, or null if the line reaches it. */
	BlockPos blockerTo(BlockPos pos) {
		BlockHitResult hit = clip(ctx.player().getEyePosition(), Vec3.atCenterOf(pos), net.minecraft.world.level.ClipContext.Fluid.NONE);
		return hit == null || hit.getBlockPos().equals(pos) ? null : hit.getBlockPos();
	}

	/** Clear line between our eye and an entity's eye (blocks only; COLLIDER shapes, like projectiles). */
	boolean canSeeEntity(net.minecraft.world.entity.Entity e) {
		Vec3 eye = ctx.player().getEyePosition();
		BlockHitResult hit = ctx.world().clip(new net.minecraft.world.level.ClipContext(eye, e.getEyePosition(),
				net.minecraft.world.level.ClipContext.Block.COLLIDER, net.minecraft.world.level.ClipContext.Fluid.NONE, ctx.player()));
		return hit == null || hit.getType() == net.minecraft.world.phys.HitResult.Type.MISS;
	}

	/** A clear line from the eye to some point of {@code pos} (its centre or a face centre). */
	boolean canSee(BlockPos pos) {
		return visiblePoint(pos) != null;
	}

	/** First point of {@code pos} (centre, then face centres) with a clear line from the eye, else null. */
	Vec3 visiblePoint(BlockPos pos) {
		Vec3 eye = ctx.player().getEyePosition();
		Vec3 c = Vec3.atCenterOf(pos);
		java.util.List<Vec3> pts = new java.util.ArrayList<>(List.of(c));
		for (Direction d : Direction.values()) pts.add(c.add(d.getStepX() * 0.49, d.getStepY() * 0.49, d.getStepZ() * 0.49));
		for (Vec3 pt : pts) {
			BlockHitResult hit = clip(eye, pt, net.minecraft.world.level.ClipContext.Fluid.NONE);
			if (hit != null && hit.getBlockPos().equals(pos)) return pt;
		}
		return null;
	}

	/** Mine {@code pos} by hand with the best tool; call every tick. Returns true once it is gone. */
	boolean breakBlock(BlockPos pos) {
		Level level = ctx.world();
		if (level.getBlockState(pos).isAir() || !level.getFluidState(pos).isEmpty() && level.getBlockState(pos).getBlock() instanceof net.minecraft.world.level.block.LiquidBlock) {
			return true;
		}
		bestToolFor(level.getBlockState(pos));
		Vec3 aim = visiblePoint(pos);
		face(aim != null ? aim : Vec3.atCenterOf(pos)); // aim where the ray actually hits this block, not through a neighbour
		Direction side = Direction.UP; // an open face toward us, else the server may reject a covered one
		double bestD = Double.MAX_VALUE;
		Vec3 eye = ctx.player().getEyePosition();
		for (Direction d : Direction.values()) {
			if (level.getBlockState(pos.relative(d)).isFaceSturdy(level, pos.relative(d), d.getOpposite())) continue;
			double dd = eye.distanceToSqr(Vec3.atCenterOf(pos).add(d.getStepX() * 0.5, d.getStepY() * 0.5, d.getStepZ() * 0.5));
			if (dd < bestD) { bestD = dd; side = d; }
		}
		ctx.minecraft().gameMode.continueDestroyBlock(pos, side);
		ctx.player().swing(InteractionHand.MAIN_HAND, net.minecraft.world.item.component.SwingAnimation.DEFAULT, false);
		return false;
	}

	private void bestToolFor(net.minecraft.world.level.block.state.BlockState state) {
		var inv = ctx.player().getInventory();
		int best = -1;
		float bestSpeed = 1f;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			float sp = inv.getItem(i).getDestroySpeed(state);
			if (sp > bestSpeed) {
				bestSpeed = sp;
				best = i;
			}
		}
		if (best >= 0) Inv.select(ctx, Inv.moveToHotbar(ctx, best));
	}

	/**
	 * A free spot next to the player to put a block on: air with a solid top below, not where we stand.
	 */
	Optional<BlockPos> placeSpot() {
		return placeSpot(true);
	}

	/** {@code headroom=false}: a block (crafting table) needs only its own cell free, not the one above (tunnels, shafts). */
	Optional<BlockPos> placeSpot(boolean headroom) {
		LocalPlayer p = ctx.player();
		Level level = ctx.world();
		BlockPos feet = p.blockPosition();
		for (int r = 1; r <= 3; r++) {
			for (BlockPos c : BlockPos.betweenClosed(feet.offset(-r, -1, -r), feet.offset(r, 1, r))) {
				BlockPos pos = c.immutable();
				if (pos.getX() == feet.getX() && pos.getZ() == feet.getZ()) continue;
				if (!level.getBlockState(pos).isAir() || (headroom && !level.getBlockState(pos.above()).isAir())) continue;
				if (!level.getBlockState(pos.below()).isFaceSturdy(level, pos.below(), Direction.UP)) continue;
				if (interactive(level, pos.below())) continue; // right-clicking a table/furnace opens it instead
				if (p.getBoundingBox().intersects(new net.minecraft.world.phys.AABB(pos))) continue;
				if (!inReach(pos.below())) continue;
				return Optional.of(pos);
			}
		}
		return Optional.empty();
	}

	/** A solid, diggable wall block next to the player's feet, in reach: dig it to make a niche for a table. */
	Optional<BlockPos> nicheWall() {
		LocalPlayer p = ctx.player();
		Level level = ctx.world();
		BlockPos feet = p.blockPosition();
		for (net.minecraft.core.Direction d : net.minecraft.core.Direction.Plane.HORIZONTAL) {
			BlockPos pos = feet.relative(d);
			var st = level.getBlockState(pos);
			if (st.isAir() || !st.getFluidState().isEmpty() || interactive(level, pos) || st.getDestroySpeed(level, pos) < 0) continue;
			if (!st.isFaceSturdy(level, pos, net.minecraft.core.Direction.UP) || !inReach(pos)) continue;
			return Optional.of(pos);
		}
		return Optional.empty();
	}

	/** Blocks that react to right-click (open a menu, toggle): placing against them doesn't place. */
	static boolean interactive(Level level, BlockPos pos) {
		var st = level.getBlockState(pos);
		var b = st.getBlock();
		return level.getBlockEntity(pos) != null || st.is(net.minecraft.world.level.block.Blocks.CRAFTING_TABLE)
				|| b instanceof net.minecraft.world.level.block.DoorBlock || b instanceof net.minecraft.world.level.block.TrapDoorBlock
				|| b instanceof net.minecraft.world.level.block.FenceGateBlock || b instanceof net.minecraft.world.level.block.ButtonBlock
				|| b instanceof net.minecraft.world.level.block.LeverBlock || b instanceof net.minecraft.world.level.block.BedBlock;
	}

	/** Nearest dropped item matching {@code want} within {@code radius} blocks. */
	Optional<ItemEntity> droppedItem(Predicate<ItemStack> want, double radius) {
		LocalPlayer p = ctx.player();
		return ctx.entitiesStream().filter(e -> e instanceof ItemEntity).map(e -> (ItemEntity) e)
				.filter(e -> e.isAlive() && want.test(e.getItem()) && e.distanceTo(p) <= radius
						&& Math.abs(e.getY() - p.getY()) < 6)
				.min(Comparator.comparingDouble(e -> e.distanceToSqr(p)));
	}

	static String pos(BlockPos p) {
		return p == null ? "none" : p.getX() + "," + p.getY() + "," + p.getZ();
	}
}
