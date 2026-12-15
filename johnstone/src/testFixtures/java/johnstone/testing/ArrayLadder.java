package johnstone.testing;

import johnstone.core.PriceLadder;
import johnstone.market.Ladder;

/** A plain {@link Ladder} over a size array, for matcher tests. */
public final class ArrayLadder implements Ladder {
    private final long[] sizes = new long[PriceLadder.TICKS];
    private final boolean highestIsBest;

    /** {@code highestIsBest}: true for atb (what a BACK takes), false for atl. */
    public ArrayLadder(boolean highestIsBest) {
        this.highestIsBest = highestIsBest;
    }

    public ArrayLadder set(int tick, long pence) {
        sizes[tick] = pence;
        return this;
    }

    @Override
    public int bestTick() {
        if (highestIsBest) {
            for (int t = PriceLadder.TICKS - 1; t >= 0; t--) {
                if (sizes[t] > 0) {
                    return t;
                }
            }
        } else {
            for (int t = 0; t < PriceLadder.TICKS; t++) {
                if (sizes[t] > 0) {
                    return t;
                }
            }
        }
        return -1;
    }

    @Override
    public long sizePenceAt(int tick) {
        return sizes[tick];
    }

    @Override
    public int nextTick(int tick) {
        int step = highestIsBest ? -1 : 1;
        for (int t = tick + step; t >= 0 && t < PriceLadder.TICKS; t += step) {
            if (sizes[t] > 0) {
                return t;
            }
        }
        return -1;
    }

    @Override
    public int levels() {
        int n = 0;
        for (long s : sizes) {
            n += s > 0 ? 1 : 0;
        }
        return n;
    }
}
