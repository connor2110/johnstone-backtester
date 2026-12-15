package johnstone.report;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import johnstone.exchange.MarketResult;

/**
 * How the markets in the statistics are split in two, after the replay, from each market's own
 * kick-off (DESIGN.md section 5). An unknown kick-off (-1) is used as it is, so it sorts first.
 */
public sealed interface SplitSpec permits SplitSpec.Halves, SplitSpec.HoldoutFrom {
    /** By kick-off, then market id. */
    Comparator<MarketResult> KICKOFF_ORDER = Comparator.comparingLong(MarketResult::kickoffMs)
            .thenComparing(MarketResult::marketId);

    /** The two parts and the cut. */
    Split apply(List<MarketResult> inStatistics);

    /** "half" or "holdout_from". */
    String kind();

    /** The names of the two parts in the summary: first and second, or in and out. */
    List<String> partNames();

    /**
     * @param cutMs  -1 when there is no market (halves)
     * @param first  FIRST (or IN), by kick-off then market id
     * @param second SECOND (or OUT)
     */
    record Split(long cutMs, List<MarketResult> first, List<MarketResult> second) {
        public Split {
            first = List.copyOf(first);
            second = List.copyOf(second);
        }
    }

    /**
     * Sorted by (kick-off, market id), the cut is the kick-off of market number {@code ceil(n/2)}
     * (1-based); FIRST is every market kicking off at or before it. Markets with one kick-off are
     * never split and FIRST is never the smaller half.
     */
    record Halves() implements SplitSpec {
        @Override
        public Split apply(List<MarketResult> inStatistics) {
            List<MarketResult> sorted = new ArrayList<>(inStatistics);
            sorted.sort(KICKOFF_ORDER);
            if (sorted.isEmpty()) {
                return new Split(-1, List.of(), List.of());
            }
            long cut = sorted.get((sorted.size() + 1) / 2 - 1).kickoffMs();
            return partition(sorted, cut, true);
        }

        @Override
        public String kind() {
            return "half";
        }

        @Override
        public List<String> partNames() {
            return List.of("first", "second");
        }
    }

    /** The cut is a date at 00:00:00.000Z: IN kicks off before it, OUT at or after it. */
    record HoldoutFrom(long cutMs) implements SplitSpec {
        @Override
        public Split apply(List<MarketResult> inStatistics) {
            List<MarketResult> sorted = new ArrayList<>(inStatistics);
            sorted.sort(KICKOFF_ORDER);
            return partition(sorted, cutMs, false);
        }

        @Override
        public String kind() {
            return "holdout_from";
        }

        @Override
        public List<String> partNames() {
            return List.of("in", "out");
        }
    }

    private static Split partition(List<MarketResult> sorted, long cut, boolean cutInFirst) {
        List<MarketResult> first = new ArrayList<>();
        List<MarketResult> second = new ArrayList<>();
        for (MarketResult m : sorted) {
            boolean isFirst = cutInFirst ? m.kickoffMs() <= cut : m.kickoffMs() < cut;
            (isFirst ? first : second).add(m);
        }
        return new Split(cut, first, second);
    }
}
