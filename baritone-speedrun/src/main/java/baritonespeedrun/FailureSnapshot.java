package baritonespeedrun;

import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Plain-text dump of the situation on death / stall / failure: a 7x7x7 block slice around the player, inventory,
 * held item, nearby entities and the last run notes. File only (no chat); the path goes into the run log.
 */
final class FailureSnapshot {
	private static final int R = 3;

	private FailureSnapshot() {
	}

	static void dump(IPlayerContext ctx, RunLog log, String trigger, Stage stage, String status, long igt) {
		if (log == null) return;
		try {
			LocalPlayer p = ctx.player();
			Level level = ctx.world();
			if (p == null || level == null) return;
			StringBuilder sb = new StringBuilder();
			sb.append("snapshot ").append(trigger).append(" run=").append(log.id).append(" igt=").append(RunLog.fmt(igt)).append('\n');
			sb.append("stage=").append(stage).append(" status=").append(status).append('\n');
			BlockPos feet = p.blockPosition();
			sb.append("dim=").append(level.dimension().identifier()).append(" pos=").append(World.pos(feet))
					.append(String.format(" hp=%.1f food=%d air=%d fall=%.1f", p.getHealth(), p.getFoodData().getFoodLevel(), p.getAirSupply(), p.fallDistance))
					.append(" onGround=").append(p.onGround()).append(" yaw=").append(Math.round(p.getYRot())).append('\n');
			sb.append("held=").append(describe(p.getMainHandItem())).append(" offhand=").append(describe(p.getOffhandItem())).append('\n');

			sb.append("\nblocks 7x7x7 around feet (rows = z, north up; columns = x; legend below), y from top to bottom\n");
			List<String> legend = new ArrayList<>();
			for (int dy = R; dy >= -R; dy--) {
				sb.append("y").append(dy >= 0 ? "+" : "").append(dy).append(" (").append(feet.getY() + dy).append(")\n");
				for (int dz = -R; dz <= R; dz++) {
					for (int dx = -R; dx <= R; dx++) {
						BlockPos b = feet.offset(dx, dy, dz);
						char c = dx == 0 && dy == 0 && dz == 0 ? '@' : dx == 0 && dy == 1 && dz == 0 ? '^' : symbol(level.getBlockState(b), legend);
						sb.append(c);
					}
					sb.append('\n');
				}
			}
			sb.append("legend: @ feet, ^ head, ").append(String.join(", ", legend)).append('\n');

			sb.append("\ninventory\n");
			var inv = p.getInventory();
			for (int i = 0; i < inv.getContainerSize(); i++) {
				ItemStack s = inv.getItem(i);
				if (!s.isEmpty()) sb.append("  [").append(i).append("] ").append(describe(s)).append('\n');
			}

			sb.append("\nentities within 16\n");
			ctx.entitiesStream().filter(e -> e != p && e.distanceTo(p) < 16)
					.sorted((a, b) -> Float.compare(a.distanceTo(p), b.distanceTo(p))).limit(20).forEach(e -> {
						sb.append(String.format("  %s d=%.1f at %s", BuiltInRegistries.ENTITY_TYPE.getKey(e.getType()).getPath(), e.distanceTo(p), World.pos(e.blockPosition())));
						if (e instanceof net.minecraft.world.entity.LivingEntity le) sb.append(String.format(" hp=%.0f", le.getHealth()));
						sb.append('\n');
					});

			sb.append("\nlast notes\n");
			for (String n : log.recentNotes(10)) sb.append("  ").append(n).append('\n');

			String name = "snapshot-" + log.id + "-" + trigger.replaceAll("[^A-Za-z0-9_-]", "_") + ".txt";
			Path file = RunLog.dir().resolve(name);
			Files.createDirectories(file.getParent());
			Files.writeString(file, sb.toString(), StandardCharsets.UTF_8);
			log.note(igt, "snapshot written: " + file);
		} catch (IOException | RuntimeException e) {
			BaritoneSpeedrun.LOGGER.warn("snapshot failed", e);
		}
	}

	private static String describe(ItemStack s) {
		if (s.isEmpty()) return "empty";
		return BuiltInRegistries.ITEM.getKey(s.getItem()).getPath() + " x" + s.getCount();
	}

	/** One character per block kind: fixed ones for common blocks, letters assigned on first sight otherwise. */
	private static char symbol(BlockState st, List<String> legend) {
		if (st.isAir()) return '.';
		String id = BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath();
		switch (id) {
			case "water": return '~';
			case "lava": return 'L';
			case "bedrock": if (!legend.contains("B=bedrock")) legend.add("B=bedrock"); return 'B';
			case "obsidian": return 'O';
			case "fire", "soul_fire": return 'F';
			default:
		}
		String key = id;
		for (int i = 0; i < legend.size(); i++) {
			if (legend.get(i).substring(2).equals(key)) return legend.get(i).charAt(0);
		}
		char c = (char) ('a' + Math.min(legend.size(), 25));
		legend.add(c + "=" + key);
		return c;
	}
}
