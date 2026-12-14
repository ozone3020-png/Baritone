package baritonespeedrun;

import baritone.api.schematic.ISchematic;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import java.util.List;

/**
 * Geometry of a bucket-cast nether portal, built facing away from the lava pool. Local coordinates:
 * x = 0..3 along the frame, y = 0..5 up, k = rows away from the start point:
 * <pre>
 *  k=0 step block       k=1 two-high pillar (bot stands on top)
 *  k=2 water curtain    k=3 frame (cobble mold, converted cell by cell), caps at y=5
 * </pre>
 * For each frame column a water source is poured off the cap into the curtain row; it falls past every cell
 * of that column. Mining a mold cell and pouring lava into it then turns that lava straight to obsidian.
 */
final class CastLayout {
	final BlockPos base;
	final Direction forward, right;

	/** Frame cells per column x, bottom-up so each lava pour has something under it. Corners stay cobble. */
	static final int[][] COLUMNS = {{0, 1, 2, 3}, {1, 0, 4}, {2, 0, 4}, {3, 1, 2, 3}};

	CastLayout(BlockPos base, Direction forward) {
		this.base = base;
		this.forward = forward;
		this.right = forward.getClockWise();
	}

	BlockPos cell(int x, int y, int k) {
		return base.relative(right, x - 1).relative(forward, k).above(y);
	}

	BlockPos frame(int x, int y) {
		return cell(x, y, 3);
	}

	BlockPos curtainTop(int x) {
		// y 4, beside the frame's top row: clicked on that row's side face from the stand. At y 5 the only face to
		// click was the cap, which can't be placed from the stand (seen live).
		return cell(x, 4, 2);
	}

	/** Feet position on top of the pillar. */
	BlockPos stand() {
		return cell(1, 2, 1);
	}

	BlockPos interior() {
		return frame(1, 1);
	}

	static boolean isBorder(int x, int y) {
		return x == 0 || x == 3 || y == 0 || y == 4;
	}

	boolean frameDone(net.minecraft.world.level.Level level) {
		for (int[] col : COLUMNS) for (int i = 1; i < col.length; i++) if (!level.getBlockState(frame(col[0], col[i])).is(Blocks.OBSIDIAN)) return false;
		return true;
	}

	/** A full, solid, non-falling block: fine as mold, step or pillar. */
	static boolean solid(BlockState st) {
		return !st.isAir() && st.getFluidState().isEmpty() && st.isSolidRender()
				&& !(st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock);
	}

	/** World-aligned origin of the mold's bounding box (Baritone schematics are axis aligned). */
	BlockPos origin() {
		BlockPos a = cell(0, 0, 0), b = cell(3, 0, 3);
		return new BlockPos(Math.min(a.getX(), b.getX()), base.getY(), Math.min(a.getZ(), b.getZ()));
	}

	ISchematic mold() {
		BlockPos o = origin();
		int wx = 4, wz = 4;
		return new ISchematic() {
			/** Local (x, k) of a schematic cell, or null. */
			private int[] local(int ix, int iz) {
				BlockPos w = o.offset(ix, 0, iz);
				int dx = w.getX() - base.getX(), dz = w.getZ() - base.getZ();
				int x = dx * right.getStepX() + dz * right.getStepZ() + 1;
				int k = dx * forward.getStepX() + dz * forward.getStepZ();
				if (x < 0 || x > 3 || k < 0 || k > 3) return null;
				return new int[]{x, k};
			}

			@Override
			public boolean inSchematic(int ix, int iy, int iz, BlockState current) {
				int[] l = local(ix, iz);
				if (l == null) return false;
				int x = l[0], k = l[1];
				return switch (k) {
					case 3, 2 -> true;
					case 1 -> x == 1 && iy <= 3;
					default -> x == 1 && iy <= 2;
				};
			}

			@Override
			public BlockState desiredState(int ix, int iy, int iz, BlockState current, List<BlockState> approx) {
				int[] l = local(ix, iz);
				BlockState air = Blocks.AIR.defaultBlockState();
				// Any solid, non-falling block already there does the job: don't mine stone to place cobble.
				BlockState cobble = solid(current) ? current : Blocks.COBBLESTONE.defaultBlockState();
				if (l == null) return current;
				int x = l[0], k = l[1];
				return switch (k) {
					case 3 -> {
						if (iy == 5) yield cobble;
						if (!isBorder(x, iy)) yield air;
						yield current.is(Blocks.OBSIDIAN) ? current : cobble; // keep cells already cast
					}
					case 2 -> current.getFluidState().isEmpty() ? air : current;
					case 1 -> iy <= 1 ? cobble : air;
					default -> iy == 0 ? cobble : air;
				};
			}

			@Override
			public int widthX() {
				return wx;
			}

			@Override
			public int heightY() {
				return 6;
			}

			@Override
			public int lengthZ() {
				return wz;
			}
		};
	}

	/** Work to build the mold here: 1 per block to change, 8 per falling block, 50 per fluid in the way. */
	int cost(net.minecraft.world.level.Level level) {
		int cost = 0;
		for (int k = 0; k < 4; k++) {
			for (int x = 0; x < 4; x++) {
				for (int y = -1; y <= 6; y++) {
					BlockPos c = cell(x, y, k);
					BlockState st = level.getBlockState(c);
					if (st.getBlock() instanceof net.minecraft.world.level.block.FallingBlock) cost += 8;
					if (!st.getFluidState().isEmpty() && y >= 0 && (k >= 2 || x == 1)) cost += 50;
					if (y >= 0) for (Direction d : Direction.values()) {
						if (level.getFluidState(c.relative(d)).is(net.minecraft.tags.FluidTags.LAVA)) {
							cost += 30; // digging here lets the pool flow onto the bot
							break;
						}
					}
					if (y < 0 || y > 5) continue;
					Boolean solid = switch (k) {
						case 3 -> y == 5 ? null : isBorder(x, y); // no cap: unplaceable from the stand (seen live), not needed
						case 2 -> false;
						case 1 -> x != 1 || y > 3 ? null : y <= 1;
						default -> x != 1 || y > 2 ? null : y == 0;
					};
					if (solid == null) continue;
					boolean isSolid = !st.isAir() && st.getFluidState().isEmpty();
					if (solid != isSolid) cost++;
				}
			}
		}
		if (lavaWithin(level, 2)) cost += 100; // digging the mold opened a pool onto the bot (seen live, died)
		return cost;
	}

	/** Any lava within {@code m} blocks of the mold's footprint (floor to roof, all four layers). */
	boolean lavaWithin(net.minecraft.world.level.Level level, int m) {
		for (int k = -m; k < 4 + m; k++) {
			for (int x = -m; x < 4 + m; x++) {
				for (int y = -1 - m; y <= 6 + m; y++) {
					if (level.getFluidState(cell(x, y, k)).is(net.minecraft.tags.FluidTags.LAVA)) return true;
				}
			}
		}
		return false;
	}

	/** First few cells that don't match the mold yet, for the log. */
	String moldMismatches(net.minecraft.world.level.Level level) {
		StringBuilder sb = new StringBuilder();
		int n = 0;
		for (int k = 0; k < 4; k++) {
			for (int x = 0; x < 4; x++) {
				for (int y = 0; y <= 5; y++) {
					BlockPos c = cell(x, y, k);
					BlockState st = level.getBlockState(c);
					String want = switch (k) {
						case 3 -> y == 5 ? null : isBorder(x, y) ? "cobble" : "air";
						case 2 -> y <= 4 ? "air" : null;
						case 1 -> x != 1 || y > 3 ? null : y <= 1 ? "cobble" : "air";
						default -> x != 1 || y > 2 ? null : y == 0 ? "cobble" : "air";
					};
					if (want == null) continue;
					boolean ok = want.equals("air") ? st.isAir() || !st.getFluidState().isEmpty() : solid(st);
					if (!ok && n++ < 6) sb.append(String.format("(x%d y%d k%d %s want %s) ", x, y, k,
							net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(st.getBlock()).getPath(), want));
				}
			}
		}
		return n == 0 ? "nothing" : n + " cells: " + sb.toString().trim();
	}

	/** Inside the mold's footprint (any layer, floor to y 5), where standing gets in the way of the cast. */
	boolean inMold(BlockPos b) {
		for (int k = 0; k < 4; k++) for (int x = 0; x < 4; x++) for (int y = -1; y <= 5; y++) if (cell(x, y, k).equals(b)) return true;
		return false;
	}

	boolean solidAt(net.minecraft.world.level.Level level, BlockPos c) {
		return solid(level.getBlockState(c));
	}

	/** Every cell the mold needs solid (built or not): never dug through on the way to other cells. */
	boolean mustBeSolid(BlockPos b) {
		for (int y = -1; y <= 5; y++) for (int k = 0; k < 4; k++) for (int x = 0; x < 4; x++) {
			boolean want = y >= 0 && switch (k) {
				case 3 -> y < 5 && isBorder(x, y);
				case 2 -> false;
				case 1 -> x == 1 && y <= 1;
				default -> x == 1 && y == 0;
			} || y == -1 && k == 3; // the frame's floor
			if (want && cell(x, y, k).equals(b)) return true;
		}
		return false;
	}

	/** Cells that need a solid block but don't have one, bottom first (each one rests on the one below). */
	java.util.List<BlockPos> solidWanted(net.minecraft.world.level.Level level) {
		java.util.List<BlockPos> out = new java.util.ArrayList<>();
		for (int y = 0; y <= 5; y++) {
			for (int k = 0; k < 4; k++) {
				for (int x = 0; x < 4; x++) {
					boolean want = switch (k) {
						case 3 -> y < 5 && isBorder(x, y);
						case 2 -> false;
						case 1 -> x == 1 && y <= 1;
						default -> x == 1 && y == 0;
					};
					BlockPos c = cell(x, y, k);
					if (want && !solid(level.getBlockState(c))) out.add(c);
				}
			}
		}
		return out;
	}

	/** Cells that must be open but still hold a block (the builder left these unbroken, seen live). */
	java.util.List<BlockPos> airWanted(net.minecraft.world.level.Level level) {
		java.util.List<BlockPos> out = new java.util.ArrayList<>();
		for (int k = 0; k < 4; k++) {
			for (int x = 0; x < 4; x++) {
				for (int y = 0; y <= 5; y++) {
					boolean air = switch (k) {
						case 3 -> y < 5 && !isBorder(x, y);
						case 2 -> y <= 4; // curtain lane up to its source (y 4); y 5 is irrelevant now
						case 1 -> x == 1 && y >= 2 && y <= 3;
						default -> x == 1 && y >= 1 && y <= 2;
					};
					BlockPos c = cell(x, y, k);
					BlockState st = level.getBlockState(c);
					if (air && !st.isAir() && st.getFluidState().isEmpty()) out.add(c);
				}
			}
		}
		// A pit under the curtain: landing on the floor at y 0 the water spread sideways into the broken bottom
		// frame cell and the lava couldn't be poured there (seen live). Falling into the pit, it never spreads at y 0.
		for (int x = 0; x < 4; x++) {
			BlockPos c = cell(x, -1, 2);
			BlockState st = level.getBlockState(c);
			if (!st.isAir() && st.getFluidState().isEmpty()) out.add(c);
		}
		return out;
	}

	/** Mold finished: cobble (or obsidian) on every border cell and cap, interior and curtain open. */
	boolean moldDone(net.minecraft.world.level.Level level) {
		for (int x = 0; x < 4; x++) {
			for (int y = 0; y <= 5; y++) {
				BlockState f = level.getBlockState(frame(x, y));
				boolean solid = solid(f);
				if (y < 5 && isBorder(x, y) != solid) return false; // y 5 (cap) left as it is
				if (y <= 4 && !level.getBlockState(cell(x, y, 2)).isAir() && level.getFluidState(cell(x, y, 2)).isEmpty()) return false;
			}
			if (!level.getBlockState(cell(x, -1, 2)).isAir() && level.getFluidState(cell(x, -1, 2)).isEmpty()) return false; // curtain pit
		}
		return solid(level.getBlockState(cell(1, 1, 1))) && solid(level.getBlockState(cell(1, 0, 1)))
				&& solid(level.getBlockState(cell(1, 0, 0)));
	}
}
