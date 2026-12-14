package baritonesurvival;

import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.AnvilBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.CartographyTableBlock;
import net.minecraft.world.level.block.CraftingTableBlock;
import net.minecraft.world.level.block.GrindstoneBlock;
import net.minecraft.world.level.block.LoomBlock;
import net.minecraft.world.level.block.NoteBlock;
import net.minecraft.world.level.block.RespawnAnchorBlock;
import net.minecraft.world.level.block.SmithingTableBlock;
import net.minecraft.world.level.block.StonecutterBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

/** Drops a torch at the player's feet whenever block light there gets low. */
final class TorchPlacer {
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	private int cooldown;

	TorchPlacer(IPlayerContext ctx, SurvivalConfig cfg) {
		this.ctx = ctx;
		this.cfg = cfg;
	}

	void tick() {
		if (!cfg.autoTorch || --cooldown > 0) return;
		cooldown = 5;
		Minecraft mc = ctx.minecraft();
		LocalPlayer p = mc.player;
		if (p == null || mc.gui.screen() != null || !p.onGround() || p.isUsingItem() || mc.gameMode.isDestroying()) return;

		Level level = p.level();
		BlockPos feet = p.blockPosition();
		if (!level.getBlockState(feet).isAir()) return;
		var light = level.getLightEngine();
		if (light.getLayerListener(LightLayer.BLOCK).getLightValue(feet) >= cfg.torchBelowBlockLight) return;
		if (!cfg.torchOnSurface && light.getLayerListener(LightLayer.SKY).getLightValue(feet) > 7) return;

		BlockHitResult hit = wallSpot(level, p, feet);
		if (hit == null) return;

		int idx = Inv.find(p.getInventory(), Inv::isTorch);
		if (idx < 0) return;
		int previous = p.getInventory().getSelectedSlot();
		int hotbar = Inv.moveToHotbar(ctx, idx);
		Inv.select(ctx, hotbar);
		mc.gameMode.useItemOn(p, InteractionHand.MAIN_HAND, hit);
		Inv.select(ctx, previous);
		cooldown = 20;
	}

	/**
	 * A side wall to hang the torch on, at head height first, preferring walls beside our direction of travel so
	 * the torch is out of the way. Never on the floor at our feet, where Baritone would dig or build through it.
	 */
	private static BlockHitResult wallSpot(Level level, LocalPlayer p, BlockPos feet) {
		Direction facing = p.getDirection();
		Direction[] order = {facing.getClockWise(), facing.getCounterClockWise(), facing.getOpposite(), facing};
		for (BlockPos cell : new BlockPos[]{feet.above(), feet}) {
			if (!level.getBlockState(cell).isAir()) continue;
			for (Direction d : order) {
				BlockPos wall = cell.relative(d);
				BlockState ws = level.getBlockState(wall);
				Direction face = d.getOpposite();
				if (!ws.isFaceSturdy(level, wall, face) || interactive(ws)) continue;
				Vec3 hitVec = Vec3.atCenterOf(wall).add(face.getStepX() * 0.5, face.getStepY() * 0.5, face.getStepZ() * 0.5);
				if (p.getEyePosition().distanceTo(hitVec) > 4.0) continue;
				return new BlockHitResult(hitVec, face, wall, false);
			}
		}
		return null;
	}

	/** Right-clicking these would open or change them instead of placing the torch. */
	private static boolean interactive(BlockState state) {
		Block b = state.getBlock();
		return state.hasBlockEntity() || b instanceof CraftingTableBlock || b instanceof CartographyTableBlock
				|| b instanceof SmithingTableBlock || b instanceof LoomBlock || b instanceof StonecutterBlock
				|| b instanceof GrindstoneBlock || b instanceof NoteBlock || b instanceof AnvilBlock
				|| b instanceof RespawnAnchorBlock;
	}
}
