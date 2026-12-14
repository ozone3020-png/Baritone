package baritonesurvival;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Plain-text trip log for diagnosing sorting and resupply decisions:
 * {@code <game dir>/baritone-survival-logs/trips-YYYY-MM-DD.log}, one file per day, appended.
 */
final class Trace {
	private Trace() {}

	static SurvivalConfig cfg;
	private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");
	private static BufferedWriter out;
	private static LocalDate day;

	static Path dir() {
		return FabricLoader.getInstance().getGameDir().resolve("baritone-survival-logs");
	}

	static synchronized void log(String tag, String msg) {
		if (cfg == null || !cfg.tripLog) return;
		try {
			LocalDate today = LocalDate.now();
			if (out == null || !today.equals(day)) {
				if (out != null) out.close();
				Files.createDirectories(dir());
				out = Files.newBufferedWriter(dir().resolve("trips-" + today + ".log"), StandardCharsets.UTF_8,
						StandardOpenOption.CREATE, StandardOpenOption.APPEND);
				day = today;
			}
			out.write(LocalTime.now().format(TIME) + " " + String.format("%-7s", tag) + " " + msg);
			out.newLine();
			out.flush();
		} catch (IOException e) {
			BaritoneSurvival.LOGGER.warn("Trip log write failed", e);
			cfg.tripLog = false;
		}
	}

	static String id(Item item) {
		return BuiltInRegistries.ITEM.getKey(item).getPath();
	}

	static String stack(ItemStack s) {
		return s.isEmpty() ? "-" : id(s.getItem()) + "x" + s.getCount();
	}

	static String pos(BlockPos p) {
		return p == null ? "none" : p.getX() + "," + p.getY() + "," + p.getZ();
	}

	static String counts(Map<Item, Integer> counts) {
		return counts.entrySet().stream().sorted(Map.Entry.<Item, Integer>comparingByValue().reversed())
				.map(e -> id(e.getKey()) + "x" + e.getValue() + "[" + ItemCategory.of(e.getKey()) + "]")
				.collect(Collectors.joining(", "));
	}
}
