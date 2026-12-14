# Project assessment (2026-12-09)

## What exists

| Part | Location | State |
|---|---|---|
| Baritone (navigation, pathing, mining, building) | `baritone-api-fabric-1.20.0.jar` (mod jar in the instance's `mods/`) | Third-party, used through its public API only |
| baritone-survival | `baritone-survival/` (Java, Fabric) | Your earlier addon: survival behaviour, home chest, farming. Not used by the speedrun bot |
| baritone-speedrun | `baritone-speedrun/` (Java 25, Fabric, MC 26.3, Gradle/Loom) | The speedrun bot, ~5.6k lines, one process registered with Baritone |
| MCSR reference data | `tools/mcsr_gold_pace.py` → `src/main/resources/mcsr_paces.json` | 150 Gold-rank ranked matches; median/p25 splits |
| Unattended testing | `AutoTest.java`, `tools/grind.sh`, `SeedScout.java` | Fresh worlds, test kits, screenshots, seed scoring, batch grinding |

Language: Java only inside the game. Python only for the offline MCSR data script. There is no external AI process,
no bridge, no ML model.

## How it works today

- **Integration**: a Fabric client mod registers an `IBaritoneProcess` (`SpeedrunProcess`). Each client tick it decides
  what to do and either returns its own `PathingCommand` (goal + path) or delegates to Baritone's mine / explore /
  builder processes. Only public Baritone API calls are used (`IMineProcess`, `IExploreProcess`, `IBuilderProcess`,
  `IWorldScanner`, `IPathingBehavior`, `Settings`), checked against the installed jar.
- **Game state**: direct client access, no vision. Inventory, health, hunger, air, position, dimension, entities in
  tracking range, and blocks in loaded chunks (Baritone's world scanner sees every loaded block: effectively x-ray
  within render distance). Container screens for crafting, furnace and chests.
- **Visual perception**: none for the bot. Screenshots are taken only so a human (or Claude) can see what happened.
- **Decision making**: a fixed stage machine (21 stages, `Stage.java`) with hand-written rules per stage, plus a
  survival layer that runs first every tick: lava escape → drowning/water escape → golem fight → creeper/outnumbered
  retreat → eating → fighting → hunting → the stage. Not a planner: the route order is fixed; within a stage there are
  some choices (loot vs golem vs mine, surface vs cave lava, cheapest portal site, reset slow seeds).
- **Learning**: per-run logs (timeline, JSONL events, CSV row, damage events, screenshots), a report, and a rule-based
  "calibrator" that nudges a few numeric targets between runs. No learned policy.

## What works (verified in live runs)

- Wood → wooden pickaxe → cobble → stone tools: reliable, stone tools at 0:45–0:55 (Gold median 0:48).
- Iron golems: pillar 3 blocks beside it, crit from above, no damage taken in successful fights (5 iron, ~17 s).
- Village/loot chests: finds and loots, skips dungeons, deep-underground and deep-underwater chests.
- Water safety (surface for air, swim to land), lava size checks, cave avoidance for water.
- Smelting with coal, buckets, HUD + progress bar, logs, self-testing, seed scout.

## What does not work yet

- Flint and the rest of the route past it: 20 logged runs, best splits: stone tools 44.8 s, iron 174.7 s,
  lava bucket 386.6 s, **nether entry never reached**. Failures: SMELT 8, FLINT 4, PORTAL 3, WATER 2, IRON 2.
- The bucket-cast portal has never completed in a live run (mold builds, cast not yet observed end to end).
- Everything after the portal (nether, bastion, fortress, pearls, stronghold, end, dragon) is written but untested.
- No bastion / piglin bartering, no blind travel, no bed dragon kill.
- No real planner: it can't choose "ruined portal first" or "fortress before bastion"; order is fixed.

## Gap to the vision

The brief asks for an agent that plans per seed, explains its choices, and learns. Today it is a rule-based bot
with a fixed route. That is the right foundation (the brief itself says rules before ML), but two things are missing
before any learning makes sense:
1. A route that completes end to end, reliably, on good seeds.
2. Decisions expressed as scored options (time, risk, success chance) instead of hard-coded order, so outcomes can
   be attributed to choices and later tuned or learned.
