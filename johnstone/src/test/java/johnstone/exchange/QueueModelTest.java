package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.market.Aggressor;
import johnstone.market.TradePrint;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.TimeInForce;
import johnstone.testing.TestRunner;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.From;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

/** The queue model of DESIGN.md 4.3 on its own: worked cases B, C, D and its properties. */
class QueueModelTest {
    private static final long SEL = 101;
    private static long nextId = 1;

    private static int t(String price) {
        return PriceLadder.tickOfText(price);
    }

    private static long p(String pounds) {
        return Money.parsePence(pounds);
    }

    private static RestingOrder rest(QueueModel q, TestRunner runner, Side side, int tick, long pence) {
        OrderRequest r = new OrderRequest("1.1", SEL, side, tick, pence, TimeInForce.GTC, null, null);
        Order o = new Order(new OrderId(nextId++), 0, r, 0);
        RestingOrder ro = new RestingOrder(o, o.id().value());
        q.onRest(ro, runner);
        return ro;
    }

    private static List<TradePrint> print(String price, String tapePounds) {
        return List.of(new TradePrint(SEL, t(price), p(tapePounds), Aggressor.UNKNOWN));
    }

    private static String show(List<Fill> fills) {
        return fills.stream().map(f -> Money.pounds(f.sizePence()) + "@" + PriceLadder.format(f.tick()) + " "
                + f.liquidity()).toList().toString();
    }

    @Test
    void caseBTheQueueTradesOffThenFillsInParts() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atb.set(t("2"), p("40"));
        RestingOrder lay = rest(q, runner, Side.LAY, t("2"), p("10")); // rests in atb behind £40
        assertEquals(p("40"), lay.queueAhead());
        assertEquals("[]", show(q.onPrints(lay, print("2", "60"), 1))); // £30 real: £10 still ahead
        assertEquals(p("10"), lay.queueAhead());
        assertEquals("[5.00@2 MAKER_QUEUE]", show(q.onPrints(lay, print("2", "30"), 2))); // £15: 10 clears, 5 fills
        assertEquals(0, lay.queueAhead());
        assertEquals("[5.00@2 MAKER_QUEUE]", show(q.onPrints(lay, print("2", "50"), 3))); // £25: the last 5
        assertEquals(0, lay.remainingPence());
    }

    @Test
    void caseBALevelThatShrinksWithNoPrintMovesTheOrderUpOnlyUnderCapAtLevel() {
        for (QueueConfig c : List.of(QueueConfig.note(), QueueConfig.kind())) {
            QueueModel q = new QueueModel(c);
            TestRunner runner = new TestRunner(SEL);
            runner.atb.set(t("2"), p("40"));
            RestingOrder lay = rest(q, runner, Side.LAY, t("2"), p("10"));
            runner.atb.set(t("2"), p("5"));
            q.onBookChanged(lay, runner, new ConsumedLedger(), 1);
            assertEquals(c.credit() == CancellationCredit.NONE ? p("40") : p("5"), lay.queueAhead(), c.toString());
        }
    }

    @Test
    void caseCATradeThroughClearsTheQueueAndFillsAtTheOrdersPrice() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atl.set(t("3"), p("200"));
        RestingOrder back = rest(q, runner, Side.BACK, t("3"), p("10"));
        assertEquals(p("200"), back.queueAhead());
        assertEquals("[4.00@3 MAKER_QUEUE]", show(q.onPrints(back, print("3.05", "8"), 1)));
        assertEquals(0, back.queueAhead());
        assertEquals(p("6"), back.remainingPence());
    }

    @Test
    void caseDCrossingFillsAtTheOrdersOwnPrice() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        RestingOrder back = rest(q, runner, Side.BACK, t("3"), p("10"));
        runner.atb.set(t("3"), p("25"));
        ConsumedLedger ledger = new ConsumedLedger();
        assertEquals("[10.00@3 MAKER_CROSSED]", show(q.onBookChanged(back, runner, ledger, 1)));
        assertEquals(p("10"), ledger.consumed(SEL, Side.BACK, t("3"))); // a taker cannot take that size again

        TestRunner other = new TestRunner(SEL);
        RestingOrder back2 = rest(q, other, Side.BACK, t("3"), p("10"));
        other.atb.set(t("3.05"), p("8"));
        assertEquals("[8.00@3 MAKER_CROSSED]", show(q.onBookChanged(back2, other, new ConsumedLedger(), 1)));
    }

    @Test
    void harshDoesNotFillOnCrossAndNeedsTheQueueTradedOffTwiceOver() {
        QueueModel q = new QueueModel(QueueConfig.harsh());
        TestRunner runner = new TestRunner(SEL);
        runner.atb.set(t("2"), p("40"));
        RestingOrder lay = rest(q, runner, Side.LAY, t("2"), p("10"));
        assertEquals("[]", show(q.onPrints(lay, print("2", "160"), 1))); // £40 real: the queue
        assertEquals("[10.00@2 MAKER_QUEUE]", show(q.onPrints(lay, print("2", "40"), 2)));
        RestingOrder lay2 = rest(q, runner, Side.LAY, t("2.5"), p("10"));
        runner.atl.set(t("2.5"), p("50"));
        assertEquals("[]", show(q.onBookChanged(lay2, runner, new ConsumedLedger(), 3)));
    }

    @Test
    void anOrderImprovingInsideTheSpreadHasNoQueueAndFillsOnTheNextEligiblePrint() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atl.set(t("3.1"), p("50")); // best offer 3.1: a BACK at 3.05 improves on it
        RestingOrder back = rest(q, runner, Side.BACK, t("3.05"), p("10"));
        assertEquals(0, back.queueAhead());
        assertEquals("[]", show(q.onPrints(back, print("3", "8"), 1))); // below a BACK's price: not eligible
        assertEquals("[3.00@3.05 MAKER_QUEUE]", show(q.onPrints(back, print("3.05", "6"), 2)));
    }

    @Test
    void twoOwnOrdersAtOnePriceShareAPrintInArrivalOrder() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atb.set(t("2"), p("4"));
        RestingOrder first = rest(q, runner, Side.LAY, t("2"), p("5"));
        RestingOrder second = rest(q, runner, Side.LAY, t("2"), p("5"));
        // £10 real: £4 of queue ahead of each, then the first takes 5 and the second the 1 left
        List<Fill> fills = q.onPrints(List.of(first, second), print("2", "20"), 1);
        assertEquals("[5.00@2 MAKER_QUEUE, 1.00@2 MAKER_QUEUE]", show(fills));
        assertEquals(first.order().id(), fills.get(0).order());
        assertEquals(second.order().id(), fills.get(1).order());
    }

    @Test
    void anImageKeepsTheQueuePositionUnlessTheOrderWaitsToBeRequeued() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atb.set(t("2"), p("40"));
        RestingOrder lay = rest(q, runner, Side.LAY, t("2"), p("10"));
        runner.atb.set(t("2"), p("70"));
        q.onImage(lay, runner);
        assertEquals(p("40"), lay.queueAhead());
        lay.setRequeueAtImage(true); // KEEP_NO_CREDIT after a hole
        q.onImage(lay, runner);
        assertEquals(p("70"), lay.queueAhead());
    }

    @Test
    void partialFillsOffFillsOnlyTheWholeRemainder() {
        QueueModel q = new QueueModel(new QueueConfig(2, CancellationCredit.NONE, true, true, false));
        TestRunner runner = new TestRunner(SEL);
        RestingOrder lay = rest(q, runner, Side.LAY, t("2"), p("10"));
        assertEquals("[]", show(q.onPrints(lay, print("2", "16"), 1))); // £8 real: not enough
        assertEquals("[10.00@2 MAKER_QUEUE]", show(q.onPrints(lay, print("2", "20"), 2)));
    }

    // ---- one print is one pool for a strategy's orders on a runner and side (4.3 step 1) -------

    @Test
    void aTradeThroughPrintFillsTheOrderTheAggressorReachesFirstAndNothingTwice() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        RestingOrder at300 = rest(q, runner, Side.BACK, t("3"), p("10"));
        RestingOrder at298 = rest(q, runner, Side.BACK, t("2.98"), p("10"));
        // £8 tape at 3.05 is £4 real: the lowest back price is reached first; as built, each took £4
        assertEquals("[4.00@2.98 MAKER_QUEUE]", show(q.onPrints(List.of(at300, at298), print("3.05", "8"), 1)));
        assertEquals(p("10"), at300.remainingPence());
        assertEquals(p("6"), at298.remainingPence());
    }

    @Test
    void theSameWithLaysMirrored() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        RestingOrder at300 = rest(q, runner, Side.LAY, t("3"), p("10"));
        RestingOrder at305 = rest(q, runner, Side.LAY, t("3.05"), p("10"));
        assertEquals("[4.00@3.05 MAKER_QUEUE]", show(q.onPrints(List.of(at300, at305), print("2.98", "8"), 1)));
        assertEquals(p("10"), at300.remainingPence());
    }

    @Test
    void aPrintAtOnePriceServesTheTradeThroughOrderFirstThenTheQueueThenTheOrderAtThePrice() {
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        runner.atl.set(t("3"), p("2"));
        RestingOrder at300 = rest(q, runner, Side.BACK, t("3"), p("10")); // £2 queued ahead
        RestingOrder at298 = rest(q, runner, Side.BACK, t("2.98"), p("3"));
        // £20 tape is a £10 pool: £3 to the 2.98 order, then £2 of queue, then £5 to the 3.00 order
        assertEquals("[3.00@2.98 MAKER_QUEUE, 5.00@3 MAKER_QUEUE]",
                show(q.onPrints(List.of(at300, at298), print("3", "20"), 1)));
        assertEquals(0, at300.queueAhead());
    }

    @Test
    void withoutTradeThroughFillsTheThroughOrderIsUntouchedAndThePoolWhole() {
        QueueModel q = new QueueModel(new QueueConfig(2, CancellationCredit.NONE, false, true, true));
        TestRunner runner = new TestRunner(SEL);
        runner.atl.set(t("3"), p("2"));
        runner.atl.set(t("2.98"), p("1"));
        RestingOrder at300 = rest(q, runner, Side.BACK, t("3"), p("10"));
        RestingOrder at298 = rest(q, runner, Side.BACK, t("2.98"), p("3"));
        assertEquals("[8.00@3 MAKER_QUEUE]", show(q.onPrints(List.of(at300, at298), print("3", "20"), 1)));
        assertEquals(p("1"), at298.queueAhead());
        assertEquals(p("3"), at298.remainingPence());
    }

    // ---- properties --------------------------------------------------------------------------

    /**
     * For one strategy, runner and side, the print fills of all its orders together never exceed
     * the real volume of the prints eligible for at least one of them.
     */
    @Property
    void printFillsOfAGroupNeverExceedTheEligibleRealVolume(@ForAll boolean back, @ForAll boolean partial,
                                                            @ForAll @Size(min = 1, max = 4) List<@From("groupOrders") int[]> orders,
                                                            @ForAll @Size(max = 6) List<@From("groupPrints") int[]> prints) {
        Side side = back ? Side.BACK : Side.LAY;
        QueueModel q = new QueueModel(new QueueConfig(2, CancellationCredit.NONE, true, true, partial));
        TestRunner runner = new TestRunner(SEL);
        int base = t("3");
        List<RestingOrder> group = new ArrayList<>();
        for (int[] o : orders) {
            (back ? runner.atl : runner.atb).set(base + o[0], o[2]);
            group.add(rest(q, runner, side, base + o[0], o[1]));
        }
        List<TradePrint> tape = new ArrayList<>();
        long eligibleReal = 0;
        for (int[] pr : prints) {
            int tick = base + pr[0];
            tape.add(new TradePrint(SEL, tick, pr[1], Aggressor.UNKNOWN));
            if (group.stream().anyMatch(o -> QueueModel.eligible(side, tick, o.tick()))) {
                eligibleReal += pr[1] / 2;
            }
        }
        long filled = 0;
        for (Fill f : q.onPrints(group, tape, 1)) {
            filled += f.sizePence();
            RestingOrder o = group.stream().filter(r -> r.order().id().equals(f.order())).findFirst().orElseThrow();
            assertEquals(o.tick(), f.tick(), "a maker fill is at the order's own price");
        }
        assertTrue(filled <= eligibleReal, filled + " filled from " + eligibleReal + " of eligible real volume");
        for (RestingOrder o : group) {
            assertTrue(o.remainingPence() >= 0 && o.queueAhead() >= 0);
        }
    }

    /** {price offset -3..3, size, queue at the price}. */
    @Provide
    Arbitrary<int[]> groupOrders() {
        return Combinators.combine(Arbitraries.integers().between(-3, 3), Arbitraries.integers().between(100, 3000),
                Arbitraries.integers().between(0, 4000)).as((d, s, qa) -> new int[] {d, s, qa});
    }

    /** {price offset -4..4, tape volume}. */
    @Provide
    Arbitrary<int[]> groupPrints() {
        return Combinators.combine(Arbitraries.integers().between(-4, 4), Arbitraries.integers().between(1, 8000))
                .as((d, v) -> new int[] {d, v});
    }

    /** One step of a random tape around the order's price: prints, then a new book on both sides near it. */
    record Step(List<int[]> prints, int ownSize, int oppositeOffset, int oppositeSize) {}

    @Provide
    Arbitrary<Step> steps() {
        Arbitrary<int[]> print = Combinators.combine(Arbitraries.integers().between(-3, 3),
                Arbitraries.integers().between(1, 6000)).as((d, v) -> new int[] {d, v});
        return Combinators.combine(print.list().ofMaxSize(3), Arbitraries.integers().between(0, 8000),
                Arbitraries.integers().between(-3, 3), Arbitraries.integers().between(0, 3000)).as(Step::new);
    }

    @Property
    void restingOrderInvariants(@ForAll @Size(max = 25) List<@From("steps") Step> steps, @ForAll boolean back,
                                @ForAll("sizes") long size, @ForAll("startQueue") int startQueue) {
        Side side = back ? Side.BACK : Side.LAY;
        int price = t("3");
        QueueModel q = new QueueModel(QueueConfig.note());
        TestRunner runner = new TestRunner(SEL);
        (back ? runner.atl : runner.atb).set(price, startQueue);
        RestingOrder o = rest(q, runner, side, price, size);
        ConsumedLedger ledger = new ConsumedLedger();
        long printFills = 0;
        long eligibleTape = 0;
        long filled = 0;
        for (Step s : steps) {
            List<TradePrint> prints = new ArrayList<>();
            for (int[] pr : s.prints()) {
                int tick = price + pr[0];
                prints.add(new TradePrint(SEL, tick, pr[1], Aggressor.UNKNOWN));
                if (QueueModel.eligible(side, tick, price)) {
                    eligibleTape += pr[1];
                }
            }
            long before = o.queueAhead();
            for (Fill f : q.onPrints(o, prints, 1)) {
                assertEquals(price, f.tick(), "a maker fill is at the order's own price");
                assertEquals(Liquidity.MAKER_QUEUE, f.liquidity());
                printFills += f.sizePence();
                filled += f.sizePence();
            }
            assertTrue(o.queueAhead() >= 0 && o.queueAhead() <= before, "queue ahead rose or went negative");
            if (prints.stream().noneMatch(pr -> QueueModel.eligible(side, pr.tick(), price))) {
                assertEquals(before, o.queueAhead(), "a print the wrong side of the price moved the queue");
            }
            // a new book: own ladder at the price, and one opposite level near it
            (back ? runner.atl : runner.atb).set(price, s.ownSize());
            (back ? runner.atb : runner.atl).set(price + s.oppositeOffset(), s.oppositeSize());
            before = o.queueAhead();
            for (Fill f : q.onBookChanged(o, runner, ledger, 2)) {
                assertEquals(price, f.tick());
                filled += f.sizePence();
            }
            assertEquals(before, o.queueAhead(), "NOTE gives no cancellation credit");
            assertTrue(filled <= size, "filled more than the order");
            assertEquals(size - filled, o.remainingPence());
            assertTrue(2 * printFills <= eligibleTape, "maker fills beyond half the tape at or through the price");
        }
    }

    @Provide
    Arbitrary<Long> sizes() {
        return Arbitraries.longs().between(100, 20_000);
    }

    @Provide
    Arbitrary<Integer> startQueue() {
        return Arbitraries.integers().between(0, 10_000);
    }

    @Property
    void aRestingBackNeverFillsFromAPrintBelowItsPriceNorALayFromOneAbove(@ForAll boolean back,
                                                                         @ForAll("below") int distance,
                                                                         @ForAll("sizes") long tape) {
        QueueModel q = new QueueModel(QueueConfig.kind());
        TestRunner runner = new TestRunner(SEL);
        int price = t("3");
        RestingOrder o = rest(q, runner, back ? Side.BACK : Side.LAY, price, 1000);
        int tick = back ? price - distance : price + distance; // the wrong side
        assertEquals(List.of(), q.onPrints(o, List.of(new TradePrint(SEL, tick, tape, Aggressor.UNKNOWN)), 1));
    }

    @Provide
    Arbitrary<Integer> below() {
        return Arbitraries.integers().between(1, 20);
    }
}
