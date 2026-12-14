# Training curriculum (stage by stage, forward only)

User's method (2026-12-10): get each stage to MCSR Gold pace from a real start before touching the next; when the whole
run is Gold, raise the target rank. No kits that skip earlier stages for training; don't assume a stage works.

Each step = a batch from WOOD with `"stopAfter": "<last stage of the step>"` in speedrun-autotest.json, on the two
test seeds (7162986239621896949, 5502007628406844707). Report: `tools/curriculum.py <runs>`.
Gate to unlock the next step: >= 5 of 6 runs finish the step, and the median time to it is at or under the Gold split
(or the derived target where MCSR has no matching split). Two failed gates on the same cause -> fix, rerun.

| Step | Stages | Gold target (MCSR Gold median) | Status |
|---|---|---|---|
| C1 | WOOD -> STONE_TOOLS | stone_tools 0:48 | PASSED 2026-12-10 (5/6 at Gold, median 43.5s) |
| C2 | -> IRON, SMELT (+ village beds, gold from chests) | derived: iron in hand by 2:00 | running |
| C3 | -> BUCKETS, FLINT, COBBLE, WATER, LAVA | bucket 2:35 | locked |
| C4 | -> PORTAL (guide exit gate: bucket, pick, sword, beds >= 5 (>= 3 after 5:00), gold armour) | nether_enter 2:53 | locked |
| C5 | -> NETHER_SCOUT, BASTION | bastion 3:48 | locked |
| C6 | -> PEARLS | pearls (guide 9:00) | locked |
| C7 | -> FORTRESS, BLAZE_RODS | fortress 8:14 / rods | locked |
| C8+ | blind travel, stronghold, end | stronghold 13:37, end 15:14, dragon 17:19 | locked |


**Milestone #5 (2026-12-12): End fight (isolated).** `tools/kits/end-dragon.json` kills the dragon and reaches the credits:
final 3-run soak 2/3 WIN (1:20.2, 1:03.8; 0 deaths; 6-7 beds in one `Landing` pass), earlier soak 2/3. Details in
`docs/DECISIONS.md` (2026-12-12). This is kit-based (not a curriculum row): the C4/C5 integration (Nether to Stronghold to
End arrival) still has to deliver beds >= 5, a water bucket, blocks and a sword to this fight.

**Milestone #6 (2026-12-12): C5 kit chain (STRONGHOLD -> FILL_PORTAL -> End).** `tools/kits/stronghold-fill.json` and
`tools/kits/stronghold-to-credits.json` (seed 42, `@near_stronghold 200` setup command): triangulation locks in ~26 s,
dig-down ~40 s, portal filled and entered in ~12 s, End arrival with beds 8 / water bucket 1 / sword (`end arrival kit` log
line). Chained run WIN at 4:43 (w1, 0 deaths). Open: 60 s stall bridging off the obsidian platform (see DECISIONS), one
death on the outer island (Enderman + dragon breath). Real Nether (C4) not yet connected: pearls/rods/eyes come from the kit.

> How to play each stage (movement settings, radar, blueprints, exclusions): see `docs/STRATEGIES.md`, which is canonical.

## Strategy notes for later stages (2026-12-11, not implemented yet)
- **Iron (C2):** one bucket only (`bucketTarget = 1`): 3 iron for the bucket + 1 for flint and steel = 4. A golem drops 3-5 iron; a 3-iron drop needs one more ingot and is RNG, so the gate does not penalise it.
- **C3 (single-bucket cast):** drop the early WATER stage; get the lava bucket first (Gold `bucket` split), cast beside natural water: pour lava into the mold, scoop water from the nearest source with the same bucket, pour it over the lava, repeat. Prefer cast sites close to both lava and water (`CastLayout`); reuse the existing "water refilled, back to the existing mold" path. Test with a LAVA-stage start loop before running full batches.
- **C4 (nether, guide 26.3):** pearls are the limit, not gold: hunt endermen in a warped forest while barters play out; take blaze rods only while passing a fortress (<= 60 s, guide E2). Cover from blaze fire with blocks/shield.
- **C5 (stronghold):** throw two eyes from different spots and triangulate; in the Nether divide overworld distances by 8 when choosing the blind-travel portal position.
- Stage numbering in this file (C4 = PORTAL, C5 = NETHER_SCOUT/BASTION) differs from where these mechanics fall in the guide's phase order (PEARLS/FORTRESS/STRONGHOLD); the notes above are by mechanic, not by curriculum row.

**C4 Nether kits (2026-12-13 overnight, not yet gated):** blaze stage 4/4 survive with fire res (3/4 reach 6 rods ~3:00), 1-3/4 without; pearls via endermen yield only 0-4 per 300 s; chain kit FORTRESS->EYES passed 2/8. Open blockers (burning, pearl yield, brute, portal relight) in docs/OVERNIGHT_2026-12-13.md.
