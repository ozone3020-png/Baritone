package baritonesurvival;

import net.minecraft.client.Minecraft;
import net.minecraft.core.RegistryAccess;
import net.minecraft.world.item.CreativeModeTab;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;

import java.util.HashMap;
import java.util.Map;

/**
 * Storage categories = the creative inventory tabs (Building Blocks, Colored Blocks, Natural Blocks, Functional
 * Blocks, Redstone Blocks, Tools & Utilities, Combat, Food & Drinks, Ingredients, Spawn Eggs). An item listed in
 * several tabs belongs to the first one, as in the creative menu order.
 */
final class ItemCategory {
	private ItemCategory() {}

	static final String OTHER = "Other";

	private static final Map<Item, String> TABS = new HashMap<>();
	private static RegistryAccess builtFor;

	static String of(Item item) {
		ensureBuilt();
		return TABS.getOrDefault(item, OTHER);
	}

	private static void ensureBuilt() {
		Level level = Minecraft.getInstance().level;
		if (level == null || level.registryAccess() == builtFor) return;
		CreativeModeTabs.tryRebuildTabContents(level.enabledFeatures(), false, level.registryAccess());
		TABS.clear();
		for (CreativeModeTab tab : CreativeModeTabs.tabs()) {
			if (tab.getType() != CreativeModeTab.Type.CATEGORY) continue;
			String name = tab.getDisplayName().getString();
			for (ItemStack s : tab.getDisplayItems()) TABS.putIfAbsent(s.getItem(), name);
		}
		if (!TABS.isEmpty()) builtFor = level.registryAccess();
	}
}
