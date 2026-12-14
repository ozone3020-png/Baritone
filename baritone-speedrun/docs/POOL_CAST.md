# Pool cast (single bucket, about 6 blocks) - spec from `docs/pool_cast/1..7.png`

Status: **spec, not implemented**. Replaces the mold-and-curtain cast (`CastLayout`, 26 cobble, per-cell fill/pour trips) when it works.
Confirmed by the user: the base row runs **along** the pool edge; the upside-down L is **3 blocks tall plus a jutting block**; **each lava pour makes exactly one obsidian**.

Frame (4 wide x 5 tall, corners not needed) needs 10 obsidian: base row 2, top row 2, two columns of 3. Interior is 2x3.

## Material and tools
One bucket (starts empty), about 6 blocks (dirt/cobble), flint and steel. Water comes from the nearest natural source (the bucket is filled once).

## Sequence (picture numbers in brackets)
1. [1] At the edge of a flat, ground-level lava pool, place **one block** (B0).
2. [2] Pour water against the side of B0: a water source forms and the lava sources it touches turn to obsidian (2 obsidian).
3. [3] Break B0 so the water flows; the flow touches two more lava sources (4 obsidian in total).
4. [3] Dig down beside the flowing water, scoop lava from the pool and place it under the water: 1 more obsidian. Repeat on the other side: this completes the **base row** of the frame, level with the pool.
5. [4] Pick the water back up. Build an **upside-down L** of 4 blocks next to the first obsidian: a column of 3 with a block jutting out at the top. Place 2 more blocks to the left of the L (low blocks, the second mold wall).
6. [4,5] Pour water into the gap between the L and the two blocks, at the **highest point of the L**, so it flows down the gap.
7. [5,6] With water flowing, scoop lava from the pool and pour it around the existing obsidian, **one pour = one obsidian**, working up the columns and the top row. [6] The frame stands with water still in the interior and one mold block in a corner.
8. [7] Pick the water up, break the mold blocks, light the interior base with flint and steel.

## Open details (to settle in the practice loop, compare world state with the pictures)
- Exact cells of B0 relative to the pool edge, and which side obsidian forms first.
- Standing positions for each pour and scoop (reach 3.0; `World.aimToPlaceAt`, `useAt`).
- Cell order for the 10 obsidian so every lava source touches flowing water when poured.

## Test loop (no walking or searching)
Autotest with `commands`: lay a flat lava pool at ground level (`fill ... lava` over a stone base, air above), give a bucket, 8 dirt, flint and steel, start the bot at the cast. Pass = 10 obsidian in the frame cells plus a lit portal, counted from the world, not from the log.
