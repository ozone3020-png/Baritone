# Overnight run log, 2026-12-12 (autonomous until 06:30)

Goal: cut End dragon fight time (kit `tools/kits/stronghold-to-credits.json`, seed 42, w1 instance).

## Baseline (run 20261212-191500)
FAIL at DRAGON after 9:34, 1 bed bomb landed. ~5 min waiting for a perch; beds were saved for Landing while crystals lived
("saving beds for Landing" while the dragon was Sitting). Died to two 10-dmg dragon passes (9:20, 9:31) at 14 and 20 HP.

## Changes made (build 0.1.0+12121931)
- `EndFight.java`: bomb Sitting perches too with crystals alive (only last 2 beds reserved for Landing while dragon > 95 HP).
- `EndFight.java`: below 11 HP, retreat 18 blocks from a flying dragon (not on a live perch).
- Rejected: punching crystals (blast ~50 dmg at reach range). Needs a bow; later stage.

## Rules in force
One run per iteration, background, no polling. Stop at 06:30. Same bug fails twice: move to another confident task.

## Run results
(appended per run below)

### Batch 1 (w1, seed 42): WIN in 4:33, 0 deaths (baseline 9:34 FAIL)
First Landing at ~4:11 bombed 7 beds in 10 s (200 -> dead). Single sample; early perch may be luck. `tools/kit-test.sh` now takes `SEEDS="a b c d"` for per-worker seeds.

### Batch 2 (seeds 7/123/999/2024, build ...1931)
- seed 7: FAIL at DRAGON 3:17. `podium rim y=58` flush with ground, "NO usable stand" on all 4 sides -> melee fallback, died in breath (3x6 dmg).
- seed 123: FAIL at STRONGHOLD 0:02 (out of eyes while locating; kit/seed issue, not dragon).
- seed 999 (w1): never launched (no run log).
- seed 2024: STOP at STRONGHOLD (600 s limit, stuck surfacing for air in stronghold).
Fix: `EndFight.digStand` digs out the 2 stand cells when end stone buries all sides (uncovers "Would change" note in DECISIONS).

(Correction: batch 2 labels: w1=7 crashed at launch, w2=123 dragon death (podium y=58, no stand), w3=999 + w4=2024 stronghold-stage failures.)

### Batch 3 (w1=42, w2=7, w3=11, w4=55; build ...1950)
- seed 42: FAIL 6:57. Sitting bombs at 4:39 took 200->132 but the dragon healed back to 200 by 6:45 (crystals). Then Landing: 8 beds, dragon at 1 HP, out of beds, melee death. => Sitting bombs with crystals alive are wasted. REVERTED.
- seed 11: stand dug out OK (0,61,5) but breath (-6) then dragon pass (-10) at 14 HP -> died 4:13. Retreat threshold raised 11 -> 14.
- seeds 7, 55: FAIL at STRONGHOLD 0:00 (out of eyes while locating; kit/seed issue). Use seeds 42/123/11 for dragon tests.
Next: batch 4 SEEDS="42 123 11 42" with Sitting-bomb revert + retreat <=14 (build ...next).

### Batch 4 (w1=42, w2=123, w3=11, w4=42; Sitting-bomb revert + retreat<=14, build ...next-1950)
- seed 11: WIN 4:57, 0 deaths (stand dug out fine; first Landing bomb 4:40).
- seed 42 (w1): STOP at 600 s cap; first Landing only at 9:52 (long perch wait, crystals alive). No death.
- w2 (123), w4 (42): FAIL STRONGHOLD 0:00 "out of eyes". ROOT CAUSE: `AutoTest` sent the kit at `ticks == 60` exactly; slow world load under 4 parallel launches skipped it (no "test kit:" log line). FIXED (`kitSent` flag, `ticks >= 60`). Test-harness bug only.

### Batch 5 (w1=42, w2=123, w3=11, w4=42; kit fix in; build ...next)
- All 4 workers got the kit now. seed 123: WIN 5:26 (first Landing 5:08). seed 42 (w1): FAIL 7:24: 6 bombs took dragon to 14 HP, ran out of Landing window, died to a 10-dmg pass walking to the stand. seed 42 (w4): FAIL 6:56 died to passes at (1,62,49) i.e. 49 blocks out (waiting for breath far from the stand). seed 11: STOP 600 s cap, no Landing in 10 min, hit by passes far out (-30,61,19).
- Pattern: deaths/time loss happen when the bot is 20-50 blocks from the fountain under the dragon's circle. Change: out-of-position guard 40 -> 25 blocks.

### Batch 6 (w1=42, w2=123, w3=11, w4=42; guard 25)
- seed 42: WIN 7:09 (first Landing 6:49, 0 deaths). seed 123: FAIL 7:19 (breath -3 then pass -10 at 17 HP). seed 11: died in STRONGHOLD (not dragon; overworld stage). seed 42 (w4): FAIL 3:54 standing in a breath cloud, -6 x3 in 3 s while "dodging dragon breath".
- Breath deaths now 3 (193911, 202302, + earlier): Baritone GoalRunAway does nothing inside the cloud. Fix: `escaping the breath cloud` = face away from cloud centre + hold forward/sprint, no pathing. Build next.

### Batch 7 (escape-cloud v1): 3 dragon deaths (3:34, 2:47, 3:48), all standing still at the stand (0,61,5) in a cloud centred on us, status "escaping the breath cloud" but position unchanged.
Cause: v1 headed "towards the fountain" when the cloud was on top of us = into the blast wall/end stone notch. Fix v2: when cloud centre < 2 blocks away, run outward (away from origin). seed 11 died in STRONGHOLD again (overworld stage, not dragon).

### Batch 8 (escape-cloud v2: run outward): seed 42 WIN 6:23. Deaths: seed 42 4:05 at (1,61,17) and seed 123 3:28 at (5,58,0), both "escaping the breath cloud" yet unmoved. Snapshots: bot sits in a 1-block notch/dug pit with end stone on the exit side; walking forward cannot climb. seed 123 (w2 slot) died in FILL_PORTAL overworld (not dragon).
Fix v3: hold jump while escaping.

### Batch 9 (escape v3 +jump): 4 dragon deaths. seed 123 x2 (5,58,0): the DUG stand is a sealed 2-deep pit (surface top y=60, stand feet y=58, end stone on 3 sides); jumping cannot leave, so a breath cloud there = death. Fix: digStand also cuts a one-block step on the outer side (feet 59) so the pit is jumpable.
seed 42 w1: killed by an Enderman (2 x -7) while dodging breath (Enderman handling runs after the dodge/escape branches). seed 42 w3: bomb #1 at 4:05 then died 4:51 (not yet analysed).

### Batch 10 (pit step fix): seed 123 WIN 4:29 (pit fix works). 3 deaths (seed 123 6:55, seed 42 3:28 + 4:29), ALL by Endermen: -7 twice within ~1 s (20->13->6) while "holding the water / fighting an Enderman / eating". Enderman is now the top killer. Suspect: gaze aggro while escaping/dodging (horizontal facing). Change: escape facing 40 degrees down. Water bucket does not stop the hits.

### Batch 11 (escape faces 40 deg down): seed 123 WIN 5:39, seed 42 WIN 5:49; deaths: seed 123 6:29 (dragon pass -10, then -9 at 8 HP, bomb #3 had dragon at 97), seed 42 4:46 (breath -3 x2 then pass -10 at 14 HP). No Enderman deaths this batch.

---
# SUMMARY (written 21:07, stopped here to protect usage; autoContinueAtUsageLimit is off)
**Result:** dragon fight went from 9:34 FAIL (1 bomb) to WINs in 4:29-7:09 on seeds 11/42/123 (7 WINs, ~9 dragon deaths over 11 batches, 0 crashes of the mod). First Landing arrives 4:00-9:50 after End entry; once it lands, 6-8 beds kill in ~10 s.
**Fixes kept (all in `EndFight.java` unless noted):**
1. Retreat from a flying dragon at <= 14 HP (a pass does 10).
2. Out-of-position guard 40 -> 25 blocks (stay near the fountain).
3. `digStand`: when the island is flush with the podium rim (seeds 123/11) all stand cells are buried; dig the stand, plus a one-block exit step (otherwise a sealed pit that a breath cloud turns into a death trap).
4. `escaping the breath cloud`: inside a cloud, skip pathing, face away/down, sprint+jump out (outward if the cloud is on us).
5. `AutoTest.java`: kit commands sent at `ticks >= 60` (was `== 60`; skipped on slow loads -> "out of eyes" 0:00 failures). `tools/kit-test.sh`: `SEEDS="a b c d"` per-worker seeds.
**Tried and reverted:** bombing Sitting perches with crystals alive (dragon healed 132 -> 200 in 2 min; wasted 2 beds).
**Rejected:** punching crystals (blast ~50 dmg); bow needs string (later stage).
**Still open (ranked):** (1) perch wait 4-10 min because crystals alive: perch chance 1/(n+3) per target -> needs crystal clearing (bow) for zero-cycle; (2) deaths from dragon pass (-10) + breath at the stand, ~50% of runs: stand 5 blocks from the fountain is in the landing path; consider retreating when the dragon is in LANDING_APPROACH until it is perched; (3) Enderman -7 hits killed 4 runs in batches 9-10 (no cause fixed; facing-down change may help); (4) w1 launch race right after a previous run's shutdown; seeds 7/11/55 stronghold-stage deaths/stalls (not dragon).
**Verify first tomorrow:** run `SEEDS="42 123 42 123" ./tools/kit-test.sh tools/kits/stronghold-to-credits.json 4` for another sample; then decide between (2) and the bow/crystal work.

### Batch 12 (flee <=17 HP within 16 blocks; build 12122216; w1=42, w2=123, w3=11, w4=42)
4/4 WIN: 3:35 (w1), 4:46 (w2), 6:15 (w3), 3:41 (w4). 0 failures. (kit-test.sh printed "NO RUN LOG" because run logs are now only in autotest.log; results read from there.) Need a second sample to confirm.

### Batch 13 (same build 12122216; w1=42, w2=123, w3=11, w4=123)
3 WIN (4:41, 4:36, 3:57), seed 11 FAIL at FILL_PORTAL (overworld 300s budget; known non-dragon, frozen). 

# MORNING SUMMARY (22:30)
Flee threshold <=17 HP / 16 blocks (was <=14 / 14): 7/8 WIN over batches 12-13, 0 dragon deaths (previously ~50% dragon deaths). WIN times 3:35-6:15. Only failure: seed 11 FILL_PORTAL (Overworld, freeze applies).
Handoff: next sample `SEEDS="42 123 42 123"` to confirm; then crystal clearing (bow) for perch wait. Note kit-test.sh reports "NO RUN LOG" - read results from `speedrun-logs/autotest.log` per worker. Stopped to protect quota.

### Smoke test 2026-12-13 (build 12122216, SEEDS="42 123", 2 workers)
seed 42 FAIL at DRAGON 5:35 (1 death); seed 123 WIN 5:26. kit-test.sh now reports results correctly. Overall flee<=17 sample: 8/11 WIN, 1 dragon death.
