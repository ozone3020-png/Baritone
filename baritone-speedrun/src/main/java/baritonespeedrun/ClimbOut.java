package baritonespeedrun;

import baritone.api.process.PathingCommand;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/**
 * Manual pillar out of a shaft, for when Baritone won't path out of it (stood 3 min at the bottom of an 11-deep 1x1
 * shaft with dirt and cobble in the inventory, seen live). Breaks whatever is over the head, jumps and places a block
 * underneath, like a player towering up.
 */
final class ClimbOut {
	private final IPlayerContext ctx;
	private final World world;
	private int takeoffY;
	private boolean jumping;

	ClimbOut(IPlayerContext ctx, World world) {
		this.ctx = ctx;
		this.world = world;
	}

	/** One tick of towering up; always a pause command (our keys do the moving). */
	PathingCommand tick(LocalPlayer p) {
		BlockPos head = BlockPos.containing(p.getX(), p.getY() + 1.9, p.getZ());
		var level = ctx.world();
		if (!level.getBlockState(head).canBeReplaced() || !level.getBlockState(head.above()).canBeReplaced() && p.onGround()) {
			jump(false);
			BlockPos b = !level.getBlockState(head).canBeReplaced() ? head : head.above();
			world.breakBlock(b);
			return Crafter.pause();
		}
		if (p.onGround()) {
			takeoffY = (int) Math.ceil(p.getY() - 1e-3);
			jump(true);
			return Crafter.pause();
		}
		BlockPos cell = new BlockPos(p.getBlockX(), takeoffY, p.getBlockZ());
		if (p.getY() > takeoffY + 1.05 && level.getBlockState(cell).canBeReplaced() && Inv.hold(ctx, GolemHunter.PILLAR)) {
			BlockPos below = cell.below();
			Vec3 top = Vec3.atCenterOf(below).add(0, 0.5, 0);
			world.face(top);
			ctx.minecraft().gameMode.useItemOn(p, InteractionHand.MAIN_HAND, new BlockHitResult(top, Direction.UP, below, false));
			p.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, false);
		}
		return Crafter.pause();
	}

	void stop() {
		jump(false);
	}

	private void jump(boolean down) {
		Minecraft mc = ctx.minecraft();
		if (down || jumping) mc.options.keyJump.setDown(down);
		jumping = down;
	}
}
