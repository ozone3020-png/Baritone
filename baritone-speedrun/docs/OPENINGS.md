# Openings (C2b) - what the bot does with structures near spawn

Rules: loaded-chunk information only (no /locate, no seed lookups), nothing keyed to AutoTest, 1-bucket meta (iron target 4: 3 bucket + 1 flint and steel).
`OpeningPlanner.scan` runs at 2 s of WOOD and logs `opening: <kind> at <pos> (<why>), budget <s>, iron target 4` (scaffold: logging + budgets; the stages do the work).

| # | Opening | Status |
|---|---|---|
| 1 | Village + blacksmith skips | DONE 2026-12-12: weaponsmith (grindstone) chests are looted before the pickaxe; a pickaxe held on entry skips WOOD_TOOLS; >= 6 iron ingots (or >= 3 with >= 10 obsidian) craft the iron pickaxe at once; >= 10 obsidian skips BUCKETS/WATER/LAVA (and COBBLE with >= 7 throwaways) and builds the frame with `ObsidianFrame` |
| 2 | Shipwreck chest (iron/gold/food) | DONE (mechanics) 2026-12-12: planned underwater chests within 90 blocks are visited (sprint-swim dive, long swims one block under the surface, 120 s timeout, 90 s opening budget then cave-iron fallback). Kit `pond.json` (chest 40 blocks out on a pond floor): looted in 11 s, +5 iron. NOT proven on a natural seed: the scouted shipwrecks are 113-150 blocks out and a 125-150 block trip cost 50-90 s for 0-1 iron, so trips beyond 90 blocks are skipped |
| 3 | Mapless buried treasure (chunk 9/x/9) | DONE 2026-12-12: the loot step digs straight down a buried chest's column (walks onto the column first, even from a hole beside it; gives up under water or after 40 s), clears the cell over it and loots; the opening budget (90 s) drops a chest that eats it and falls back to cave iron. Seed -5586478467492141402: SMELT done 90.0 / 65.8 / 93.9 s (baseline 177 / 192) |
| 4 | Completable ruined portal | planned, reuse `ObsidianFrame` |
| 5 | Desert temple (side dig, pull the plate, loot 4 chests) | planned; until then chests near a plate/TNT are skipped |

## Tests (kits, no gameplay branching): `tools/kit-test.sh spec.json`
- Obsidian frame: 10 obsidian + flint and steel + 16 cobble at PORTAL on flat ground: lit in 10 s, nether at 14 s.
- Pickaxe skip: 3 iron + 10 obsidian + 2 logs, and 6 iron + 2 logs: no wooden pickaxe; 3 iron alone still crafts it.
- Village seed -5294324672007247628, STOP_AFTER=SMELT: 112.8 / 109.8 / 86.6 s (baseline 89.9-137).
- Seed 5693528444470099160 has no trees within 200 blocks (desert village): not usable for the village opening.

## Gotchas found
- The pickaxe skip must only fire on entry to WOOD_TOOLS: firing after our own craft skipped the table pick-up (+25 s).
- Looting every village chest before the pickaxe cost 40 s for bread: only chests near a grindstone.

## Flintless wood lighting (user's layout, screenshots 8-11)
Pool cast, no flint and steel / fire charge: from the bank 2 blocks back, dig a 2-wide trench behind the frame (z=-1, down to the bottom row's level), pour one lava source in it, place a 2x3 plank wall (z=-1, y 0..2) above it (interior z=0 stays empty air), wait 3-4 blocks back (a burning bot dumps its water bucket on the fire). When the portal lights, break the planks at x=1, y 1-2 (the bottom plank stays as floor over the lava) and walk in. A lit portal at any step ends the cast; being in the nether at PORTAL/LAVA/WATER/FLINT/COBBLE counts as PORTAL done (no cast in the nether).
- Pool kit (`poolwood.json`: water bucket, 8 dirt, 8 planks, no flint): lit, planks cleared, nether at 0:52, clean stop.
- Obsidian-frame kit (`framewood.json`: 10 obsidian, lava bucket, 8 planks): EXPERIMENTAL - builds the planks and pit but the fire did not start in 90 s: on flat ground the frame's bottom row is at ground level, so the lava is one block below it, not flush as in the user's layout. Needs the frame sunk one block (dig first) to match.
- Ignition is a lava random tick: expect 20-100 s of waiting. Iron rule: a golem/chest that leaves exactly 3 iron (bucket only) no longer digs for the 4th iron or the gravel (needs 6 planks/logs in the bag).
