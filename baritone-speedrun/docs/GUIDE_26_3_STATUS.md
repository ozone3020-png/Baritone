# Speedrun_Bot_26.3_Guide.md: adoption status

The guide (../Speedrun_Bot_26.3_Guide.md) is the target spec from 2026-12-10. MCSR Ranked paces stay as a skill
yardstick (they're 1.16.1); `guide_26_3` / `guide_26_3_limit` in mcsr_paces.json hold the guide's budgets.

## Adopted
| Guide item | Where | State |
|---|---|---|
| Phase budgets -> fallback, not retry (§7.5.1) | LAVA: deep-lava dig after `lavaDeepAfterSec` (120 s); seed reset only after 300 s | built 12101024, untested |
| Nether entry order: surface pool, near-surface caves, dig toward y -54 (§3.3) | `lava()` | built, untested step 4 |
| 5-7 regular beds, village first; never straw beds (§3.1, §1) | IRON stage, `targetBeds` 6, `bedBudgetSec` 60 | built, untested |
| Nether settings: no water-bucket falls, no parkour, no water pour (§7.4) | update tick, WaterSafety | built |
| Log beds at nether entry (§7.5.6) | `beds_at_nether` leftover | built |
| Bucket-cast portal (§1, §3.3) | PORTAL | working: lit 3/3 in kit tests |

## Next (in order)
1. Overworld exit kit (§3.1): sword (iron if possible), shears / kill sheep for wool if short of beds, gold armour piece.
2. Nether survival (§4): ghasts, hoglins, brutes; health gates (§7.5.4: retreat below 8 hearts in bastions).
3. Pearls from two sources (§4.2): enderman hunting under a 2-high roof in warped forests + bartering in a pen.
   Log pearls per source.
4. Leave the nether only when pearls >= eyes needed and rods*2 >= eyes needed (§7.5.2).
5. Stronghold: deeper dig, staircase (§5.1). End: one-cycle with wool beds, keep the last 5 beds for the End (§7.5.5).

## (verify) items
| Item | Result |
|---|---|
| Straw beds exist in 26.3 and are not in the `beds` tag | Confirmed (26.3 jar: straw_bed block/item; tags/item/beds.json lists 16 wool beds only) |
| Regular beds still explode in the Nether/End | not yet tested |
| Deep caves fill with lava below y ~ -55 | not yet tested (bot saw a lake at y -55 on the practice seed: consistent) |
| Pearl barter ~2.2%, 2-4 pearls | not yet tested |
| Stronghold ring 1 1280-2816 | **Questioned**: the scout's server locate found a stronghold 703 blocks from spawn (seed -2117543521049115524); 59 of 60 seeds were 1277-2347. Check that seed in game |
| Bastions never in basalt deltas | not yet tested |

## Blaze technique (2026-12-10)
Sources: minecraft.wiki Tutorial:Speedrun (protected spot by the spawner: walls + roof, or a 2-high pillar to block
fireballs; leave with 6-8 rods); an MCSR community guide (blazes fire 3 shots then cool down; 6-7 rods). No public
written breakdown of Feinberg's or Infume's blaze fights was found; their VODs would be the next source.
Bot (12101249): camps a spot by the spawner with a view of it, builds a pocket (2-high walls left/right/back + roof,
open toward the spawner), shield on the doorway for incoming/charging fireballs, hits what reaches the doorway, eats
inside, never chases or retreats into the open from the pocket. Outside the pocket: shield + attack between volleys.

## Guide §0 (binding rules), adopted 2026-12-10
- Stage order now matches §0.2: PORTAL -> NETHER_SCOUT -> BASTION -> PEARLS -> FORTRESS/BLAZE_RODS -> RETURN/EYES
  (blind travel) -> STRONGHOLD -> END. `PhaseRules` (pure Java) holds the order, budgets (§0.3) and exceptions
  E1-E4 (§0.4); every stage change goes through `transition(to, reason, exception)`, which refuses illegal moves
  and logs from/to/reason/phase time/key counts ("transition" events in each run log).
- §0.6 scenario tests: `tools/test-rules.sh` (JUnit 4, plain javac; Loom's test runtime needs online-only deps).
  7 tests, all passing.
- NETHER_SCOUT: scans for bastion blocks, records a seen fortress without visiting it, E1 after 120 s.
- BASTION: type classification (treasure: spawner; stables: hoglins; bridge: exposed gold cluster; else housing) with
  a per-type policy (max descent below the entry level, budget, brute keep-away distance). Exact per-type paths are
  only published as videos (Metacor guide links), so the bot follows these constraints, not block-by-block routes.
- E4: below 6 hearts in a nether phase, wall in (4 sides + roof), eat, heal to 8 hearts, same phase.
- Not yet: piglin pen (§4.2), PEARLS running barters + enderman hunting in parallel, E2 trigger, beds rule 7 in END.
