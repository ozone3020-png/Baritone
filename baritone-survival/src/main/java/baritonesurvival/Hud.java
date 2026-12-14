package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.behavior.IPathingBehavior;
import baritone.api.pathing.calc.IPath;
import baritone.api.pathing.goals.Goal;
import baritone.api.pathing.path.IPathExecutor;
import baritone.api.process.IBaritoneProcess;
import net.fabricmc.fabric.api.client.rendering.v1.hud.HudElementRegistry;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

import java.util.ArrayList;
import java.util.List;

/** Top-right status panel: what the bot is doing, path progress, toggles, supplies and tool wear. */
final class Hud {
	private static final int BG = 0xB0101418, BORDER = 0xFF3A7BD5;
	private static final int WHITE = 0xFFFFFFFF, GREY = 0xFF8A8F98, GREEN = 0xFF55E07A, RED = 0xFFFF5F5F,
			YELLOW = 0xFFFFD45A, CYAN = 0xFF6FD3FF;
	private static final int LINE = 10, PAD = 4, ICON = 18;

	private final IBaritone baritone;
	private final SurvivalConfig cfg;
	private final SurvivalProcess process;

	Hud(IBaritone baritone, SurvivalConfig cfg, SurvivalProcess process) {
		this.baritone = baritone;
		this.cfg = cfg;
		this.process = process;
	}

	/** Register once at startup; {@code current} is filled in when Baritone is ready. */
	static void register(java.util.function.Supplier<Hud> current) {
		HudElementRegistry.addLast(Identifier.fromNamespaceAndPath("baritone_survival", "hud"), (g, delta) -> {
			Hud hud = current.get();
			if (hud != null) hud.render(g, delta);
		});
	}

	private record Seg(String text, int color) {}

	private void render(GuiGraphicsExtractor g, DeltaTracker delta) {
		Minecraft mc = Minecraft.getInstance();
		LocalPlayer p = mc.player;
		if (!cfg.hud || p == null || mc.level == null) return;
		Font font = mc.font;
		Inventory inv = p.getInventory();

		List<List<Seg>> lines = new ArrayList<>();
		lines.add(List.of(new Seg("Baritone Survival", CYAN)));
		lines.add(List.of(new Seg("Doing: ", GREY), new Seg(activity(), WHITE)));
		pathLines(lines, p);

		SurvivalConfig.Home h = cfg.home();
		if (h == null) {
			lines.add(List.of(new Seg("Home: ", GREY), new Seg("not set (#home set)", YELLOW)));
		} else {
			BlockPos home = h.pos();
			boolean here = h.dimension.equals(mc.level.dimension().identifier().toString());
			String d = here ? (int) Math.sqrt(home.distSqr(p.blockPosition())) + " blocks away" : "other dimension";
			lines.add(List.of(new Seg("Home: ", GREY), new Seg(d, WHITE)));
		}
		int cd = process.resupply.cooldownSeconds();
		if (cd > 0 && !process.resupply.active()) lines.add(List.of(new Seg("Next auto trip in: ", GREY), new Seg(cd + "s", WHITE)));

		int food = Inv.count(inv, Inv::isGoodFood), torches = Inv.count(inv, Inv::isTorch);
		int free = Inv.emptyMainSlots(inv), diamonds = Inv.count(inv, s -> s.is(Items.DIAMOND));
		lines.add(List.of(new Seg("HP ", GREY), new Seg(String.format("%.0f/%.0f", p.getHealth(), p.getMaxHealth()),
						p.getHealth() <= cfg.emergencyHealth ? RED : GREEN),
				new Seg("  Hunger ", GREY), new Seg(p.getFoodData().getFoodLevel() + "/20",
						p.getFoodData().getFoodLevel() <= cfg.eatHungerAtOrBelow ? YELLOW : GREEN)));
		int wood = TreeFarmer.wood(inv);
		lines.add(List.of(new Seg("Wood ", GREY), new Seg(wood + "/" + cfg.minWood, wood < cfg.minWood ? YELLOW : WHITE),
				new Seg("  Saplings ", GREY), new Seg(String.valueOf(Inv.count(inv, TreeFarmer::isSapling)), WHITE),
				new Seg("  Bone meal ", GREY), new Seg(String.valueOf(Inv.count(inv, x -> x.is(Items.BONE_MEAL))), WHITE),
				new Seg("  Tree plots ", GREY), new Seg(process.trees.plotsNear(p).size() + "/" + cfg.treePlots, WHITE)));
		lines.add(List.of(new Seg("Food ", GREY), new Seg(String.valueOf(food), food < cfg.minFoodItems ? RED : WHITE),
				new Seg("  Free slots ", GREY), new Seg(String.valueOf(free), free == 0 ? RED : free < 4 ? YELLOW : WHITE),
				new Seg("  Diamonds ", GREY), new Seg(String.valueOf(diamonds), CYAN)));
		List<Seg> tog = toggles();
		int half = tog.size() / 2 + 1; // split after a separator so lines stay narrow
		lines.add(tog.subList(0, half));
		lines.add(tog.subList(half + 1, tog.size()));

		// Item counts: torches, Baritone building blocks, loot waiting to be unloaded.
		int blocks = Inv.count(inv, Inv::isThrowaway);
		int lootItems = 0, lootStacks = 0;
		for (int i = 0; i < Inv.MAIN_SIZE; i++) {
			ItemStack s = inv.getItem(i);
			if (isLoot(s)) {
				lootItems += s.getCount();
				lootStacks++;
			}
		}
		lines.add(List.of(new Seg("Torches ", GREY), new Seg(String.valueOf(torches), cfg.autoTorch && torches < cfg.minTorches ? RED : WHITE),
				new Seg("  Blocks ", GREY), new Seg(String.valueOf(blocks), blocks < 16 ? YELLOW : WHITE),
				new Seg("  Loot ", GREY), new Seg(lootItems + " (" + lootStacks + " stacks)", free == 0 ? RED : WHITE)));

		// Icon rows: tools + weapon + shield, then armour, each with durability under it.
		List<ItemStack> tools = new ArrayList<>();
		List<Boolean> required = new ArrayList<>();
		for (Inv.ToolType t : Inv.ToolType.values()) {
			int idx = Inv.bestTool(inv, t, 0);
			tools.add(idx < 0 ? ItemStack.EMPTY : inv.getItem(idx));
			required.add(cfg.requiredTools.contains(t.name().toLowerCase()));
		}
		int weapon = Inv.bestWeapon(inv);
		if (weapon >= 0 && !inv.getItem(weapon).is(net.minecraft.tags.ItemTags.SWORDS)) {
			tools.add(inv.getItem(weapon)); // best weapon is an axe or similar
			required.add(false);
		}
		tools.add(Inv.isShield(p.getOffhandItem()) ? p.getOffhandItem() : ItemStack.EMPTY);
		required.add(cfg.useShield);
		List<ItemStack> armour = new ArrayList<>();
		for (EquipmentSlot slot : List.of(EquipmentSlot.HEAD, EquipmentSlot.CHEST, EquipmentSlot.LEGS, EquipmentSlot.FEET)) {
			armour.add(p.getItemBySlot(slot));
		}

		int rowW = font.width("Armour ") + Math.max(tools.size(), armour.size()) * (ICON + 6);
		// Long Baritone goals (e.g. #mine with many blocks) get cut with "..." instead of stretching the panel.
		int maxW = Math.max(rowW, Math.min(260, g.guiWidth() * 2 / 5));
		List<List<Seg>> fitted = new ArrayList<>();
		for (List<Seg> line : lines) fitted.add(fit(font, line, maxW));
		int width = rowW;
		for (List<Seg> line : fitted) width = Math.max(width, lineWidth(font, line));
		int height = fitted.size() * LINE + 2 * (ICON + 10);
		int panelW = width + PAD * 2, panelH = height + PAD * 2;
		// Shrink the whole panel if it still doesn't fit (small window / big GUI scale).
		float scale = Math.min(1f, Math.min((g.guiWidth() - 8f) / panelW, (g.guiHeight() - 8f) / panelH));
		var pose = g.pose();
		pose.pushMatrix();
		pose.translate(g.guiWidth() - 4 - panelW * scale, 4);
		pose.scale(scale, scale);

		g.fill(0, 0, panelW, panelH, BG);
		g.fill(0, 0, panelW, 1, BORDER);
		int ty = PAD;
		for (List<Seg> line : fitted) {
			int tx = PAD;
			for (Seg seg : line) {
				g.text(font, seg.text(), tx, ty, seg.color(), true);
				tx += font.width(seg.text());
			}
			ty += LINE;
		}
		ty += 2;
		iconRow(g, font, "Tools ", tools, required, PAD, ty);
		iconRow(g, font, "Armour ", armour, null, PAD, ty + ICON + 10);
		pose.popMatrix();
	}

	/** Cut a line to {@code maxW} pixels, ending in an ellipsis. */
	private static List<Seg> fit(Font font, List<Seg> line, int maxW) {
		if (lineWidth(font, line) <= maxW) return line;
		List<Seg> out = new ArrayList<>();
		int used = 0, dots = font.width("\u2026");
		for (Seg seg : line) {
			int w = font.width(seg.text());
			if (used + w <= maxW - dots) {
				out.add(seg);
				used += w;
				continue;
			}
			String cut = font.plainSubstrByWidth(seg.text(), Math.max(0, maxW - dots - used));
			out.add(new Seg(cut + "\u2026", seg.color()));
			break;
		}
		return out;
	}

	private void iconRow(GuiGraphicsExtractor g, Font font, String label, List<ItemStack> items, List<Boolean> required, int x, int y) {
		g.text(font, label, x, y + 4, GREY, true);
		int ix = x + font.width("Armour ");
		for (int i = 0; i < items.size(); i++) {
			ItemStack s = items.get(i);
			if (s.isEmpty()) {
				boolean req = required != null && required.get(i);
				g.text(font, req ? "!" : "-", ix + 6, y + 4, req ? RED : GREY, true);
			} else {
				g.item(s, ix, y);
				double dur = Inv.durability(s);
				String pct = s.isDamageableItem() ? (int) Math.round(dur * 100) + "%" : "";
				int c = dur < cfg.minToolDurability ? RED : dur < 0.3 ? YELLOW : GREEN;
				g.text(font, pct, ix + (16 - font.width(pct)) / 2, y + 17, c, true);
			}
			ix += ICON + 6;
		}
	}

	/** Items that get unloaded at home: not gear, food, torches, building blocks or keep-listed. */
	private boolean isLoot(ItemStack s) {
		return !s.isEmpty() && !s.isDamageableItem() && !Inv.isGoodFood(s) && !Inv.isEmergencyFood(s) && !Inv.isTorch(s)
				&& !Inv.isThrowaway(s) && Inv.armorSlot(s) == null && !Inv.isKeepListed(s, cfg)
				&& !TreeFarmer.isSapling(s) && !s.is(Items.BONE_MEAL);
	}

	private String activity() {
		SurvivalProcess.Mode mode = process.mode();
		if (mode != SurvivalProcess.Mode.NONE) return process.displayName0().replace("Survival: ", "");
		IBaritoneProcess in = baritone.getPathingControlManager().mostRecentInControl().orElse(null);
		if (in != null && in != process && in.isActive()) return in.displayName();
		return baritone.getPathingBehavior().isPathing() ? "pathing" : "idle";
	}

	private void pathLines(List<List<Seg>> lines, LocalPlayer p) {
		IPathingBehavior pb = baritone.getPathingBehavior();
		Goal goal = pb.getGoal();
		if (goal == null) return;
		lines.add(List.of(new Seg("Goal: ", GREY), new Seg(shorten(goal.toString(), 40), WHITE)));
		IPathExecutor cur = pb.getCurrent();
		if (cur == null) return;
		IPath path = cur.getPath();
		int nodesLeft = Math.max(0, path.positions().size() - 1 - cur.getPosition());
		int dist = (int) Math.sqrt(path.getDest().distSqr(p.blockPosition()));
		List<Seg> l = new ArrayList<>(List.of(new Seg("Path: ", GREY), new Seg(dist + " blocks", WHITE),
				new Seg(" (" + nodesLeft + " moves)", GREY)));
		pb.estimatedTicksToGoal().ifPresent(t -> l.add(new Seg("  ETA " + Math.round(t / 20) + "s", YELLOW)));
		if (pb.getNext() != null || !goal.isInGoal(path.getDest())) l.add(new Seg(" +more", GREY));
		lines.add(l);
	}

	private List<Seg> toggles() {
		List<Seg> out = new ArrayList<>();
		toggle(out, "Fight", cfg.combat);
		toggle(out, "Eat", cfg.autoEat);
		toggle(out, "Home", cfg.resupply);
		toggle(out, "Torch", cfg.autoTorch);
		toggle(out, "Shield", cfg.useShield);
		toggle(out, "Farm", cfg.farm);
		toggle(out, "Build", cfg.buildStations);
		toggle(out, "Diamond", cfg.upgradeToDiamond);
		toggle(out, "Repair", cfg.repairTools);
		toggle(out, "Chests", cfg.buildChests);
		toggle(out, "Anvil", cfg.buildAnvil);
		toggle(out, "Trees", cfg.treeFarm);
		toggle(out, "Lava", cfg.lavaFuelOnly);
		toggle(out, "Natural", cfg.naturalMovement);
		return out;
	}

	private static void toggle(List<Seg> out, String name, boolean on) {
		if (!out.isEmpty()) out.add(new Seg(" ", GREY));
		out.add(new Seg((on ? "●" : "○") + name, on ? GREEN : GREY));
	}

	private static int lineWidth(Font font, List<Seg> line) {
		int w = 0;
		for (Seg s : line) w += font.width(s.text());
		return w;
	}

	private static String shorten(String s, int max) {
		return s.length() <= max ? s : s.substring(0, max - 1) + "…";
	}
}
