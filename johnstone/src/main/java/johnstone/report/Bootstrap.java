package johnstone.report;

import java.util.Arrays;
import java.util.List;
import java.util.SplittableRandom;
import java.util.TreeMap;
import johnstone.exchange.MarketResult;

/**
 * How sure a strategy's return is: a percentile bootstrap of the markets in its statistics,
 * resampled by day. Markets that settle on the same UTC day are drawn together, because they are
 * not independent (one round of fixtures, one batch of team news, one evening's drift), and drawing
 * them one by one would make the interval too narrow. With one market a day it is the plain
 * bootstrap of markets.
 *
 * <p>Each of {@code resamples} draws picks as many days as there are, with replacement, and takes
 * the total net and the return on total stake of the markets of the days drawn. The intervals are
 * the 2.5th and 97.5th percentiles of those; {@code lossShare} is the share of draws with a total net
 * below zero. The draws come from a fixed seed, so a run gives the same figures every time.
 *
 * <p>Undefined ({@code NaN}) with fewer than two days, or with no resamples asked for.
 *
 * @param resamples   draws made (0: not computed)
 * @param days        the days resampled
 * @param roiLow      2.5th percentile of the return on stake
 * @param roiHigh     97.5th percentile of the return on stake
 * @param netLow      2.5th percentile of the total net, pounds
 * @param netHigh     97.5th percentile of the total net, pounds
 * @param lossShare   share of draws whose total net is below zero
 */
public record Bootstrap(int resamples, int days, double roiLow, double roiHigh, double netLow, double netHigh,
                        double lossShare) {
    public static final int DEFAULT_RESAMPLES = 2000;
    static final long SEED = 20_261_203L;
    private static final long DAY_MS = 86_400_000L;

    public static Bootstrap none(int days) {
        return new Bootstrap(0, days, Double.NaN, Double.NaN, Double.NaN, Double.NaN, Double.NaN);
    }

    /** @param markets the markets of one strategy's statistics, in any order */
    public static Bootstrap of(List<MarketResult> markets, int resamples) {
        // net (E4) and stake (pence) by settlement day, days in date order: the draws do not depend
        // on the order the markets came in
        TreeMap<Long, long[]> byDay = new TreeMap<>();
        for (MarketResult m : markets) {
            long[] d = byDay.computeIfAbsent(Math.floorDiv(m.settledMs(), DAY_MS), k -> new long[2]);
            d[0] += m.netE4();
            d[1] += m.stakedPence();
        }
        int n = byDay.size();
        if (n < 2 || resamples <= 0) {
            return none(n);
        }
        long[] net = new long[n];
        long[] stake = new long[n];
        int i = 0;
        for (long[] d : byDay.values()) {
            net[i] = d[0];
            stake[i] = d[1];
            i++;
        }
        SplittableRandom random = new SplittableRandom(SEED);
        double[] nets = new double[resamples];
        double[] rois = new double[resamples];
        int roiCount = 0;
        int losses = 0;
        for (int r = 0; r < resamples; r++) {
            long sumNet = 0;
            long sumStake = 0;
            for (int k = 0; k < n; k++) {
                int pick = random.nextInt(n);
                sumNet += net[pick];
                sumStake += stake[pick];
            }
            nets[r] = sumNet / 10_000.0;
            losses += sumNet < 0 ? 1 : 0;
            if (sumStake > 0) {
                rois[roiCount++] = (sumNet / 100.0) / sumStake;
            }
        }
        Arrays.sort(nets);
        double[] r = Arrays.copyOf(rois, roiCount);
        Arrays.sort(r);
        return new Bootstrap(resamples, n, percentile(r, 0.025), percentile(r, 0.975), percentile(nets, 0.025),
                percentile(nets, 0.975), (double) losses / resamples);
    }

    /** The q-quantile of sorted values, interpolating between neighbours; NaN if there are none. */
    static double percentile(double[] sorted, double q) {
        if (sorted.length == 0) {
            return Double.NaN;
        }
        double at = q * (sorted.length - 1);
        int lo = (int) Math.floor(at);
        int hi = Math.min(lo + 1, sorted.length - 1);
        return sorted[lo] + (at - lo) * (sorted[hi] - sorted[lo]);
    }
}
