# Bastion Spec (C4)

Rules and invariants: see `CLAUDE.md` -> "State-Machine & Sandbox Rules". API calls: `MC26_3_API_CHEATSHEET.md`.

## Overworld-Entry Kit (`tools/kits/nether-bastion.json`)
No free gold ingots. Contents: `iron_pickaxe`, `iron_axe`, `iron_sword`, `golden_helmet`, iron armor, `shield`, `cobblestone 64`, `lava_bucket`, `oak_boat 2`, `flint_and_steel`, `white_bed 2`, `cooked_beef 16`.

## Nether-Exit Shopping List
| Item | Target | Source |
|---|---|---|
| Gold (fuel) | 36-54 ingot equivalents | mined `GOLD_BLOCK`s + Bastion chests |
| Ender Pearls | 12+ | bartering |
| Obsidian | 10+ | chests + bartering |
| Fire Resistance | 1+ potion | bartering |
| String | 24-48+ | chests + bartering (beds/bow) |
| Arrows / Spectral Arrows | 16+ | chests |
| Portal lighter | Flint & Steel or Fire Charge | kit / chests |
| Gear upgrades | Iron/Diamond/Crossbow/Enchanted armor | chests |

## Modular Extraction Plan (out of `SpeedrunProcess.java`)
Three isolated steps, one per test batch.

### Module 1: `BastionLootAndGold`
- Unified chest looting: 48-block scan, >= 5 s chunk-load hold before any `lootDone`.
- `DryMiner` gold-block mining with a `y >= 34` floor (keeps `TREASURE` above the magma-cube room).
- Remove the `entryY - 4` cap (it rejected 19/19 blocks).
- Log reject reasons on 0 candidates.

### Module 2: `BruteHandler`
- Ignore Brutes > 10 blocks away, behind walls, or riding a boat (`isPassenger()`).
- Boat/lava placement: verify in `tools/kits/test-brute-boat.json`. Use `gameMode.useItem` with synced hotbar slot and look vector (`BoatItem`/`BucketItem` use `Item.use`, not `useOn`; see cheatsheet).
- Brute-facing-first ground box-in stays as last-resort fallback.
- No 28-block `fighter.flee` detours during chest/gold approaches.

### Module 3: `PiglinBarter`
- Keep pocket/open bartering as the working baseline.
- Speedrun pit (1x1x2 walled alcove, place-and-break 1 `GOLD_BLOCK` for aggro, gravel collect) replaces it only after passing its own 1-worker sandbox kit.
