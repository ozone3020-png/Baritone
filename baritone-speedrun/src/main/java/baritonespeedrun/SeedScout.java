package baritonespeedrun;

import com.mojang.datafixers.util.Pair;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.tags.FluidTags;
import net.minecraft.tags.StructureTags;
import net.minecraft.world.entity.animal.golem.IronGolem;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.StreamSupport;

/**
 * Scores a fresh world for the 26.3 guide's route (Speedrun_Bot_26.3_Guide.md §2-§4) with the real generator.
 * Near spawn (loaded chunks): village, golems, wool beds, chests, castable lava, exposed gravel, sheep, trees.
 * Far away (exact, from the integrated server's locate functions, no travel): ruined portal, nether fortress,
 * bastion, warped forest (all measured from the nether point under spawn, where the portal goes), stronghold.
 * One row per seed in speedrun-logs/seed-scout-v2.csv; the best seeds so far in seed-scout-top.md.
 */
final class SeedScout {
	private SeedScout() {}

	static final String HEADER = "seed,score,village,golems,beds,chests,surface_lava,cave_lava,gravel,sheep,logs,"
			+ "ruined_portal,fortress,bastion,warped_forest,stronghold,world";

	static void evaluate(Minecraft mc, SpeedrunProcess proc, String world) {
		LocalPlayer p = mc.player;
		Level level = mc.level;
		World w = proc.worldHelper();
		BlockPos spawn = p.blockPosition();
		var sp = mc.getSingleplayerServer();
		long seed = sp != null ? sp.overworld().getSeed() : 0;

		// ---- near spawn: entities from the client; blocks from the server below (scanNear)
		int village = -1;
		long golems = entities(mc).filter(e -> e instanceof IronGolem).count();
		long sheep = entities(mc).filter(e -> e instanceof Sheep && e.distanceToSqr(p) < 96 * 96).count();
		int logs = w.scan(SpeedrunProcess.LOGS, 200, 3).size();
		int surfaceLavaD = -1, caveLavaD = -1, beds = 0, chestCount = 0;
		long gravel = 0;

		// ---- far away, exact, from the server's locate functions
		int shipwreck = -1, buried = -1, temple = -1, oceanRuin = -1;
		int ruined = -1, fortress = -1, bastion = -1, warped = -1, stronghold = -1;
		// village: from the bell scan above, replaced by the exact locate below when that is closer
		if (sp != null) {
			try {
				Near n = sp.submit(() -> scanNear(sp.overworld(), spawn, 8)).get(120, TimeUnit.SECONDS);
				surfaceLavaD = n.surfaceLava();
				caveLavaD = n.caveLava();
				gravel = n.gravel();
				beds = n.beds();
				chestCount = n.chests();
				village = n.bellDist(); // a bell within 128 blocks; the locate below finds farther villages
				int[] far = sp.submit(() -> locate(sp, spawn)).get(90, TimeUnit.SECONDS);
				ruined = far[0];
				fortress = far[1];
				bastion = far[2];
				warped = far[3];
				stronghold = far[4];
				if (village < 0) village = far[5];
				shipwreck = far[6];
				buried = far[7];
				temple = far[8];
				oceanRuin = far[9];
			} catch (Exception e) {
				AutoTest.log("scout: locate failed: " + e);
			}
		}

		int score = score(village, golems, beds, chestCount, surfaceLavaD, caveLavaD, gravel, sheep, logs, ruined, fortress, bastion,
				warped, stronghold);
		String row = String.join(",", String.valueOf(seed), String.valueOf(score), String.valueOf(village), String.valueOf(golems),
				String.valueOf(beds), String.valueOf(chestCount), String.valueOf(surfaceLavaD), String.valueOf(caveLavaD), String.valueOf(gravel),
				String.valueOf(sheep), String.valueOf(logs), String.valueOf(ruined), String.valueOf(fortress), String.valueOf(bastion),
				String.valueOf(warped), String.valueOf(stronghold), world);
		try {
			Path f = RunLog.dir().resolve("seed-scout-v2.csv");
			Files.createDirectories(f.getParent());
			if (!Files.exists(f)) Files.writeString(f, HEADER + "\n");
			Files.writeString(f, row + "\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
			writeTop(f);
		} catch (Exception e) {
			BaritoneSpeedrun.LOGGER.warn("seed-scout write failed", e);
		}
		AutoTest.log("scout openings " + seed + ": village " + village + ", golems " + golems + ", beds " + beds + ", chests(near) " + chestCount + ", shipwreck " + shipwreck
				+ ", buried_treasure " + buried + ", desert_temple " + temple + ", ocean_ruin " + oceanRuin + ", ruined_portal " + ruined
				+ ", surface_lava " + surfaceLavaD + ", cave_lava " + caveLavaD + ", gravel " + gravel);
		AutoTest.log("scout seed " + seed + ": score " + score + " (village " + village + ", golems " + golems + ", beds " + beds
				+ ", surface lava " + surfaceLavaD + ", cave lava " + caveLavaD + ", gravel " + gravel + ", fortress " + fortress + ", bastion " + bastion
				+ ", warped " + warped + ", stronghold " + stronghold + ")");
	}

	/** Near-spawn features from the server's own chunks (generated if needed): the same answer every time. */
	record Near(int surfaceLava, int caveLava, int gravel, int beds, int chests, int bellDist) {}

	/**
	 * Server thread. The client-side scan depended on which chunks had loaded after 15 s: the practice seed's surface
	 * pool 60 blocks from spawn read as missing, and one seed gave lava 93 then none (seen live).
	 */
	static Near scanNear(ServerLevel ow, BlockPos spawn, int radiusChunks) {
		int scx = spawn.getX() >> 4, scz = spawn.getZ() >> 4;
		List<BlockPos> lava = new ArrayList<>();
		int gravel = 0, bedBlocks = 0, chests = 0, bellDist = -1;
		for (int cx = scx - radiusChunks; cx <= scx + radiusChunks; cx++) {
			for (int cz = scz - radiusChunks; cz <= scz + radiusChunks; cz++) {
				var chunk = ow.getChunk(cx, cz);
				var sections = chunk.getSections();
				for (int i = 0; i < sections.length; i++) {
					var sec = sections[i];
					if (sec.hasOnlyAir()) continue;
					int sy = chunk.getSectionYFromSectionIndex(i) << 4;
					if (sy + 16 < spawn.getY() - 40 || sy > spawn.getY() + 40) continue; // near spawn height only
					boolean hasLava = sec.getStates().maybeHas(st -> st.is(Blocks.LAVA));
					boolean hasGravel = sec.getStates().maybeHas(st -> st.is(Blocks.GRAVEL));
					boolean hasOther = sec.getStates().maybeHas(st -> st.is(BlockTags.BEDS) || st.is(Blocks.CHEST) || st.is(Blocks.BARREL) || st.is(Blocks.BELL));
					if (!hasLava && !hasGravel && !hasOther) continue;
					for (int x = 0; x < 16; x++) for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) {
						var st = sec.getBlockState(x, y, z);
						BlockPos b = new BlockPos((cx << 4) + x, sy + y, (cz << 4) + z);
						if (hasLava && st.is(Blocks.LAVA) && st.getFluidState().isSource()) lava.add(b);
						else if (hasGravel && st.is(Blocks.GRAVEL) && Math.abs(b.getY() - spawn.getY()) <= 12 && ow.getBlockState(b.above()).isAir()) gravel++;
						else if (hasOther) {
							if (st.is(BlockTags.BEDS)) bedBlocks++;
							else if (st.is(Blocks.CHEST) || st.is(Blocks.BARREL)) chests++;
							else if (st.is(Blocks.BELL) && (bellDist < 0 || dist(b, spawn) < bellDist)) bellDist = dist(b, spawn);
						}
					}
				}
			}
		}
		lava.sort(Comparator.comparingDouble(b -> b.distSqr(spawn)));
		int surface = -1, cave = -1;
		java.util.Set<Long> checked = new java.util.HashSet<>();
		for (BlockPos l : lava) {
			if (surface >= 0) break;
			if (!ow.getBlockState(l.above()).isAir()) continue;
			// "Surface" = what the bot can walk to and cast at: open sky, or an open-topped pool near spawn height
			// (the practice seed's pool is under cover at -4 y and the bot casts there every run).
			boolean sky = ow.canSeeSky(l.above()) || Math.abs(l.getY() - spawn.getY()) <= 10;
			if (!sky && cave >= 0) continue;
			if (!checked.add(BlockPos.asLong(l.getX() >> 3, l.getY() >> 3, l.getZ() >> 3))) continue;
			int n = 0;
			for (BlockPos b : BlockPos.betweenClosed(l.offset(-10, -4, -10), l.offset(10, 4, 10))) {
				var f = ow.getFluidState(b);
				if (f.isSource() && f.is(FluidTags.LAVA)) n++;
			}
			if (n < 12) continue;
			if (sky) surface = dist(l, spawn);
			else cave = dist(l, spawn);
		}
		return new Near(surface, cave, gravel, bedBlocks / 2, chests, bellDist);
	}

	/** Runs on the server thread. Nether distances are from the nether point under spawn (where the portal goes). */
	private static int[] locate(net.minecraft.server.MinecraftServer sp, BlockPos spawn) {
		ServerLevel ow = sp.overworld();
		ServerLevel nether = sp.getLevel(Level.NETHER);
		int[] out = {-1, -1, -1, -1, -1, -1, -1, -1, -1, -1};
		// Villages by locate too: the bell scan only saw loaded chunks and missed every village (11 seeds, seen live).
		out[5] = flat(ow.findNearestMapStructure(StructureTags.VILLAGE, spawn, 8, false), spawn, 400);
		{ // opening structures within 16 chunks (256 blocks): shipwreck, buried treasure, desert temple, ocean ruin
			var oreg = ow.registryAccess().lookupOrThrow(Registries.STRUCTURE);
			out[6] = flat(ow.findNearestMapStructure(HolderSet.direct(oreg.getOrThrow(BuiltinStructures.SHIPWRECK), oreg.getOrThrow(BuiltinStructures.SHIPWRECK_BEACHED)), spawn, 16, false), spawn, 400);
			out[7] = flat(ow.findNearestMapStructure(HolderSet.direct(oreg.getOrThrow(BuiltinStructures.BURIED_TREASURE)), spawn, 16, false), spawn, 400);
			out[8] = flat(ow.findNearestMapStructure(HolderSet.direct(oreg.getOrThrow(BuiltinStructures.DESERT_PYRAMID)), spawn, 16, false), spawn, 400);
			out[9] = flat(ow.findNearestMapStructure(HolderSet.direct(oreg.getOrThrow(BuiltinStructures.OCEAN_RUIN_COLD), oreg.getOrThrow(BuiltinStructures.OCEAN_RUIN_WARM)), spawn, 16, false), spawn, 400);
		}
		BlockPos rp = ow.findNearestMapStructure(StructureTags.RUINED_PORTAL, spawn, 8, false);
		out[0] = flat(rp, spawn, 400);
		BlockPos sh = ow.findNearestMapStructure(StructureTags.EYE_OF_ENDER_LOCATED, spawn, 100, false);
		out[4] = flat(sh, spawn, 100000);
		if (nether != null) {
			BlockPos origin = new BlockPos(spawn.getX() / 8, 64, spawn.getZ() / 8);
			var reg = nether.registryAccess().lookupOrThrow(Registries.STRUCTURE);
			BlockPos f = nether.findNearestMapStructure(HolderSet.direct(reg.getOrThrow(BuiltinStructures.FORTRESS)), origin, 16, false);
			out[1] = flat(f, origin, 600);
			AutoTest.log("scout: nether fortress at " + World.pos(f) + ", nether origin " + World.pos(origin)); // for test kits
			BlockPos b = nether.findNearestMapStructure(HolderSet.direct(reg.getOrThrow(BuiltinStructures.BASTION_REMNANT)), origin, 16, false);
			out[2] = flat(b, origin, 600);
			AutoTest.log("scout: bastion at " + World.pos(b));
			Pair<BlockPos, ?> wf = nether.findClosestBiome3d(h -> h.is(Biomes.WARPED_FOREST), origin, 400, 16, 32);
			out[3] = wf == null ? -1 : flat(wf.getFirst(), origin, 400);
		}
		return out;
	}

	/**
	 * Weights follow the guide's bottlenecks: a castable lava pool and a village (iron, beds, food) make the overworld;
	 * a close fortress plus a warped forest (pearls are the 26.3 bottleneck) make the nether; a close stronghold
	 * shortens blind travel. Missing = -1 = no points.
	 */
	static int score(int village, long golems, int beds, int chests, int surfaceLava, int caveLava, long gravel, long sheep,
			int logs, int ruined, int fortress, int bastion, int warped, int stronghold) {
		double s = 0;
		s += near(village, 200) * 25 + Math.min(golems, 2) * 8 + Math.min(beds, 7) * 2 + Math.min(chests, 5);
		s += surfaceLava >= 0 ? near(surfaceLava, 200) * 25 : caveLava >= 0 ? near(caveLava, 200) * 10 : 0;
		s += Math.min(gravel, 5) * 2 + Math.min(sheep, 4) + (logs > 20 ? 4 : 0);
		s += near(ruined, 200) * 4;
		s += near(fortress, 250) * 20 + near(bastion, 250) * 6 + near(warped, 250) * 12;
		if (stronghold >= 0) s += Math.max(0, Math.min(1, (2816.0 - stronghold) / 1536)) * 8;
		return (int) Math.round(s);
	}

	/** 1 at 0 blocks, 0 at {@code far} or missing. */
	private static double near(int d, int far) {
		return d < 0 ? 0 : Math.max(0, 1 - d / (double) far);
	}

	/** Best seeds so far, for picking a practice seed (grind.sh reads the first one when asked). */
	private static void writeTop(Path csv) throws Exception {
		List<String[]> rows = new ArrayList<>();
		for (String l : Files.readAllLines(csv)) {
			if (l.startsWith("seed")) continue;
			String[] c = l.split(",");
			if (c.length >= 17) rows.add(c);
		}
		rows.sort(Comparator.comparingInt((String[] c) -> Integer.parseInt(c[1])).reversed());
		StringBuilder sb = new StringBuilder("# Best scouted seeds (" + rows.size() + " scouted)\n\nDistances in blocks; nether ones from the "
				+ "nether point under spawn; -1 = none found.\n\n| seed | score | village | golems | beds | surface lava | gravel | "
				+ "fortress | bastion | warped | stronghold |\n|---|---|---|---|---|---|---|---|---|---|---|\n");
		for (String[] c : rows.subList(0, Math.min(15, rows.size()))) {
			sb.append("| ").append(String.join(" | ", c[0], c[1], c[2], c[3], c[4], c[6], c[8], c[12], c[13], c[14], c[15])).append(" |\n");
		}
		Files.writeString(csv.resolveSibling("seed-scout-top.md"), sb.toString(), StandardCharsets.UTF_8);
	}

	private static java.util.stream.Stream<net.minecraft.world.entity.Entity> entities(Minecraft mc) {
		return mc.level.entitiesForRendering() == null ? java.util.stream.Stream.empty()
				: StreamSupport.stream(mc.level.entitiesForRendering().spliterator(), false);
	}

	private static boolean noSpawner(Level level, BlockPos c) {
		for (BlockPos b : BlockPos.betweenClosed(c.offset(-7, -4, -7), c.offset(7, 4, 7))) if (level.getBlockState(b).is(Blocks.SPAWNER)) return false;
		return true;
	}

	private static int flat(BlockPos a, BlockPos b, int max) {
		if (a == null) return -1;
		int d = (int) Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
		return d > max ? -1 : d;
	}

	private static int dist(BlockPos a, BlockPos b) {
		return (int) Math.sqrt(a.distSqr(b));
	}

	private static String d(BlockPos a, BlockPos b) {
		return a == null ? "-1" : String.valueOf(dist(a, b));
	}
}
