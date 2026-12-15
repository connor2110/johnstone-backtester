package johnstone.report;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Outcome;
import johnstone.exchange.Pnl;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.From;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** Section 5's statistics, drawdown, daily rows and the split, on hand-computed series. */
class StatsTest {
    private static final long DAY = 86_400_000L;

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    /** A settled market: net and stake in E4 / pence, commission in pence. */
    private static MarketResult m(String id, long kickoffMs, long settledMs, long netE4, long stakePence,
                                  long commissionPence) {
        return new MarketResult("s", id, kickoffMs, settledMs, 1, stakePence, -stakePence * 100, netE4,
                netE4 + commissionPence * 100, commissionPence, netE4, -1, Outcome.SETTLED);
    }

    private static MarketResult m(String id, long day, long netE4) {
        return m(id, day * DAY, day * DAY + 1000, netE4, 1000, 0);
    }

    private static String f(double x, int d) {
        return Double.isNaN(x) ? "NaN" : String.format(Locale.ROOT, "%." + d + "f", x);
    }

    /** Three settled markets, two kicking off at 12:30 and one at 15:00, all settling on one day. */
    private static List<MarketResult> threeMarkets() {
        return List.of(
                m("9.000000301", ms("2030-03-08T15:00:00Z"), ms("2030-03-08T16:55:12.250Z"), 78400, 1000, 16),
                m("9.000000302", ms("2030-03-08T12:30:00Z"), ms("2030-03-08T14:25:40.500Z"), 49000, 1000, 10),
                m("9.000000303", ms("2030-03-08T12:30:00Z"), ms("2030-03-08T14:27:03.125Z"), -100000, 1000, 0));
    }

    @Test
    void threeMarketsAllAndTheirHalves() {
        Stats all = Stats.of(threeMarkets());
        assertEquals(3, all.markets());
        assertEquals("2.7400", f(all.totalNet(), 4));
        assertEquals("30.00", f(all.totalStake(), 2));
        assertEquals("0.26", f(all.commission(), 2));
        assertEquals("10.00", f(all.avgStake(), 2));
        assertEquals("0.091333", f(all.roiPerStake(), 6));
        assertEquals("0.091333", f(all.roiPerTrade(), 6));
        assertEquals("0.666667", f(all.hitRate(), 6));
        assertEquals("0.165391", f(all.tStat(), 6));
        assertEquals("10.0000", f(all.maxDrawdown(), 4)); // +4.90, then -10.00, by settlement time
        assertEquals("NaN", f(all.sharpeDaily(), 6)); // every settlement on one day
        SplitSpec.Split sp = new SplitSpec.Halves().apply(threeMarkets());
        assertEquals(ms("2030-03-08T12:30:00Z"), sp.cutMs());
        Stats first = Stats.of(sp.first());
        Stats second = Stats.of(sp.second());
        assertEquals(List.of(2, 1), List.of(first.markets(), second.markets()));
        assertEquals("-5.1000 0.10 -0.255000 0.500000 -0.342282 10.0000", f(first.totalNet(), 4) + " "
                + f(first.commission(), 2) + " " + f(first.roiPerTrade(), 6) + " " + f(first.hitRate(), 6) + " "
                + f(first.tStat(), 6) + " " + f(first.maxDrawdown(), 4));
        assertEquals("7.8400 0.784000 1.000000 NaN 0.0000", f(second.totalNet(), 4) + " " + f(second.roiPerStake(), 6)
                + " " + f(second.hitRate(), 6) + " " + f(second.tStat(), 6) + " " + f(second.maxDrawdown(), 4));
    }

    @Test
    void oneMarketHasNoTStatAndNoSharpe() {
        Stats s = Stats.of(List.of(m("1.1", 0, 5000)));
        assertEquals("0.050000", f(s.roiPerTrade(), 6));
        assertEquals("NaN", f(s.tStat(), 6));
        assertEquals("NaN", f(s.sharpeDaily(), 6));
        assertEquals("NaN", f(s.sharpeAnnualised(), 6));
    }

    @Test
    void zeroVarianceHasNoTStat() {
        Stats s = Stats.of(List.of(m("1.1", 0, 5000), m("1.2", 0, 5000)));
        assertEquals("NaN", f(s.tStat(), 6));
        assertEquals("1.000000", f(s.hitRate(), 6));
    }

    @Test
    void allLosses() {
        Stats s = Stats.of(List.of(m("1.1", 0, -100000), m("1.2", 1, -50000), m("1.3", 2, -100000)));
        assertEquals("0.000000", f(s.hitRate(), 6));
        assertEquals("-25.0000", f(s.totalNet(), 4));
        assertEquals("-0.833333", f(s.roiPerStake(), 6));
        assertEquals("25.0000", f(s.maxDrawdown(), 4)); // the peak starts at 0
        assertEquals("0.00", f(s.commission(), 2));
    }

    @Test
    void noMarketsIsZerosAndUndefinedRatios() {
        Stats s = Stats.of(List.of());
        assertEquals(0, s.markets());
        assertEquals("0.0000 0.00 NaN NaN NaN NaN 0.0000", f(s.totalNet(), 4) + " " + f(s.totalStake(), 2) + " "
                + f(s.avgStake(), 2) + " " + f(s.roiPerStake(), 6) + " " + f(s.hitRate(), 6) + " " + f(s.tStat(), 6)
                + " " + f(s.maxDrawdown(), 4));
    }

    @Test
    void drawdownIsPerMarketByAndSettlementTimeAndCanExceedTheDailyOne() {
        // day 0: +10, -6 (same day), day 1: +1. Per market: peak 10, trough 4 -> 6. Per day: 4 then 5 -> 0.
        List<MarketResult> ms = List.of(m("1.1", 0, 100000), m("1.2", 0, -60000), m("1.3", 1, 10000));
        assertEquals(60000, Stats.maxDrawdownE4(ms));
        List<DailyRow> days = DailyRow.of("s", ms);
        assertEquals(2, days.size());
        assertEquals(0, days.stream().mapToLong(DailyRow::drawdownE4).max().orElseThrow());
        assertEquals(30000, Stats.maxDrawdownE4(List.of(m("1.1", 0, -10000), m("1.2", 1, -20000))));
    }

    @Test
    void dailyRowsCoverEveryDayAndTheSharpeUsesThem() {
        List<MarketResult> ms = List.of(m("1.1", 0, 20000), m("1.2", 3, -10000));
        List<DailyRow> days = DailyRow.of("s", ms);
        assertEquals(List.of(LocalDate.of(1970, 1, 1), LocalDate.of(1970, 1, 2), LocalDate.of(1970, 1, 3),
                LocalDate.of(1970, 1, 4)), days.stream().map(DailyRow::dateUtc).toList());
        assertEquals(List.of(1, 0, 0, 1), days.stream().map(DailyRow::markets).toList());
        assertEquals(List.of(20000L, 20000L, 20000L, 10000L), days.stream().map(DailyRow::cumulativeE4).toList());
        assertEquals(List.of(0L, 0L, 0L, 10000L), days.stream().map(DailyRow::drawdownE4).toList());
        // daily net 2, 0, 0, -1: mean 0.25, sample sd sqrt(((1.75)^2 + 2 (0.25)^2 + (1.25)^2) / 3)
        double sd = Math.sqrt((1.75 * 1.75 + 2 * 0.0625 + 1.25 * 1.25) / 3);
        Stats s = Stats.of(ms);
        assertEquals(0.25 / sd, s.sharpeDaily(), 1e-12);
        assertEquals(0.25 / sd * Math.sqrt(365), s.sharpeAnnualised(), 1e-9);
    }

    // ---- the split ---------------------------------------------------------------------------

    private static List<String> ids(List<MarketResult> ms) {
        return ms.stream().map(MarketResult::marketId).toList();
    }

    @Test
    void halvesForOneToFourMarkets() {
        SplitSpec h = new SplitSpec.Halves();
        List<MarketResult> four = List.of(m("1.4", 4, 1), m("1.1", 1, 1), m("1.3", 3, 1), m("1.2", 2, 1));
        assertEquals(List.of("1.1"), ids(h.apply(four.subList(1, 2)).first())); // n = 1: SECOND is empty
        assertEquals(List.of(), h.apply(four.subList(1, 2)).second());
        SplitSpec.Split two = h.apply(List.of(four.get(1), four.get(3)));
        assertEquals(List.of("1.1"), ids(two.first())); // even n: the lower middle one
        assertEquals(DAY, two.cutMs());
        SplitSpec.Split three = h.apply(four.subList(1, 4));
        assertEquals(List.of("1.1", "1.2"), ids(three.first()));
        assertEquals(List.of("1.3"), ids(three.second()));
        SplitSpec.Split all = h.apply(four);
        assertEquals(List.of("1.1", "1.2"), ids(all.first()));
        assertEquals(List.of("1.3", "1.4"), ids(all.second()));
        assertEquals(new SplitSpec.Split(-1, List.of(), List.of()), h.apply(List.of()));
    }

    @Test
    void marketsWithOneKickoffAreNeverSplit() {
        List<MarketResult> same = List.of(m("1.1", 5, 1), m("1.2", 5, 1), m("1.3", 5, 1), m("1.4", 5, 1));
        SplitSpec.Split sp = new SplitSpec.Halves().apply(same);
        assertEquals(4, sp.first().size());
        assertEquals(0, sp.second().size());
    }

    @Test
    void theHoldoutCutPutsAMarketKickingOffAtMidnightOut() {
        long midnight = ms("2026-08-08T00:00:00Z");
        MarketResult before = m("1.1", midnight - 1, midnight + 7_200_000, 1, 1000, 0);
        MarketResult atCut = m("1.2", midnight, midnight + 7_200_000, 1, 1000, 0);
        SplitSpec.Split sp = new SplitSpec.HoldoutFrom(midnight).apply(List.of(atCut, before));
        assertEquals(List.of("1.1"), ids(sp.first()));
        assertEquals(List.of("1.2"), ids(sp.second()));
    }

    // ---- properties --------------------------------------------------------------------------

    @Provide
    Arbitrary<MarketResult> results() {
        return Combinators.combine(Arbitraries.integers().between(1, 400), Arbitraries.integers().between(0, 40),
                Arbitraries.integers().between(0, 50_000), Arbitraries.longs().between(-500_000, 900_000),
                Arbitraries.longs().between(100, 50_000)).as((id, day, sec, net, stake) ->
                m("1." + id, day * DAY + sec * 1000L, day * DAY + sec * 1000L + 7_200_000, net, stake,
                        Pnl.commissionPence(net, 200)));
    }

    @Property
    void totalNetIsTheSumOfTheMarketNets(@ForAll @Size(max = 30) List<@From("results") MarketResult> ms) {
        long sum = ms.stream().mapToLong(MarketResult::netE4).sum();
        assertEquals(sum / 10_000.0, Stats.of(ms).totalNet(), 1e-9);
    }

    @Property
    void shufflingTheInputChangesNoStatistic(@ForAll @Size(max = 30) List<@From("results") MarketResult> drawn,
                                             @ForAll long seed) {
        // one result per market id, as in a run
        List<MarketResult> ms = new ArrayList<>(drawn.stream().collect(java.util.stream.Collectors.toMap(
                MarketResult::marketId, x -> x, (a, b) -> a, java.util.LinkedHashMap::new)).values());
        List<MarketResult> shuffled = new ArrayList<>(ms);
        Collections.shuffle(shuffled, new Random(seed));
        assertEquals(Stats.of(ms), Stats.of(shuffled));
        assertEquals(new SplitSpec.Halves().apply(ms), new SplitSpec.Halves().apply(shuffled));
    }

    @Property
    void theTwoPartsPartitionTheMarketsAndFirstKicksOffNoLaterThanSecond(
            @ForAll @Size(max = 30) List<@From("results") MarketResult> ms, @ForAll boolean holdout,
            @ForAll("days") int cutDay) {
        SplitSpec spec = holdout ? new SplitSpec.HoldoutFrom(cutDay * DAY) : new SplitSpec.Halves();
        SplitSpec.Split sp = spec.apply(ms);
        assertEquals(ms.size(), sp.first().size() + sp.second().size());
        HashSet<MarketResult> both = new HashSet<>(sp.first());
        both.addAll(sp.second());
        assertEquals(new HashSet<>(ms), both);
        long lastFirst = sp.first().stream().mapToLong(MarketResult::kickoffMs).max().orElse(Long.MIN_VALUE);
        long firstSecond = sp.second().stream().mapToLong(MarketResult::kickoffMs).min().orElse(Long.MAX_VALUE);
        assertTrue(lastFirst <= firstSecond);
        if (!holdout && !ms.isEmpty()) {
            assertTrue(sp.first().size() >= sp.second().size(), "FIRST is never the smaller half");
        }
    }

    @Provide
    Arbitrary<Integer> days() {
        return Arbitraries.integers().between(0, 41);
    }
}
