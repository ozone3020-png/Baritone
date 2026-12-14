# Baritone Speedrun (26.3)

Baritone addon that plays Any% from a fresh world to the credits and logs every attempt.
Needs `baritone-api-fabric-1.20.0.jar` and Fabric API. Build: `JAVA_HOME=<jdk25> ./gradlew build` → `build/libs/`.

Turn baritone-survival's resupply off during runs (`#survival resupply off`) or leave it out of the instance.

## Commands
- `#speedrun start [stage]` (`#sr`): start a run, optionally from a later stage to test one part
- `#speedrun stop | skip | status`
- `#speedrun report`: rebuilds `speedrun-logs/report.md` from every logged run
- `#speedrun pace [mcsr_gold|mcsr_gold_fast|wr_2021_analysis]`: reference pace (default mcsr_gold)
- `#speedrun hud`: toggle the panel

## Route (MCSR overworld formula)
WOOD → WOOD_TOOLS → STONE → STONE_TOOLS (stone pick + axe + furnace; the crafting table is carried, not walked back to)
→ IRON (7: loot structure chests within 6 chunks first — shipwreck, buried treasure, village, ruined portal — then mine the rest)
→ SMELT → BUCKETS (2; looted nuggets become ingots, looted buckets count) → FLINT → WATER → LAVA (lava pool, "bucket" split)
→ PORTAL (bucket cast: cobble mold, water curtain per column, lava poured into each frame cell sets as obsidian, light, enter)
→ FORTRESS → BLAZE_RODS → PEARLS → RETURN → EYES → STRONGHOLD (eye throws, least-squares triangulation) → FILL_PORTAL
→ DRAGON → CREDITS. Cobble is kept out of Baritone's scaffolding blocks until the portal is built.

Not yet MCSR-style: killing iron golems, bastion bartering for pearls, nether blind travel, bed dragon kills.

## HUD
Top-left panel (`#speedrun hud` toggles it): IGT, stage n/20 with its own timer and current action, time left
to the next MCSR Gold split (red when over), last split ±Gold, and what is being recorded this run (splits,
samples, events, speed, sprint %, sprint-jump %, deaths, leftover materials) plus last run's Gold summary.

## Calibration
After every run the bot compares its splits with `mcsr_gold` and adjusts `config/baritone-speedrun.json`:
raises targets that ran short (a failed craft), lowers ones left over at checkpoints (unused logs, cobble, iron, rods),
and lowers `sprintJumpLookahead` when sprint-jumps rarely fire. Each change and the gap to Gold per split is
appended to `speedrun-logs/calibration.log`. Set `autoCalibrate` false to freeze tuning.

## MCSR data
`tools/mcsr_gold_pace.py` pulls completed ranked matches from api.mcsrranked.com, keeps those won by
Gold-rank players (900-1199 Elo), and writes median (`mcsr_gold`) and 25th-percentile (`mcsr_gold_fast`) split
times to `src/main/resources/mcsr_paces.json`, bundled in the jar. Refresh with `python3 tools/mcsr_gold_pace.py`
then rebuild. `--rank emerald` etc. targets other ranks.

## Logs (`<game dir>/speedrun-logs/`)
- `run-<id>.log`: readable timeline (stages, splits vs every pace, notes, deaths, samples every 5 s)
- `run-<id>.jsonl`: the same events as JSON lines
- `runs.csv`: one row per attempt (outcome, stage reached, reason, stage durations, splits, distance, speed, sprint %, jump %)
- `report.md`: where runs die, top failure reasons, bottleneck stages, best and median splits vs paces, movement trend, suggestions

Tuning lives in `config/baritone-speedrun.json` (targets, stage budgets, sprint-jump lookahead, custom paces).
Each stage has a time budget; going over it ends the run as a FAIL with that stage recorded, so report.md shows where to work next.
