package baritonespeedrun;

import org.junit.Test;

import static org.junit.Assert.*;

/** Speedrun_Bot_26.3_Guide.md §0.6: the required scenario tests for the phase order and exceptions. */
public class PhaseRulesTest {
	/** 1. Fortress visible from the portal, bastion 150 blocks away: bastion; fortress only recorded. */
	@Test
	public void fortressVisibleBastionFound_goesToBastion() {
		PhaseRules.Decision d = PhaseRules.scout(true, true, 10);
		assertEquals(Stage.BASTION, d.to());
		assertNull(d.exception());
		assertTrue(d.reason().contains("not visited"));
		assertFalse("NETHER_SCOUT -> FORTRESS without E1 must be illegal", PhaseRules.allowed(Stage.NETHER_SCOUT, Stage.FORTRESS, null));
	}

	/** 2. Fortress visible, no bastion: E1 only after the scout budget, logged as E1. */
	@Test
	public void noBastion_e1OnlyAfterBudget() {
		assertNull(PhaseRules.scout(false, true, PhaseRules.SCOUT_BUDGET - 1));
		PhaseRules.Decision d = PhaseRules.scout(false, true, PhaseRules.SCOUT_BUDGET);
		assertEquals(Stage.FORTRESS, d.to());
		assertEquals("E1", d.exception());
		assertTrue(d.reason().startsWith("E1"));
		assertTrue(PhaseRules.allowed(Stage.NETHER_SCOUT, Stage.FORTRESS, "E1"));
	}

	/** 3. Bastion found while in the fortress under E1: leave after the rod target (or at once if rods >= 6). */
	@Test
	public void bastionFoundDuringE1_returnsAfterRods() {
		assertNull(PhaseRules.fortress(3, 0, 60, "E1", true));
		PhaseRules.Decision d = PhaseRules.fortress(PhaseRules.ROD_TARGET, 0, 90, "E1", true);
		assertEquals(Stage.BASTION, d.to());
		assertEquals("E1-return", d.exception());
		assertTrue(PhaseRules.allowed(Stage.BLAZE_RODS, Stage.BASTION, "E1-return"));
		// No bastion yet: stay in the fortress area and keep scanning.
		assertNull(PhaseRules.fortress(PhaseRules.ROD_TARGET, 0, 90, "E1", false));
	}

	/** 4. Fortress directly between portal and bastion: E2, max 60 s, then the bastion. */
	@Test
	public void fortressInTheWay_e2() {
		assertTrue(PhaseRules.e2Applies(10, 20));
		assertFalse(PhaseRules.e2Applies(30, 20));
		assertFalse(PhaseRules.e2Applies(10, 40));
		assertEquals(60, PhaseRules.E2_MAX);
		assertTrue(PhaseRules.allowed(Stage.NETHER_SCOUT, Stage.BLAZE_RODS, "E2"));
		assertTrue(PhaseRules.allowed(Stage.BLAZE_RODS, Stage.BASTION, "E2-return"));
	}

	/** 5. Pearls < 12 after the PEARLS budget: E3 to the fortress, then back to pearls. */
	@Test
	public void pearlStall_e3AndBack() {
		assertNull(PhaseRules.pearls(8, PhaseRules.PEARLS_BUDGET - 1, false));
		PhaseRules.Decision d = PhaseRules.pearls(8, PhaseRules.PEARLS_BUDGET, false);
		assertEquals(Stage.FORTRESS, d.to());
		assertEquals("E3", d.exception());
		assertTrue(PhaseRules.allowed(Stage.PEARLS, Stage.FORTRESS, "E3"));
		PhaseRules.Decision back = PhaseRules.fortress(PhaseRules.ROD_TARGET, 8, 60, "E3", false);
		assertEquals(Stage.PEARLS, back.to());
		assertTrue(PhaseRules.allowed(Stage.BLAZE_RODS, Stage.PEARLS, "E3-return"));
		PhaseRules.Decision done = PhaseRules.pearls(12, 40, true);
		assertEquals(Stage.RETURN, done.to());
		assertTrue(PhaseRules.allowed(Stage.PEARLS, Stage.RETURN, done.exception()));
	}

	/** 6. A transition without a valid reason fails. */
	@Test
	public void transitionWithoutReason_rejected() {
		assertFalse(PhaseRules.allowed(Stage.BASTION, Stage.FORTRESS, null));
		assertFalse(PhaseRules.allowed(Stage.PORTAL, Stage.FORTRESS, null));
		assertFalse(PhaseRules.allowed(Stage.BASTION, Stage.FORTRESS, "fortress was closer"));
		assertTrue(PhaseRules.allowed(Stage.PORTAL, Stage.NETHER_SCOUT, null));
		assertTrue(PhaseRules.allowed(Stage.NETHER_SCOUT, Stage.BASTION, null));
		assertTrue(PhaseRules.allowed(Stage.FLINT, Stage.IRON, null)); // overworld regather stays legal
	}

	/** Bastion exit: all gold thrown with gold worn, else the budget. */
	@Test
	public void bastionExit() {
		assertNull(PhaseRules.bastion(true, true, true, 30));
		assertEquals(Stage.PEARLS, PhaseRules.bastion(false, false, true, 90).to());
		assertEquals(Stage.PEARLS, PhaseRules.bastion(true, true, false, PhaseRules.BASTION_BUDGET).to());
	}
}
