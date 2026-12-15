package johnstone.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Outcome;
import org.junit.jupiter.api.Test;

/** The day bootstrap of {@link Bootstrap}, on series whose answer is known. */
class BootstrapTest {
    private static final long DAY = 86_400_000L;

    /** A market settled on `day` (an hour in), net in pounds on a £10 stake. */
    private static MarketResult m(String id, long day, double netPounds) {
        long netE4 = Math.round(netPounds * 10_000);
        return new MarketResult("s", id, day * DAY, day * DAY + 3_600_000, 1, 1000, -100_000, netE4, netE4, 0,
                netE4, -1, Outcome.SETTLED);
    }

    @Test
    void oneDayOrNoResamplesIsUndefined() {
        // ten markets on one day are one draw, however many markets: no interval
        List<MarketResult> oneDay = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            oneDay.add(m("1." + i, 5, i % 2 == 0 ? 3 : -1));
        }
        Bootstrap b = Bootstrap.of(oneDay, 2000);
        assertEquals(0, b.resamples());
        assertEquals(1, b.days());
        assertTrue(Double.isNaN(b.roiLow()) && Double.isNaN(b.netHigh()) && Double.isNaN(b.lossShare()));
        Bootstrap off = Bootstrap.of(List.of(m("1.1", 1, 1), m("1.2", 2, 1)), 0);
        assertEquals(0, off.resamples());
        assertEquals(2, off.days());
        assertTrue(Double.isNaN(off.roiLow()));
        assertEquals(0, Bootstrap.of(List.of(), 2000).days());
    }

    @Test
    void theSameReturnEveryDayHasNoWidth() {
        List<MarketResult> ms = new ArrayList<>();
        for (int d = 0; d < 20; d++) {
            ms.add(m("1." + d, d, 1));
        }
        Bootstrap b = Bootstrap.of(ms, 500);
        assertEquals(0.1, b.roiLow(), 1e-12);
        assertEquals(0.1, b.roiHigh(), 1e-12);
        assertEquals(20.0, b.netLow(), 1e-12);
        assertEquals(20.0, b.netHigh(), 1e-12);
        assertEquals(0.0, b.lossShare());
    }

    /**
     * Two days, +£10 and -£10 on £10 each: a draw of two days is both winners (+£20, roi +1) a
     * quarter of the time, one of each (0) half, both losers (-£20, roi -1) a quarter.
     */
    @Test
    void twoDaysGiveTheKnownDistribution() {
        Bootstrap b = Bootstrap.of(List.of(m("1.1", 1, 10), m("1.2", 2, -10)), 4000);
        assertEquals(2, b.days());
        assertEquals(-1.0, b.roiLow(), 1e-12);
        assertEquals(1.0, b.roiHigh(), 1e-12);
        assertEquals(-20.0, b.netLow(), 1e-12);
        assertEquals(20.0, b.netHigh(), 1e-12);
        assertEquals(0.25, b.lossShare(), 0.025);
    }

    /** Markets of one day are drawn together: their net and stake add before the draw. */
    @Test
    void marketsOfADayAreDrawnTogether() {
        // day 1: +£10 and -£10 (net 0 on £20); day 2: +£5 on £10. Every draw is a mix of {0 on 20, +5 on 10}:
        // the total net is never below zero, which a draw of single markets (the -£10 twice) would allow.
        Bootstrap b = Bootstrap.of(List.of(m("1.1", 1, 10), m("1.2", 1, -10), m("1.3", 2, 5)), 2000);
        assertEquals(2, b.days());
        assertEquals(0.0, b.lossShare());
        assertEquals(0.0, b.netLow(), 1e-12);
        assertEquals(10.0, b.netHigh(), 1e-12);
        assertEquals(0.0, b.roiLow(), 1e-12);
        assertEquals(0.5, b.roiHigh(), 1e-12);
    }

    @Test
    void theSameMarketsInAnyOrderGiveTheSameFigures() {
        Random r = new Random(7);
        List<MarketResult> ms = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            ms.add(m("1." + i, r.nextInt(60), r.nextDouble() * 20 - 9.5));
        }
        Bootstrap a = Bootstrap.of(ms, 2000);
        List<MarketResult> shuffled = new ArrayList<>(ms);
        Collections.shuffle(shuffled, new Random(11));
        assertEquals(a, Bootstrap.of(shuffled, 2000));
        assertEquals(a, Bootstrap.of(ms, 2000));
        assertTrue(a.roiLow() < a.roiHigh() && a.netLow() < a.netHigh());
        assertTrue(a.lossShare() > 0 && a.lossShare() < 1);
    }

    @Test
    void percentileInterpolates() {
        double[] xs = {1, 2, 3, 4, 5};
        assertEquals(1.0, Bootstrap.percentile(xs, 0), 1e-12);
        assertEquals(3.0, Bootstrap.percentile(xs, 0.5), 1e-12);
        assertEquals(5.0, Bootstrap.percentile(xs, 1), 1e-12);
        assertEquals(1.1, Bootstrap.percentile(xs, 0.025), 1e-12);
        assertTrue(Double.isNaN(Bootstrap.percentile(new double[0], 0.5)));
    }
}
