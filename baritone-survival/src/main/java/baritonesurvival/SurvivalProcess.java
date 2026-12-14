package baritonesurvival;

import baritone.api.IBaritone;
import baritone.api.process.IBaritoneProcess;
import baritone.api.process.PathingCommand;
import baritone.api.process.PathingCommandType;
import baritone.api.utils.IPlayerContext;
import net.minecraft.client.player.LocalPlayer;

/**
 * Temporary, high-priority Baritone process. It takes control only while eating, fighting or restocking,
 * so whatever the bot was doing (mine, explore, farm...) resumes afterwards.
 */
public final class SurvivalProcess implements IBaritoneProcess {
	enum Mode { NONE, EAT, EMERGENCY_EAT, FIGHT, RESUPPLY, TREES }

	private final IPlayerContext ctx;
	private final SurvivalConfig cfg;
	final AutoEat eat;
	final Combat combat;
	final Resupply resupply;
	final TorchPlacer torches;
	final Humanizer human;
	final TreeFarmer trees;

	private Mode mode = Mode.NONE;
	private int lastEvalTick = Integer.MIN_VALUE;
	private boolean eatingEmergency;

	SurvivalProcess(IBaritone baritone, SurvivalConfig cfg) {
		this.ctx = baritone.getPlayerContext();
		this.cfg = cfg;
		this.human = new Humanizer(baritone, cfg);
		this.eat = new AutoEat(ctx, cfg);
		this.combat = new Combat(baritone, cfg, human);
		this.trees = new TreeFarmer(baritone, cfg, human);
		this.resupply = new Resupply(baritone, cfg, human, trees);
		this.torches = new TorchPlacer(ctx, cfg);
	}

	Mode mode() {
		return mode;
	}

	@Override
	public boolean isActive() {
		LocalPlayer p = ctx.player();
		if (p == null || ctx.world() == null || p.isDeadOrDying()) {
			if (mode != Mode.NONE) {
				eat.stop();
				combat.reset();
				resupply.abort(null);
				trees.stop();
			}
			mode = Mode.NONE;
			return false;
		}
		if (p.tickCount != lastEvalTick) {
			lastEvalTick = p.tickCount;
			mode = decide(p);
			if (mode != Mode.FIGHT) combat.stopBlocking();
			if (mode == Mode.NONE) torches.tick();
		}
		return mode != Mode.NONE;
	}

	private Mode decide(LocalPlayer p) {
		eat.tickCooldown();
		if (eat.isEating()) return eatingEmergency ? Mode.EMERGENCY_EAT : Mode.EAT;
		if (eat.wantsEmergency(p)) {
			resupply.interrupt();
			trees.interrupt();
			eatingEmergency = true;
			return Mode.EMERGENCY_EAT;
		}
		if (combat.update(false)) {
			resupply.interrupt();
			trees.interrupt();
			return Mode.FIGHT;
		}
		if (resupply.inContainer()) return Mode.RESUPPLY;
		if (eat.wantsNormal(p, combat.calm(6))) {
			resupply.interrupt();
			trees.interrupt();
			eatingEmergency = false;
			return Mode.EAT;
		}
		// Resupply drives the tree farmer itself while at home (tending trees there when out of wood).
		if (resupply.active()) return Mode.RESUPPLY;
		if (p.tickCount % 20 == 0) {
			String reason = resupply.needReason(p);
			if (reason != null) {
				trees.stop();
				resupply.start(reason);
				if (resupply.active()) return Mode.RESUPPLY;
			}
		}
		if (trees.active()) return Mode.TREES;
		if (p.tickCount % 40 == 5 && combat.calm(12) && trees.wants(p)) return Mode.TREES;
		return Mode.NONE;
	}

	@Override
	public PathingCommand onTick(boolean calcFailed, boolean isSafeToCancel) {
		PathingCommand cmd = switch (mode) {
			case EAT, EMERGENCY_EAT -> {
				eat.tick(mode == Mode.EMERGENCY_EAT);
				yield null;
			}
			case FIGHT -> combat.tick();
			case RESUPPLY -> resupply.tick(calcFailed);
			case TREES -> trees.tick(calcFailed);
			case NONE -> null;
		};
		return cmd != null ? cmd : new PathingCommand(null, PathingCommandType.REQUEST_PAUSE);
	}

	@Override
	public boolean isTemporary() {
		return true;
	}

	/** Only reached when the user cancels everything (e.g. #stop): back off and don't restart right away. */
	@Override
	public void onLostControl() {
		eat.stop();
		combat.reset();
		if (resupply.active()) resupply.abort("Resupply cancelled.");
		trees.stop();
		mode = Mode.NONE;
	}

	@Override
	public double priority() {
		return 100;
	}

	@Override
	public String displayName0() {
		return switch (mode) {
			case EAT, EMERGENCY_EAT -> "Survival: eating";
			case FIGHT -> combat.isFleeing() ? "Survival: fleeing"
					: "Survival: fighting " + (combat.target() == null ? "" : combat.target().getName().getString());
			case RESUPPLY -> "Survival: resupply (" + resupply.status() + ")";
			case TREES -> "Survival: " + trees.status();
			case NONE -> "Survival: idle";
		};
	}

	void onRespawn() {
		if (cfg.resupply && cfg.home() != null) resupply.requestNext();
	}
}
