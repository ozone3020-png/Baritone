# Speedrun Bot Guide: Minecraft Java 26.3 (Wilderness Bound)

> **For the agent building the bot.** This replaces the 1.16.1 / MCSR Ranked guide as the target spec. The run structure is the same (portal → bastion → fortress → stronghold → dragon). But 26.3 changes the numbers, removes several 1.16.1 tricks, and adds some new considerations. Read §1 first: it lists what's different. Most of the strategy and fallback logic from the 1.16.1 guide still applies where this file doesn't override it.
>
> **Scope:** Offline / single-player only. MCSR Ranked runs on 1.16.1, so "Netherite tier" there means skill level, not a 26.3 ruleset. A bot isn't allowed in any official leaderboard category.
>
> **(verify)** marks numbers and mechanics taken from older versions or community sources that the agent should confirm in a 26.3 test world before relying on them.
>
> **Precedence:** §0 is binding. If anything else in this file, the 1.16.1 guide, or the agent's own reasoning conflicts with §0, **§0 wins.** The 1.16.1 guide's line "fortress first if no bastion found" is **superseded** by Rule 3 below.

---

## 0. Hard rules and phase gates (binding)

### 0.1 Why bastion comes before fortress
- Pearls are the bottleneck in 26.3 (§1). Bartering only produces pearls **while time passes**, so the gold has to be thrown as early as possible. Enderman hunting is then done while the barters play out.
- Rods are fast and predictable: one spawner gives 6–7 rods in a couple of minutes. Pearls aren't.
- The bastion gives gold armour, which protects the bot from piglins on the way to the fortress. The fortress gives nothing that helps in the bastion.
- **So the default order is always: BASTION → (warped forest) → FORTRESS.**

### 0.2 The rules
1. **Phase order is fixed:** `OVERWORLD → NETHER_SCOUT → BASTION → PEARLS → FORTRESS → BLIND_TRAVEL → STRONGHOLD → END`. The bot only moves forward along this list. Skipping or reordering is allowed **only** through an exception listed in 0.4. Any other transition is a bug.
2. **Seeing a fortress is not a reason to go to it.** In NETHER_SCOUT and BASTION, a visible fortress is only **recorded** (position saved in `knownFortress`). The bot must not path toward it.
3. **No bastion found ≠ go to the fortress.** If NETHER_SCOUT can't find a bastion, keep scouting until the scout budget is used up (0.3). Only then does exception E1 apply.
4. **Exactly one active goal.** The RunController holds one current phase and one Baritone goal. Modules may not set Baritone goals outside their own phase. A module that sets a goal while it isn't active is a bug.
5. **Exit conditions are checked, not assumed.** A phase ends only when its exit condition in 0.3 is true, or when its budget runs out and the listed fallback fires.
6. **Every transition is logged** with: from, to, reason (exit condition / budget / exception ID), elapsed time, key inventory counts. A transition without a logged reason is a bug.
7. **Beds are reserved.** Never place or use a bed outside the END phase unless `beds > 7`.
8. **Gold is for bartering.** Don't craft gold items except one armour piece (boots or helmet). All other gold is thrown to piglins.

### 0.3 Phase gates

| Phase | Entry condition | Exit condition (all must be true) | Budget | On budget expiry |
|---|---|---|---|---|
| OVERWORLD | Run start | Portal lit; has bucket, pick, sword; beds ≥ 5 (or beds ≥ 3 after 5:00) | 6:00 | Accept what you have; go to the nearest lava (Y≈−54 if needed) |
| NETHER_SCOUT | Arrived in the Nether | `targetBastion` set | 2:00 | E1 |
| BASTION | `targetBastion` set | Gold blocks reachable on the chosen route mined; chests on route looted; 1 gold armour worn; **all gold thrown** to penned piglins | 4:00 | Throw whatever gold you have, then go to PEARLS |
| PEARLS | Gold thrown | `pearls ≥ PEARL_TARGET` (12) | 5:00 | E3 |
| FORTRESS | Pearl exit met (or E1/E3) | `rods ≥ ceil(PEARL_TARGET / 2)` (6), or rods matching current pearls if fewer | 4:00 | Leave with `min(pearls, rods×2)` eyes |
| BLIND_TRAVEL | Fortress exit met | Stronghold position estimated from 2 eye throws | 3:00 | Throw a third eye from a new spot |
| STRONGHOLD | Estimate known | In the portal room, portal active | 4:00 | Widen the search at the dig site |
| END | Entered the End | Dragon dead | — | — |

`PEARL_TARGET` = 12 by default (verify against eye break rates in 26.3).

### 0.4 Allowed exceptions (the only legal ways to break the order)

| ID | Condition (all must be true) | Allowed action | Return to |
|---|---|---|---|
| **E1** No bastion | NETHER_SCOUT budget used up **and** no bastion block (gilded/polished blackstone bricks) seen | Go to FORTRESS (use `knownFortress` if set). While in the fortress, keep scanning for bastion blocks | BASTION as soon as one is found; then PEARLS |
| **E2** Fortress in the way | The fortress lies on the straight path to `targetBastion` (within 16 blocks of the line) **and** a blaze spawner is visible within 24 blocks | Kill blazes **only while passing**, max 60 s, then continue to the bastion | BASTION |
| **E3** Pearl stall | PEARLS budget used up and `pearls < PEARL_TARGET` | Go to FORTRESS for rods, then come back to the warped forest | PEARLS (until the target is met) |
| **E4** Low health | Health < 6 hearts, any Nether phase | Retreat: wall in, eat, regenerate | Same phase as before |

There are **no other exceptions.** "The fortress was closer", "the fortress was visible first" and "rods are faster" are **not** valid reasons.

### 0.5 Bastion vs fortress decision (pseudocode)
```text
on enter NETHER_SCOUT:
    scan visible/loaded chunks
    record knownFortress if seen          # record only, never path to it
    if bastion seen:
        targetBastion = nearest bastion
        -> BASTION
    else if scoutTime > SCOUT_BUDGET:
        -> FORTRESS via E1
    else:
        pick next scout direction away from basalt deltas
        (bastions never spawn there)

on enter BASTION:
    classify type (housing / stables / bridge / treasure)
    load the route for that type
    if fortress on the straight path and spawner visible:
        E2 (max 60 s)
```

### 0.6 Required tests for the agent
Before full runs, the agent must write and pass these scenario tests (practice worlds or a mocked RunController):
1. **Fortress visible from the portal, bastion 150 blocks away** → bot goes to the bastion. Fortress is recorded, not visited.
2. **Fortress visible, no bastion within scout budget** → E1 fires only after the budget is used up; it's logged as E1.
3. **Bastion found while the bot is in the fortress under E1** → bot leaves the fortress after the current rod target, or immediately if rods ≥ 6, and goes to the bastion.
4. **Fortress directly between the portal and the bastion** → E2: ≤ 60 s of blaze killing, then the bastion.
5. **Pearls < 12 after the PEARLS budget** → E3 to the fortress, then back to pearls.
6. **Any phase transition without a logged reason** → test fails.

---

## 1. What changes from 1.16.1 → 26.3

| Area | 1.16.1 (MCSR) | 26.3 | Effect on bot |
|---|---|---|---|
| **Piglin pearl barter** | ~4.7%/barter, 4–8 pearls | ~2.2%/barter (10/459), **2–4 pearls** (verify the 26.3 loot table) | Roughly **4× fewer pearls per gold**. About 180–190 gold ingots for 12 pearls by bartering alone. Bartering can no longer be the only pearl source. |
| **Piglin string barter** | Common | About 3× rarer | Beds from string are impractical. Get beds in the overworld. |
| Obsidian / fire res / crying obsidian barters | Common | Rarer | Plan to cast portals with buckets, and don't count on fire res. |
| **Piglin brutes** | Don't exist | Spawn in bastions, always hostile, axe damage | Bastion routes need combat/avoidance logic. Wear armour. |
| **F3 pie chart** | Works for finding chests/spawners | Broken since 1.17 | No pie-ray / E-ray. The bot locates structures from block data or by sight. |
| **Magma ravines** | Common ocean Nether entry | Gone (1.18+) | Remove the magma-ravine branch. |
| **World height / lava** | Y 0–256, lava lakes around Y11 | Y −64 to 320. Caves below about **Y −55** fill with lava (verify) | The deep-lava fallback is "dig toward Y ≈ −54", not Y11. |
| **Strongholds** | Shallower | Generate deeper (1.18+) | More digging at the end of triangulation. |
| **Trial chambers** (1.21+) | — | Exist (deepslate layer): breezes, wind charges, mace | Optional. Usually not worth it in Any% (see §6). |
| **Straw beds** (26.3) | — | Crafted from 3 hay bales → 4 straw beds. **Can't be used in the Nether or End; they're destroyed instead of exploding** | **Useless for bed-bombing.** Only regular (wool) beds work for blazes and the dragon (verify that regular beds still explode in 26.3). |
| Abandoned camps (26.3) | — | Tent, straw beds, chests/barrels, a hidden copper chest, explorer maps | Low value for Any%. Copper-tier loot at best. Only loot one if it's directly on the path. |
| Nether structure regions | 27-chunk regions, fortress ~40% / bastion ~60% | Same structure-set system (verify spacing/weights) | Region logic still works for guessing where the other structure is. |
| Stronghold ring 1 | 1280–2816 blocks, 3 strongholds | Same (verify) | Blind-travel numbers unchanged. |

**Biggest strategic shift:** In 1.16.1 the run is limited by gold and bastion speed. In 26.3 it's limited by **pearls**. The bot has to combine bartering with **enderman hunting in warped forests**.

---

## 2. Run plan for 26.3

```
OVERWORLD (≤ 5 min)
  loot start → iron (bucket, pick, shears/sword) → WOOL BEDS (5–7) → food → lava → portal
NETHER (strict order, see §0)
  1. NETHER_SCOUT: find the bastion (record any fortress, don't go to it)
  2. BASTION: gold → pen piglins → throw ALL gold
  3. PEARLS: hunt endermen in a warped forest while the barters play out;
             collect barter drops; stop at 12 pearls
  4. FORTRESS: 6–7 blaze rods, then leave
  Only exceptions E1–E4 in §0.4 can change this order.
BLIND TRAVEL (nether ~200–220 from 0,0) → triangulate → dig to stronghold (deeper now)
END: one-cycle with wool beds (zero-cycle only if conditions are perfect)
```

### Time budgets (rough, verify by measuring the bot's own runs)
There's no Netherite-level 26.3 meta to copy, so these are starting values to tune:

| Split | Target | Hard limit → fallback |
|---|---|---|
| Enter Nether | 3:00 | 6:00 → dig to lava at Y≈−54 |
| 12 pearls in hand | 9:00 | 13:00 → switch fully to enderman hunting |
| 6 blaze rods | 11:00 | 15:00 |
| Enter End | 14:00 | — |
| Dragon dead | 16:00 | — |

---

## 3. Overworld (26.3)

### 3.1 Leave the overworld with
| Item | Priority | Notes |
|---|---|---|
| Bucket (+ water) | Critical | Portal casting, fall saves |
| Flint & steel | High | Fire charges are rarer from barters |
| Iron pickaxe (stone minimum) | High | |
| **Sword (iron if possible)** | **High** | Needed for enderman hunting and brutes |
| Axe, shovel | Medium | |
| **Shears or a way to kill sheep** | **High** | Wool for beds. Shears give 1–3 wool per sheep, killing gives 1 |
| **5–7 regular beds** | **Critical** | Village beds are the fastest. Don't count on string barters |
| Iron armour pieces | Medium | Brutes; also lets one gold piece + iron protect you |
| Food | High | Endermen + brutes cost health → more food |
| Gold armour piece (1) | Critical before piglins | Ruined portal chests often have gold |

### 3.2 Starts (no Ranked seed filter, so any start is possible)
- **Village:** Best overall. Beds, iron golem, hay (bread). Take every bed. Don't make straw beds from hay; they're useless in the Nether and End.
- **Ruined portal:** Gold armour, flint & steel, obsidian. Complete the portal with lava casting.
- **Desert temple:** Gold, iron, TNT. Deserts have no sheep, so beds must come from elsewhere.
- **Shipwreck / buried treasure:** Iron and food, but no magma ravine afterwards. You need a surface lava pool or deep lava.
- **Abandoned camp (new):** Only if it's on the way. Explorer maps aren't useful for Any%.
- **Trial chamber:** Skip (see §6).

### 3.3 Nether entry (fallback order)
1. Surface lava pool + bucket cast
2. Ruined portal completion
3. Lava in caves/ravines near the surface
4. **Dig toward Y ≈ −54**, where cave lava is common. Strip-mine down in a staircase and keep water ready.

---

## 4. Nether (26.3)

### 4.1 Finding structures without the pie chart
- **By sight:** blackstone (bastion), nether brick (fortress), blue-green fog and trees (warped forest).
- **Bot advantage:** scan loaded chunks for `minecraft:gilded_blackstone`, `minecraft:polished_blackstone_bricks` (bastion), `minecraft:nether_bricks` (fortress), and `minecraft:warped_nylium` (warped forest).
  - If the goal is human-like play, limit scanning to blocks in line of sight. Otherwise full chunk scanning is fine for an offline bot. Pick one and keep it consistent.
- Region logic: bastion and fortress each take one 27×27-chunk region; neighbouring regions likely hold the other (verify).
- Bastions never spawn in basalt deltas (verify still true).

### 4.2 Pearls: two sources at once
**A. Bartering (bastion)**
- Mine gold blocks (9 ingots each) and loot chests.
- Trap piglins in a 1-deep hole or a fenced pen away from brutes, then throw gold in batches.
- Expect ~0.15 pearls per ingot (verify). Use all gold. Don't wait on bartering when hunting is faster.

**B. Enderman hunting (warped forest)**
- Each enderman drops a pearl 50% of the time (+1 max per Looting level).
- **2-high ceiling trick:** Stand under a roof exactly 2 blocks high. Endermen are 3 blocks tall and can't reach you. Provoke them (look at them or hit them), then hit their legs.
- Don't fight in open water/lava areas. Endermen teleport away when damaged by water.
- About 24 kills for 12 pearls with no Looting.

**Combined plan:** Pen the piglins → throw all the gold → hunt endermen nearby while the barters play out → collect the barter drops → repeat until pearls ≥ target.

### 4.3 Bastions with brutes
- Brutes are always hostile, even if you wear gold. Treat every bastion route as combat.
- Avoid melee in the open. Pillar up, wall them off with blocks, or fight from a 1-wide corridor.
- Treasure and stables are the most dangerous types. Housing and bridge are usually safest.
- Opening chests or mining gold still angers normal piglins.

### 4.4 Fortress
- Same as 1.16.1: 6–7 rods, cover with gaps, kill blazes at the spawner.
- **Bed blazes** still work with **regular beds only**. Each one costs a bed you'd otherwise use in the End, so only do this if you have spare beds.
- Fire res is rarer. The bot shouldn't count on it, and should avoid lava paths (Baritone setting, §7).

---

## 5. Stronghold and End

### 5.1 Blind travel / triangulation
- Unchanged in principle: ring 1 is 1280–2816 blocks from 0,0 (verify). Make the blind portal about 200–220 blocks from 0,0 in the Nether.
- Throw two eyes from different positions and compute the intersection.
- **Strongholds are deeper:** expect to dig further down at the predicted location. Dig in a staircase, never straight down without checking.

### 5.2 End
- **Beds: regular wool beds only.** Straw beds are destroyed, not exploded. 5–7 beds.
- **One-cycle** is the default: wait for the perch, place a bed next to the dragon's head with a block shielding you, explode it, repeat.
- **Zero-cycle** only if the dragon's approach is clear and you have ≥ 6 beds.
- **Fallback:** bow and crystals, or melee during perches.

---

## 6. Optional 1.21+ tools (usually skip)

| Tool | Source | Use | Verdict |
|---|---|---|---|
| Wind charges | Breezes (trial chambers) | Vertical mobility, knockback | Trial chambers are deep and dangerous. Not worth a detour |
| Mace | Heavy core (ominous vault) | Big fall-damage hits | Far too slow to get |
| Trial keys / vaults | Trial chambers | Random loot | Skip |
| Explorer maps | Abandoned camps | Point to other structures | Not useful for Any% |
| Copper tools/armour | Abandoned camps, crafting | Between stone and iron | Only if iron is missing |

---

## 7. Bot architecture

### 7.1 Platform
- **Minecraft 26.3, Fabric, Java 25.** 26.x is unobfuscated, so the code uses Mojang names directly. That makes porting mods easier.
- **Baritone:**
  - The official cabaletta builds stop at the 1.21.x line.
  - The `dekrom/baritone` fork has Fabric builds for **26.1 and 26.2** (release 1.3.0) with an API jar. Check for a 26.3 build. If there isn't one, porting from the 26.2 branch is the shortest path, since 26.2 → 26.3 had mostly data-pack/number-provider changes.
  - Depend on the **API jar** (`baritone-api-fabric-*.jar`) so the bot's mod drives Baritone through code, not chat commands.

### 7.2 Module layout
```
speedrunbot/
├─ RunController            state machine: phase, timers, budgets, fallbacks
├─ Perception
│   ├─ StructureScanner     bastion / fortress / warped forest / village / lava / ruined portal
│   ├─ InventoryState       counts: pearls, rods, beds, gold, iron, food
│   └─ ThreatTracker        brutes, hoglins, blazes, ghasts, endermen, dragon
├─ Phases
│   ├─ OverworldLoot        per start type
│   ├─ PortalBuilder        bucket casting, ruined-portal completion, lighting
│   ├─ BastionRunner        per bastion type, gold mining, piglin pen
│   ├─ Barter               throw gold, collect drops, keep count
│   ├─ EndermanHunter       2-high roof setup, provoke, kill, pick up
│   ├─ FortressRunner       spawner search, cover build, blaze kills
│   ├─ BlindTravel          nether coords, portal, eye throws, triangulation
│   ├─ StrongholdNav        dig down, find the portal room, fill eyes
│   └─ DragonFight          perch detection, bed placement, explosion timing
├─ Combat                   target selection, crits, shield/blocks, retreat
└─ BaritoneBridge           wraps goals, settings, cancel/resume
```

### 7.3 Baritone's job vs custom code
| Baritone (pathing) | Custom code |
|---|---|
| Walking/sprinting to a goal (`GoalXZ`, `GoalBlock`, `GoalNear`, `GoalGetToBlock`) | All combat (golem, brutes, blazes, endermen, dragon) |
| Mining targets (`getMineProcess().mine(...)`) | Portal casting (water/lava placement order) |
| Exploring (`getExploreProcess()`) | Bartering (throwing items, pen building) |
| Nether travel to coordinates | Bed placement + explosion timing |
| Digging staircases to a Y level (`GoalYLevel`) | Eye throws + triangulation maths |
| | Structure classification and route choice |

Core API pattern (check names against the fork's API jar):
```java
IBaritone b = BaritoneAPI.getProvider().getPrimaryBaritone();
b.getCustomGoalProcess().setGoalAndPath(new GoalXZ(x, z));
b.getMineProcess().mine(64, Blocks.GOLD_BLOCK);
b.getPathingBehavior().cancelEverything();   // before any custom action
```

### 7.4 Baritone settings per phase (verify names in the fork)
| Phase | Settings |
|---|---|
| Overworld | `allowBreak=true`, `allowPlace=true`, `allowSprint=true`, `allowParkour=true` |
| Nether, no fire res | Avoid lava, `allowWaterBucketFall=false` (water evaporates), throwaway blocks = netherrack/cobble |
| Bastion | Avoid breaking gold blocks/chests while path-finding (piglin aggro), `mobAvoidanceRadius` up for brutes |
| End | Throwaway = end stone/cobble; no breaking obsidian pillars |

### 7.5 Decision rules (core logic)
**§0 is the decision logic.** Implement the phase gates (§0.3) and exceptions (§0.4) as data in the RunController, not as scattered if-statements in modules. Additional rules:
1. **Run pearl sources in parallel** inside the PEARLS phase: barter drops keep coming while the bot hunts endermen nearby.
2. **Health gates.** Retreat and eat below ~8 hearts in the bastion. Avoid melee with brutes below ~12 hearts.
3. **Log everything:** phase times, transitions with reasons, deaths with cause, pearls per source, beds used. Use the logs to tune budgets.

### 7.6 Enforcing the order in code
```java
enum Phase { OVERWORLD, NETHER_SCOUT, BASTION, PEARLS, FORTRESS,
             BLIND_TRAVEL, STRONGHOLD, END }

// The only method allowed to change phase.
void transition(Phase to, String reason) {
    if (!isForwardOrAllowedException(current, to, reason))
        throw new IllegalStateException(
            "Illegal transition " + current + " -> " + to + " (" + reason + ")");
    log(current, to, reason, elapsed(), inventorySnapshot());
    baritone.getPathingBehavior().cancelEverything();
    current = to;
    phaseStart = now();
}
```
- `isForwardOrAllowedException` accepts the next phase in order, or a transition matching one of E1–E4 whose conditions are true **right now**.
- Modules ask the RunController for permission before setting a Baritone goal. A goal request from an inactive module is rejected and logged.
- The structure scanner only **reports** positions (`knownFortress`, `targetBastion`, `warpedForest`). It never sets goals.

### 7.7 Training/testing setup
- Build practice worlds per phase (bastion type ×4, fortress, End). Use commands/datapacks to give the starting inventory, and test each module alone before running full seeds.
- Run batches of random seeds and track completion rate and median time. Consistency comes before speed.
- Record each "(verify)" item from this guide in a test log once confirmed or corrected.

---

## 8. Glossary additions (26.3)
| Term | Meaning |
|---|---|
| Brute | Piglin brute; always hostile, heavy axe damage |
| Warped forest | Nether biome where endermen spawn heavily; main pearl source in 26.3 |
| 2-high roof | Standing under a 2-block ceiling so endermen can't reach you |
| Straw bed | 26.3 single-use bed; destroyed (not exploded) in the Nether/End |
| Abandoned camp | 26.3 overworld structure; low Any% value |
| Trial chamber | 1.21 deepslate structure with breezes; skip in Any% |
