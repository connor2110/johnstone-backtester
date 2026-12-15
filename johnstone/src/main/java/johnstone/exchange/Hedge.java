package johnstone.exchange;

import johnstone.core.PriceLadder;

/** Green-up arithmetic (DESIGN.md 4.6). */
public final class Hedge {
    private Hedge() {}

    /**
     * The opposite-side stake at {@code exitTick} that makes a bet of {@code entryStakePence} at
     * {@code entryTick} flat whoever wins: {@code round(entryStake x entryPrice / exitPrice)},
     * half up, in whole pence.
     */
    public static long greenStake(long entryStakePence, int entryTick, int exitTick) {
        if (entryStakePence < 0) {
            throw new IllegalArgumentException("negative stake");
        }
        return greenStake(entryStakePence * PriceLadder.hundredths(entryTick), exitTick);
    }

    /**
     * The same for an entry of several fills: {@code round(sum(size x hundredths) / exitHundredths)},
     * half up, in whole pence, the sum taken over the entry's fills.
     */
    public static long greenStake(long sumSizeTimesHundredths, int exitTick) {
        if (sumSizeTimesHundredths < 0) {
            throw new IllegalArgumentException("negative stake");
        }
        long den = PriceLadder.hundredths(exitTick);
        return (2 * sumSizeTimesHundredths + den) / (2 * den);
    }
}
