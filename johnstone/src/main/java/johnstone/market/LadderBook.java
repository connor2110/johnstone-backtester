package johnstone.market;

import java.util.Arrays;
import johnstone.core.PriceLadder;

/**
 * A mutable side of a book: sizes by tick in a {@code long[350]} with a cached best tick.
 * Allocation-free; walking the book is a scan over at most 350 slots.
 */
final class LadderBook implements Ladder {
    private final boolean highestIsBest;
    private final long[] sizes = new long[PriceLadder.TICKS];
    private int best = -1;
    private int levels;

    /** {@code highestIsBest} for available-to-back, false for available-to-lay. */
    LadderBook(boolean highestIsBest) {
        this.highestIsBest = highestIsBest;
    }

    /** Absolute: replaces the size at a tick; 0 deletes the level. */
    void set(int tick, long sizePence) {
        long old = sizes[tick];
        long size = Math.max(0, sizePence);
        sizes[tick] = size;
        if (old == 0 && size > 0) {
            levels++;
            if (best < 0 || better(tick, best)) {
                best = tick;
            }
        } else if (old > 0 && size == 0) {
            levels--;
            if (tick == best) {
                best = levels == 0 ? -1 : nextTick(tick);
            }
        }
    }

    void clear() {
        if (levels > 0) {
            Arrays.fill(sizes, 0);
        }
        levels = 0;
        best = -1;
    }

    @Override
    public int bestTick() {
        return best;
    }

    @Override
    public long sizePenceAt(int tick) {
        return sizes[tick];
    }

    @Override
    public int nextTick(int tick) {
        if (highestIsBest) {
            for (int t = tick - 1; t >= 0; t--) {
                if (sizes[t] > 0) {
                    return t;
                }
            }
        } else {
            for (int t = tick + 1; t < PriceLadder.TICKS; t++) {
                if (sizes[t] > 0) {
                    return t;
                }
            }
        }
        return -1;
    }

    @Override
    public int levels() {
        return levels;
    }

    private boolean better(int a, int b) {
        return highestIsBest ? a > b : a < b;
    }
}
