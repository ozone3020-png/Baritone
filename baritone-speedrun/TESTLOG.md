# Test log

Development checks. In-game attempts are logged automatically to `speedrun-logs/` (see README).

## 2026-12-09: v0.1.0

| Check | Result |
|---|---|
| `./gradlew build --offline` (JDK 25.0.5, Loom 1.19, MC 26.3, Baritone API 1.20.0) | Pass, `baritone-speedrun-0.1.0.jar` |
| Triangulation Monte Carlo: 1000 random ring-1 strongholds, 0.3° throw noise | |
| v1 (first two rays intersected, 40% along / 35% sideways) | 2 throws: 210/1000 estimates over 150 blocks off (outside the scan range) |
| v2 (50% along / 60% sideways step) | 2 throws: 15/1000 outside; 3rd throw intersected with last ray only, worse: 116/1000 |
| v3 (least-squares over all throws) | 2 throws: 15/1000 outside; 3 throws: mean error 38 blocks, 15/1000 outside |
| In-game run | Not run yet: needs a live client |

Changes from review before the first in-game test:
- Water/empty buckets act through item use (raycast), not block use: the pour now aims at the floor top face.
- Walking into portals stops once inside (it used to walk through the 1-block-thick nether portal).
- Chasing flyers (blazes, dragon head) targets the ground beneath them instead of pillaring up.
- Baritone's cancel on dimension change is no longer read as a user `#stop`.
- Added the CREDITS stage so the run ends at the exit portal, like leaderboard timing.

## What to watch in the first live runs
- OBSIDIAN: does Baritone mine obsidian next to lava, and does the water pickup ray hit the source?
- PORTAL: does the builder clear the interior and place obsidian from the inventory?
- STRONGHOLD: the `throw` events carry from/angle/estimate; compare the estimates with where the portal room turned up.
- DRAGON: hits per perch (see `fighter` at the end of the run log) and deaths to breath or knockback.

## 2026-12-09: wired into Prism instance "test" (folder `26.3(1)`)
- Added Fabric Loader 0.19.5 + intermediary (copied from Friends Server 26.3; old file kept as `mmc-pack.json.bak-prefabric`)
- Mods: fabric-api 0.169.0, baritone-api-fabric 1.20.0, baritone-speedrun 0.1.0
- Launch check: reached the main menu, 53 mods loaded incl. baritone_speedrun, config/baritone-speedrun.json written.
  Only error: the narrator can't load libflite (Linux, unrelated).

## 2026-12-09: v0.1.0 test feedback, run 20261209-122738
- Result: STOP at IRON after 5:42; looped STONE <-> STONE_TOOLS five times ("missing ingredients for furnace").
- Cause: cobble was in Baritone's throwaway list, and the crafter walked back to the original table (up to 24 blocks
  away, uphill from the mine), so Baritone spent the cobble on scaffolding before the furnace craft.
- Fix: cobble is not a throwaway block until the portal is built; the crafting table is placed where the bot stands
  and picked back up after crafting (MCSR habit), only a table within 5 blocks is reused.

## 2026-12-09: v0.2 route + data
- MCSR Ranked API: 150 completed Gold (900-1199 Elo) matches out of 1124 scanned. Median splits: stone 0:48,
  iron 0:30 (looted), lava bucket 2:35, nether 2:53, fortress 8:14, first rod 8:57, blind 10:31, stronghold 13:37,
  end 15:14, dragon 17:19, finish 17:29.
- Route: diamond pick + mined obsidian replaced by a 2-bucket cast portal at a lava pool.
- Build: pass. Triangulation check unchanged (3 throws: mean 38 blocks). CastLayout geometry check: OK for all 4 facings.
- Installed to the test instance. Not yet run in game: the cast portal, table pickup and HUD need a live test.

## 2026-12-09: MCSR iron (loot first)
- IRON stage opens chests/barrels within `lootRadiusChunks` (6) for up to `lootBudgetSec` (150 s), taking iron
  (ingots, nuggets, raw, blocks), flint and steel, flint, buckets, obsidian, pearls, gold, food, beds and iron+ weapons.
  Looted flint and steel / buckets count toward the 7-iron target. Then mines whatever is still missing.
- Each chest is logged as a `loot` event (position, items, iron gained); `iron_from_loot` is recorded as a leftover.
- Build: pass. Installed to the test instance. Not yet run in game.

## 2026-12-10: smelt stall, lava depth, hole trap
- Build 12091801, 3 full runs: 0/3, all FAIL at SMELT, standing idle 4 min on "cobble for a furnace". Cause: smelt
  sub 0 stopped Baritone's mine every tick, cancelling the furnace-cobble mine the tick after it started. Fixed
  (12100514): stop only once the furnace step is reached.
- 12100514 SMELT kit (4 cobble), 2 runs: smelting 2/2 (1:30, 1:34; furnace load check OK). Run 1 got flint, cobble
  and water as side jobs, then RESET at LAVA: the practice seed has no surface lava; after 60 s surface-only it
  chose the y -55 lake (120 down) and bounced between its sources. Run 2 stuck 3 min in a 3-deep hole hunting gravel.
- Fixes (12100524): cave lava within lavaMaxDepth from the start (surface preferred), 2x depth after 60 s; an
  unreachable source blacklists its whole pool; stall watchdog anchor radius 2 -> 5 blocks; toSurface triggers
  for 3-deep holes; gravel search widens to exposed gravel within 16 blocks of our level after 60 s.
- Build 12100524, 3 full practice runs: 0/3. (1) SMELT: Baritone's unrestricted gravel side-mine led 20 blocks down a
  cave, two 8 dmg falls, trapped below the furnace with cobble under the reserve, then eat/open-furnace alternated
  3 min (eating never fires with a menu open). (2) IRON: died; the golem stepped onto a block beside the 3-high
  pillar, hit 12.5 and knocked the bot off. (3) SMELT: load check reported "fuel empty" every tick (checked in the
  same tick as the clicks, logs as fuel).
- Fixes (12100533-12100540): side-job gravel = exposed dry gravel within 16 and ±4 y of the furnace (DryMiner);
  eat closes any open menu first; cobble becomes scaffolding after 8 s without moving; pillar 4 high when the
  golem could stand a block higher within 2; furnace load verified 10 ticks later, shift-click fuel fallback,
  logs whether the client accepts the fuel item, refuel/regress after repeated failures.
- Logs-only fuel kit (12100540): smelting 2/2, so the "fuel empty" spin was the same-tick check, not logs.
- 12100545 batch: 0/3 at FLINT (no gravel on the surface near spawn; dark-oak trunks made flat ground read as a hole).
  Fixed: terrain height ignores logs/leaves/plants; gravel picked up during iron mining; buried gravel after 60 s;
  DryMiner digs down only for stone; travel-scaled give-up.
- 12100607 batch: run 1 reached PORTAL for the first time this session (flint 7:34, lava 9:22) and died in lava
  building the mold 2-3 blocks from the pool. Runs 2-3: frozen 3 min at spawn: the stall watchdog's "move away until"
  stamp survived into the next run (game time restarts). Fixes (12100629-31): mold sites with lava within 2 blocks
  cost +100, searched out to 8 blocks; gravel placement that never takes moves to open ground; every per-run timer reset.
- Golem from a 4-high pillar (higher ground nearby): 11 crits, killed, no damage.
- 12100631 batch: run 1 FLINT (stuck 4 min at the bottom of an 11-deep shaft; Baritone never pillared, status
  flipped so the watchdog never fired) -> ClimbOut: down a hole and not moving 30 s = tower up by hand (12100644).
  Run 2 PORTAL: flint 5:11, lava 6:16, mold left 8 stone cells unbroken and the builder fell into a cave -> after
  20 s the bot clears leftover mold cells by hand (12100654). Run 3 PORTAL: **mold done** (11:08, first time), cast
  failed: lava didn't set, then curtain water unreachable. Added curtain diagnostics (12100706) and a LAVA-stage kit
  test with night vision to watch the cast.
- Portal kit tests (LAVA start, night vision, practice seed surface pool), builds 12100713-12100756. Each fix from a live failure:
  World.useAt never placed blocks (useItem only) -> placeBlockAt (useItemOn); mold built by hand (Baritone's builder
  dug shafts / fell into caves / died in lava twice), standing on the mold's pillar for the top row; cap row dropped
  (unplaceable); curtain source at y4 beside the frame's top row; curtain must be a source; pit under the curtain
  so water doesn't spread into the bottom cell; lava in hand before breaking and poured the tick after (top cell
  floods within 5 ticks otherwise); judge obsidian 12 ticks after the pour (client shows its own guess first);
  aim margin 0.6 (4.4/4.5 reach missed); steps act from wherever the cell is in reach; mold repaired by hand before
  each column. Result: mold done in 10-20 s every run, **casting reached 6/10 obsidian**, all 4 columns attempted.
- **Milestone (12100802): first bucket-cast portal lit and entered.** LAVA-stage kit run: lava bucket 0:16, mold
  0:30, 10/10 obsidian, portal lit 4:30, nether arrival 4:35. Last fixes: cast steps stand 2 blocks in front of the
  cell (not "near" it, which put the bot inside the cell or the pit); a step acts only within reach - 1.0 so break
  and pour both land; 15 s aim window; curtain take-back window 12 s.
- Portal reliability (12100843-46, LAVA kit): lit and entered 3 runs in a row (portal lit 2:40-2:44 after the lava
  bucket; entry 4 s, or 77 s when the bot started in the curtain pit -> pit filled before entering, 12100851).
  Fixes on the way: standing spots searched and checked with a pour ray from that eye; weighted to the mold's ground
  level; "arrived" counts in water (the curtain runs over the spots).
- Nether (untested stages): 3 deaths in the first minute: walked into a lava pool (same spot twice), ghast fireballs
  + hoglin while eating, water pour evaporates. Fixed so far: no water pour in the nether, no parkour in the nether.
  Next: nether survival (ghasts, hoglins, fire, eating under cover).
- **Milestone (12101135, practice seed, full run from WOOD): nether 11:49, fortress 13:06**, then blaze rods until the
  20-min limit. Lost time: STONE 2:02 (hole check interrupted a dig-down), golem unhittable from a 4-high pillar,
  5 min "towering out" in fortress corridors (nether heightmap = roof), blazes 10 hits 0 kills. Fixed in 12101203
  except blaze combat. Same build: surface pool chosen, mold built to the last corner (spot search fix 12101142).
- Seed scout v2 (60 seeds, server-side scan + locate): the practice seed ranks #1 (71); second seed 5502007628406844707 (67).
- Blaze stage (BLAZE_RODS kit in the practice fortress, 12101204-12101244): fighting reworked with the user's input:
  shield (crafted with the buckets, offhand, raised with an explicit offhand use; up for incoming fireballs, pre-raised
  for a charging blaze in sight, held >= 15 ticks), attack between volleys, chase only visible blazes (8 s then camp),
  camp the spawner from a spot with a view of it, punch out fire blocks, health gate (retreat out of sight, eat),
  auto-wear armour, bounded spawn-box clearing. Best: 6/7 rods in 2:35 (12101236). Still dying to burning + volleys
  from two blazes; "blocking" logged hits suggest the server didn't see the shield raised (toggling) -> hold fix 12101244.
- Verified in 26.3: fireball damage does not bypass shields (tags/damage_type/bypasses_shield.json).
