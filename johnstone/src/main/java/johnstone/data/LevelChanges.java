package johnstone.data;

import java.util.Arrays;
import johnstone.core.Money;
import johnstone.core.PriceLadder;

/**
 * Ladder levels from one record, as parallel arrays: {@code ticks[i]} gets size
 * {@code sizesPence[i]}. A size of 0 deletes the level. For the traded ladder the size is
 * the new cumulative at that price.
 */
public record LevelChanges(int[] ticks, long[] sizesPence) {
    public static final LevelChanges EMPTY = new LevelChanges(new int[0], new long[0]);

    public LevelChanges {
        if (ticks.length != sizesPence.length) {
            throw new IllegalArgumentException("ticks and sizes differ in length");
        }
    }

    public int size() {
        return ticks.length;
    }

    public boolean isEmpty() {
        return ticks.length == 0;
    }

    public int tick(int i) {
        return ticks[i];
    }

    public long sizePence(int i) {
        return sizesPence[i];
    }

    /** By content, not array identity, so parsed records compare as values. */
    @Override
    public boolean equals(Object o) {
        return o instanceof LevelChanges l && Arrays.equals(ticks, l.ticks) && Arrays.equals(sizesPence, l.sizesPence);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(ticks) + Arrays.hashCode(sizesPence);
    }

    @Override
    public String toString() {
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < ticks.length; i++) {
            b.append(i == 0 ? "" : ", ").append(PriceLadder.format(ticks[i])).append('=')
                    .append(Money.pounds(sizesPence[i]));
        }
        return b.append(']').toString();
    }
}
