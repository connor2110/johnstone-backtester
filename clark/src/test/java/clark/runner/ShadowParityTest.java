package clark.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import clark.replay.CursorMerge;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import johnstone.data.Catalogue;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.GapPolicy;
import johnstone.exchange.Order;
import johnstone.report.Ledger;
import johnstone.strategies.FavouriteHold;
import johnstone.strategies.Variant;
import johnstone.strategy.Strategy;
import johnstone.testing.RecordingStrategy;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;

/**
 * The shadow loop, fed a tape item by item, trades exactly as Johnstone's batch loop does on the same
 * tape: the same orders (ids, prices, sizes, times, statuses), the same fills, the same per-market
 * results. Three strategies at once, 200 ms latency (order arrivals interleave with the tape), under
 * both coverage policies, on the synthetic league tape (sixteen markets, several live at once, with
 * holes, suspensions and a tape that ends before its result). Two of the strategies are seeded random
 * traders: they set timers, and submit and cancel takers and resting orders near the touch, so the
 * queue model, crossing, lapsing at the off and cancelling at suspensions and holes are all exercised.
 */
class ShadowParityTest {
    private static final Path TAPE = TestTapes.LEAGUE_TAPE;

    private static List<Strategy> strategies() {
        return List.of(new Variant(new RecordingStrategy(7), "a"), new Variant(new RecordingStrategy(8), "b"),
                new FavouriteHold(200, 30));
    }

    /** Every market of the tape, by first recorded time. */
    private static Set<String> sample() {
        try (CursorMerge m = CursorMerge.of(Tape.open(TAPE), MarketCursor.DEFAULT_BRIDGE_GAP_MS, Set.of(),
                Long.MIN_VALUE, Long.MAX_VALUE)) {
            return new LinkedHashSet<>(m.marketIds());
        }
    }

    private static Ledger batch(Set<String> ids, ExchangeConfig x) {
        EventLoop loop = new EventLoop(Tape.open(TAPE), new MarketFilter(ids, Long.MIN_VALUE, Long.MAX_VALUE),
                strategies(), new EngineConfig(MarketCursor.DEFAULT_BRIDGE_GAP_MS, x));
        loop.run();
        return loop.ledger();
    }

    private static Ledger shadow(Set<String> ids, ExchangeConfig x) {
        ShadowLoop loop = new ShadowLoop(strategies(), x, Catalogue.EMPTY);
        try (CursorMerge m = CursorMerge.of(Tape.open(TAPE), MarketCursor.DEFAULT_BRIDGE_GAP_MS, ids, Long.MIN_VALUE,
                Long.MAX_VALUE)) {
            while (m.hasNext()) {
                CursorMerge.Item i = m.next();
                loop.accept(i.marketId(), i.timeMs(), i.item());
            }
        }
        return loop.end();
    }

    private static List<String> orders(Ledger l) {
        return l.orders().stream().map(ShadowParityTest::order).toList();
    }

    private static String order(Order o) {
        return o.id() + " s" + o.strategy() + " " + o.request() + " " + o.status() + " " + o.reason() + " sub "
                + o.submittedMs() + " arr " + o.arrivalMs() + " fin " + o.finishedMs() + " filled " + o.filledPence();
    }

    private void parity(GapPolicy gaps) {
        Set<String> ids = sample();
        assertEquals(16, ids.size());
        ExchangeConfig x = ExchangeConfig.defaults().withGapPolicy(gaps);
        Ledger b = batch(ids, x);
        Ledger s = shadow(ids, x);
        assertTrue(b.orders().size() > 200 && b.fills().size() > 20,
                "too little traded to prove anything: " + b.orders().size() + " orders, " + b.fills().size() + " fills");
        assertTrue(b.fills().stream().anyMatch(f -> f.liquidity() != johnstone.exchange.Liquidity.TAKER),
                "no resting fills: the queue model is not exercised");
        assertEquals(b.strategies(), s.strategies());
        assertEquals(orders(b), orders(s));
        assertEquals(b.fills(), s.fills());
        assertEquals(b.markets(), s.markets());
        assertEquals(b.totalNetE4(), s.totalNetE4());
    }

    @Test
    void tradesAsTheBatchLoopDoesCancellingAtHoles() {
        parity(GapPolicy.CANCEL);
    }

    @Test
    void tradesAsTheBatchLoopDoesKeepingThroughHoles() {
        parity(GapPolicy.KEEP_NO_CREDIT);
    }
}
