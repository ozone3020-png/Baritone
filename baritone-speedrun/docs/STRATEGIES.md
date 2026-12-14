# Java 26.3 Strategy Reference (canonical)

Source of truth for how `baritone-speedrun` should play. `docs/CURRICULUM.md` says *which stage* is being trained; this file says *how*.
`tools/train-stage.sh` prompts point here. Status tags: **[done]** implemented and measured, **[spec]** not implemented yet.

> Before implementing any Baritone setting below, check its exact name in `docs/MC26_3_API_CHEATSHEET.md` (do not `javap` jars); names marked `?` were not verified there.

## 1. Baritone movement and tick tuning [spec]

- Overworld (C1-C3, C5): `allowParkour = true`, `allowParkourAscend = true`, `allowParkourPlace = true`, `allowDiagonalAscend = true`.
- Near open Nether lava (C4): `allowParkour = false`, `allowDiagonalDescend = false`.
- `allowWaterBucketFall = true` in the Overworld while holding a water bucket; otherwise `maxFallHeightNoWater = 3`.
- `blockBreakSpeed = 1`?, `rightClickSpeed = 1` (2 during `PORTAL`), `jumpPenalty = 1.0`, `blockPlacementPenalty = 8.0` when holding >= 16 throwaway blocks, `cancelOnGoalInvalidation = false` while mining ore/logs.
- 45-degree air-strafe sprint-jumping: `SPRINT + JUMP + FORWARD + STRAFE_LEFT` with a +45 deg movement-yaw offset on straight segments >= 6 blocks, snapping back to 0 deg on landing ticks. 45-degree sneak bridging (`SNEAK + BACKWARD + STRAFE`) over Nether/End gaps.
- `Crafter.java`: batch container packets into a single tick; load the furnace as soon as `containerId` syncs.

## 2. Bot-native chunk radar (`World.java`, `DryMiner.java`) [spec]

`Villager` entities only sync within about 48-64 blocks, so find villages from blocks in loaded chunks (full render distance):
- Village radar: `BellBlockEntity`, `HAY_BLOCK`, `COMPOSTER`, `DIRT_PATH`, beds. (Today's village approach uses villager entities and triggered in 1 of 32 runs.)
- Cave / exposed-ore radar in `DryMiner.java`: scan loaded chunks below Y=62 for `IRON_ORE` adjacent to `AIR` or `CAVE_AIR` before digging blind vertical shafts.
- Spawner and chest radar: `MobSpawnerBlockEntity`, `ChestBlockEntity`, `MinecartChest` (chest minecarts: loot step [done], radar [spec]).

## 3. Stage blueprints

### C1-C2: iron (`bucketTarget = 1`) [done unless noted]
- 4-log start. 4 iron total: 3 for the bucket + 1 for flint and steel (`SpeedrunConfig.bucketTarget`).
- Golem fight: pillar 4-5 blocks so `feet >= golem.maxY + 1.0` while still within the 3.0 (+0.5 server leniency) attack reach. A 3-high pillar was hit in 14 of 59 fights (24% deaths); 4-5 high: 1 death in 32.
- A golem drops 3-5 iron; on a 3-iron drop fall back to a chest/minecart or ore for the 4th ingot [partly: chests and minecarts looted in the IRON stage]. A 3-iron drop is RNG and is not counted against the gate.

### C3: single-bucket cast [spec]
- Skip the standalone `WATER` stage when `bucketTarget == 1`: go from `BUCKETS` straight to `LAVA`.
- Score lava pools by `poolDist + 2.5 * nearestWaterDist`, preferring natural water within 12 blocks or blacksmith lava top-ups.
- Cast with one bucket: place water source -> pick the water back up -> pour lava. Reuse the existing "water refilled, back to the existing mold" path and `CastLayout`.
- Validate with a LAVA-stage-start loop before full batches.

### C4: Nether 26.3 [spec]
- Avoid bastion quadrants on the 432x432 Nether region grid: shift +/-432 blocks on X/Z if blackstone bastion structures appear.
- Primary C4 strategy is `BASTION_SPEC.md`: Bastion chests + gold-block mining + piglin bartering for pearls, obsidian, fire resistance and string.
- Fallback (`PEARLS`): farm any remaining pearls from Warped Forest endermen from a 2-high, 2-deep alcove or a 3-block pillar. Bartering is slow in 26.3 (2.13% pearl rate, about 15.6 gold per pearl), so budget gold accordingly.
- Open blaze spawners: 3-high netherrack roof plus a 2-block blast wall.
- Bastion looting, gold, Brute and barter design: see `BASTION_SPEC.md`.

### C5: stronghold and dragon [spec]
- Throw eye #1, read the `EyeOfEnder` velocity `(dx1, dz1)` from the entity stream after 3 ticks, strafe about 22 blocks perpendicular, throw eye #2, solve the exact 2D ray intersection `(targetX, targetZ)`.
- If the distance is > 600 blocks and obsidian >= 10, travel to `(targetX / 8, targetZ / 8)` in the Nether.
- End: place a blast-shield block at `(0, y, 0)` and detonate beds on dragon perch ticks where `dragon.hurtTime == 0`.

## 4. Explicit exclusions (do not implement)
- No 1.16.1 bastion pearl-bartering routes, no ocean monuments, no underwater magma-ravine portals.
- Zero `AutoTest` / curriculum-stage branching inside gameplay code (see `CLAUDE.md`): every optimisation applies identically to a full run. `AutoTest` may only start, end or time-limit a run.
