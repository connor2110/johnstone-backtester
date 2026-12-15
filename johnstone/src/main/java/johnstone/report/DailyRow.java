package johnstone.report;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import johnstone.exchange.MarketResult;

/**
 * One row of {@code daily.csv}: one strategy's markets in the statistics settled on one UTC day.
 *
 * @param netE4        their net
 * @param cumulativeE4 the running sum from the strategy's first settlement day
 * @param drawdownE4   the highest cumulative so far, floored at 0, minus the cumulative: never negative
 */
public record DailyRow(String strategy, LocalDate dateUtc, int markets, long netE4, long cumulativeE4,
                       long drawdownE4) {
    /**
     * Every calendar day from the first settlement to the last, days with nothing included; no
     * row at all when there is no market.
     *
     * @param inStatistics the SETTLED and FLAT results of one strategy
     */
    public static List<DailyRow> of(String strategy, List<MarketResult> inStatistics) {
        TreeMap<LocalDate, long[]> byDay = new TreeMap<>();
        for (MarketResult m : inStatistics) {
            long[] d = byDay.computeIfAbsent(day(m.settledMs()), k -> new long[2]);
            d[0]++;
            d[1] += m.netE4();
        }
        List<DailyRow> rows = new ArrayList<>();
        if (byDay.isEmpty()) {
            return rows;
        }
        long cumulative = 0;
        long peak = 0;
        for (LocalDate d = byDay.firstKey(); !d.isAfter(byDay.lastKey()); d = d.plusDays(1)) {
            long[] v = byDay.getOrDefault(d, new long[2]);
            cumulative += v[1];
            peak = Math.max(peak, cumulative);
            rows.add(new DailyRow(strategy, d, (int) v[0], v[1], cumulative, peak - cumulative));
        }
        return rows;
    }

    static LocalDate day(long ms) {
        return LocalDate.ofInstant(Instant.ofEpochMilli(ms), ZoneOffset.UTC);
    }
}
