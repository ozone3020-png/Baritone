package baritonespeedrun;

import baritone.api.utils.IPlayerContext;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.Set;
import java.util.function.Predicate;

/** Inventory queries and slot clicks (same slot mapping as baritone-survival). Indices: 0-8 hotbar, 9-35 main. */
final class Inv {
	private Inv() {}

	static final int MAIN_SIZE = 36;

	private static final Set<Item> BAD_FOOD = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO,
			Items.PUFFERFISH, Items.CHORUS_FRUIT, Items.SUSPICIOUS_STEW, Items.CHICKEN);

	static boolean isFood(ItemStack s) {
		return !s.isEmpty() && s.get(DataComponents.FOOD) != null && !BAD_FOOD.contains(s.getItem());
	}

	static int nutrition(ItemStack s) {
		FoodProperties f = s.get(DataComponents.FOOD);
		return f == null ? 0 : f.nutrition();
	}

	static int tier(ItemStack s) {
		String path = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
		if (path.startsWith("netherite")) return 6;
		if (path.startsWith("diamond")) return 5;
		if (path.startsWith("iron")) return 4;
		if (path.startsWith("copper")) return 3;
		if (path.startsWith("stone")) return 2;
		if (path.startsWith("golden")) return 1;
		return 0;
	}

	static double weaponScore(ItemStack s) {
		if (s.is(ItemTags.SWORDS)) return 10 + tier(s) * 10;
		if (s.is(ItemTags.AXES)) return 5 + tier(s) * 10;
		return 0;
	}

	static int count(Inventory inv, Predicate<ItemStack> p) {
		int n = 0;
		for (int i = 0; i < MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (!s.isEmpty() && p.test(s)) n += s.getCount();
		}
		return n;
	}

	static int count(Inventory inv, Item item) {
		return count(inv, s -> s.is(item));
	}

	static int find(Inventory inv, Predicate<ItemStack> p) {
		for (int i = 0; i < MAIN_SIZE; i++) if (!inv.getItem(i).isEmpty() && p.test(inv.getItem(i))) return i;
		return -1;
	}

	static int bestWeapon(Inventory inv) {
		int best = -1;
		double bestScore = 0;
		for (int i = 0; i < MAIN_SIZE; i++) {
			double score = weaponScore(inv.getItem(i));
			if (score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		return best;
	}

	/** Number of non-player slots in an open container menu. */
	static int containerSlots(AbstractContainerMenu menu) {
		return menu instanceof InventoryMenu ? 0 : menu.slots.size() - MAIN_SIZE;
	}

	static int menuSlot(AbstractContainerMenu menu, int invIdx) {
		if (menu instanceof InventoryMenu) return invIdx < 9 ? 36 + invIdx : invIdx;
		int base = menu.slots.size() - MAIN_SIZE;
		return invIdx < 9 ? base + 27 + invIdx : base + invIdx - 9;
	}

	static void click(IPlayerContext ctx, AbstractContainerMenu menu, int slot, int button, ContainerInput type) {
		ctx.playerController().windowClick(menu.containerId, slot, button, type, ctx.player());
	}

	/**
	 * Put back whatever is on the mouse cursor (an interrupted pick-up/place leaves a stack there, invisible to
	 * inventory counts: "missing ingredients" with the items right there).
	 */
	static void returnCarried(IPlayerContext ctx, AbstractContainerMenu menu) {
		if (menu.getCarried().isEmpty()) return;
		Inventory inv = ctx.player().getInventory();
		for (int i = 0; i < MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (s.isEmpty() || ItemStack.isSameItemSameComponents(s, menu.getCarried()) && s.getCount() < s.getMaxStackSize()) {
				click(ctx, menu, menuSlot(menu, i), 0, ContainerInput.PICKUP);
				if (menu.getCarried().isEmpty()) return;
			}
		}
	}

	/** Make sure inventory slot {@code invIdx} is on the hotbar; returns the hotbar index. */
	static int moveToHotbar(IPlayerContext ctx, int invIdx) {
		if (invIdx < 9) return invIdx;
		Player p = ctx.player();
		Inventory inv = p.getInventory();
		int target = -1;
		for (int i = 0; i < 9 && target < 0; i++) if (inv.getItem(i).isEmpty()) target = i;
		for (int i = 8; i >= 0 && target < 0; i--) if (!inv.getItem(i).isDamageableItem()) target = i;
		if (target < 0) target = 8;
		click(ctx, p.inventoryMenu, invIdx, target, ContainerInput.SWAP);
		return target;
	}

	static void select(IPlayerContext ctx, int hotbar) {
		if (ctx.player().getInventory().getSelectedSlot() == hotbar) return;
		ctx.player().getInventory().setSelectedSlot(hotbar);
		ctx.playerController().syncHeldItem();
	}

	/** Put the first matching item in hand. Returns false if there is none. */
	static boolean hold(IPlayerContext ctx, Predicate<ItemStack> p) {
		int idx = find(ctx.player().getInventory(), p);
		if (idx < 0) return false;
		select(ctx, moveToHotbar(ctx, idx));
		return true;
	}
}
