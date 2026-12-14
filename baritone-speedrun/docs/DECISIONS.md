# Architecture decisions and milestones

Newest first. Each entry: what was decided, why, and what would change it.

## 2026-12-12 (C5 stronghold -> End, Milestone #6)
- **Throws:** 2nd throw uses a ~100-block perpendicular baseline (was ~800 blocks, 7 min); later throws step <= 400 blocks
  toward the estimate. First sighting of the eye entity is awaited up to 2 s (the 5-tick limit caused "lost track").
- **Dig-down:** an eye that dives, or stronghold bricks (y < 50) in loaded chunks, starts `S_DIG` (path to the bricks, else
  `GoalYLevel 30`), then `S_SEARCH` (unvisited brick floors, 8-block cells, tunnel fallback). Frames seen -> `S_FRAME`.
- **Portal entry:** the portal sits over lava, so Baritone cannot path onto it. Walk in by hand only at portal level
  (`y >= centre.y - 0.05`, <= 3.5 horizontal); otherwise path to `portalRimGoal` (standable cells 2-3 out on the cardinal sides).
  Silverfish ignored once the portal is lit (HP > 8). `allowWaterBucketFall` off in STRONGHOLD/FILL_PORTAL.
- **Water bucket:** `WaterSafety.noPour` only when an `END_PORTAL` block is within 2.5 blocks (falling through the lit portal
  lands in lava before the teleport); the room's outer lava pools still use the bucket (a death when it was room-wide).
- **Test setup:** `@near_stronghold <dist>` in a kit's commands (AutoTest) teleports to dry land near the real stronghold.
- **Open (2 failed fixes, ask before a third):** End obsidian platform bridging stalls 60 s at x=98 on every arrival
  (`EndFight.bridge`). Creeping forward when `placeBlockAt` returns false did not help; maybe it returns true while the server
  places nothing. Next step: log bridge state per second and read the stall snapshot before changing logic.

## 2026-12-12 (End fight, Milestone #5)
- **Milestone #5:** isolated End fight (`tools/kits/end-dragon.json`) kills the Ender Dragon and reaches the credits.
  Final soak on `0.1.0+12121731`: 2/3 WINs (1:20.2 and 1:03.8, 0 deaths, 6-7 beds in one `Landing` pass, -1.0 self-damage
  per bed over all 20 detonations); the miss was a bed held at headDist 5.3 against a 5.2 gate. Code: `EndFight.java`.
- **Podium:** the rim is bedrock at distance 3 on the axes (not 4). `findPodiumY` takes the highest bedrock with air
  above in the ring 2.5-5 from centre (skips the torch pillar) and logs a layout map once.
- **Stand/bed geometry:** stand only at `y = podiumY` on the axis at distance 5 (a side whose ground is `podiumY` would put
  us a block closer to the blast: unused). Pedestal block on the rim, bed foot at distance 3 / head at 2 on
  `y = podiumY+2`, 2-high blast wall at distance 4 placed by clicking the block below (never next to a bed) before the bed.
  `onStand` = exact height, centred within 0.35, hitbox clear of the wall; hard guard: feet >= 1.7 below the bed.
- **When to bomb:** clicking a bed explodes at its HEAD cell, so gate on `dragon.head` to `head(standIdx)`: <= 4.1 in
  `LANDING` (grazing at 4.2 only did 15-20), <= 5.2 in `Sitting*`/`Takeoff`. Landing hits do not count towards the 50-HP
  sitting takeoff cap. While any End crystal lives (it heals the dragon) save beds for `LANDING` unless the dragon <= 95 HP.
  Never switch stands on a live perch (the head turns onto the prepared bed); only between perches and only if a cloud
  covers the stand while the dragon is > 20 away. Beds stay in the inventory until the head is within 7.
- **Bed protection:** no bed is placed while a dragon sub-entity box overlaps either bed cell; a detonation that did no
  damage triggers a 20-tick cooldown (5 beds were lost in 1.7 s without it).
- **Survival:** breath clouds are judged at their final radius 7 with a fixed 14-block run-away goal (a radius-dependent
  goal went INACTIVE inside the cloud); on a live perch leave only when inside the cloud; hold only if every side is
  covered; path to the stand is held while a cloud lies on the line. Eating is cancelled near clouds or hostiles < 4.
  Fire touching the hitbox (3x2x3 scan) is punched out every tick. Angry Endermen (< 4.5): place the water bucket at the
  feet and hold in it (on a live perch keep bombing), scoop 15 ticks after the last one; never chase one off a perch
  stand; look ~70 degrees down while idle.
- **2026-12-12 (run 191500 died 9:34, 1 bomb in 9 min):** with crystals alive, Sitting perches are now bombed too (only the
  last 2 beds are saved for Landing while dragon > 95 HP). Below 11 HP keep 18 blocks from a flying dragon (a pass does 10).
  Crystal punching rejected: a crystal blast is ~50 damage at reach range; clearing needs a bow (later stage).
- **Would change:** with the 50-HP cap, a no-crystal variant (crystals destroyed first) could use Sitting hits freely;
  digging out the `podiumY` end stone would reopen the sides that are currently unusable.

## 2026-12-10 (route correction)
- **Mistake corrected (user):** the nether route went straight to the fortress. The guide's plan is bastion first
  (gold, one gold armour piece, barter for pearls / fire resistance / obsidian / string; endermen in the warped
  forest in parallel), then the fortress. Without fire resistance the blaze fight was much harder than it should be,
  and time went into blaze micro-tuning instead of the route. New stage BASTION between PORTAL and FORTRESS
  (budget `bastionBudgetSec` 240 s, search `bastionSearchSec` 60 s, then on to the fortress); fire resistance is
  drunk before engaging blazes. Rule for the future: check the guide's route order before tuning any stage.

## 2026-12-10 (guide)
- **The user's Speedrun_Bot_26.3_Guide.md is now the target spec** (status: docs/GUIDE_26_3_STATUS.md). Main shifts:
  pearls, not gold, are the 26.3 bottleneck (barters ~4x worse) -> enderman hunting + bartering; 5-7 wool beds from
  the overworld for the End (straw beds useless); phase budgets trigger fallbacks instead of retries; deep-lava
  (y -54) is the last nether-entry fallback (this reverses the earlier "deep lava never worth it").
- MCSR Ranked splits stay as the skill yardstick (they're 1.16.1); the guide's 26.3 budgets are pace `guide_26_3`.
- Not adopted: the guide's module layout (§7.2) as a rewrite. The existing process is extended toward it piece by
  piece, as agreed earlier (no rebuild).

## 2026-12-10
- **Milestone: first bucket-cast portal completed and entered** (kit test from LAVA, practice seed): 4:19 from
  lava bucket to nether. Too slow for Gold (whole overworld 2:53) but the mechanism works end to end.
- **Decision: build the portal mold by hand, not with Baritone's builder.** The builder dug shafts, fell into caves
  and died in lava; the mold is ~16 placements, which a direct placer finishes in 10-20 s. Builder kept as no fallback.
- **Decision: curtain source at y4 beside the frame's top row, with a pit under the curtain, no cap row.** Every
  part was forced by a live failure (unplaceable cap, water spreading into the bottom cell, flooding of the top cell).

## 2026-12-09 (later)
- **Confirmed by the user:** roadmap order (finish the route, then the decision engine); Java is fine as long as it works.
- **Goal: Netherite pace.** Bundled MCSR Ranked medians (120-150 completed matches per rank): Gold finish 17:29,
  Emerald 13:47, Diamond 11:23, Netherite 9:40 (nether entry 1:53, end entry 8:37). The bot's target climbs
  `paceLadder` Gold → Emerald → Diamond → Netherite after 3 runs in a row at pace on every split reached (min 3 splits,
  "iron" excluded because ranked players loot it). Logged in calibration.log, shown on the HUD.
- **No regressions:** every build is stamped (`0.1.0+MMddHHmm`), every run row records its build, and report.md
  compares the latest build with the previous one per stage (reach rate, median time) and flags REGRESSION.
  Install with `tools/install.sh` (removes older jars).

## 2026-12-09
- **Decision: keep the intelligence in-process (Java, inside the Fabric mod) for now.** Baritone, game state and
  input all live in the client; a tick-level loop needs them with no latency. A Python bridge would add a protocol,
  a second process and failure modes before there is anything for Python to learn from. Revisit when there are
  thousands of logged decisions to train on (then: export logs to Python offline first, live bridge only if needed).
- **Decision: no vision.** Game state is read directly (blocks, entities, inventory). Vision would only re-derive
  what the client already knows exactly. Screenshots stay as a debugging aid.
- **Decision: route = MCSR overworld formula** (loot/golem iron, buckets, cast portal at a lava pool), measured
  against MCSR Ranked Gold splits fetched from api.mcsrranked.com.
- **Decision: test on a scouted practice seed first** (7162986239621896949: village + golem + castable lava), then
  random seeds once the route completes.
- Milestone: stone tools at Gold pace (0:45–0:55 vs 0:48 median).
- Milestone: golem kills from a pillar with no damage.
- Milestone: self-test, grind script, seed scout, HUD and progress bar working.
- Milestone (2026-12-10): C1 passed Gold gate: 6/6 runs at or under target, median 44.2s (train-stage.sh).
- Milestone (2026-12-10): C1 passed Gold gate: 5/6 runs at or under target, median 43.5s (train-stage.sh).

## 2026-12-12 (overnight End tuning; see docs/OVERNIGHT_2026-12-12.md)
- Sitting-bomb with crystals alive reverted (healed back to 200). Kept: flee <= 14 HP from a flying dragon, 25-block fountain guard,
  `digStand` (+ exit step) for flush-rim seeds, breath-cloud sprint-jump escape, AutoTest kit-send fix. Dragon fight: 9:34 FAIL -> 4:29-7:09 WINs on 3 seeds.
- 2026-12-12 (late): flee from flying dragon raised to <=17 HP within 16 blocks; 7/8 WIN, 0 dragon deaths in 2 batches.
- 2026-12-13: seed 11 FILL_PORTAL fail (batch 13): bot idle for ~4 min at (-1103,-14,797) in a cave pocket ("portal 0/12 eyes, carrying 14"), "stuck down a hole -> towering up by hand" repeated every 30 s without leaving (ceiling is solid stone; towering needs digging). Not a clear low-risk fix; left for later (Stronghold stage, no new Overworld work under the dragon-first freeze).
- 2026-12-13: `tools/kit-test.sh` no longer says "NO RUN LOG": run-*.log is only written for some runs (fails); results now always printed from autotest.log.

## 2026-12-13 (overnight C4; see docs/OVERNIGHT_2026-12-13.md)
- Kits for C4 isolate stages via `@nether fortress|bastion|warped` (AutoTest setup only; the run does not know where it is). Chain: `nether-chain.json`.
- Blaze fight: an unfinishable pocket no longer blocks fighting (15 s give-up); in-reach blazes are hit down to 5 hp instead of shielded; shield time-share; stop eating near any melee mob or in fire. Result with fire res: 4/4 survive, 3/4 six rods in under 3:25.
- Piglins are neutral while we wear gold (Fighter.isHostile); allowWaterBucketFall off in the Nether; PEARLS exits to RETURN at its 300 s budget when rods are done.
- Rejected: stare-and-wait Enderman hunting (no better than chasing, kept behind `STARE_HUNT=false`).

## 2026-12-13 (BASTION milestone: barter pocket + Brute box-in; nether-bastion kit, seeds 42/7/123/999)
- Piglin Brutes are never meleed (Fighter.isHostile false) and ignore gold; their golden axe disables the shield, so a shield is no defence (two hits of -8.6 kill).
- Barter pocket (`pocketStep`): walled 1x1x2 + roof, feet level closed all round, one eye-height window towards the nearest piglin whose lane (3 cells at eye height) is open. A window at feet level made thrown ingots drop back at our feet (self-pickup, 0 pearls from ~60 gold). Throw cadence 60 ticks (45 with >= 2 piglins), `ingotOnFloor` blocks a throw for at most 7 s. Fire/lava/magma within 3 blocks rejects a site; fire inside is punched out; 25 s without a throw gives the pocket up; loot within 5 blocks is fetched by opening the foot cell below the window. Window is plugged when a Brute is within 3.5.
- Brute handling (`control`, Nether): detect at 16 blocks (12 without line of sight above 5 dy); inside the pocket stay; pocket <= 6 away and closer than the Brute and lava-free: walk back; else `emergencyBox` (E4 cells on the spot, needs >= 9 throwaway and a solid floor, 25 s cap, fights a Hoglin within 2.5 instead of shielding); else flee to `netherArrival` (lava-checked) / GoalRunAway. Flee triggers debounced (5 s); only brute time after the first pocket counts towards leaving BASTION.
- Gold routing: gold blocks are harvested only after the first pocket ran dry and no Brute has triggered; depth cap min(4, maxDescend) below the entry y, no gold within 2 of lava/fire; per-type avoid (HOUSING/TREASURE low gold, STABLES wall-side gold).
- Rejected: pillaring from Brutes (they hit from ledges before a 3-block tower is done), open-room fleeing (3 deaths), 4-side drop scan before boxing in (refused most bastion floors).
- Result (build 0.1.0+12131023): 3/4 survive; pearls remain luck-limited (~1%/ingot, +0..+4 per run). Open: Brute still two-shots a bot that is caught with < 9 throwaway or no solid floor.
