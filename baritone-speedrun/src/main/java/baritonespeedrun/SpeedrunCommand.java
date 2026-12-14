package baritonespeedrun;

import baritone.api.IBaritone;
import baritone.api.command.Command;
import baritone.api.command.argument.IArgConsumer;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

/** #speedrun (alias #sr): start/stop runs, show status, build the improvement report. */
final class SpeedrunCommand extends Command {
	private final SpeedrunProcess process;

	SpeedrunCommand(IBaritone baritone, SpeedrunProcess process) {
		super(baritone, "speedrun", "sr");
		this.process = process;
	}

	@Override
	public void execute(String label, IArgConsumer args) {
		String sub = args.hasAny() ? args.getString().toLowerCase() : "status";
		switch (sub) {
			case "start" -> {
				Stage from = null;
				if (args.hasAny()) {
					String s = args.getString();
					from = Stage.parse(s);
					if (from == null) {
						logDirect("Unknown stage " + s + ". Stages: " + Arrays.toString(Stage.values()));
						return;
					}
				}
				process.start(from);
			}
			case "stop" -> {
				if (!process.running()) logDirect("No run in progress");
				else process.stop("stopped by user");
			}
			case "skip" -> {
				if (!process.running()) logDirect("No run in progress");
				else process.skip();
			}
			case "report" -> {
				try {
					Report.build(process.cfg).forEach(this::logDirect);
				} catch (Exception e) {
					logDirect("Report failed: " + e);
				}
			}
			case "pace" -> {
				if (!args.hasAny()) {
					logDirect("Comparing against " + process.cfg.comparePace + ". Paces: " + Reference.paceNames(process.cfg));
					return;
				}
				String name = args.getString();
				if (Reference.pace(process.cfg, name) == null) {
					logDirect("Unknown pace " + name + ". Paces: " + Reference.paceNames(process.cfg));
					return;
				}
				process.cfg.comparePace = name;
				process.cfg.save();
				logDirect("Comparing against " + name);
			}
			case "status" -> {
				logDirect("Speedrun: " + process.status());
				if (process.running() && process.log != null) {
					var pace = Reference.pace(process.cfg, process.cfg.comparePace);
					process.log.splits().forEach((k, v) -> logDirect("  " + k + " " + RunLog.fmt(v)
							+ (pace != null && pace.containsKey(k) ? String.format(" (%+ds vs %s)", v / 20 - pace.get(k), process.cfg.comparePace) : "")));
				}
				logDirect("Logs: " + RunLog.dir());
			}
			case "grind" -> {
				int n = args.hasAny() ? Math.max(1, args.getAs(Integer.class)) : 5;
				logDirect("Grinding " + n + " fresh-world run(s); slow seeds are reset (resetAfterSec). Results: speedrun-logs/autotest.log");
				BaritoneSpeedrun.autotest = AutoTest.grind(ctx.minecraft(), n);
			}
			case "hud" -> {
				process.cfg.hud = !process.cfg.hud;
				process.cfg.save();
				logDirect("HUD " + (process.cfg.hud ? "on" : "off"));
			}
			default -> logDirect("Usage: #speedrun <start [stage]|stop|skip|status|report|pace [name]|hud|grind [n]>");
		}
	}

	@Override
	public Stream<String> tabComplete(String label, IArgConsumer args) {
		if (args.hasExactlyOne()) return Stream.of("start", "stop", "skip", "status", "report", "pace", "hud", "grind");
		if (args.hasExactly(2)) {
			String first = args.peekString();
			if (first.equalsIgnoreCase("start")) return Arrays.stream(Stage.values()).map(s -> s.name().toLowerCase());
			if (first.equalsIgnoreCase("pace")) return Reference.paceNames(process.cfg).stream();
		}
		return Stream.empty();
	}

	@Override
	public String getShortDesc() {
		return "Run Any% to the dragon kill with logged splits";
	}

	@Override
	public List<String> getLongDesc() {
		return List.of(
				"MCSR-style route: wood -> stone tools -> iron -> buckets -> lava pool cast portal -> fortress rods -> pearls ->",
				"eyes -> triangulate stronghold -> end -> dragon, logging every attempt to speedrun-logs/.",
				"",
				"Usage:",
				"> speedrun start - start a run from the beginning (fresh world recommended)",
				"> speedrun start <stage> - start from a later stage (testing a single part)",
				"> speedrun stop | skip | status",
				"> speedrun report - aggregate all logged runs into speedrun-logs/report.md",
				"> speedrun pace [name] - reference pace for split comparison (default mcsr_gold)",
				"> speedrun hud - toggle the run panel",
				"> speedrun grind [n] - n runs on fresh worlds, resetting slow seeds like a runner",
				"Targets and budgets: config/baritone-speedrun.json");
	}
}
