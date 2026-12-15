package johnstone.exchange;

import static johnstone.testing.Scripted.req;
import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import johnstone.cli.MainAccess;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.report.Ledger;
import johnstone.strategy.Persistence;
import johnstone.strategy.TimeInForce;
import johnstone.testing.Scripted;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Resting orders in the loop: DESIGN.md 4.2's resting rules and 4.3 end to end. */
class RestingRulesTest {
    private static final String KO = "1970-01-01T01:00:00.000Z";
    private static final String PRE = definition("OPEN", false, 0, KO);
    private static final String IN_PLAY = definition("OPEN", true, 5, KO);
    private static final TimeInForce GTC = TimeInForce.GTC;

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

    private void segment(String m, long openedMs, int seq, String... lines) {
        TestTapes.writeSegment(dir, m, openedMs, seq, List.of(lines));
    }

    private Ledger run(ExchangeConfig cfg, Scripted s) {
        EventLoop loop = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(s),
                EngineConfig.defaults().withExchange(cfg));
        loop.run();
        return loop.ledger();
    }

    private static ExchangeConfig zero() {
        return ExchangeConfig.defaults().withLatencyMs(0);
    }

    /** "id status reason filled finished" per order. */
    private static List<String> orders(Ledger l) {
        List<String> out = new ArrayList<>();
        for (Order o : l.orders()) {
            out.add(o.id() + " " + o.status() + " " + o.reason() + " " + Money.pounds(o.filledPence()) + " "
                    + o.finishedMs());
        }
        return out;
    }

    private static List<String> fills(Ledger l) {
        return l.fills().stream().map(f -> f.timeMs() + " " + f.order() + " " + Money.pounds(f.sizePence()) + "@"
                + PriceLadder.format(f.tick()) + " " + f.liquidity()).toList();
    }

    @Test
    void aGtcOrderThatCrossesOnArrivalTakesThenRests() {
        String m = "1.50";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,3],[1.99,10]],\"atl\":[[2.02,7]]}"),
                delta(m, 3000, "{\"id\":11,\"trd\":[[2,4]]}"), delta(m, 4000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2", "5", GTC)); // takes £3 at 2, rests £2 at 2 with nothing ahead
        s.at(2000, m, ctx -> { // the arrival (rank 2) came between the two timers (rank 4)
            assertEquals(OrderStatus.RESTING, ctx.openOrders(m).getFirst().status());
            assertEquals(200, ctx.openOrders(m).getFirst().remainingPence());
        });
        Ledger l = run(zero(), s);
        assertEquals(List.of("2000 #1 3.00@2 TAKER", "3000 #1 2.00@2 MAKER_QUEUE"), fills(l)); // £2 real of a £4 print
        assertEquals(List.of("#1 FILLED  5.00 3000"), orders(l));
        assertEquals(List.of("2000 timer 0", "2000 #1 Accepted RESTING", "2000 #1 Filled 2x3.00 TAKER RESTING",
                "2000 timer 1", "3000 #1 Filled 2x2.00 MAKER_QUEUE FILLED", "end"), s.log);
    }

    /** DESIGN.md 4.3 step 1: a print is one pool for a strategy's orders on one runner and side. */
    @Test
    void oneStrategysOrdersAtTwoPricesShareOnePrintAsOnePool() {
        String m = "1.59";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2.9,50]],\"atl\":[[3.05,30]]}"),
                delta(m, 3000, "{\"id\":11,\"trd\":[[3.05,8]]}"), delta(m, 4000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "3", "10", GTC)); // rests at 3 with nothing ahead
        s.submitAt(2000, req(m, 11, Side.BACK, "2.98", "10", GTC)); // rests at 2.98 with nothing ahead
        // £8 tape at 3.05 is £4 real: the 2.98 order is reached first and the 3.00 order gets nothing
        // (pooling only orders at one price would let each take £4 from the same print)
        assertEquals(List.of("3000 #2 4.00@2.98 MAKER_QUEUE"), fills(run(zero(), s)));
    }

    /**
     * Case I of DESIGN.md 4.4: one strategy's orders at one price fill first
     * come, first served. LAY £10 at 2.00 rests behind £10; the level drops to 0 with no print; a
     * second LAY £10 at 2.00 rests; one £20 print at 2.00 follows. Before the fix the second order
     * rested with nothing ahead and jumped the first (it filled £5 HARSH, £10 NOTE).
     */
    @Test
    void caseIOneStrategysOrdersAtOnePriceFillInTheOrderTheyRested() {
        String m = "1.60";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.02,50]]}"),
                delta(m, 3000, "{\"id\":11,\"atb\":[[2,0]]}"),
                delta(m, 5000, "{\"id\":11,\"trd\":[[2,20]]}"), delta(m, 6000, ""));
        List<String> got = new ArrayList<>();
        for (QueueConfig q : List.of(QueueConfig.harsh(), QueueConfig.note(), QueueConfig.kind())) {
            Scripted s = new Scripted();
            s.submitAt(2000, req(m, 11, Side.LAY, "2", "10", GTC)); // behind the £10 shown at 2.00
            s.submitAt(4000, req(m, 11, Side.LAY, "2", "10", GTC)); // the level is empty now: behind order 1
            Ledger l = run(zero().withQueue(q), s);
            got.add(Money.pounds(l.orders().get(0).filledPence()) + "/" + Money.pounds(l.orders().get(1).filledPence()));
        }
        // HARSH, NOTE: the £5 / £10 real eats the £10 still counted ahead of order 1, and so of order 2;
        // KIND: the drop to 0 moved order 1 to the front, and it takes the whole £10 real
        assertEquals(List.of("0.00/0.00", "0.00/0.00", "10.00/0.00"), got);
    }

    @Test
    void aCrossingFillIsInTheLedgerSoATakerInTheSameRecordCannotTakeItAgain() {
        String m = "1.51";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2.98,5]],\"atl\":[[3.05,5]]}"),
                delta(m, 3000, "{\"id\":11,\"atb\":[[3,25]]}"), delta(m, 4000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "3", "10", GTC)); // rests at 3
        s.submitAt(3000, req(m, 11, Side.BACK, "3", "25", TimeInForce.FILL_AND_KILL)); // arrives after the record
        Ledger l = run(zero(), s);
        assertEquals(List.of("3000 #1 10.00@3 MAKER_CROSSED", "3000 #2 15.00@3 TAKER"), fills(l));
    }

    @Test
    void atTheTurnInPlayLapseOrdersLapseAndPersistOrdersStay() {
        String m = "1.52";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.5,10]]}"),
                def(m, 3000, definition("SUSPENDED", false, 0, KO)), // the kick-off suspension
                def(m, 4000, IN_PLAY), delta(m, 5000, "{\"id\":11,\"trd\":[[2.2,40]]}"), delta(m, 6000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC, Persistence.LAPSE));
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC, Persistence.PERSIST));
        Ledger l = run(zero(), s);
        assertEquals(List.of("#1 LAPSED TURN_IN_PLAY 0.00 3000", "#2 FILLED  5.00 5000"), orders(l)); // queue kept
        assertEquals(List.of("5000 #2 5.00@2.2 MAKER_QUEUE"), fills(l));
    }

    @Test
    void anInPlaySuspensionCancelsEveryRestingOrderUnlessSwitchedOff() {
        String m = "1.53";
        segment(m, 0, 1, img(m, 1000, IN_PLAY, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.5,10]]}"),
                def(m, 10_000, definition("SUSPENDED", true, 5, KO)), def(m, 11_000, IN_PLAY), delta(m, 12_000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC, Persistence.PERSIST)); // rests at 7000
        s.submitAt(2000, req(m, 11, Side.LAY, "2.4", "5", GTC, Persistence.LAPSE));
        assertEquals(List.of("#1 CANCELLED IN_PLAY_SUSPEND 0.00 10000", "#2 CANCELLED IN_PLAY_SUSPEND 0.00 10000"),
                orders(run(zero(), s)));
        Scripted t = new Scripted();
        t.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC, Persistence.PERSIST));
        assertEquals(List.of("#1 CANCELLED COVERAGE_LOST 0.00 12000"), // it survived the suspension; the tape ended
                orders(run(zero().withCancelRestingOnInPlaySuspend(false), t)));
    }

    @Test
    void aSyntheticCloseCancelsEveryRestingOrder() {
        String m = "1.54";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.5,10]]}"),
                rec(m, 3000, 3000, true, "\"marketDefinition\":{\"status\":\"CLOSED\",\"inPlay\":false}"));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC, Persistence.PERSIST));
        assertEquals(List.of("#1 CANCELLED CLOSED 0.00 3000"), orders(run(zero(), s)));
    }

    @Test
    void aStrategyCancelsARestingOrder() {
        String m = "1.55";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.5,10]]}"),
                delta(m, 5000, "{\"id\":11,\"trd\":[[2.2,40]]}"), delta(m, 6000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC));
        s.at(3000, m, ctx -> {
            assertEquals(OrderStatus.RESTING, ctx.openOrders(m).getFirst().status());
            ctx.cancel(s.ids.getFirst());
        });
        assertEquals(List.of("#1 CANCELLED BY_STRATEGY 0.00 3200"), orders(run(ExchangeConfig.defaults(), s)));
    }

    /** A hole after 3000; coverage resumes on an image at 60000 showing £30 at the order's price. */
    private void holeTape(String m) {
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.2,10],[2.5,10]]}"),
                delta(m, 3000, ""));
        segment(m, 60_000, 2, img(m, 60_000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.2,30],[2.5,10]]}"),
                delta(m, 61_000, "{\"id\":11,\"trd\":[[2.2,64]]}"), delta(m, 62_000, "{\"id\":11,\"trd\":[[2.2,80]]}"));
    }

    @Test
    void atAHoleCancelCancelsAndKeepNoCreditRequeuesBehindTheSizeAtTheNextImage() {
        holeTape("1.56");
        Scripted s = new Scripted();
        s.submitAt(2000, req("1.56", 11, Side.BACK, "2.2", "5", GTC)); // £10 ahead
        assertEquals(List.of("#1 CANCELLED COVERAGE_LOST 0.00 3000"), orders(run(zero(), s)));

        Scripted k = new Scripted();
        k.submitAt(2000, req("1.56", 11, Side.BACK, "2.2", "5", GTC));
        Ledger l = run(zero().withGapPolicy(GapPolicy.KEEP_NO_CREDIT), k);
        // re-queued behind £30 at 60000: the £32 real print leaves £2, the next £8 real fills the other £3
        assertEquals(List.of("61000 #1 2.00@2.2 MAKER_QUEUE", "62000 #1 3.00@2.2 MAKER_QUEUE"), fills(l));
        assertEquals(List.of("#1 FILLED  5.00 62000"), orders(l));
    }

    @Test
    void atTheTapeEndKeepNoCreditLeavesTheOrderToTheTerminalPass() {
        String m = "1.57";
        segment(m, 0, 1, img(m, 1000, PRE, "{\"id\":11,\"atb\":[[2,10]],\"atl\":[[2.5,10]]}"), delta(m, 3000, ""));
        Scripted s = new Scripted();
        s.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC));
        assertEquals(List.of("#1 CANCELLED COVERAGE_LOST 0.00 3000"), orders(run(zero(), s)));
        Scripted k = new Scripted();
        k.submitAt(2000, req(m, 11, Side.BACK, "2.2", "5", GTC));
        assertEquals(List.of("#1 CANCELLED RUN_END 0.00 3000"),
                orders(run(zero().withGapPolicy(GapPolicy.KEEP_NO_CREDIT), k)));
        // the terminal pass raised nothing: the strategy never heard of the RUN_END
        assertEquals(List.of("2000 timer 0", "2000 #1 Accepted RESTING", "end"), k.log);
    }

    /** The queue model on the committed queue tapes (cases B, C, D), through the command line. */
    @Test
    void queueCasesThroughTheCommandLine(@TempDir Path out) throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MainAccess.run(new String[] {"run", "strategy=fixed-bets", "bets=src/test/resources/queue/bets.csv",
            "tape=src/test/resources/queue", "latency_ms=0", "out=" + out},
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertEquals("""
                time_utc,order_id,strategy,market_id,selection_id,side,price,size,liquidity
                2030-01-01T13:02:00.000Z,1,fixed-bets,9.000000031,101,LAY,2,5.00,MAKER_QUEUE
                2030-01-01T13:03:00.000Z,1,fixed-bets,9.000000031,101,LAY,2,5.00,MAKER_QUEUE
                2030-01-01T14:01:00.000Z,2,fixed-bets,9.000000032,101,BACK,3,4.00,MAKER_QUEUE
                2030-01-01T15:01:00.000Z,3,fixed-bets,9.000000033,101,BACK,3,10.00,MAKER_CROSSED
                """, Files.readString(out.resolve("fills.csv")));
        List<String> statuses = Files.readAllLines(out.resolve("orders.csv")).stream().skip(1)
                .map(line -> String.join(",", List.of(line.split(",")).subList(12, 16))).toList();
        assertEquals(List.of("FILLED,,2030-01-01T13:03:00.000Z,10.00",
                "CANCELLED,COVERAGE_LOST,2030-01-01T14:02:00.000Z,4.00",
                "FILLED,,2030-01-01T15:01:00.000Z,10.00"), statuses);
        assertEquals(3, Files.readAllLines(out.resolve("markets.csv")).stream().filter(x -> x.contains(",UNSETTLED,"))
                .count());
    }
}
