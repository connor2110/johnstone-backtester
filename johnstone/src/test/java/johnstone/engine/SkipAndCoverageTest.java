package johnstone.engine;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BiConsumer;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Outcome;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.report.CoverageRow;
import johnstone.report.RunResult;
import johnstone.report.SkipRow;
import johnstone.strategies.CountStrategy;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.Strategy;
import johnstone.strategy.TimeInForce;
import johnstone.strategy.Timer;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** {@code Context.skip}, the one-fate rule of {@code skipped.csv} and the coverage rows (DESIGN.md 3.4, 5). */
class SkipAndCoverageTest {
    private static final String KO = "1970-01-01T05:00:00.000Z";
    private static final String S = "fates";

    @TempDir
    Path dir;

    /** A CLOSED real definition in which runner 11 has {@code status11} and the others lost. */
    private static String closed(String status11) {
        return "\"marketDefinition\":{\"status\":\"CLOSED\",\"inPlay\":true,\"betDelay\":5,\"marketTime\":\"" + KO
                + "\",\"marketType\":\"MATCH_ODDS\",\"version\":2,\"runners\":["
                + "{\"status\":\"" + status11 + "\",\"sortPriority\":1,\"id\":11},"
                + "{\"status\":\"LOSER\",\"sortPriority\":2,\"id\":22},"
                + "{\"status\":\"LOSER\",\"sortPriority\":3,\"id\":58805}]}";
    }

    /**
     * Seven markets, one of each fate: 1.71 never gets a real definition; 1.72 is bet and settles;
     * 1.73 is bet and has no result; 1.74 is bet on a runner that is REMOVED (void); 1.75 the
     * strategy skips; 1.76 it skips and then bets; 1.77 it leaves alone.
     */
    private void sevenMarkets() {
        String book = ",\"rc\":[{\"id\":11,\"atb\":[[2,100]],\"atl\":[[2.1,100]]}]";
        String pre = definition("OPEN", false, 0, KO);
        TestTapes.writeSegment(dir, "1.71", 0, 1, List.of(rec("1.71", 1000, 1000, true,
                "\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":false}"), rec("1.71", 2000, 2000, false, "")));
        for (String m : List.of("1.72", "1.73", "1.74", "1.75", "1.76", "1.77")) {
            List<String> lines = new ArrayList<>(List.of(rec(m, 1000, 1000, true, pre + book),
                    rec(m, 2000, 2000, false, "\"rc\":[{\"id\":22,\"atb\":[[3,5]]}]")));
            if (!m.equals("1.73")) {
                lines.add(rec(m, 3000, 3000, true, closed(m.equals("1.74") ? "REMOVED" : "WINNER")));
            }
            TestTapes.writeSegment(dir, m, 0, 1, lines);
        }
    }

    /** A strategy whose callbacks are given as lambdas. */
    private static final class Probe implements Strategy {
        BiConsumer<Context, String> onOpen = (c, m) -> {};
        java.util.function.Consumer<Context> onStart = c -> {};
        BiConsumer<Context, Timer> onTimer = (c, t) -> {};
        java.util.function.Consumer<Context> onEnd = c -> {};
        Context kept;

        @Override
        public String name() {
            return S;
        }

        @Override
        public void onStart(Context ctx) {
            kept = ctx;
            onStart.accept(ctx);
        }

        @Override
        public void onMarketOpen(Context ctx, MarketView m) {
            onOpen.accept(ctx, m.marketId());
        }

        @Override
        public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {}

        @Override
        public void onTimer(Context ctx, Timer t) {
            onTimer.accept(ctx, t);
        }

        @Override
        public void onEnd(Context ctx) {
            onEnd.accept(ctx);
        }
    }

    private static OrderRequest back(String m) {
        return new OrderRequest(m, 11, Side.BACK, PriceLadder.tickOfText("2"), 200, TimeInForce.FILL_AND_KILL,
                Persistence.LAPSE, null);
    }

    private RunResult run(Strategy s) {
        EventLoop loop = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(s),
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0)));
        loop.run();
        return loop.result();
    }

    private static List<String> rows(RunResult r) {
        return r.skipped().stream().map(x -> x.strategy() + "," + x.marketId() + "," + x.reason()).toList();
    }

    /** Markets in the statistics + rows naming the strategy + market-level rows = markets replayed. */
    private static void assertTally(RunResult r, String strategy) {
        long inStatistics = r.ledger().markets().stream().filter(m -> m.strategy().equals(strategy)
                && (m.outcome() == Outcome.SETTLED || m.outcome() == Outcome.FLAT)).count();
        long own = r.skipped().stream().filter(x -> x.strategy().equals(strategy)).count();
        long marketLevel = r.skipped().stream().filter(x -> x.strategy().isEmpty()).count();
        assertEquals(r.replayedMarketIds().size(), inStatistics + own + marketLevel, rows(r).toString());
    }

    @Test
    void everyMarketHasExactlyOneFate() {
        sevenMarkets();
        Probe p = new Probe();
        p.onStart = c -> {
            c.skip("1.71", "SEEN_NOTHING"); // never opened: not written
            c.skip("1.99", "NOT_ON_THE_TAPE"); // not replayed: not written
        };
        p.onOpen = (c, m) -> {
            switch (m) {
                case "1.72", "1.73", "1.74" -> c.submit(back(m));
                case "1.75" -> c.skip(m, "NOT_INTERESTED");
                case "1.76" -> {
                    c.skip(m, "LATER"); // then bet: the row goes
                    c.submit(back(m));
                }
                default -> {}
            }
        };
        RunResult r = run(p);
        assertEquals(List.of("1.71", "1.72", "1.73", "1.74", "1.75", "1.76", "1.77"), r.replayedMarketIds());
        assertEquals(List.of(",1.71,NO_DEFINITION", S + ",1.73,UNSETTLED", S + ",1.74,VOID", S + ",1.75,NOT_INTERESTED",
                S + ",1.77,NO_BET"), rows(r));
        Map<String, Outcome> outcomes = new TreeMap<>();
        for (MarketResult m : r.ledger().markets()) {
            outcomes.put(m.marketId(), m.outcome());
        }
        assertEquals(Map.of("1.72", Outcome.SETTLED, "1.73", Outcome.UNSETTLED, "1.74", Outcome.VOID, "1.76",
                Outcome.SETTLED), outcomes);
        assertTally(r, S);
    }

    @Test
    void skipIsAllowedInOnStartATimerAndOnEndAndTheLastCallWins() {
        sevenMarkets();
        Probe p = new Probe();
        p.onStart = c -> {
            c.skip("1.72", "FIRST");
            c.scheduleAt(2500, null, "t");
        };
        p.onTimer = (c, t) -> {
            c.skip("1.72", "SECOND");
            c.skip("1.75", "IN_A_TIMER");
        };
        p.onEnd = c -> c.skip("1.75", "AT_THE_END");
        RunResult r = run(p);
        assertEquals(List.of(",1.71,NO_DEFINITION", S + ",1.72,SECOND", S + ",1.73,NO_BET", S + ",1.74,NO_BET",
                S + ",1.75,AT_THE_END", S + ",1.76,NO_BET", S + ",1.77,NO_BET"), rows(r));
        assertTally(r, S);
    }

    @Test
    void aBadOrReservedReasonOrNoMarketThrowsAndSoDoesACallOutsideACallback() {
        sevenMarkets();
        Probe p = new Probe();
        List<Class<?>> thrown = new ArrayList<>();
        p.onStart = c -> {
            for (String bad : new String[] {"lower", "9LIVES", "HAS SPACE", "", "NO_BET", "UNSETTLED", "EMPTY"}) {
                thrown.add(assertThrows(IllegalArgumentException.class, () -> c.skip("1.72", bad)).getClass());
            }
            assertThrows(IllegalArgumentException.class, () -> c.skip(null, "FINE"));
            assertThrows(IllegalArgumentException.class, () -> c.skip("1.72", null));
            c.skip("1.72", "FINE_2");
        };
        RunResult r = run(p);
        assertEquals(7, thrown.size());
        assertTrue(rows(r).contains(S + ",1.72,FINE_2"));
        assertThrows(IllegalStateException.class, () -> p.kept.skip("1.72", "TOO_LATE"));
    }

    @Test
    void theRuleIsAPureFunctionOfItsInputs() {
        MarketResult settled = result("1.2", Outcome.SETTLED);
        MarketResult flat = result("1.3", Outcome.FLAT);
        List<SkipRow> rows = SkipRow.build(List.of("1.1", "1.2", "1.3", "1.4"), Map.of("1.1", "EMPTY"), List.of("a", "b"),
                List.of(Map.of("1.4", "MINE", "1.1", "IGNORED"), Map.of()), List.of(Map.of(), Map.of()),
                List.of(settled, flat));
        assertEquals(List.of(new SkipRow("", "1.1", "EMPTY"), new SkipRow("a", "1.4", "MINE"),
                new SkipRow("b", "1.2", "NO_BET"), new SkipRow("b", "1.3", "NO_BET"), new SkipRow("b", "1.4", "NO_BET")),
                rows);
    }

    @Test
    void aMarketAStrategyExcludesIsListedAndLeavesItsStatistics() {
        List<SkipRow> rows = SkipRow.build(List.of("1.2", "1.3", "1.4"), Map.of(), List.of("a"), List.of(Map.of()),
                List.of(Map.of("1.3", "EXIT_MISSED", "1.4", "EXIT_MISSED")),
                List.of(result("1.2", Outcome.SETTLED), result("1.3", Outcome.SETTLED),
                        result("1.4", Outcome.UNSETTLED)));
        assertEquals(List.of(new SkipRow("a", "1.3", "EXIT_MISSED"), new SkipRow("a", "1.4", "UNSETTLED")), rows);
        // one strategy's exclusion is its own: the other's result in the same market stays
        rows = SkipRow.build(List.of("1.3"), Map.of(), List.of("a", "b"), List.of(Map.of(), Map.of()),
                List.of(Map.of("1.3", "EXIT_MISSED"), Map.of()), List.of(result("1.3", Outcome.SETTLED),
                        new MarketResult("b", "1.3", 0, 0, 1, 100, -100, 100, 0, 0, 0, -1, Outcome.SETTLED)));
        assertEquals(List.of(new SkipRow("a", "1.3", "EXIT_MISSED")), rows);
    }

    private static MarketResult result(String id, Outcome o) {
        return new MarketResult("a", id, 0, 0, 1, 100, -100, 100, 0, 0, 0, -1, o);
    }

    // ---- coverage.csv ------------------------------------------------------------------------

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    @Test
    void coverageRowsOnTheFixtures() {
        EventLoop loop = new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(),
                List.of(new CountStrategy()), EngineConfig.defaults());
        loop.run();
        List<CoverageRow> rows = loop.result().coverage();
        List<String> kinds = rows.stream().map(r -> r.marketId() + " " + r.kind()).toList();
        String f1 = TestTapes.F1;
        String f2 = TestTapes.F2;
        assertEquals(List.of(f1 + " HOLE", f1 + " HOLE", f1 + " HOLE", f1 + " HOLE", f1 + " TAPE_END", f2 + " HOLE",
                f2 + " TAPE_END"), kinds);
        // each loss is stamped at the last record before the hole (the first is where fixed bet 9 is lost)
        assertEquals(List.of(ms("2030-03-02T16:24:02.079Z"), ms("2030-03-02T16:34:53.721Z"),
                ms("2030-03-02T16:47:58.421Z"), ms("2030-03-02T16:53:56.979Z")),
                rows.subList(0, 4).stream().map(CoverageRow::lostMs).toList());
        assertEquals(ms("2030-03-03T16:57:58.626Z"), rows.get(5).lostMs());
        // each hole is as long as the gap between the records either side of it
        Tape tape = Tape.open(TestTapes.FIXTURE_TAPE);
        List<long[]> gaps = new ArrayList<>();
        for (String id : tape.marketIds()) {
            try (MarketCursor c = tape.cursor(id, MarketCursor.DEFAULT_BRIDGE_GAP_MS)) {
                long before = -1;
                boolean inHole = false;
                while (c.hasNext()) {
                    TapeItem item = c.next();
                    if (item instanceof TapeItem.CoverageLost l && !l.tapeEnd()) {
                        inHole = true;
                    } else if (item instanceof TapeItem.Change ch) {
                        if (inHole) {
                            gaps.add(new long[] {before, ch.timeMs()});
                            inHole = false;
                        }
                        before = ch.timeMs();
                    }
                }
            }
        }
        List<CoverageRow> holes = rows.stream().filter(r -> !r.tapeEnd()).toList();
        assertEquals(gaps.size(), holes.size());
        for (int i = 0; i < holes.size(); i++) {
            assertEquals(gaps.get(i)[0], holes.get(i).lostMs());
            assertEquals(gaps.get(i)[1], holes.get(i).resumedMs());
            assertEquals(gaps.get(i)[1] - gaps.get(i)[0], holes.get(i).lengthMs());
        }
        for (CoverageRow r : rows) {
            if (r.tapeEnd()) {
                assertEquals(-1, r.resumedMs());
            }
        }
    }

    @Test
    void resultIsOnlyThereAfterTheRun() {
        EventLoop loop = new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(), List.of(),
                EngineConfig.defaults());
        assertThrows(IllegalStateException.class, loop::result);
    }
}
