package baritonespeedrun;

/**
 * The binding phase order and exceptions from Speedrun_Bot_26.3_Guide.md §0, as data and pure functions (no game
 * classes), so they're unit-tested (§0.6) and every stage change goes through one check.
 *
 * Phases (§0.2): OVERWORLD → NETHER_SCOUT → BASTION → PEARLS → FORTRESS → BLIND_TRAVEL → STRONGHOLD → END.
 * Exceptions (§0.4): E1 no bastion, E2 fortress in the way, E3 pearl stall, E4 low health (same phase).
 */
final class PhaseRules {
	private PhaseRules() {}

	enum Phase { OVERWORLD, NETHER_SCOUT, BASTION, PEARLS, FORTRESS, BLIND_TRAVEL, STRONGHOLD, END }

	static final int PEARL_TARGET = 12;
	static final int ROD_TARGET = (PEARL_TARGET + 1) / 2; // ceil(PEARL_TARGET / 2) = 6
	/** Budgets in seconds (§0.3). */
	static final int SCOUT_BUDGET = 120, BASTION_BUDGET = 240, PEARLS_BUDGET = 300, FORTRESS_BUDGET = 240;
	static final int E2_MAX = 60;

	static Phase of(Stage s) {
		return switch (s) {
			case NETHER_SCOUT -> Phase.NETHER_SCOUT;
			case BASTION -> Phase.BASTION;
			case PEARLS -> Phase.PEARLS;
			case FORTRESS, BLAZE_RODS -> Phase.FORTRESS;
			case RETURN, EYES -> Phase.BLIND_TRAVEL;
			case STRONGHOLD, FILL_PORTAL -> Phase.STRONGHOLD;
			case DRAGON, CREDITS, DONE -> Phase.END;
			default -> Phase.OVERWORLD;
		};
	}

	/**
	 * Is {@code from → to} legal? Forward to the next stage, backwards inside one phase (overworld re-gathering,
	 * the portal going back for water), or one of the exceptions with its ID as {@code exception}.
	 */
	static boolean allowed(Stage from, Stage to, String exception) {
		Phase pf = of(from), pt = of(to);
		if (to.ordinal() == from.ordinal() + 1) return true;
		if (pf == pt) return true; // within a phase, either way (e.g. FLINT -> IRON, BLAZE_RODS -> FORTRESS)
		if (exception == null) return false;
		return switch (exception) {
			case "E1" -> pf == Phase.NETHER_SCOUT && pt == Phase.FORTRESS;
			case "E1-return" -> pf == Phase.FORTRESS && to == Stage.BASTION;
			case "E2" -> (pf == Phase.NETHER_SCOUT || pf == Phase.BASTION) && to == Stage.BLAZE_RODS;
			case "E2-return" -> pf == Phase.FORTRESS && to == Stage.BASTION;
			case "E3" -> pf == Phase.PEARLS && pt == Phase.FORTRESS;
			case "E3-return" -> pf == Phase.FORTRESS && to == Stage.PEARLS;
			// Recovery after losing items or the dimension (e.g. back to WATER for the curtain): backwards only, logged.
			case "recover" -> to.ordinal() < from.ordinal();
			case "rods-done" -> pf == Phase.PEARLS && pt == Phase.BLIND_TRAVEL; // pearls met after the fortress already ran
			default -> false;
		};
	}

	record Decision(Stage to, String reason, String exception) {
		static Decision stay() {
			return null;
		}
	}

	/** §0.5: in NETHER_SCOUT. A seen fortress is only recorded; it never decides anything here. */
	static Decision scout(boolean bastionSeen, boolean fortressSeen, int scoutSec) {
		if (bastionSeen) return new Decision(Stage.BASTION, "exit: bastion found" + (fortressSeen ? " (fortress recorded, not visited)" : ""), null);
		if (scoutSec >= SCOUT_BUDGET) return new Decision(Stage.FORTRESS, "E1: no bastion after " + scoutSec + "s scouting", "E1");
		return null;
	}

	/** §0.4 E2: only when the fortress lies on the straight path to the bastion and a spawner is close. */
	static boolean e2Applies(double fortressDistFromLine, double spawnerDist) {
		return fortressDistFromLine <= 16 && spawnerDist <= 24;
	}

	/** §0.3 BASTION exit (all gold thrown with gold armour worn) or budget. */
	static Decision bastion(boolean goldLeft, boolean goldSourcesLeft, boolean wearingGold, int sec) {
		if (!goldLeft && !goldSourcesLeft && wearingGold) return new Decision(Stage.PEARLS, "exit: all gold thrown", null);
		if (sec >= BASTION_BUDGET) return new Decision(Stage.PEARLS, "budget: bastion " + sec + "s, remaining gold thrown", null);
		return null;
	}

	/** §0.3 PEARLS exit or E3. {@code backFromE3}: already did the fortress trip once. */
	static Decision pearls(int pearls, int sec, boolean rodsDone) {
		if (pearls >= PEARL_TARGET) return rodsDone ? new Decision(Stage.RETURN, "exit: " + pearls + " pearls, rods already done", "rods-done")
				: new Decision(Stage.FORTRESS, "exit: " + pearls + " pearls", null);
		if (sec >= PEARLS_BUDGET && rodsDone) return new Decision(Stage.RETURN, "budget: " + pearls + " pearls after " + sec + "s, rods already done", "rods-done");
		if (sec >= PEARLS_BUDGET && !rodsDone) return new Decision(Stage.FORTRESS, "E3: " + pearls + " pearls after " + sec + "s", "E3");
		return null;
	}

	/**
	 * §0.3 FORTRESS exit. Under E1 a bastion found meanwhile pulls the bot back (§0.6 test 3: after the rod target,
	 * or at once if rods are already ≥ 6). Under E3 it returns to PEARLS once the rods are in.
	 */
	static Decision fortress(int rods, int pearls, int sec, String via, boolean bastionFound) {
		boolean rodsDone = rods >= ROD_TARGET;
		if ("E1".equals(via) && bastionFound && rodsDone) return new Decision(Stage.BASTION, "E1-return: bastion found, " + rods + " rods", "E1-return");
		if ("E3".equals(via) && rodsDone) return new Decision(Stage.PEARLS, "E3-return: " + rods + " rods", "E3-return");
		if (rodsDone && pearls >= PEARL_TARGET) return new Decision(Stage.RETURN, "exit: " + rods + " rods, " + pearls + " pearls", null);
		if (rodsDone && "E1".equals(via)) return null; // keep scanning for a bastion (E1 says return as soon as one is found)
		if (rodsDone) return new Decision(Stage.RETURN, "exit: " + rods + " rods", null);
		if (sec >= FORTRESS_BUDGET) return new Decision(Stage.RETURN, "budget: leaving with min(pearls, rods*2) = " + Math.min(pearls, rods * 2) + " eyes", null);
		return null;
	}

	/** §0.4 E4: below 6 hearts in any nether phase, retreat (wall in, eat) without changing phase. */
	static boolean e4(float health, Stage s) {
		Phase p = of(s);
		if (p == Phase.PEARLS && health <= 12) return true; // Endermen hit for 3.8: start walling at 12 so one hit doesn't land mid-wall
		return health < 12 && (p == Phase.NETHER_SCOUT || p == Phase.BASTION || p == Phase.PEARLS || p == Phase.FORTRESS);
	}
}
