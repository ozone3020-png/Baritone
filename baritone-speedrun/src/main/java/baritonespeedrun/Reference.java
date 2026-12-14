package baritonespeedrun;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Reference split paces (seconds from run start) the bot is measured against.
 *
 * <ul>
 * <li>{@code mcsr_gold} / {@code mcsr_gold_fast}: median / 25th percentile of Gold-rank (900-1199 Elo) MCSR
 * Ranked winners, from {@code mcsr_paces.json}, built by {@code tools/mcsr_gold_pace.py} from
 * api.mcsrranked.com. This is the bot's target.</li>
 * <li>{@code wr_2021_analysis}: published analysis of the 2021 1.16 RSG record (nether 3:59, bastion 4:44,
 * fortress 7:08, 11:01 final); later splits interpolated.</li>
 * </ul>
 * Override or add paces via customPaces in the config.
 */
final class Reference {
	private Reference() {}

	static final String DEFAULT_PACE = "mcsr_gold";

	/** Split order used for reports and the HUD. */
	static final List<String> SPLITS = List.of("stone_tools", "iron", "bucket", "nether_enter", "bastion", "fortress", "first_rod",
			"rods", "pearls", "overworld_return", "stronghold", "end_enter", "dragon", "credits");

	static final Map<String, Map<String, Integer>> PACES = new LinkedHashMap<>();
	/** Where the bundled MCSR data came from (shown in reports). */
	static String mcsrSource = "not bundled";

	static {
		try (InputStream in = Reference.class.getResourceAsStream("/mcsr_paces.json")) {
			if (in != null) {
				JsonObject root = JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
				JsonObject paces = root.getAsJsonObject("paces");
				for (String name : paces.keySet()) {
					Map<String, Integer> m = new LinkedHashMap<>();
					JsonObject o = paces.getAsJsonObject(name);
					for (String k : o.keySet()) m.put(k, o.get(k).getAsInt());
					PACES.put(name, m);
				}
				mcsrSource = root.get("source").getAsString() + ", " + root.get("rank").getAsString() + " "
						+ root.get("elo") + " Elo, " + root.get("matches").getAsInt() + " matches, fetched "
						+ root.get("fetched").getAsString();
			}
		} catch (Exception e) {
			BaritoneSpeedrun.LOGGER.warn("Couldn't read bundled MCSR paces", e);
		}
		PACES.put("wr_2021_analysis", splits(
				"stone_tools", 45, "iron", 120, "nether_enter", 239, "pearls", 400, "fortress", 428, "rods", 480,
				"overworld_return", 540, "stronghold", 600, "end_enter", 610, "dragon", 661));
	}

	// ---- movement data (blocks per second, flat ground) ----
	static final double WALK_SPEED = 4.317;
	static final double SPRINT_SPEED = 5.612;
	/** Sprint-jumping is the runners' default overland travel. */
	static final double SPRINT_JUMP_SPEED = 7.127;

	static Map<String, Integer> pace(SpeedrunConfig cfg, String name) {
		Map<String, Integer> custom = cfg.customPaces.get(name);
		Map<String, Integer> base = PACES.get(name);
		if (base == null) return custom;
		if (custom == null) return base;
		Map<String, Integer> merged = new LinkedHashMap<>(base);
		merged.putAll(custom);
		return merged;
	}

	static List<String> paceNames(SpeedrunConfig cfg) {
		List<String> names = new ArrayList<>(PACES.keySet());
		for (String n : cfg.customPaces.keySet()) if (!names.contains(n)) names.add(n);
		return names;
	}

	private static Map<String, Integer> splits(Object... kv) {
		Map<String, Integer> m = new LinkedHashMap<>();
		for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], (Integer) kv[i + 1]);
		return m;
	}
}
