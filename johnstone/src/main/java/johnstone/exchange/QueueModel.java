package johnstone.exchange;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import johnstone.core.Side;
import johnstone.market.Ladder;
import johnstone.market.RunnerView;
import johnstone.market.TradePrint;

/**
 * The queue model of DESIGN.md 4.3. "Own ladder" is {@code atl} for a resting BACK and {@code atb}
 * for a resting LAY; the opposite ladder is the other. Maker fills are always at the order's own
 * price. The model only updates {@link RestingOrder}s and returns fills; the exchange records them.
 */
final class QueueModel {
    private final QueueConfig config;

    QueueModel(QueueConfig config) {
        this.config = config;
    }

    QueueConfig config() {
        return config;
    }

    /** On resting, with no other order of its strategy resting at its runner, side and price. */
    void onRest(RestingOrder o, RunnerView runner) {
        onRest(o, runner, List.of());
    }

    /**
     * On resting: the queue ahead is the recorded size at the price on the own ladder (0 inside
     * the spread), but never less than the queue ahead of an order of the same strategy that came
     * to rest earlier at the same runner, side and price and still has a remainder. One strategy's
     * orders at one price therefore fill first come, first served (DESIGN.md 4.3, as fixed after
     * review): every later step (the shared eat, a trade-through, {@code CAP_AT_LEVEL}, the image
     * re-queue) moves those queues together and keeps a later order's queue at least as long.
     *
     * @param resting the market's resting orders, in the order they came to rest; {@code o} need not be among them
     */
    void onRest(RestingOrder o, RunnerView runner, List<RestingOrder> resting) {
        o.setQueueAhead(Math.max(own(o, runner).sizePenceAt(o.tick()), ownQueueFloor(o, resting)));
    }

    /**
     * The longest queue ahead among {@code o}'s strategy's orders that came to rest before it at its
     * runner, side and price and are not yet filled; 0 if there are none.
     */
    static long ownQueueFloor(RestingOrder o, List<RestingOrder> resting) {
        long floor = 0;
        for (RestingOrder r : resting) {
            if (r != o && r.seq() < o.seq() && r.remainingPence() > 0 && r.order().strategy() == o.order().strategy()
                    && r.selectionId() == o.selectionId() && r.side() == o.side() && r.tick() == o.tick()) {
                floor = Math.max(floor, r.queueAhead());
            }
        }
        return floor;
    }

    /** One order alone (no other order of its strategy on its runner and side). */
    List<Fill> onPrints(RestingOrder o, List<TradePrint> prints, long timeMs) {
        return onPrints(List.of(o), prints, timeMs);
    }

    /**
     * Step 1, judged on the book before the record. {@code group} is one strategy's resting orders
     * on one runner and side, at any prices, in resting order: one print is one pool of volume for
     * all of them (DESIGN.md 4.3), so the strategy is never given the same pound twice. For each
     * print, with {@code pool = tape / tapeDivisor}: first the orders it trades through, in the
     * order the aggressor reaches their prices (lowest price first for resting BACKs, highest for
     * LAYs; resting order within a price), each taking from the pool; then the orders at the
     * print's own price, in resting order, behind their queue, from what is left.
     */
    List<Fill> onPrints(List<RestingOrder> group, List<TradePrint> prints, long timeMs) {
        List<Fill> fills = new ArrayList<>(0);
        if (group.isEmpty()) {
            return fills;
        }
        RestingOrder first = group.getFirst();
        long selectionId = first.selectionId();
        Side side = first.side();
        List<RestingOrder> byPrice = group;
        if (group.size() > 1) {
            byPrice = new ArrayList<>(group);
            Comparator<RestingOrder> reached = side == Side.BACK
                    ? Comparator.comparingInt(RestingOrder::tick)
                    : Comparator.comparingInt(RestingOrder::tick).reversed();
            byPrice.sort(reached.thenComparingLong(RestingOrder::seq));
        }
        for (TradePrint p : prints) {
            if (p.selectionId() != selectionId) {
                continue;
            }
            long pool = p.tapePence() / config.tapeDivisor();
            if (config.fillOnTradeThrough()) {
                for (RestingOrder o : byPrice) {
                    if (!through(side, p.tick(), o.tick())) {
                        continue;
                    }
                    o.setQueueAhead(0); // the level was traded through
                    long fill = take(o.remainingPence(), pool);
                    if (fill > 0) {
                        o.filled(fill);
                        pool -= fill;
                        fills.add(new Fill(o.order().id(), timeMs, o.tick(), fill, Liquidity.MAKER_QUEUE));
                    }
                }
            }
            long base = pool;
            long used = 0;
            for (RestingOrder o : group) {
                if (o.tick() != p.tick()) {
                    continue;
                }
                // the queue ahead of two of our orders at one price is the same queue: it is not taken off twice
                long eat = Math.min(o.queueAhead(), base);
                o.setQueueAhead(o.queueAhead() - eat);
                long fill = take(o.remainingPence(), base - eat - used);
                if (fill > 0) {
                    o.filled(fill);
                    used += fill;
                    fills.add(new Fill(o.order().id(), timeMs, o.tick(), fill, Liquidity.MAKER_QUEUE));
                }
            }
        }
        return fills;
    }

    /**
     * Steps 3 and 4, after the record is applied: crossing (the opposite ladder has size at or
     * through the price: fill at the order's own price and add it to the ledger), then the
     * cancellation credit.
     */
    List<Fill> onBookChanged(RestingOrder o, RunnerView runner, ConsumedLedger consumed, long timeMs) {
        List<Fill> fills = cross(o, runner, consumed, timeMs);
        credit(o, runner);
        return fills;
    }

    /** Step 4 alone: {@code CAP_AT_LEVEL} caps the queue ahead at the size now recorded at the price. */
    void credit(RestingOrder o, RunnerView runner) {
        if (config.credit() == CancellationCredit.CAP_AT_LEVEL) {
            o.setQueueAhead(Math.min(o.queueAhead(), own(o, runner).sizePenceAt(o.tick())));
        }
    }

    /** {@link #onImage(RestingOrder, RunnerView, List)} for an order alone. */
    void onImage(RestingOrder o, RunnerView runner) {
        onImage(o, runner, List.of());
    }

    /**
     * On an image: no prints and the queue ahead is unchanged, unless a KEEP_NO_CREDIT order is
     * waiting to be re-queued behind what the image shows, as on resting (and so behind its
     * strategy's earlier orders at the price; the exchange re-queues in resting order). The
     * crossing check ({@link #cross}) follows.
     */
    void onImage(RestingOrder o, RunnerView runner, List<RestingOrder> resting) {
        if (o.requeueAtImage()) {
            onRest(o, runner, resting);
            o.setRequeueAtImage(false);
        }
    }

    /**
     * Step 3: if the opposite ladder now has size at or through the price (less this strategy's
     * own consumption), fill {@code min(remaining, that size)} at the order's own price, liquidity
     * MAKER_CROSSED, and add it to the ledger, best level first.
     */
    List<Fill> cross(RestingOrder o, RunnerView runner, ConsumedLedger consumed, long timeMs) {
        if (!config.fillOnCross() || o.remainingPence() == 0) {
            return List.of();
        }
        Side side = o.side();
        Ladder opposite = side == Side.BACK ? runner.availableToBack() : runner.availableToLay();
        long avail = TakerMatcher.available(o.selectionId(), side, o.tick(), o.remainingPence(), opposite, consumed);
        long fill = take(o.remainingPence(), avail);
        if (fill == 0) {
            return List.of();
        }
        long left = fill;
        for (int t = opposite.bestTick(); t >= 0 && left > 0 && TakerMatcher.within(side, t, o.tick());
                t = opposite.nextTick(t)) {
            long a = opposite.sizePenceAt(t) - consumed.consumed(o.selectionId(), side, t);
            if (a > 0) {
                long q = Math.min(a, left);
                consumed.add(o.selectionId(), side, t, q);
                left -= q;
            }
        }
        o.filled(fill);
        return List.of(new Fill(o.order().id(), timeMs, o.tick(), fill, Liquidity.MAKER_CROSSED));
    }

    /** {@code min(remaining, available)}, or all-or-nothing when partial fills are off. */
    private long take(long remaining, long available) {
        if (available <= 0) {
            return 0;
        }
        if (config.partialFills()) {
            return Math.min(remaining, available);
        }
        return available >= remaining ? remaining : 0;
    }

    /** A print at or through the price: {@code p >= P} for a resting BACK, {@code p <= P} for a LAY. */
    static boolean eligible(Side side, int printTick, int price) {
        return side == Side.BACK ? printTick >= price : printTick <= price;
    }

    /** A print strictly through the price: {@code p > P} for a resting BACK, {@code p < P} for a LAY. */
    static boolean through(Side side, int printTick, int price) {
        return side == Side.BACK ? printTick > price : printTick < price;
    }

    private static Ladder own(RestingOrder o, RunnerView runner) {
        return o.side() == Side.BACK ? runner.availableToLay() : runner.availableToBack();
    }
}
