package johnstone.engine;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import johnstone.data.MarketStatus;
import johnstone.data.RunnerStatus;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;
import johnstone.strategy.Context;
import johnstone.strategy.Strategy;
import johnstone.strategy.Timer;
import johnstone.testing.RecordingStrategy;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class EventLoopTest {
    private static final String A = "1.10";
    private static final String B = "1.20";
    private static final String C = "1.30";
    private static final String KO = "1970-01-01T00:00:10.000Z";

    @TempDir
    Path dir;

    /**
     * A: one segment 1000..4000, closes with runner 22 the winner at 4000.
     * B: 1500..2500, a hole, then one image at 60000.
     * C: only a synthetic image: never gets a definition.
     */
    private Tape twoMarketTape() {
        String closed = definition("CLOSED", true, 5, KO)
                .replace("{\"status\":\"ACTIVE\",\"sortPriority\":1", "{\"status\":\"LOSER\",\"sortPriority\":1")
                .replace("{\"status\":\"ACTIVE\",\"sortPriority\":2", "{\"status\":\"WINNER\",\"sortPriority\":2")
                .replace("{\"status\":\"ACTIVE\",\"sortPriority\":3", "{\"status\":\"LOSER\",\"sortPriority\":3");
        TestTapes.writeSegment(dir, A, 0, 1, List.of(
                rec(A, 1000, 1000, true, definition("OPEN", false, 0, KO) + ",\"rc\":[{\"id\":11,\"atb\":[[2,5]]}]"),
                rec(A, 2000, 2000, false, "\"rc\":[{\"id\":11,\"atb\":[[2,4]],\"trd\":[[2,2]]}]"),
                rec(A, 3000, 3000, false, "\"rc\":[{\"id\":22,\"atl\":[[3,1]]}]"),
                rec(A, 4000, 4000, true, closed)));
        TestTapes.writeSegment(dir, B, 0, 1, List.of(
                rec(B, 1500, 1500, true, definition("OPEN", false, 0, KO)),
                rec(B, 2000, 2000, false, "\"rc\":[{\"id\":11,\"ltp\":2}]"),
                rec(B, 2500, 2500, false, "\"rc\":[{\"id\":11,\"ltp\":3}]")));
        TestTapes.writeSegment(dir, B, 60_000, 2, List.of(rec(B, 60_000, 60_000, true, definition("OPEN", true, 5, KO))));
        TestTapes.writeSegment(dir, C, 0, 1, List.of(
                rec(C, 1200, 1200, true, "\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":false}")));
        return Tape.open(dir);
    }

    /** Logs callbacks as "time kind market/key", with a few checks made inside the callbacks. */
    private static final class Probe implements Strategy {
        final List<String> log = new ArrayList<>();
        boolean pastTimerRejected;
        boolean futureMarketWasEmpty;
        boolean winnerSeenBeforeClose;

        @Override
        public String name() {
            return "probe";
        }

        @Override
        public void onMarketOpen(Context ctx, MarketView m) {
            log.add(ctx.nowMs() + " open " + m.marketId());
            if (m.marketId().equals(A)) {
                ctx.scheduleAt(2000, A, "equal");
                ctx.scheduleAt(2200, A, "between");
                ctx.scheduleAt(60_000, null, "last");
                ctx.scheduleAt(70_000, null, "late");
                MarketView b = ctx.market(B);
                futureMarketWasEmpty = b.status() == MarketStatus.INACTIVE && b.kickoffMs() == -1 && b.runners().isEmpty();
                try {
                    ctx.scheduleAt(ctx.nowMs() - 1, A, "past");
                } catch (IllegalArgumentException e) {
                    pastTimerRejected = true;
                }
            }
        }

        @Override
        public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
            log.add(ctx.nowMs() + " update " + m.marketId());
            if (m.status() != MarketStatus.CLOSED) {
                winnerSeenBeforeClose |= m.winner().isPresent();
                for (RunnerView r : m.runners()) {
                    winnerSeenBeforeClose |= r.status() != RunnerStatus.ACTIVE;
                }
            }
        }

        @Override
        public void onTimer(Context ctx, Timer t) {
            log.add(ctx.nowMs() + " timer " + t.key());
        }

        @Override
        public void onCoverageLost(Context ctx, MarketView m) {
            log.add(ctx.nowMs() + " coverage-lost " + m.marketId());
        }

        @Override
        public void onMarketClosed(Context ctx, MarketView m) {
            log.add(ctx.nowMs() + " closed " + m.marketId() + " winner=" + m.winner().getAsLong());
        }
    }

    @Test
    void eventsAreDeliveredByTimeThenRankThenMarketThenSequence() {
        Probe probe = new Probe();
        RunSummary s = new EventLoop(twoMarketTape(), MarketFilter.all(), List.of(probe), EngineConfig.defaults()).run();
        assertEquals(List.of(
                "1000 open 1.10", "1000 update 1.10",
                "1500 open 1.20", "1500 update 1.20",
                "2000 update 1.10", "2000 update 1.20", "2000 timer equal",
                "2200 timer between",
                "2500 update 1.20", "2500 coverage-lost 1.20",
                "3000 update 1.10",
                "4000 update 1.10", "4000 closed 1.10 winner=22", // A's tape end follows its result: not passed on
                "60000 update 1.20", "60000 coverage-lost 1.20", "60000 timer last"), probe.log);
        assertTrue(probe.pastTimerRejected);
        assertTrue(probe.futureMarketWasEmpty);
        assertFalse(probe.winnerSeenBeforeClose);
        assertEquals(3, s.markets());
        assertEquals(9, s.tapeEvents());
        assertEquals(1, s.prints());
        assertEquals(200, s.printVolumePence());
        assertEquals(1, s.closedWithResult());
        assertEquals(4, s.coverageLost()); // B's hole, and the tape ends of A, B and C
        assertEquals(3, s.tapeEnds());
        assertEquals(3, s.timersFired());
        assertEquals(1, s.eventsDropped()); // "late", after the tape
        assertEquals(Map.of(C, "NO_DEFINITION"), s.skipped());
    }

    @Test
    void filteredMarketsAreNeverOpened() {
        Probe probe = new Probe();
        RunSummary s = new EventLoop(twoMarketTape(), MarketFilter.ids(java.util.Set.of(B)), List.of(probe),
                EngineConfig.defaults()).run();
        assertEquals(1, s.markets());
        assertEquals(List.of("1500 open 1.20", "1500 update 1.20", "2000 update 1.20", "2500 update 1.20",
                "2500 coverage-lost 1.20", "60000 update 1.20", "60000 coverage-lost 1.20"), probe.log);
    }

    @Test
    void eachStrategyGetsEveryCallbackInListOrder() {
        RecordingStrategy first = new RecordingStrategy();
        RecordingStrategy second = new RecordingStrategy();
        new EventLoop(twoMarketTape(), MarketFilter.all(), List.of(first, second), EngineConfig.defaults()).run();
        assertEquals(first.log(), second.log());
        assertEquals(13, first.log().size());
    }

    /** A strategy that writes what Context.market shows at each timer. */
    private static final class MarketPeek implements Strategy {
        final List<String> log = new ArrayList<>();
        final List<Long> at;
        final String market;

        MarketPeek(String market, List<Long> at) {
            this.market = market;
            this.at = at;
        }

        @Override
        public String name() {
            return "peek";
        }

        @Override
        public void onStart(Context ctx) {
            at.forEach(t -> ctx.scheduleAt(t, market, "peek"));
        }

        @Override
        public void onMarketOpen(Context ctx, MarketView m) {
            log.add(ctx.nowMs() + " open " + m.marketId());
        }

        @Override
        public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {}

        @Override
        public void onCoverageLost(Context ctx, MarketView m) {
            log.add(ctx.nowMs() + " coverage-lost " + m.marketId());
        }

        @Override
        public void onTimer(Context ctx, Timer t) {
            MarketView m = ctx.market(market);
            log.add(ctx.nowMs() + " sees " + m.status() + " ko=" + m.kickoffMs() + " runners=" + m.runners().size());
        }
    }

    @Test
    void aMarketIsEmptyToStrategiesUntilItsFirstRealDefinition() {
        // synthetic images first (a book, a status), then a hole, then the first real definition
        TestTapes.writeSegment(dir, A, 0, 1, List.of(
                rec(A, 1000, 1000, true, "\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":true},"
                        + "\"rc\":[{\"id\":11,\"atb\":[[2,5]]}]"),
                rec(A, 2000, 2000, false, "\"rc\":[{\"id\":11,\"atb\":[[2,6]]}]")));
        TestTapes.writeSegment(dir, A, 30_000, 2, List.of(
                rec(A, 30_000, 30_000, true, definition("OPEN", true, 5, KO))));
        MarketPeek peek = new MarketPeek(A, List.of(1500L, 2000L, 29_000L, 30_000L));
        RunSummary s = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(peek), EngineConfig.defaults()).run();
        // the hole at 2000 happened before the market opened: no callback; the tape end at 30000 is passed on
        assertEquals(List.of("1500 sees INACTIVE ko=-1 runners=0", "2000 sees INACTIVE ko=-1 runners=0",
                "29000 sees INACTIVE ko=-1 runners=0", "30000 open 1.10", "30000 coverage-lost 1.10",
                "30000 sees OPEN ko=10000 runners=3"), peek.log);
        assertEquals(2, s.coverageLost());
        assertEquals(1, s.tapeEnds());
    }

    @Test
    void unsupportedMarketsAreSkippedAtTheirFirstRealDefinitionAndABspMarketOpens() {
        String[][] cases = {
            {"1.41", "\"bettingType\":\"LINE\""},
            {"1.42", "\"numberOfWinners\":2"},
            {"1.43", "\"bspMarket\":true"},
            {"1.44", "\"priceLadderDefinition\":{\"type\":\"FINEST\"},\"bettingType\":\"LINE\""},
            {"1.45", "\"bettingType\":\"ODDS\",\"numberOfWinners\":1,\"bspMarket\":false"},
        };
        for (String[] c : cases) {
            String def = definition("OPEN", false, 0, KO).replace("\"marketType\"", c[1] + ",\"marketType\"");
            if (c[0].equals("1.44")) {
                def = def.replace("\"priceLadderDefinition\":{\"type\":\"CLASSIC\"},", "");
            }
            TestTapes.writeSegment(dir, c[0], 0, 1, List.of(rec(c[0], 1000, 1000, true, def),
                    rec(c[0], 2000, 2000, false, "\"rc\":[{\"id\":11,\"atb\":[[2,5]]}]")));
        }
        Probe probe = new Probe();
        RunSummary s = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(probe), EngineConfig.defaults()).run();
        assertEquals(Map.of("1.41", "NOT_ODDS", "1.42", "MULTI_WINNER", "1.44", "NOT_CLASSIC"), s.skipped());
        // the BSP market (1.43) opens like any other
        assertEquals(List.of("1000 open 1.43", "1000 update 1.43", "1000 open 1.45", "1000 update 1.45",
                "2000 update 1.43", "2000 update 1.45", "2000 coverage-lost 1.43", "2000 coverage-lost 1.45"),
                probe.log);
    }

    @Test
    void anEventLoopRunsOnce() {
        EventLoop loop = new EventLoop(twoMarketTape(), MarketFilter.all(), List.of(), EngineConfig.defaults());
        loop.run();
        assertThrows(IllegalStateException.class, loop::run);
    }

    @Test
    void twoRunsOverTheFixtureTapeSeeTheSameThings() {
        Tape tape = Tape.open(TestTapes.FIXTURE_TAPE);
        RecordingStrategy a = new RecordingStrategy(42);
        RecordingStrategy b = new RecordingStrategy(42);
        RunSummary sa = new EventLoop(tape, MarketFilter.all(), List.of(a), EngineConfig.defaults()).run();
        RunSummary sb = new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(), List.of(b),
                EngineConfig.defaults()).run();
        assertEquals(a.log(), b.log());
        assertEquals(sa, sb);
        // the second market starts on synthetic images: its records before the first real definition reach no strategy
        assertTrue(a.log().size() > 400, "log size " + a.log().size());
        // the seeded strategy trades: its log holds fills and rejections
        assertTrue(a.log().stream().anyMatch(e -> e.text().contains("Filled[")), "no fills");
        assertTrue(a.log().stream().anyMatch(e -> e.text().contains("Rejected[")), "no rejections");
    }

    @Test
    void eventOrderIsTimeRankMarketSequence() {
        TapeItem.Change dummy = new TapeItem.Change(
                new johnstone.data.MarketChange(B, 5, 5, false, false, null, List.of()), 5);
        Timer timer = new Timer(0, 5, A, "t");
        List<Event> events = new ArrayList<>(List.of(
                new Event.TimerDue(5, 0, 0, timer),
                new Event.CancelArrival(5, 1, A, 1),
                new Event.OrderArrival(5, 2, A, 1),
                new Event.Coverage(5, 3, A, false),
                new Event.Tape(5, 4, dummy),
                new Event.Coverage(5, 5, "1.05", false),
                new Event.OrderArrival(4, 6, B, 2),
                new Event.Coverage(5, 7, A, true)));
        events.sort(Event.ORDER);
        assertEquals(List.of(6L, 4L, 5L, 3L, 7L, 2L, 1L, 0L), events.stream().map(Event::seq).toList());
    }
}
