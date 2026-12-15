package johnstone.exchange;

import static johnstone.testing.Scripted.req;
import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import johnstone.core.Side;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.engine.RunSummary;
import johnstone.report.ReportWriter;
import johnstone.report.Ledger;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Strategy;
import johnstone.strategy.TimeInForce;
import johnstone.testing.Scripted;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The order life cycle of DESIGN.md 4.2 (the PENDING rules), settlement of 4.7 and the loop wiring of 3.2. */
class ExchangeRulesTest {
    private static final String KO = "1970-01-01T01:00:00.000Z";
    private static final String PRE = definition("OPEN", false, 0, KO);
    private static final String IN_PLAY = definition("OPEN", true, 5, KO);
    private static final TimeInForce FAK = TimeInForce.FILL_AND_KILL;

    @TempDir
    Path dir;

    private static String img(String m, long t, String def, String rc) {
        return rec(m, t, t, true, def + (rc.isEmpty() ? "" : ",\"rc\":[" + rc + "]"));
    }

    private static String delta(String m, long t, String rc) {
        return rec(m, t, t, false, "\"rc\":[" + rc + "]");
    }

    private static String def(String m, long t, String def) {
        return rec(m, t, t, false, def);
    }

    private void segment(String m, long openedMs, String... lines) {
        TestTapes.writeSegment(dir, m, openedMs, (int) (openedMs % 1000 + 1), List.of(lines));
    }

    private EventLoop loop(ExchangeConfig cfg, Strategy... strategies) {
        return new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(strategies),
                EngineConfig.defaults().withExchange(cfg));
    }

    private static ExchangeConfig latency(long ms) {
        return ExchangeConfig.defaults().withLatencyMs(ms);
    }

    @Test
    void atOneMillisecondTheOrderMeetsTheBookAfterEveryRecordAndItsEventsComeAfterTheCallback() {
        String m = "1.50";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,5]],\"atl\":[[2.02,5]]}"),
                delta(m, 2000, "{\"id\":11,\"atb\":[[2,7]]}"),
                delta(m, 3000, "{\"id\":11,\"atl\":[[2.04,1]]}"));
        Scripted s = new Scripted();
        s.logMarkets = true;
        s.at(2000, m, ctx -> {
            s.ids.add(ctx.submit(req(m, 11, Side.BACK, "2", "6", FAK))); // latency 0, pre-match: due at 2000
            s.ids.add(ctx.submit(new OrderRequest(m, 11, Side.BACK, 350, 600, FAK, null, null))); // bad price
            assertEquals(1, ctx.openOrders(m).size()); // the PENDING one shows at once
            assertEquals(OrderStatus.PENDING, ctx.openOrders(m).getFirst().status());
        });
        loop(latency(0), s).run();
        assertEquals(List.of("1000 open 1.50", "1000 update 1.50", "2000 update 1.50", "2000 timer 0",
                "2000 #2 Rejected BAD_PRICE REJECTED", // raised in the timer callback, delivered when it returns
                "2000 #1 Accepted FILLED", "2000 #1 Filled 2x6.00 TAKER FILLED", // the arrival (rank 2) after the timer (rank 4)
                "3000 update 1.50", "3000 coverage-lost 1.50", "end"), s.log);
    }

    @Test
    void anOrderSubmittedFromAMarketUpdateArrivesBeforeTheTimersOfThatMillisecond() {
        String m = "1.51";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,5]]}"), delta(m, 2000, "{\"id\":11,\"atb\":[[2,7]]}"),
                delta(m, 3000, "")); // not ending at 2000: the tape end would lose the order (rank 1 before 2)
        List<String> log = new ArrayList<>();
        Strategy s = new Strategy() {
            @Override
            public String name() {
                return "s";
            }

            @Override
            public void onStart(Context ctx) {
                ctx.scheduleAt(2000, m, "t");
            }

            @Override
            public void onMarketUpdate(Context ctx, johnstone.market.MarketView v, johnstone.market.MarketUpdate u) {
                if (ctx.nowMs() == 2000) {
                    ctx.submit(req(m, 11, Side.BACK, "2", "1", FAK));
                    log.add("submit");
                }
            }

            @Override
            public void onTimer(Context ctx, johnstone.strategy.Timer t) {
                log.add("timer");
            }

            @Override
            public void onOrderUpdate(Context ctx, OrderView o, OrderEvent e) {
                log.add(Scripted.describe(e));
                if (e instanceof OrderEvent.Filled) {
                    assertEquals(100 * 100, ctx.position(m).ifWinsE4(11)); // £1 @ 2.00 wins £1
                    assertEquals(-100 * 100, ctx.position(m).ifWinsE4(22));
                    assertEquals(100, ctx.position(m).matchedStakePence());
                }
            }
        };
        loop(latency(0), s).run();
        assertEquals(List.of("submit", "Accepted", "Filled 2x1.00 TAKER", "timer"), log);
    }

    @Test
    void cancelsArriveAfterTheLatencyAndAFinishedOrderIsANoOp() {
        String live = "1.52";
        String pre = "1.53";
        segment(live, 0, img(live, 1000, IN_PLAY, "{\"id\":11,\"atb\":[[2,50]]}"), delta(live, 30_000, "{\"id\":11,\"atl\":[[3,1]]}"));
        segment(pre, 0, img(pre, 1000, PRE, "{\"id\":11,\"atb\":[[2,50]]}"), delta(pre, 30_000, "{\"id\":11,\"atl\":[[3,1]]}"));
        Scripted s = new Scripted();
        s.submitAt(10_000, req(live, 11, Side.BACK, "2", "5", FAK)); // due 15.2 s (delay 5, latency 0.2)
        s.at(11_000, live, ctx -> ctx.cancel(s.ids.get(0))); // arrives 11.2 s
        s.at(12_000, live, ctx -> {
            s.ids.add(ctx.submit(req(live, 11, Side.BACK, "2", "5", FAK)));
            ctx.cancel(s.ids.get(1)); // same callback: arrives 12.2 s, long before the order
        });
        s.at(20_000, pre, ctx -> {
            s.ids.add(ctx.submit(req(pre, 11, Side.BACK, "2", "5", FAK)));
            ctx.cancel(s.ids.get(2)); // both due at 20.2 s: the arrival (rank 2) before the cancel (rank 3)
            ctx.cancel(new OrderId(999)); // unknown: a no-op
        });
        Scripted other = new Scripted("other");
        other.at(20_100, pre, ctx -> ctx.cancel(new OrderId(3))); // someone else's order: a no-op
        loop(latency(200), s, other).run();
        assertEquals(List.of("10000 timer 0", "11000 timer 1", "11200 #1 Cancelled BY_STRATEGY CANCELLED",
                "12000 timer 2", "12200 #2 Cancelled BY_STRATEGY CANCELLED",
                "20000 timer 3", "20200 #3 Accepted FILLED", "20200 #3 Filled 2x5.00 TAKER FILLED", "end"), s.log);
        assertEquals(List.of("20100 timer 0", "end"), other.log);
    }

    @Test
    void everyRejectionReasonInOrder() {
        String m = "1.54";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,50]]}"),
                def(m, 5000, definition("SUSPENDED", false, 0, KO)), def(m, 6000, PRE), delta(m, 7000, ""));
        segment(m, 60_000, img(m, 60_000, PRE, ""), delta(m, 70_000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req("1.99", 11, Side.BACK, "2", "5", FAK)); // no such market
        s.submitAt(2000, req(m, 999, Side.BACK, "2", "0.50", FAK)); // unknown runner beats the stake test
        s.submitAt(2000, req(m, 11, Side.BACK, "2", "0.99", FAK));
        s.submitAt(2000, new OrderRequest(m, 11, Side.BACK, -1, 500, FAK, null, null));
        s.submitAt(2000, new OrderRequest(m, 11, Side.BACK, 350, 500, FAK, null, null));
        s.submitAt(2000, req(m, 11, Side.BACK, "2", "1.00", FAK)); // the minimum stake is allowed
        s.submitAt(5500, req(m, 11, Side.BACK, "2", "0.50", FAK)); // suspended beats the stake test
        s.submitAt(30_000, req(m, 11, Side.BACK, "2", "5", FAK)); // inside the hole
        EventLoop loop = loop(latency(0), s);
        loop.run();
        List<String> got = new ArrayList<>();
        for (Order o : loop.ledger().orders()) {
            got.add(o.id() + " " + o.status() + " " + o.reason() + " " + o.finishedMs() + " " + o.arrivalMs());
        }
        assertEquals(List.of("#1 REJECTED UNKNOWN_MARKET 2000 -1", "#2 REJECTED UNKNOWN_RUNNER 2000 -1",
                "#3 REJECTED BELOW_MIN_STAKE 2000 -1", "#4 REJECTED BAD_PRICE 2000 -1", "#5 REJECTED BAD_PRICE 2000 -1",
                "#6 FILLED  2000 2000", "#7 REJECTED MARKET_NOT_OPEN 5500 -1", "#8 REJECTED NOT_COVERED 30000 -1"), got);
    }

    @Test
    void pendingOrdersAreLostAtASuspensionASyntheticCloseAHoleAndTheTapeEnd() {
        String susp = "1.61";
        String synth = "1.62";
        String hole = "1.63";
        String end = "1.64";
        String book = "{\"id\":11,\"atb\":[[2,50]]}";
        segment(susp, 0, img(susp, 1000, IN_PLAY, book), def(susp, 3000, definition("SUSPENDED", true, 5, KO)),
                def(susp, 4000, IN_PLAY), delta(susp, 20_000, ""));
        segment(synth, 0, img(synth, 1000, IN_PLAY, book),
                rec(synth, 3000, 3000, true, "\"marketDefinition\":{\"status\":\"CLOSED\",\"inPlay\":true}"));
        segment(hole, 0, img(hole, 1000, IN_PLAY, book), delta(hole, 3000, ""));
        segment(hole, 60_000, img(hole, 60_000, IN_PLAY, book), delta(hole, 70_000, ""));
        segment(end, 0, img(end, 1000, IN_PLAY, book), delta(end, 3000, ""));
        Scripted s = new Scripted();
        for (String m : List.of(susp, synth, hole, end)) {
            s.submitAt(2000, req(m, 11, Side.BACK, "2", "5", FAK)); // due at 7000: delay 5, latency 0
        }
        EventLoop loop = loop(latency(0), s);
        RunSummary summary = loop.run();
        assertEquals(List.of("2000 timer 0", "2000 timer 1", "2000 timer 2", "2000 timer 3",
                "3000 #1 LostInDelay SUSPENDED LOST_IN_DELAY", "3000 #2 LostInDelay CLOSED LOST_IN_DELAY",
                "3000 #3 LostInDelay COVERAGE_LOST LOST_IN_DELAY", "3000 #4 LostInDelay COVERAGE_LOST LOST_IN_DELAY",
                "end"), s.log); // OPEN again at 4000 changes nothing; the arrivals at 7000 are no-ops
        for (Order o : loop.ledger().orders()) {
            assertEquals(7000, o.arrivalMs());
            assertEquals(0, o.filledPence());
        }
        assertEquals(0, summary.eventsDropped());
    }

    @Test
    void ownConsumptionIsEagerSoALevelThatDipsAndRecoversHoldsNewOrders() {
        String m = "1.70";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[3,5]]}"),
                delta(m, 3000, "{\"id\":11,\"atb\":[[3,4.07]]}"), delta(m, 4000, "{\"id\":11,\"atb\":[[3,5.92]]}"),
                delta(m, 5000, "{\"id\":11,\"atb\":[[3,4.07]]}"), delta(m, 6000, "{\"id\":11,\"atb\":[[3,0]]}"),
                delta(m, 7000, "{\"id\":11,\"atb\":[[3,3]]}"), delta(m, 8000, "{\"id\":11,\"atb\":[[3,10.25]]}"),
                img(m, 10_000, PRE, "{\"id\":11,\"atb\":[[3,5]]}"), delta(m, 12_000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "3", "5", FAK)); // takes the whole £5
        s.submitAt(2000, req(m, 11, Side.BACK, "3", "4", FAK)); // nothing left for the second taker
        s.submitAt(3500, req(m, 11, Side.BACK, "3", "1", FAK)); // the level shrank to 4.07: consumed 4.07, none free
        s.submitAt(9000, req(m, 11, Side.BACK, "3", "8", FAK)); // back to 0 at 6000, now 10.25: all free
        s.submitAt(9000, req(m, 11, Side.BACK, "3", "8", FAK)); // 2.25 left
        // the image at 10000 shows £5 at 3 and £10.25 was taken there: consumed is capped at £5, none free
        // (an image that cleared the ledger instead would let this order take the same £5 again)
        s.submitAt(11_000, req(m, 11, Side.BACK, "3", "5", FAK));
        EventLoop loop = loop(latency(0), s);
        loop.run();
        assertEquals(List.of("2000 #1 3x5.00", "2000 #2 -", "3500 #3 -", "9000 #4 3x8.00", "9000 #5 3x2.25",
                "11000 #6 -"), fills(loop.ledger()));
    }

    /** "time #id price x size" per order, or "-" with no fill. */
    private static List<String> fills(Ledger l) {
        List<String> out = new ArrayList<>();
        for (Order o : l.orders()) {
            StringBuilder b = new StringBuilder(o.submittedMs() + " " + o.id());
            List<Fill> fs = l.fills().stream().filter(f -> f.order().equals(o.id())).toList();
            if (fs.isEmpty()) {
                b.append(" -");
            }
            for (Fill f : fs) {
                b.append(' ').append(johnstone.core.PriceLadder.format(f.tick())).append('x')
                        .append(johnstone.core.Money.pounds(f.sizePence()));
            }
            out.add(b.toString());
        }
        return out;
    }

    private void flatAndOpenMarkets() {
        // no result in either tape; U ends flat, V does not
        for (String m : List.of("1.80", "1.81")) {
            segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[3,20]],\"atl\":[[2,20]]}"), delta(m, 5000, ""));
        }
    }

    private static Scripted flatAndOpenBets() {
        Scripted s = new Scripted();
        s.submitAt(2000, req("1.80", 11, Side.BACK, "3", "10", FAK)); // +20 if 11 wins, -10 if not
        s.submitAt(2000, req("1.80", 11, Side.LAY, "2", "15", FAK)); // -15 if 11 wins, +15 if not: flat at +5
        s.submitAt(2000, req("1.81", 11, Side.BACK, "3", "10", FAK));
        return s;
    }

    @Test
    void withNoResultAFlatPositionSettlesAsFlatAndAnyOtherIsUnsettled() {
        flatAndOpenMarkets();
        Scripted s = flatAndOpenBets();
        EventLoop loop = loop(latency(0), s);
        RunSummary summary = loop.run();
        assertEquals("""
                strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net
                scripted,1.80,1970-01-01T01:00:00.000Z,1970-01-01T00:00:05.000Z,FLAT,,2,10.00,5.0000,5.0000,5.0000,0.10,4.9000
                scripted,1.81,1970-01-01T01:00:00.000Z,1970-01-01T00:00:05.000Z,UNSETTLED,,1,10.00,-10.0000,20.0000,,,
                """, ReportWriter.markets(loop.ledger()));
        // the terminal pass called no strategy: nothing after the last tape event but onEnd
        assertEquals("end", s.log.getLast());
        for (String line : s.log.subList(0, s.log.size() - 1)) {
            assertTrue(Long.parseLong(line.substring(0, line.indexOf(' '))) <= summary.lastEventMs(), line);
        }
    }

    @Test
    void leaveUnsettledKeepsEvenAFlatPositionOut() {
        flatAndOpenMarkets();
        EventLoop loop = loop(latency(0).withUnsettledPolicy(UnsettledPolicy.LEAVE_UNSETTLED), flatAndOpenBets());
        loop.run();
        assertEquals(List.of(Outcome.UNSETTLED, Outcome.UNSETTLED),
                loop.ledger().markets().stream().map(MarketResult::outcome).toList());
    }

    @Test
    void aSuppliedResultSettlesAMarketTheTapeLeftOpen() {
        flatAndOpenMarkets();
        EventLoop loop = loop(latency(0), flatAndOpenBets());
        loop.exchange().setSuppliedResults(Map.of("1.81", 11L));
        loop.run();
        MarketResult v = loop.ledger().markets().get(1);
        assertEquals(Outcome.SETTLED, v.outcome());
        assertEquals(11, v.winner());
        assertEquals(20 * 10_000, v.grossE4());
        assertEquals(40, v.commissionPence());
    }

    @Test
    void ordersOnlyFromACallbackAndNeverFromOnEnd() {
        String m = "1.90";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,50]]}"));
        Scripted s = new Scripted();
        s.atEnd = ctx -> ctx.submit(req(m, 11, Side.BACK, "2", "5", FAK));
        assertThrows(IllegalStateException.class, () -> loop(latency(0), s).run());

        List<Context> kept = new ArrayList<>();
        Scripted t = new Scripted();
        t.at(1000, m, kept::add);
        loop(latency(0), t).run();
        assertThrows(IllegalStateException.class, () -> kept.getFirst().submit(req(m, 11, Side.BACK, "2", "5", FAK)));
        assertThrows(IllegalStateException.class, () -> kept.getFirst().cancel(new OrderId(1)));
    }

    @Test
    void aGtcRemainderRestsUntilTheTapeEnds() {
        String m = "1.91";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,3]]}"), delta(m, 5000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2", "5", TimeInForce.GTC));
        EventLoop loop = loop(latency(0), s);
        loop.run();
        Order o = loop.ledger().orders().getFirst();
        assertEquals(OrderStatus.CANCELLED, o.status());
        assertEquals(5000, o.finishedMs());
        assertEquals("COVERAGE_LOST", o.reason()); // it rested from 2000; the tape end cancelled it
        assertEquals(300, o.filledPence());
    }

    @Test
    void eachStrategyIsItsOwnAccount() {
        String m = "1.92";
        segment(m, 0, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,5]]}"), delta(m, 5000, ""));
        Scripted a = new Scripted("a");
        Scripted b = new Scripted("b");
        a.submitAt(2000, req(m, 11, Side.BACK, "2", "5", FAK));
        b.submitAt(2000, req(m, 11, Side.BACK, "2", "5", FAK)); // b's ledger is its own: it gets the same £5
        EventLoop loop = loop(latency(0), a, b);
        loop.run();
        assertEquals(List.of("2000 #1 2x5.00", "2000 #2 2x5.00"), fills(loop.ledger()));
        assertEquals(List.of("a", "b"), loop.ledger().markets().stream().map(MarketResult::strategy).toList());
    }
}
