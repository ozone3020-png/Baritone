# MCSR Netherite Techniques — Bot Translation Roadmap (MC 26.3)

Reference for post-Gold optimization (Emerald -> Diamond -> Netherite).
Do NOT implement Diamond/Netherite items until the full Gold curriculum passes.

## Important Version & Bot Differences
- MCSR Ranked runs on MC 1.16.1 with filtered seeds and boosted barter RNG. This bot runs vanilla MC 26.3.
- **Never implement human F3 workarounds** (E-Ray, Pie-Ray, Boat Eye pixel zoom, Preemptive pie-chart spikes, pause-buffering). Use direct client world/entity APIs instead.
- **Never implement Dragon One-Shot** (too inconsistent for RSG; use One-Cycle first, Zero-Cycle later).

---

## Tier 1: Gold -> Emerald (Consistency + Clean Splits)
1. **Continuous Movement (All Stages)**
   - Minimize path cancellations and idle ticks between sub-tasks (e.g., craft/smelt while gathering nearby blocks).
   - Tune Baritone sprint-ascends, diagonal moves, and timeouts via `tools/autotune.py`.
2. **Hitless Bastion Execution**
   - Zero deaths beats raw speed. Keep brute distance, wear gold armor from Overworld when possible, and wall in immediately on E4 low health.
   - Trap/corral piglins for safe bulk bartering; run Warped Forest Enderman hunting under 2-high roofs in parallel for 26.3 pearls.
3. **Exact Vector Eye Triangulation**
   - Throw Eye 1 -> record exact entity origin & velocity vector (`EyeOfEnder`).
   - Move ~18 blocks perpendicular -> throw Eye 2 -> intersect rays to estimate stronghold chunk.
   - Target chunk coordinates `(4, y, 4)` for the starter staircase instead of digging randomly.
4. **Reliable One-Cycle Dragon Kill (+ Half-Bow Backup)**
   - Monitor `EnderDragonPhase` (`LANDING_APPROACH` / `LANDING`). Stand opposite the tall towers to encourage a predictable perch, then move/pearl to the fountain as soon as it snaps to center.
   - Place blast-protection block, then time bed explosions directly off `dragon.head` position and hurt-time ticks (4–6 beds) to avoid early/late detonations that cause dragon flips.
   - Carry a bow + arrows from bastion chests for half-bow damage if beds run short.

---

## Tier 2: Emerald -> Diamond (Cutting Minutes Off Travel)
1. **Multi-Opener Overworld Routing**
   - Add fast Ruined Portal (chest gold armor + obsidian + flint/steel) and Shipwreck openers alongside Village + lava-pool routes.
2. **Nether Terrain & Pearl Traversal**
   - Avoid basalt deltas when pathing between structures; use Ender Pearls to cross wide lava gaps or high cliffs once pearl surplus > target.
   - Add fall-clutching (water bucket in Overworld, hay bale / boat / pearl clutch in Nether) to allow aggressive downward paths.
3. **Rule-Guided Stronghold Navigation**
   - Check loaded chunks for `END_PORTAL_FRAME` and silverfish `SPAWNER` first.
   - If portal room is unloaded, explore using stronghold generation heuristics (prefer 5-way crossings and forward staircases; backtrack quickly from dead-end libraries, prisons, and storerooms).

---

## Tier 3: Diamond -> Netherite (Top-End Speed)
1. **Zero-Cycle Ender Dragon**
   - Skip waiting for a perch entirely: on End arrival, track the dragon's initial node height and flight vector (`DragonHoldingPatternPhase`).
   - Pillar/pearl to the matching obsidian tower setup, place blast-shield + bed chain (5–6 beds).
   - Use a timed bow shot to trigger knockback / halt `dragon.head` over the bed spot and chain double-bed detonations across invulnerability windows.
2. **Micro & Split Compression**
   - Eliminate all redundant container re-opens and tool swaps.
   - Measure every split gap against MCSR pace medians via `tools/curriculum.py` and prune the single slowest segment per cycle.