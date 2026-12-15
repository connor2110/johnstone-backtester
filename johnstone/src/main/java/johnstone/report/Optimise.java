package johnstone.report;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import johnstone.core.Times;
import johnstone.exchange.MarketResult;

/**
 * An honest figure for a grid of settings: walk-forward selection.
 *
 * <p>Picking the best of many variants on the same data that reports it flatters the pick: the
 * winner is partly the luckiest. Here the settlement days of all the variants' markets are cut into
 * {@code folds + 1} blocks of (nearly) equal days. For fold {@code i} the rule, fixed before
 * anything is seen, picks one variant on blocks {@code 0..i-1} (the training days, growing), and
 * only that variant's markets in block {@code i} (the test days) count. The test blocks stitched
 * together are the out-of-sample record of the whole procedure, grid and rule included: what the
 * rule would have earned had it been used as time went by.
 *
 * <p>For contrast the report also gives what hindsight would have claimed over the same test days:
 * the one variant that did best on them, picked after the fact. The gap between the two is the
 * selection's flattery.
 */
public final class Optimise {
    private static final long DAY_MS = 86_400_000L;

    private Optimise() {}

    /** How the training days choose. */
    public enum Rule {
        /** the highest lower bound of the bootstrap interval of the return on stake (the default) */
        ROI_LOW,
        /** the highest return on stake */
        ROI,
        /** the highest total net */
        NET;

        public static Rule parse(String s) {
            return switch (s) {
                case "roi_low" -> ROI_LOW;
                case "roi" -> ROI;
                case "net" -> NET;
                default -> throw new IllegalArgumentException("select must be roi_low, roi or net, got '" + s + "'");
            };
        }

        public String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * One fold: its training and test days (first and last day, UTC midnight), the variant chosen
     * (null if none had enough training markets), its training score and markets, and the chosen
     * variant's test markets.
     */
    public record Fold(int index, long trainFromMs, long trainToMs, long testFromMs, long testToMs, String chosen,
                       int trainMarkets, double trainScore, List<MarketResult> test) {}

    /**
     * @param folds      the folds: the stitched test blocks
     * @param stitched   the chosen variants' test markets, all folds
     * @param outOfSample statistics of {@code stitched}
     * @param interval   its bootstrap interval
     * @param hindsight  the one variant best over all the test days, picked after the fact (null if none traded)
     * @param hindsightStats its statistics over the test days
     */
    public record Result(Rule rule, int minMarkets, int resamples, List<Fold> folds, List<MarketResult> stitched,
                         Stats outOfSample, Bootstrap interval, String hindsight, Stats hindsightStats) {}

    /**
     * @param byVariant  each variant's markets in its statistics, in the variants file's order (the
     *                   order breaks ties: the earlier line wins)
     * @param folds      test blocks, at least 1
     * @param resamples  for {@link Rule#ROI_LOW} and the final interval
     */
    public static Result of(Map<String, List<MarketResult>> byVariant, int folds, Rule rule, int minMarkets,
                            int resamples) {
        if (folds < 1) {
            throw new IllegalArgumentException("folds must be at least 1, got " + folds);
        }
        TreeSet<Long> daySet = new TreeSet<>();
        byVariant.values().forEach(ms -> ms.forEach(m -> daySet.add(day(m))));
        List<Long> days = new ArrayList<>(daySet);
        int blocks = folds + 1;
        if (days.size() < blocks) {
            throw new IllegalArgumentException(days.size() + " day(s) with results: too few for " + folds
                    + " fold(s), which need at least " + blocks);
        }
        // block b holds days [start(b), start(b+1))
        int[] start = new int[blocks + 1];
        for (int b = 0; b <= blocks; b++) {
            start[b] = (int) ((long) b * days.size() / blocks);
        }
        List<Fold> out = new ArrayList<>();
        List<MarketResult> stitched = new ArrayList<>();
        long testFrom = days.get(start[1]);
        long testTo = days.get(days.size() - 1);
        for (int i = 1; i < blocks; i++) {
            long trainLast = days.get(start[i] - 1);
            long foldFrom = days.get(start[i]);
            long foldLast = days.get(start[i + 1] - 1);
            String best = null;
            double bestScore = Double.NEGATIVE_INFINITY;
            int bestTrain = 0;
            for (Map.Entry<String, List<MarketResult>> e : byVariant.entrySet()) {
                List<MarketResult> train = between(e.getValue(), Long.MIN_VALUE, trainLast);
                if (train.size() < Math.max(1, minMarkets)) {
                    continue;
                }
                double score = score(train, rule, resamples);
                if (!Double.isNaN(score) && score > bestScore) {
                    best = e.getKey();
                    bestScore = score;
                    bestTrain = train.size();
                }
            }
            List<MarketResult> test = best == null ? List.of() : between(byVariant.get(best), foldFrom, foldLast);
            stitched.addAll(test);
            out.add(new Fold(i, days.get(0) * DAY_MS, trainLast * DAY_MS, foldFrom * DAY_MS, foldLast * DAY_MS, best,
                    bestTrain, best == null ? Double.NaN : bestScore, test));
        }
        String hindsight = null;
        Stats hindsightStats = Stats.of(List.of());
        double hindsightRoi = Double.NEGATIVE_INFINITY;
        for (Map.Entry<String, List<MarketResult>> e : byVariant.entrySet()) {
            Stats s = Stats.of(between(e.getValue(), testFrom, testTo));
            if (!Double.isNaN(s.roiPerStake()) && s.roiPerStake() > hindsightRoi) {
                hindsight = e.getKey();
                hindsightStats = s;
                hindsightRoi = s.roiPerStake();
            }
        }
        return new Result(rule, minMarkets, resamples, out, stitched, Stats.of(stitched),
                Bootstrap.of(stitched, resamples), hindsight, hindsightStats);
    }

    static double score(List<MarketResult> train, Rule rule, int resamples) {
        return switch (rule) {
            case ROI_LOW -> Bootstrap.of(train, resamples).roiLow();
            case ROI -> Stats.of(train).roiPerStake();
            case NET -> Stats.of(train).totalNet();
        };
    }

    private static long day(MarketResult m) {
        return Math.floorDiv(m.settledMs(), DAY_MS);
    }

    /** The markets settled on days {@code fromDay..toDay}, inclusive. */
    private static List<MarketResult> between(List<MarketResult> ms, long fromDay, long toDay) {
        return ms.stream().filter(m -> day(m) >= fromDay && day(m) <= toDay).toList();
    }

    /** {@code optimise.csv}: a row per fold. */
    public static String csv(Result r) {
        StringBuilder b = new StringBuilder("fold,train_from,train_to,test_from,test_to,chosen,train_markets,"
                + "train_score,test_markets,test_net,test_stake,test_roi_per_stake\n");
        for (Fold f : r.folds()) {
            Stats s = Stats.of(f.test());
            b.append(f.index()).append(',').append(date(f.trainFromMs())).append(',').append(date(f.trainToMs()))
                    .append(',').append(date(f.testFromMs())).append(',').append(date(f.testToMs())).append(',')
                    .append(f.chosen() == null ? "" : f.chosen()).append(',').append(f.trainMarkets()).append(',')
                    .append(num(f.trainScore(), 6)).append(',').append(s.markets()).append(',')
                    .append(num(s.totalNet(), 4)).append(',').append(num(s.totalStake(), 2)).append(',')
                    .append(num(s.roiPerStake(), 6)).append('\n');
        }
        return b.toString();
    }

    /** {@code optimise.txt}. */
    public static String text(Result r, int variants) {
        StringBuilder b = new StringBuilder();
        b.append(String.format(Locale.ROOT, "walk-forward selection: %d variants, %d folds, select=%s, min_markets=%d%n",
                variants, r.folds().size(), r.rule().key(), r.minMarkets()));
        b.append("each fold picks on every day before it and is scored only on its own days\n\n");
        b.append(String.format(Locale.ROOT, "%-4s %-23s %-23s %-28s %7s %10s %7s %11s %13s%n", "fold", "train",
                "test", "chosen", "train_n", "score", "test_n", "test_net", "test_roi"));
        for (Fold f : r.folds()) {
            Stats s = Stats.of(f.test());
            b.append(String.format(Locale.ROOT, "%-4d %-23s %-23s %-28s %7d %10s %7d %11s %13s%n", f.index(),
                    date(f.trainFromMs()) + ".." + date(f.trainToMs()), date(f.testFromMs()) + ".." + date(f.testToMs()),
                    f.chosen() == null ? "(none qualified)" : f.chosen(), f.trainMarkets(),
                    text(f.trainScore(), 6), s.markets(), text(s.totalNet(), 4), text(s.roiPerStake(), 6)));
        }
        Stats o = r.outOfSample();
        Bootstrap c = r.interval();
        b.append('\n').append(String.format(Locale.ROOT,
                "OUT OF SAMPLE (the procedure): %d markets, %d bets, net %s on %s staked, roi_per_stake %s, t %s%n",
                o.markets(), o.bets(), text(o.totalNet(), 4), text(o.totalStake(), 2), text(o.roiPerStake(), 6),
                text(o.tStat(), 2)));
        if (c.resamples() > 0) {
            b.append(String.format(Locale.ROOT,
                    "  95%% interval by day (%d resamples): roi_per_stake [%s, %s], net [%s, %s]; %s of draws lose"
                            + " (%d days)%n", c.resamples(), text(c.roiLow(), 6), text(c.roiHigh(), 6),
                    text(c.netLow(), 4), text(c.netHigh(), 4), text(c.lossShare(), 4), c.days()));
        } else {
            b.append(String.format(Locale.ROOT, "  no interval: %d day(s)%n", c.days()));
        }
        Stats h = r.hindsightStats();
        b.append(String.format(Locale.ROOT,
                "HINDSIGHT (not achievable): %s, the best on the same test days after the fact: %d markets, net %s,"
                        + " roi_per_stake %s%n", r.hindsight() == null ? "none" : r.hindsight(), h.markets(),
                text(h.totalNet(), 4), text(h.roiPerStake(), 6)));
        b.append("Quote the OUT OF SAMPLE line. The gap to HINDSIGHT is what choosing from the grid flatters.\n");
        return b.toString();
    }

    private static String date(long ms) {
        return Times.iso(ms).substring(0, 10);
    }

    private static String num(double x, int decimals) {
        return Json.number(x, decimals).equals("null") ? "" : Json.number(x, decimals);
    }

    private static String text(double x, int decimals) {
        String s = Json.number(x, decimals);
        return s.equals("null") ? "n/a" : s;
    }
}
