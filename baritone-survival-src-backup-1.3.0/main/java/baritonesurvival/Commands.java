package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;

import java.util.List;
import java.util.stream.Stream;

/** Baritone chat commands: #survival and #home. */
final class Commands {
	private Commands() {}

	static final class SurvivalCommand extends Command {
		private final SurvivalConfig cfg;
		private final SurvivalProcess process;

		SurvivalCommand(IBaritone baritone, SurvivalConfig cfg, SurvivalProcess process) {
			super(baritone, "survival", "sv");
			this.cfg = cfg;
			this.process = process;
		}

		@Override
		public void execute(String label, IArgConsumer args) {
			if (!args.hasAny()) {
				status();
				return;
			}
			String what = args.getString().toLowerCase();
			if (what.equals("tools")) {
				List<String> tools = new java.util.ArrayList<>();
				while (args.hasAny()) {
					String t = args.getString().toLowerCase();
					if (Inv.ToolType.parse(t) == null) {
						logDirect("Unknown tool " + t + ". Use pickaxe, axe, shovel, sword");
						return;
					}
					tools.add(t);
				}
				if (!tools.isEmpty()) {
					cfg.requiredTools = tools;
					cfg.save();
				}
				logDirect("required tools=" + cfg.requiredTools);
				return;
			}
			if (!args.hasAny()) {
				logDirect("Usage: #survival <combat|eat|resupply|respawn|players|torch|shield|storage> <on|off>");
				return;
			}
			boolean on = switch (args.getString().toLowerCase()) {
				case "on", "true", "1" -> true;
				default -> false;
			};
			switch (what) {
				case "combat" -> cfg.combat = on;
				case "eat" -> cfg.autoEat = on;
				case "resupply" -> cfg.resupply = on;
				case "respawn" -> cfg.autoRespawn = on;
				case "players" -> cfg.attackPlayers = on;
				case "torch" -> cfg.autoTorch = on;
				case "shield" -> cfg.useShield = on;
				case "storage" -> cfg.useStorageChests = on;
				default -> {
					logDirect("Unknown option " + what);
					return;
				}
			}
			cfg.save();
			logDirect(what + " " + (on ? "on" : "off"));
		}

		private void status() {
			SurvivalConfig.Home h = cfg.home();
			logDirect("combat=" + cfg.combat + " eat=" + cfg.autoEat + " resupply=" + cfg.resupply
					+ " respawn=" + cfg.autoRespawn + " players=" + cfg.attackPlayers + " torch=" + cfg.autoTorch + " shield=" + cfg.useShield + " storage=" + cfg.useStorageChests);
			logDirect("required tools=" + cfg.requiredTools + " storage chests known=" + process.resupply.knownStorage());
			logDirect("home=" + (h == null ? "not set" : h.pos().toShortString() + " in " + h.dimension));
			logDirect(process.displayName0());
		}

		@Override
		public Stream<String> tabComplete(String label, IArgConsumer args) {
			if (args.hasExactlyOne()) return Stream.of("combat", "eat", "resupply", "respawn", "players", "torch", "shield", "storage", "tools");
			if (args.hasAtMost(1)) return Stream.empty();
			if (args.peekString().equalsIgnoreCase("tools")) return Stream.of("pickaxe", "axe", "shovel", "sword");
			if (args.hasExactly(2)) return Stream.of("on", "off");
			return Stream.empty();
		}

		@Override
		public String getShortDesc() {
			return "Toggle auto combat, auto eat and home resupply";
		}

		@Override
		public List<String> getLongDesc() {
			return List.of(
					"Survival addon: fights hostile mobs, eats, and restocks from a home chest.",
					"",
					"Usage:",
					"> survival - show status",
					"> survival <combat|eat|resupply|respawn|players|torch|shield|storage> <on|off>",
					"> survival tools <pickaxe|axe|shovel|sword>... - set the tools the bot must carry",
					"Other values live in config/baritone-survival.json");
		}
	}

	static final class HomeCommand extends Command {
		private final SurvivalConfig cfg;
		private final SurvivalProcess process;

		HomeCommand(IBaritone baritone, SurvivalConfig cfg, SurvivalProcess process) {
			super(baritone, "home");
			this.cfg = cfg;
			this.process = process;
		}

		@Override
		public void execute(String label, IArgConsumer args) {
			String sub = args.hasAny() ? args.getString().toLowerCase() : "";
			switch (sub) {
				case "set" -> set(args);
				case "clear" -> {
					cfg.setHome(null);
					logDirect("Home cleared");
				}
				case "go" -> {
					if (cfg.home() == null) logDirect("No home set");
					else {
						process.resupply.requestNext();
						logDirect("Will go home on the next tick");
					}
				}
				default -> {
					SurvivalConfig.Home h = cfg.home();
					logDirect(h == null ? "No home set. Look at a chest and run #home set"
							: "Home chest at " + h.pos().toShortString() + " in " + h.dimension);
				}
			}
		}

		private void set(IArgConsumer args) {
			LocalPlayer p = ctx.player();
			Level level = ctx.world();
			BlockPos pos = null;
			if (args.hasExactly(3)) {
				pos = new BlockPos(args.getAs(Integer.class), args.getAs(Integer.class), args.getAs(Integer.class));
			} else {
				HitResult hit = ctx.minecraft().hitResult;
				if (hit instanceof BlockHitResult bhr && hit.getType() == HitResult.Type.BLOCK && isContainer(level, bhr.getBlockPos())) {
					pos = bhr.getBlockPos();
				} else {
					double best = Double.MAX_VALUE;
					for (BlockPos c : BlockPos.betweenClosed(p.blockPosition().offset(-5, -3, -5), p.blockPosition().offset(5, 3, 5))) {
						double d = c.distSqr(p.blockPosition());
						if (d < best && isContainer(level, c)) {
							best = d;
							pos = c.immutable();
						}
					}
				}
			}
			if (pos == null || !isContainer(level, pos)) {
				logDirect("No chest/barrel found. Look at one or stand next to it.");
				return;
			}
			cfg.setHome(new SurvivalConfig.Home(pos, level.dimension().identifier().toString()));
			logDirect("Home chest set to " + pos.toShortString()
					+ ". Put food, tools, armor, or materials (logs, sticks, cobblestone, iron, diamonds, wheat, coal) in it."
					+ " A crafting table and furnace/smoker within " + cfg.stationRadius + " blocks get used too.");
		}

		private static boolean isContainer(Level level, BlockPos pos) {
			return level.getBlockEntity(pos) instanceof Container;
		}

		@Override
		public Stream<String> tabComplete(String label, IArgConsumer args) {
			if (args.hasExactlyOne()) return Stream.of("set", "clear", "go");
			return Stream.empty();
		}

		@Override
		public String getShortDesc() {
			return "Set the home chest used for restocking";
		}

		@Override
		public List<String> getLongDesc() {
			return List.of(
					"The bot returns here to unload loot and restock food, tools and armor.",
					"",
					"Usage:",
					"> home - show the home chest",
					"> home set - use the chest you're looking at (or the nearest one)",
					"> home set <x> <y> <z>",
					"> home go - restock now",
					"> home clear");
		}
	}
}
