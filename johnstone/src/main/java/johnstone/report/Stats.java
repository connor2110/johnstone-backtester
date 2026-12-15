package johnstone.report;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import johnstone.exchange.MarketResult;

/**
 * One strategy's statistics over a set of markets (DESIGN.md section 5). The unit of observation is
 * the market, because commission is per market. Money is in pounds; the sums are taken in
 * integers first. {@code NaN} means undefined, never 0.
 *
 * @param totalNet    pounds, from E4
 * @param totalStake  pounds: the matched entry stakes
 * @param commission  pounds
 * @param roiPerStake total net / total stake
 * @param roiPerTrade mean over markets of net / stake
 * @param hitRate     share of markets with net > 0
 * @param tStat       mean(net/stake) / (sample sd / sqrt(n))
 * @param maxDrawdown largest peak-to-trough fall of cumulative net, peak from 0, markets by (settled, id)
 * @param sharpeDaily mean / sample sd of the daily net, every day from the first settlement to the last
 */
public record Stats(int markets, int bets, double totalNet, double totalStake, double commission, double avgStake,
                    double roiPerStake, double roiPerTrade, double hitRate, double tStat, double maxDrawdown,
                    double sharpeDaily, double sharpeAnnualised) {

    /** Markets by settlement time, then id: the order of the drawdown. */
    public static final Comparator<MarketResult> SETTLED_ORDER = Comparator.comparingLong(MarketResult::settledMs)
            .thenComparing(MarketResult::marketId);

    /** @param markets the SETTLED and FLAT results of one strategy, in any order */
    public static Stats of(List<MarketResult> markets) {
        // one fixed order, so the floating-point sums do not depend on the order given
        List<MarketResult> inStatistics = new ArrayList<>(markets);
        inStatistics.sort(SETTLED_ORDER);
        int n = inStatistics.size();
        int bets = 0;
        long netE4 = 0;
        long stakePence = 0;
        long commissionPence = 0;
        int winners = 0;
        boolean everyStakePositive = true;
        double[] returns = new double[n];
        for (int i = 0; i < n; i++) {
            MarketResult m = inStatistics.get(i);
            bets += m.bets();
            netE4 += m.netE4();
            stakePence += m.stakedPence();
            commissionPence += m.commissionPence();
            winners += m.netE4() > 0 ? 1 : 0;
            everyStakePositive &= m.stakedPence() > 0;
            returns[i] = m.stakedPence() > 0 ? (m.netE4() / 100.0) / m.stakedPence() : Double.NaN;
        }
        boolean ratios = n >= 1 && stakePence > 0;
        double roiPerStake = ratios ? (netE4 / 100.0) / stakePence : Double.NaN;
        double roiPerTrade = ratios && everyStakePositive ? mean(returns) : Double.NaN;
        double avgStake = ratios ? stakePence / 100.0 / n : Double.NaN;
        double hitRate = n >= 1 ? (double) winners / n : Double.NaN;
        double tStat = Double.NaN;
        if (n >= 2 && everyStakePositive) {
            double sd = sampleSd(returns);
            if (sd > 0) {
                tStat = mean(returns) / (sd / Math.sqrt(n));
            }
        }
        List<DailyRow> days = DailyRow.of("", inStatistics);
        double sharpe = Double.NaN;
        if (days.size() >= 2) {
            double[] daily = days.stream().mapToDouble(d -> d.netE4() / 10_000.0).toArray();
            double sd = sampleSd(daily);
            if (sd > 0) {
                sharpe = mean(daily) / sd;
            }
        }
        return new Stats(n, bets, netE4 / 10_000.0, stakePence / 100.0, commissionPence / 100.0, avgStake,
                roiPerStake, roiPerTrade, hitRate, tStat, maxDrawdownE4(inStatistics) / 10_000.0, sharpe,
                Double.isNaN(sharpe) ? Double.NaN : sharpe * Math.sqrt(365));
    }

    /** The largest fall of cumulative net from its running peak (the peak starts at 0), E4. */
    public static long maxDrawdownE4(List<MarketResult> markets) {
        List<MarketResult> sorted = new ArrayList<>(markets);
        sorted.sort(SETTLED_ORDER);
        long cumulative = 0;
        long peak = 0;
        long worst = 0;
        for (MarketResult m : sorted) {
            cumulative += m.netE4();
            peak = Math.max(peak, cumulative);
            worst = Math.max(worst, peak - cumulative);
        }
        return worst;
    }

    private static double mean(double[] xs) {
        double s = 0;
        for (double x : xs) {
            s += x;
        }
        return s / xs.length;
    }

    private static double sampleSd(double[] xs) {
        double m = mean(xs);
        double ss = 0;
        for (double x : xs) {
            ss += (x - m) * (x - m);
        }
        return Math.sqrt(ss / (xs.length - 1));
    }
}
