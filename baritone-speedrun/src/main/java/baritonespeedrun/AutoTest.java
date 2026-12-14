package baritonespeedrun;

import com.google.gson.Gson;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.LevelSettings;
import net.minecraft.world.level.WorldDataConfiguration;
import net.minecraft.world.level.levelgen.WorldOptions;
import net.minecraft.world.level.levelgen.presets.WorldPresets;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Unattended test runs. If {@code <game dir>/speedrun-autotest.json} exists at startup, the mod creates a fresh
 * survival world from the title screen, starts a run once the world is loaded, leaves when the run ends and
 * repeats; it quits the game when done. Progress goes to speedrun-logs/autotest.log. Example file:
 * <pre>{"runs": 3, "startStage": "", "seed": "", "quitWhenDone": true, "maxRunSec": 900}</pre>
 */
final class AutoTest {
	static final class Spec {
		int runs = 1;
		String startStage = "";
		/** Curriculum: end each run once this stage is done (train stage by stage from the start, user's method). */
		String stopAfter = "";
		String seed = "";
		boolean quitWhenDone = true;
		int maxRunSec = 900;
		/** Commands run on join (e.g. "give @s bucket 2") to test a later stage; enables cheats for that world. */
		java.util.List<String> commands = new java.util.ArrayList<>();
		/** Scout mode: score this many random seeds by what's near spawn (no runs), see seed-scout.csv. */
		int scout = 0;
		/** One seed per run/scout, in order (overrides {@code seed}). */
		java.util.List<String> seeds = new java.util.ArrayList<>();
	}

	private enum Phase { IDLE, JOINING, RUNNING, LEAVING }

	private final Spec spec;
	private Phase phase = Phase.IDLE;
	private int done, ticks;
	private boolean kitSent;
	private String world;

	private AutoTest(Spec spec) {
		this.spec = spec;
	}

	static Path file() {
		return FabricLoader.getInstance().getGameDir().resolve("speedrun-autotest.json");
	}

	/** Start {@code runs} back-to-back fresh-world runs from inside a world (#speedrun grind). */
	static AutoTest grind(Minecraft mc, int runs) {
		Spec s = new Spec();
		s.runs = runs;
		s.quitWhenDone = false;
		s.maxRunSec = 3600;
		AutoTest t = new AutoTest(s);
		log("grind: " + runs + " fresh-world run(s)");
		if (mc.level != null) {
			mc.disconnectWithSavingScreen();
			mc.gui.setScreen(new TitleScreen());
		}
		t.phase = Phase.LEAVING;
		return t;
	}

	boolean finished() {
		return done >= spec.runs && phase == Phase.IDLE;
	}

	static AutoTest load() {
		Path f = file();
		if (!Files.exists(f)) return null;
		try {
			Spec s = new Gson().fromJson(Files.readString(f), Spec.class);
			if (s == null) s = new Spec();
			log("autotest armed: " + s.runs + " run(s), stage=" + (s.startStage.isEmpty() ? "WOOD" : s.startStage)
					+ ", seed=" + (s.seed.isEmpty() ? "random" : s.seed) + ", maxRunSec=" + s.maxRunSec);
			return new AutoTest(s);
		} catch (Exception e) {
			BaritoneSpeedrun.LOGGER.error("Bad {}", f, e);
			return null;
		}
	}

	void tick(Minecraft mc, SpeedrunProcess proc) {
		mc.options.pauseOnLostFocus = false; // the game must keep running unfocused
		ticks++;
		switch (phase) {
			case IDLE -> {
				if (mc.level != null || !(mc.gui.screen() instanceof TitleScreen) || ticks < 40) return;
				if (done >= Math.max(spec.runs, spec.scout)) {
					log("all " + done + " run(s) finished");
					if (spec.runs > 0 && proc != null) {
						try {
							Report.build(proc.cfg); // keep report.md current for unattended grinding
						} catch (Exception e) {
							log("report failed: " + e);
						}
					}
					if (spec.quitWhenDone) mc.stop();
					else return;
					phase = Phase.LEAVING;
					done = Integer.MAX_VALUE / 2;
					return;
				}
				leftovers.removeIf(AutoTest::deleteTree);
				world = "sr-autotest-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("MMdd-HHmmss"));
				String seedText = spec.seeds != null && done < spec.seeds.size() ? spec.seeds.get(done) : spec.seed;
				long seed = seedText.isEmpty() ? WorldOptions.randomSeed() : WorldOptions.parseSeed(seedText).orElse(WorldOptions.randomSeed());
				boolean cheats = spec.commands != null && !spec.commands.isEmpty();
				LevelSettings settings = new LevelSettings(world, GameType.SURVIVAL,
						new LevelSettings.DifficultySettings(Difficulty.NORMAL, false, false), cheats, WorldDataConfiguration.DEFAULT);
				log("run " + (done + 1) + "/" + spec.runs + ": creating world " + world + " seed " + seed);
				mc.createWorldOpenFlows().createFreshLevel(world, settings, new WorldOptions(seed, true, false),
						WorldPresets::createNormalWorldDimensions, new TitleScreen());
				phase = Phase.JOINING;
				kitSent = false;
				ticks = 0;
			}
			case JOINING -> {
				if (mc.player == null || mc.level == null || proc == null) {
					if (ticks > 20 * 180) {
						log("world never loaded; back to title");
						phase = Phase.IDLE;
						ticks = 0;
					}
					return;
				}
				if (ticks >= 60 && !kitSent && spec.commands != null) { // not "== 60": a slow load skipped the kit (out of eyes at 0:00)
					kitSent = true;
					for (String c : spec.commands) {
						if (c.startsWith("@near_stronghold")) c = nearStronghold(mc, c);
							else if (c.startsWith("@nether")) c = netherTp(mc, c);
						if (c != null) mc.player.connection.sendCommand(c.startsWith("/") ? c.substring(1) : c);
					}
					if (!spec.commands.isEmpty()) log("test kit: " + String.join("; ", spec.commands));
				}
				if (spec.scout > 0) {
					if (ticks < 20 * 15) return; // let the render distance load
					SeedScout.evaluate(mc, proc, world);
					done++;
					mc.disconnectWithSavingScreen();
					mc.gui.setScreen(new TitleScreen());
					phase = Phase.LEAVING;
					ticks = 0;
					return;
				}
				if (ticks < 100) return; // let spawn chunks arrive
				Stage from = spec.startStage.isEmpty() ? null : Stage.parse(spec.startStage);
				proc.start(from);
				log("run started (" + proc.log.id + ")");
				phase = Phase.RUNNING;
				ticks = 0;
			}
			case RUNNING -> {
				if (proc.running() && proc.igt() > spec.maxRunSec * 20L) proc.stop("autotest time limit " + spec.maxRunSec + "s");
				Stage until = spec.stopAfter.isEmpty() ? null : Stage.parse(spec.stopAfter);
				if (proc.running() && until != null && proc.stage().ordinal() > until.ordinal()) {
					proc.stop("curriculum: " + until + " done");
				}
				if (proc.running()) return;
				done++;
				RunLog l = proc.log;
				log("run " + done + " ended: " + l.outcome + " at " + l.endStage + (l.endReason == null ? "" : " (" + l.endReason + ")")
						+ " after " + RunLog.fmt(proc.igt()) + "; " + Calibrator.lastSummary);
				mc.disconnectWithSavingScreen();
				mc.gui.setScreen(new TitleScreen());
				phase = Phase.LEAVING;
				ticks = 0;
			}
			case LEAVING -> {
				if (mc.level == null && ticks > 20 && spec.scout > 0 && world != null && ticks < 400) {
					// Scouted worlds are only scored once: delete them so hundreds of seeds don't fill the disk.
					Path dir = mc.gameDirectory.toPath().resolve("saves").resolve(world);
					if (ticks % 40 == 0 && Files.exists(dir)) { // retried: the save may still be finishing
						try (var walk = Files.walk(dir)) {
							walk.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
						} catch (Exception ignored) {
						}
					}
					if (Files.exists(dir) && ticks < 380) return;
					if (Files.exists(dir)) leftovers.add(dir); // Baritone writes its cache after unload: retry later
					world = null;
				}
				if (mc.level == null && ticks > 20) {
					if (!(mc.gui.screen() instanceof TitleScreen)) mc.gui.setScreen(new TitleScreen());
					phase = Phase.IDLE;
					ticks = 0;
				}
			}
		}
	}

	private final java.util.List<Path> leftovers = new java.util.ArrayList<>();

	/** Delete a folder; true once it is gone. */
	private static boolean deleteTree(Path dir) {
		if (!Files.exists(dir)) return true;
		try (var walk = Files.walk(dir)) {
			walk.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
		} catch (Exception ignored) {
		}
		return !Files.exists(dir);
	}

	/**
	 * Test-setup pseudo command "@near_stronghold [dist]": a tp command to dry land ~dist blocks (default 200) from the
	 * nearest stronghold, chosen on the integrated server. Setup only; the run itself does not know where it is.
	 */
	private static String nearStronghold(Minecraft mc, String cmd) {
		String[] parts = cmd.trim().split("\\s+");
		int dist = parts.length > 1 ? Integer.parseInt(parts[1]) : 200;
		var sp = mc.getSingleplayerServer();
		if (sp == null) return null;
		var from = mc.player.blockPosition();
		try {
			return sp.submit(() -> {
				var ow = sp.overworld();
				var sh = ow.findNearestMapStructure(net.minecraft.tags.StructureTags.EYE_OF_ENDER_LOCATED, from, 100, false);
				if (sh == null) return (String) null;
				double base = Math.atan2(from.getZ() - sh.getZ(), from.getX() - sh.getX());
				String best = null;
				for (int k = 0; k < 16 && best == null; k++) {
					double a = base + Math.toRadians(22.5 * ((k % 2 == 0 ? 1 : -1) * ((k + 1) / 2)));
					int x = sh.getX() + (int) Math.round(Math.cos(a) * dist), z = sh.getZ() + (int) Math.round(Math.sin(a) * dist);
					ow.getChunk(x >> 4, z >> 4);
					int y = ow.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z);
					if (y > 62 && ow.getFluidState(new net.minecraft.core.BlockPos(x, y - 1, z)).isEmpty()) best = "tp @s " + x + " " + (y + 1) + " " + z;
				}
				log("kit: stronghold at " + sh.getX() + "," + sh.getZ() + "; start " + best);
				return best;
			}).get(60, java.util.concurrent.TimeUnit.SECONDS);
		} catch (Exception e) {
			log("kit: @near_stronghold failed: " + e);
			return null;
		}
	}

	/**
	 * Test-setup pseudo command "@nether fortress|bastion|warped [dist]": teleports into the Nether to a standable spot about
	 * dist (default 30) blocks from the nearest such feature (searched from the overworld spawn / 8). Setup only.
	 */
	private static String netherTp(Minecraft mc, String cmd) {
		String[] parts = cmd.trim().split("\\s+");
		String kind = parts.length > 1 ? parts[1] : "fortress";
		final int dist = kind.equals("warped") ? 0 : parts.length > 2 ? Integer.parseInt(parts[2]) : 30;
		var sp = mc.getSingleplayerServer();
		if (sp == null) return null;
		var from = mc.player.blockPosition();
		try {
			return sp.submit(() -> {
				var nether = sp.getLevel(net.minecraft.world.level.Level.NETHER);
				if (nether == null) return (String) null;
				var origin = new net.minecraft.core.BlockPos(from.getX() / 8, 64, from.getZ() / 8);
				net.minecraft.core.BlockPos at;
				if (kind.equals("warped")) {
					var wf = nether.findClosestBiome3d(h -> h.is(net.minecraft.world.level.biome.Biomes.WARPED_FOREST), origin, 600, 16, 32);
					at = wf == null ? null : wf.getFirst();
				} else {
					var reg = nether.registryAccess().lookupOrThrow(net.minecraft.core.registries.Registries.STRUCTURE);
					var key = kind.equals("bastion") ? net.minecraft.world.level.levelgen.structure.BuiltinStructures.BASTION_REMNANT
							: net.minecraft.world.level.levelgen.structure.BuiltinStructures.FORTRESS;
					at = nether.findNearestMapStructure(net.minecraft.core.HolderSet.direct(reg.getOrThrow(key)), origin, 16, false);
				}
				if (at == null) {
					log("kit: no nether " + kind + " found");
					return null;
				}
				String best = null;
				for (int r = dist; r <= dist + 24 && best == null; r += 3) {
					for (int k = 0; k < 16 && best == null; k++) {
						double a = Math.toRadians(22.5 * k);
						int x = at.getX() + (int) Math.round(Math.cos(a) * r), z = at.getZ() + (int) Math.round(Math.sin(a) * r);
						nether.getChunk(x >> 4, z >> 4);
						for (int y = 100; y > 33 && best == null; y--) {
							var b = new net.minecraft.core.BlockPos(x, y, z);
							var floor = nether.getBlockState(b.below());
							boolean air = nether.getBlockState(b).isAir() && nether.getBlockState(b.above()).isAir() && nether.getBlockState(b.above(2)).isAir();
							boolean dry = java.util.stream.StreamSupport.stream(net.minecraft.core.BlockPos.betweenClosed(b.offset(-2, -1, -2), b.offset(4, 3, 4)).spliterator(), false)
									.noneMatch(q -> nether.getFluidState(q).is(net.minecraft.tags.FluidTags.LAVA));
							if (air && dry && floor.isFaceSturdy(nether, b.below(), net.minecraft.core.Direction.UP) && !floor.is(net.minecraft.world.level.block.Blocks.BEDROCK)
									&& !floor.is(net.minecraft.world.level.block.Blocks.MAGMA_BLOCK) && !floor.is(net.minecraft.world.level.block.Blocks.SOUL_SAND))
								best = "execute in minecraft:the_nether run tp @s " + x + " " + y + " " + z;
						}
					}
				}
				log("kit: nether " + kind + " at " + at.getX() + "," + at.getY() + "," + at.getZ() + "; start " + best);
				return best;
			}).get(90, java.util.concurrent.TimeUnit.SECONDS);
		} catch (Exception e) {
			log("kit: @nether failed: " + e);
			return null;
		}
	}

	static void log(String msg) {
		BaritoneSpeedrun.LOGGER.info("[autotest] {}", msg);
		try {
			Files.createDirectories(RunLog.dir());
			Files.writeString(RunLog.dir().resolve("autotest.log"),
					LocalDateTime.now().format(DateTimeFormatter.ISO_LOCAL_TIME) + " " + msg + "\n", StandardCharsets.UTF_8,
					StandardOpenOption.CREATE, StandardOpenOption.APPEND);
		} catch (Exception ignored) {
		}
	}
}
