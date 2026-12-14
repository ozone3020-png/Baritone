package baritonesurvival;

import baritone.api.utils.IPlayerContext;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;

/** Eats when hungry, or immediately when health is critical. */
final class AutoEat {
	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;

	private boolean eating;
	private int eatTicks;
	private int retryCooldown;

	AutoEat(IPlayerContext ctx, SurvivalConfig cfg) {
		this.ctx = ctx;
		this.cfg = cfg;
	}

	boolean isEating() {
		return eating;
	}

	/** Critical health and something edible right now. */
	boolean wantsEmergency(LocalPlayer p) {
		if (!cfg.autoEat || retryCooldown > 0 || p.getHealth() > cfg.emergencyHealth) return false;
		return pickFood(p, true) >= 0;
	}

	/** Normal hunger management; {@code calm} means no hostile is close. */
	boolean wantsNormal(LocalPlayer p, boolean calm) {
		if (!cfg.autoEat || retryCooldown > 0) return false;
		int food = p.getFoodData().getFoodLevel();
		boolean hungry = food <= cfg.eatHungerAtOrBelow;
		// Natural regeneration needs 18+ hunger, so top up when hurt and safe.
		boolean healing = calm && food < 18 && p.getHealth() < p.getMaxHealth();
		return (hungry || healing) && pickFood(p, false) >= 0;
	}

	void tickCooldown() {
		if (retryCooldown > 0) retryCooldown--;
	}

	/** Drives one tick of eating. Returns false once finished. */
	boolean tick(boolean emergency) {
		LocalPlayer p = ctx.player();
		Minecraft mc = ctx.minecraft();
		if (!eating) {
			int idx = pickFood(p, emergency);
			if (idx < 0) return false;
			int hotbar = Inv.moveToHotbar(ctx, idx);
			Inv.select(ctx, hotbar);
			mc.gameMode.useItem(p, InteractionHand.MAIN_HAND);
			if (!p.isUsingItem()) {
				retryCooldown = 20;
				return false;
			}
			eating = true;
			eatTicks = 0;
		}
		// Holding the use key keeps vanilla from releasing the item early.
		mc.options.keyUse.setDown(true);
		eatTicks++;
		if ((!p.isUsingItem() && eatTicks > 3) || eatTicks > 80) {
			stop();
			return false;
		}
		return true;
	}

	void stop() {
		if (eating) {
			Minecraft mc = ctx.minecraft();
			mc.options.keyUse.setDown(false);
			if (ctx.player() != null && ctx.player().isUsingItem()) mc.gameMode.releaseUsingItem(ctx.player());
		}
		eating = false;
	}

	/** Inventory index of the food to eat, or -1. */
	private int pickFood(LocalPlayer p, boolean emergency) {
		Inventory inv = p.getInventory();
		int food = p.getFoodData().getFoodLevel();
		if (emergency) {
			int gapple = Inv.find(inv, Inv::isEmergencyFood);
			if (gapple >= 0) return gapple;
		}
		if (food >= 20) return -1;
		int missing = 20 - food;
		int best = -1;
		int bestScore = Integer.MIN_VALUE;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!Inv.isGoodFood(s)) continue;
			int n = Inv.nutrition(s);
			// Prefer the biggest item that does not overfill; otherwise the smallest overfill.
			int score = n <= missing ? n : -n;
			if (score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		return best;
	}
}
