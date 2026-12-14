package baritonesurvival;

import baritone.api.BaritoneAPI;
import baritone.api.utils.IPlayerContext;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.tags.ItemTags;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodProperties;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.equipment.Equippable;

import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/** Item classification and inventory/menu slot helpers. Inventory indices: 0-8 hotbar, 9-35 main. */
public final class Inv {
	private Inv() {}

	public static final int MAIN_SIZE = 36;

	private static final Set<Item> BAD_FOOD = Set.of(Items.ROTTEN_FLESH, Items.SPIDER_EYE, Items.POISONOUS_POTATO,
			Items.PUFFERFISH, Items.CHORUS_FRUIT, Items.SUSPICIOUS_STEW, Items.CHICKEN);
	private static final Set<Item> EMERGENCY_FOOD = Set.of(Items.GOLDEN_APPLE, Items.ENCHANTED_GOLDEN_APPLE);
	private static final Set<Item> RAW_FOOD = Set.of(Items.BEEF, Items.PORKCHOP, Items.CHICKEN, Items.MUTTON,
			Items.RABBIT, Items.COD, Items.SALMON, Items.POTATO);

	public enum ToolType {
		PICKAXE(ItemTags.PICKAXES, 3, 2), AXE(ItemTags.AXES, 3, 2), SHOVEL(ItemTags.SHOVELS, 1, 2), SWORD(ItemTags.SWORDS, 2, 1);

		public final TagKey<Item> tag;
		public final int materials;
		public final int sticks;

		ToolType(TagKey<Item> tag, int materials, int sticks) {
			this.tag = tag;
			this.materials = materials;
			this.sticks = sticks;
		}

		public static ToolType parse(String s) {
			try {
				return valueOf(s.trim().toUpperCase());
			} catch (IllegalArgumentException e) {
				return null;
			}
		}
	}

	/** Craftable tool tiers, best first. */
	public static final List<TagKey<Item>> MATERIAL_TIERS = List.of(ItemTags.DIAMOND_TOOL_MATERIALS,
			ItemTags.IRON_TOOL_MATERIALS, ItemTags.COPPER_TOOL_MATERIALS, ItemTags.STONE_TOOL_MATERIALS,
			ItemTags.WOODEN_TOOL_MATERIALS);

	// ---- classification ----

	public static boolean isEmergencyFood(ItemStack s) {
		return !s.isEmpty() && EMERGENCY_FOOD.contains(s.getItem());
	}

	public static boolean isGoodFood(ItemStack s) {
		return !s.isEmpty() && s.get(DataComponents.FOOD) != null
				&& !BAD_FOOD.contains(s.getItem()) && !EMERGENCY_FOOD.contains(s.getItem());
	}

	public static boolean isRawFood(ItemStack s) {
		return !s.isEmpty() && RAW_FOOD.contains(s.getItem());
	}

	public static boolean isFuel(ItemStack s) {
		return !s.isEmpty() && s.is(ItemTags.COALS);
	}

	public static int nutrition(ItemStack s) {
		FoodProperties f = s.get(DataComponents.FOOD);
		return f == null ? 0 : f.nutrition();
	}

	public static ToolType toolType(ItemStack s) {
		if (s.isEmpty()) return null;
		for (ToolType t : ToolType.values()) if (s.is(t.tag)) return t;
		return null;
	}

	public static double durability(ItemStack s) {
		if (!s.isDamageableItem() || s.getMaxDamage() <= 0) return 1.0;
		return 1.0 - (double) s.getDamageValue() / s.getMaxDamage();
	}

	/** Rough material tier from the item id: netherite 6 ... wooden 0. */
	public static int tier(ItemStack s) {
		String path = BuiltInRegistries.ITEM.getKey(s.getItem()).getPath();
		if (path.startsWith("netherite")) return 6;
		if (path.startsWith("diamond")) return 5;
		if (path.startsWith("iron")) return 4;
		if (path.startsWith("copper")) return 3;
		if (path.startsWith("stone")) return 2;
		if (path.startsWith("golden")) return 1;
		return 0;
	}

	public static double weaponScore(ItemStack s) {
		if (s.is(ItemTags.SWORDS)) return 10 + tier(s) * 10;
		if (s.is(ItemTags.AXES)) return 5 + tier(s) * 10;
		return 0;
	}

	public static EquipmentSlot armorSlot(ItemStack s) {
		Equippable e = s.get(DataComponents.EQUIPPABLE);
		if (e == null) return null;
		EquipmentSlot slot = e.slot();
		return slot.getType() == EquipmentSlot.Type.HUMANOID_ARMOR ? slot : null;
	}

	public static boolean isThrowaway(ItemStack s) {
		return !s.isEmpty() && BaritoneAPI.getSettings().acceptableThrowawayItems.value.contains(s.getItem());
	}

	public static boolean isKeepListed(ItemStack s, SurvivalConfig cfg) {
		return !s.isEmpty() && cfg.keepItems.contains(BuiltInRegistries.ITEM.getKey(s.getItem()).toString());
	}

	/** Items that must not be displaced from the hotbar. */
	public static boolean isEssential(ItemStack s) {
		return s.isDamageableItem() || isThrowaway(s) || isGoodFood(s) || isEmergencyFood(s) || isTorch(s);
	}

	public static boolean isShield(ItemStack s) {
		return !s.isEmpty() && s.is(Items.SHIELD);
	}

	/** Swap the best shield from the inventory into the off hand if it isn't holding one. */
	public static void equipShield(IPlayerContext ctx) {
		Player p = ctx.player();
		if (isShield(p.getOffhandItem())) return;
		int best = -1;
		for (int i = 0; i < MAIN_SIZE; i++) {
			ItemStack s = p.getInventory().getItem(i);
			if (isShield(s) && (best < 0 || durability(s) > durability(p.getInventory().getItem(best)))) best = i;
		}
		// Button 40 swaps the clicked slot with the off hand.
		if (best >= 0) click(ctx, p.inventoryMenu, menuSlot(p.inventoryMenu, best), 40, ContainerInput.SWAP);
	}

	public static boolean isTorch(ItemStack s) {
		return !s.isEmpty() && s.is(Items.TORCH);
	}

	// ---- inventory queries ----

	public static int count(Inventory inv, Predicate<ItemStack> p) {
		int n = 0;
		for (int i = 0; i < MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (p.test(s)) n += s.getCount();
		}
		return n;
	}

	public static int find(Inventory inv, Predicate<ItemStack> p) {
		for (int i = 0; i < MAIN_SIZE; i++) if (!inv.getItem(i).isEmpty() && p.test(inv.getItem(i))) return i;
		return -1;
	}

	public static int emptyMainSlots(Inventory inv) {
		int n = 0;
		for (int i = 0; i < MAIN_SIZE; i++) if (inv.getItem(i).isEmpty()) n++;
		return n;
	}

	/** Best tool of a type whose durability is above the threshold, or -1. */
	public static int bestTool(Inventory inv, ToolType type, double minDurability) {
		int best = -1;
		double bestScore = -1;
		for (int i = 0; i < MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (toolType(s) != type || durability(s) < minDurability) continue;
			double score = tier(s) * 10 + durability(s);
			if (score > bestScore) {
				bestScore = score;
				best = i;
			}
		}
		return best;
	}

	public static int bestWeapon(Inventory inv) {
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

	// ---- menu slot mapping and clicks ----

	/** Number of non-player slots in an open container menu. */
	public static int containerSlots(AbstractContainerMenu menu) {
		return menu instanceof InventoryMenu ? 0 : menu.slots.size() - MAIN_SIZE;
	}

	/** Menu slot index holding player inventory index {@code invIdx}. */
	public static int menuSlot(AbstractContainerMenu menu, int invIdx) {
		if (menu instanceof InventoryMenu) return invIdx < 9 ? 36 + invIdx : invIdx;
		int base = menu.slots.size() - MAIN_SIZE;
		return invIdx < 9 ? base + 27 + invIdx : base + invIdx - 9;
	}

	public static void click(IPlayerContext ctx, AbstractContainerMenu menu, int slot, int button, ContainerInput type) {
		ctx.playerController().windowClick(menu.containerId, slot, button, type, ctx.player());
	}

	/** Make sure inventory slot {@code invIdx} is on the hotbar; returns the hotbar index it ends up in. */
	public static int moveToHotbar(IPlayerContext ctx, int invIdx) {
		if (invIdx < 9) return invIdx;
		Player p = ctx.player();
		Inventory inv = p.getInventory();
		int target = -1;
		for (int i = 0; i < 9 && target < 0; i++) if (inv.getItem(i).isEmpty()) target = i;
		for (int i = 8; i >= 0 && target < 0; i--) if (!isEssential(inv.getItem(i))) target = i;
		if (target < 0) target = 8;
		click(ctx, p.inventoryMenu, invIdx, target, ContainerInput.SWAP);
		return target;
	}

	public static void select(IPlayerContext ctx, int hotbar) {
		ctx.player().getInventory().setSelectedSlot(hotbar);
		ctx.playerController().syncHeldItem();
	}
}
