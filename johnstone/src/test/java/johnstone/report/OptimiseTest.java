package johnstone.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Outcome;
import org.junit.jupiter.api.Test;

/** Walk-forward selection on hand-made variants whose answer is worked out on paper. */
class OptimiseTest {
    private static final long DAY = 86_400_000L;

    /** A market settled on `day`, net in pounds on a £10 stake. */
    private static MarketResult m(String variant, long day, double netPounds) {
        long netE4 = Math.round(netPounds * 10_000);
        return new MarketResult(variant, "1." + variant + day, day * DAY, day * DAY + 3_600_000, 1, 1000, -100_000,
                netE4, netE4, 0, netE4, -1, Outcome.SETTLED);
    }

    private static List<MarketResult> daily(String variant, int from, int to, double net) {
        List<MarketResult> out = new ArrayList<>();
        for (int d = from; d <= to; d++) {
            out.add(m(variant, d, net));
        }
        return out;
    }

    /**
     * Ten days, four folds: blocks of two days, [0,1] [2,3] [4,5] [6,7] [8,9].
     * a: +£1 a day (roi 0.1). b: +£5 a day on days 0-3, then -£5 a day. c: one market, +£100 on day 9.
     * With select=roi:
     *   fold 1 trains on 0-1: a 0.1, b 0.5 (c has none)  -> b, tested on 2-3: +10
     *   fold 2 trains on 0-3: a 0.1, b 0.5               -> b, on 4-5: -10
     *   fold 3 trains on 0-5: a 0.1, b 10/60 = 0.1667    -> b, on 6-7: -10
     *   fold 4 trains on 0-7: a 0.1, b 0/80 = 0          -> a, on 8-9: +2
     * Out of sample: 8 markets, -£8 on £80. Hindsight on days 2-9: c, +£100 on £10 (roi 10).
     */
    private static Map<String, List<MarketResult>> grid() {
        Map<String, List<MarketResult>> g = new LinkedHashMap<>();
        g.put("s@a", daily("a", 0, 9, 1));
        List<MarketResult> b = new ArrayList<>(daily("b", 0, 3, 5));
        b.addAll(daily("b", 4, 9, -5));
        g.put("s@b", b);
        g.put("s@c", List.of(m("c", 9, 100)));
        return g;
    }

    @Test
    void eachFoldPicksOnTheDaysBeforeItAndIsScoredOnItsOwn() {
        Optimise.Result r = Optimise.of(grid(), 4, Optimise.Rule.ROI, 1, 500);
        assertEquals(List.of("s@b", "s@b", "s@b", "s@a"), r.folds().stream().map(Optimise.Fold::chosen).toList());
        assertEquals(List.of(2, 4, 6, 8), r.folds().stream().map(Optimise.Fold::trainMarkets).toList());
        assertEquals(0.5, r.folds().get(0).trainScore(), 1e-12);
        assertEquals(10.0 / 60, r.folds().get(2).trainScore(), 1e-12);
        assertEquals(List.of(10.0, -10.0, -10.0, 2.0),
                r.folds().stream().map(f -> Stats.of(f.test()).totalNet()).toList());
        assertEquals(2 * DAY, r.folds().get(0).testFromMs());
        assertEquals(3 * DAY, r.folds().get(0).testToMs());
        assertEquals(0, r.folds().get(3).trainFromMs());
        assertEquals(7 * DAY, r.folds().get(3).trainToMs());
        assertEquals(8, r.outOfSample().markets());
        assertEquals(-8.0, r.outOfSample().totalNet(), 1e-12);
        assertEquals(-0.1, r.outOfSample().roiPerStake(), 1e-12);
        assertEquals("s@c", r.hindsight());
        assertEquals(10.0, r.hindsightStats().roiPerStake(), 1e-12);

        String text = Optimise.text(r, 3);
        assertTrue(text.contains("walk-forward selection: 3 variants, 4 folds, select=roi, min_markets=1"), text);
        assertTrue(text.contains("OUT OF SAMPLE (the procedure): 8 markets, 8 bets, net -8.0000 on 80.00 staked,"
                + " roi_per_stake -0.100000"), text);
        assertTrue(text.contains("HINDSIGHT (not achievable): s@c"), text);
        assertEquals("""
                fold,train_from,train_to,test_from,test_to,chosen,train_markets,train_score,test_markets,test_net,test_stake,test_roi_per_stake
                1,1970-01-01,1970-01-02,1970-01-03,1970-01-04,s@b,2,0.500000,2,10.0000,20.00,0.500000
                2,1970-01-01,1970-01-04,1970-01-05,1970-01-06,s@b,4,0.500000,2,-10.0000,20.00,-0.500000
                3,1970-01-01,1970-01-06,1970-01-07,1970-01-08,s@b,6,0.166667,2,-10.0000,20.00,-0.500000
                4,1970-01-01,1970-01-08,1970-01-09,1970-01-10,s@a,8,0.100000,2,2.0000,20.00,0.100000
                """, Optimise.csv(r));
    }

    @Test
    void tooFewTrainingMarketsMeansNoPick() {
        // min_markets=3: on fold 1 each variant has two training markets, so nothing is chosen and nothing counts
        Optimise.Result r = Optimise.of(grid(), 4, Optimise.Rule.ROI, 3, 500);
        assertNull(r.folds().get(0).chosen());
        assertTrue(r.folds().get(0).test().isEmpty());
        assertEquals("s@b", r.folds().get(1).chosen());
        assertEquals(6, r.outOfSample().markets());
        assertTrue(Optimise.text(r, 3).contains("(none qualified)"));
    }

    @Test
    void theLowerBoundPrefersTheSteadyVariant() {
        // steady: +£1 a day. noisy: +£20, -£15 alternating, a higher mean (roi 0.25) but a bootstrap low of -1.5
        // on its first two days. Five days, one fold: train on days 0-1, test on 2-4.
        Map<String, List<MarketResult>> g = new LinkedHashMap<>();
        g.put("s@noisy", List.of(m("n", 0, 20), m("n", 1, -15), m("n", 2, 20), m("n", 3, -15), m("n", 4, 20)));
        g.put("s@steady", daily("s", 0, 4, 1));
        assertEquals("s@noisy", Optimise.of(g, 1, Optimise.Rule.ROI, 1, 500).folds().get(0).chosen());
        assertEquals("s@noisy", Optimise.of(g, 1, Optimise.Rule.NET, 1, 500).folds().get(0).chosen());
        Optimise.Result low = Optimise.of(g, 1, Optimise.Rule.ROI_LOW, 1, 500);
        assertEquals("s@steady", low.folds().get(0).chosen());
        assertEquals(0.1, low.folds().get(0).trainScore(), 1e-12);
    }

    @Test
    void aTieGoesToTheEarlierLine() {
        Map<String, List<MarketResult>> g = new LinkedHashMap<>();
        g.put("s@first", daily("f", 0, 3, 1));
        g.put("s@second", daily("s", 0, 3, 1));
        assertEquals("s@first", Optimise.of(g, 1, Optimise.Rule.ROI, 1, 500).folds().get(0).chosen());
    }

    @Test
    void tooFewDaysOrFoldsAreRefused() {
        Map<String, List<MarketResult>> g = Map.of("s@a", daily("a", 0, 3, 1));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> Optimise.of(g, 4, Optimise.Rule.ROI, 1, 500));
        assertTrue(e.getMessage().contains("4 day(s) with results: too few for 4 fold(s)"), e.getMessage());
        assertThrows(IllegalArgumentException.class, () -> Optimise.of(g, 0, Optimise.Rule.ROI, 1, 500));
        assertThrows(IllegalArgumentException.class, () -> Optimise.Rule.parse("best"));
    }
}
