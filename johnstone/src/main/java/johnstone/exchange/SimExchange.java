package johnstone.exchange;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.DataCapabilities;
import johnstone.data.MarketChange;
import johnstone.data.MarketStatus;
import johnstone.market.Ladder;
import johnstone.market.MarketState;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;
import johnstone.market.TradePrint;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.TimeInForce;

/**
 * The simulated exchange (DESIGN.md 4). Called only by the event loop, one instance per run. It
 * never changes the recorded book; each strategy is its own account with its own orders,
 * positions, own-consumption ledgers and commission.
 *
 * <p>While the loop handles one event the exchange only changes its own state and queues order
 * events; the loop {@link #drain() drains} them to the strategies after the event's callbacks.
 */
public final class SimExchange {
    private final ExchangeConfig config;
    private final EventSink sink;
    private final List<String> strategyNames;
    private final DataCapabilities capabilities;

    private final List<Order> orders = new ArrayList<>();
    private final List<Order> ordersView = Collections.unmodifiableList(orders);
    private final List<Fill> fills = new ArrayList<>();
    private final List<Fill> fillsView = Collections.unmodifiableList(fills);
    private final List<Raised> raised = new ArrayList<>();
    private final TreeMap<String, Book> books = new TreeMap<>();
    private final QueueModel queue;
    private Map<String, Long> suppliedResults = Map.of();
    private long restSeq;
    private boolean finished;

    /** A source with a book (every capability). */
    public SimExchange(ExchangeConfig config, EventSink sink, List<String> strategyNames) {
        this(config, sink, strategyNames, DataCapabilities.FULL);
    }

    /**
     * @param capabilities what the run's one source carries: without {@code fullDepth} a GTC order is
     *                     rejected UNSUPPORTED and takers fill by the LTP model (4.8)
     */
    public SimExchange(ExchangeConfig config, EventSink sink, List<String> strategyNames,
                       DataCapabilities capabilities) {
        this.config = config;
        this.sink = sink;
        this.strategyNames = List.copyOf(strategyNames);
        this.capabilities = capabilities;
        this.queue = new QueueModel(config.queue());
    }

    public DataCapabilities capabilities() {
        return capabilities;
    }

    /** One market as the exchange keeps it. */
    private static final class Book {
        final String marketId;
        MarketState state;
        long lastRecordMs = -1;
        boolean resultSeen;
        /** Status and in-play before the record being handled, for the transition rules of 4.2. */
        MarketStatus prevStatus;
        boolean prevInPlay;
        /** Strategy index to its account in this market. */
        final TreeMap<Integer, Account> accounts = new TreeMap<>();
        /** PENDING and RESTING orders of every strategy, by order id. */
        final List<Order> open = new ArrayList<>();
        /** RESTING orders of every strategy, in the order they came to rest. */
        final List<RestingOrder> resting = new ArrayList<>();

        Book(String marketId) {
            this.marketId = marketId;
        }
    }

    /** One strategy in one market. */
    private static final class Account {
        final ConsumedLedger ledger = new ConsumedLedger();
        final Position position;
        final List<Settlement.Matched> matched = new ArrayList<>();
        MarketResult result;

        Account(MarketView market) {
            this.position = new Position(market);
        }
    }

    public ExchangeConfig config() {
        return config;
    }

    /**
     * Results for markets whose result the tape never shows ({@code market_id -> winner}), used
     * only by the terminal pass (4.7).
     */
    public void setSuppliedResults(Map<String, Long> results) {
        this.suppliedResults = Map.copyOf(results);
    }

    // ---- strategy requests -------------------------------------------------------------------

    /**
     * A strategy submits at {@code nowMs}. {@code stateOrNull} is the market if it is open to
     * strategies, else null. Always returns an id; a rejection is raised as an event.
     */
    public OrderId submit(int strategy, OrderRequest r, MarketState stateOrNull, long nowMs) {
        checkRunning();
        OrderId id = new OrderId(orders.size() + 1L);
        Order o = new Order(id, strategy, r, nowMs);
        orders.add(o);
        Reason rejected = check(r, stateOrNull);
        if (rejected != Reason.NONE) {
            o.finish(OrderStatus.REJECTED, rejected, nowMs);
            raise(o, new OrderEvent.Rejected(nowMs, rejected));
            return id;
        }
        MarketState state = stateOrNull;
        Book b = book(state);
        account(b, strategy);
        int delaySec = !state.inPlay() ? 0
                : state.betDelaySec() >= 0 ? state.betDelaySec() : config.defaultInPlayDelaySec();
        long arrival = nowMs + config.latencyMs() + 1000L * delaySec;
        o.setArrivalMs(arrival);
        b.open.add(o);
        sink.orderArrival(arrival, r.marketId(), id.value());
        return id;
    }

    private Reason check(OrderRequest r, MarketState state) {
        if (state == null || !state.marketId().equals(r.marketId())) {
            return Reason.UNKNOWN_MARKET;
        }
        if (state.runner(r.selectionId()) == null) {
            return Reason.UNKNOWN_RUNNER;
        }
        if (state.status() != MarketStatus.OPEN) {
            return Reason.MARKET_NOT_OPEN;
        }
        if (!state.covered()) {
            return Reason.NOT_COVERED;
        }
        if (r.sizePence() < config.minStakePence() || r.sizePence() <= 0) {
            return Reason.BELOW_MIN_STAKE;
        }
        if (!PriceLadder.isTick(r.limitTick())) {
            return Reason.BAD_PRICE;
        }
        if (r.tif() == TimeInForce.GTC && !capabilities.fullDepth()) {
            return Reason.UNSUPPORTED; // nothing can rest without a book
        }
        return Reason.NONE;
    }

    /** Enqueues the cancel's arrival after the latency; an unknown, foreign or finished order is a no-op. */
    public void cancel(int strategy, OrderId id, long nowMs) {
        checkRunning();
        Order o = find(id);
        if (o == null || o.strategy() != strategy || !o.status().isOpen()) {
            return;
        }
        sink.cancelArrival(nowMs + config.latencyMs(), o.request().marketId(), id.value());
    }

    /** The strategy's PENDING and RESTING orders in a market, by order id. */
    public List<OrderView> openOrders(int strategy, String marketId) {
        Book b = books.get(marketId);
        if (b == null) {
            return List.of();
        }
        List<OrderView> out = new ArrayList<>();
        for (Order o : b.open) {
            if (o.strategy() == strategy) {
                out.add(o);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /** The strategy's matched position in a market; never null. */
    public PositionView position(int strategy, String marketId) {
        Book b = books.get(marketId);
        Account a = b == null ? null : b.accounts.get(strategy);
        return a == null ? EMPTY_POSITION : a.position;
    }

    private static final PositionView EMPTY_POSITION = new PositionView() {
        @Override
        public long ifWinsE4(long selectionId) {
            return 0;
        }

        @Override
        public long worstE4() {
            return 0;
        }

        @Override
        public long bestE4() {
            return 0;
        }

        @Override
        public long matchedStakePence() {
            return 0;
        }
    };

    // ---- tape events -------------------------------------------------------------------------

    /** One strategy's resting orders on one runner and side: the unit that shares a print (4.3 step 1). */
    private record GroupKey(int strategy, long selectionId, Side side) {
        static GroupKey of(RestingOrder r) {
            return new GroupKey(r.order().strategy(), r.selectionId(), r.side());
        }
    }

    /** Resting fills from prints, judged on the book before the record. */
    public void onPrints(MarketState before, List<TradePrint> prints, long nowMs) {
        Book b = books.get(before.marketId());
        if (b == null || b.resting.isEmpty() || prints.isEmpty() || !matching(before)) {
            return;
        }
        // one strategy's orders on one runner and side share a print, whatever their prices (4.3 step 1);
        // groups in the order their earliest-resting order came to rest, orders within a group likewise
        Map<GroupKey, List<RestingOrder>> groups = new LinkedHashMap<>();
        for (RestingOrder r : b.resting) {
            groups.computeIfAbsent(GroupKey.of(r), k -> new ArrayList<>()).add(r);
        }
        for (List<RestingOrder> group : groups.values()) {
            for (Fill f : queue.onPrints(group, prints, nowMs)) {
                recordMakerFill(b, f);
            }
        }
        closeFilled(b, nowMs);
    }

    /**
     * After a record is applied: the ledger clamp, the status rules, crossing fills and the
     * cancellation credit, then settlement if the record made the result visible (4.1 to 4.3, 4.7).
     */
    public void onRecordApplied(MarketState after, MarketChange change, long nowMs) {
        Book b = book(after);
        b.lastRecordMs = nowMs;
        for (Account a : b.accounts.values()) {
            a.ledger.onRecord(change, after);
        }
        if (change.definition() != null) {
            statusRules(b, after, nowMs);
        }
        if (!b.resting.isEmpty()) {
            bookChanged(b, after, change.image(), nowMs);
        }
        if (!b.resultSeen && after.resultVisible()) {
            b.resultSeen = true;
            settle(b, nowMs);
        }
        b.prevStatus = after.status();
        b.prevInPlay = after.inPlay();
    }

    /**
     * 4.2: SUSPENDED or CLOSED loses PENDING orders; CLOSED (real or synthetic) cancels every
     * resting order; the turn in-play (inPlay becomes true, or OPEN to SUSPENDED while not in-play)
     * lapses resting LAPSE orders; a suspension of a market already in-play cancels every resting
     * order when {@code cancelRestingOnInPlaySuspend}.
     */
    private void statusRules(Book b, MarketState after, long nowMs) {
        MarketStatus s = after.status();
        boolean inPlay = after.inPlay();
        if (s == MarketStatus.SUSPENDED) {
            losePending(b, Reason.SUSPENDED, nowMs);
        } else if (s == MarketStatus.CLOSED) {
            losePending(b, Reason.CLOSED, nowMs);
        }
        if (b.resting.isEmpty()) {
            return;
        }
        if (s == MarketStatus.CLOSED) {
            closeResting(b, r -> true, OrderStatus.CANCELLED, Reason.CLOSED, nowMs);
            return;
        }
        boolean turn = (!b.prevInPlay && inPlay)
                || (b.prevStatus == MarketStatus.OPEN && s == MarketStatus.SUSPENDED && !inPlay);
        if (turn) {
            closeResting(b, r -> r.order().request().persistence() == Persistence.LAPSE, OrderStatus.LAPSED,
                    Reason.TURN_IN_PLAY, nowMs);
        }
        boolean inPlaySuspension = b.prevInPlay && inPlay && s == MarketStatus.SUSPENDED
                && b.prevStatus != MarketStatus.SUSPENDED;
        if (inPlaySuspension && config.cancelRestingOnInPlaySuspend()) {
            closeResting(b, r -> true, OrderStatus.CANCELLED, Reason.IN_PLAY_SUSPEND, nowMs);
        }
    }

    /**
     * 4.3 steps 3 and 4 for every resting order, in arrival order: on an image, re-queue a
     * KEEP_NO_CREDIT order and run the crossing check; otherwise crossing, then the cancellation
     * credit. Nothing matches unless the market is OPEN and covered.
     */
    private void bookChanged(Book b, MarketState after, boolean image, long nowMs) {
        boolean matching = matching(after);
        for (RestingOrder r : List.copyOf(b.resting)) {
            Account a = b.accounts.get(r.order().strategy());
            RunnerView runner = after.runner(r.selectionId());
            List<Fill> fs;
            if (image) {
                queue.onImage(r, runner, b.resting);
                fs = matching ? queue.cross(r, runner, a.ledger, nowMs) : List.of();
            } else if (matching) {
                fs = queue.onBookChanged(r, runner, a.ledger, nowMs);
            } else {
                queue.credit(r, runner);
                fs = List.of();
            }
            for (Fill f : fs) {
                recordMakerFill(b, f);
            }
        }
        closeFilled(b, nowMs);
    }

    /** Matching happens only in an OPEN, covered market. */
    private static boolean matching(MarketState s) {
        return s.status() == MarketStatus.OPEN && s.covered();
    }

    /**
     * A hole or the tape's end: every PENDING order of the market is lost (4.2); resting orders
     * are cancelled ({@code CANCEL}) or kept with no credit, to be re-queued behind the size shown
     * at the next image ({@code KEEP_NO_CREDIT}).
     */
    public void onCoverageLost(MarketState state, long nowMs) {
        Book b = books.get(state.marketId());
        if (b == null) {
            return;
        }
        losePending(b, Reason.COVERAGE_LOST, nowMs);
        if (config.gapPolicy() == GapPolicy.CANCEL) {
            closeResting(b, r -> true, OrderStatus.CANCELLED, Reason.COVERAGE_LOST, nowMs);
        } else {
            for (RestingOrder r : b.resting) {
                r.setRequeueAtImage(true);
            }
        }
    }

    /** An order's arrival is due. A no-op unless it is still PENDING. */
    public void onArrival(long orderId, MarketState state, long nowMs) {
        Order o = find(new OrderId(orderId));
        if (o == null || o.status() != OrderStatus.PENDING) {
            return;
        }
        Book b = book(state);
        Account a = account(b, o.strategy());
        raise(o, new OrderEvent.Accepted(nowMs));
        OrderRequest r = o.request();
        RunnerView runner = state.runner(r.selectionId());
        List<Fill> taken;
        if (capabilities.fullDepth()) {
            Ladder opposite = r.side() == Side.BACK ? runner.availableToBack() : runner.availableToLay();
            taken = TakerMatcher.match(o.id(), nowMs, r.selectionId(), r.side(), r.limitTick(), o.unfilledPence(),
                    r.tif(), opposite, a.ledger);
        } else {
            taken = LtpFillModel.match(o.id(), nowMs, r.side(), r.limitTick(), o.unfilledPence(), runner.ltpTick(),
                    config.ltpFill());
        }
        for (Fill f : taken) {
            recordFill(a, o, f);
        }
        if (o.unfilledPence() == 0) {
            close(b, o, OrderStatus.FILLED, Reason.NONE, nowMs);
            return;
        }
        switch (r.tif()) {
            case FILL_OR_KILL -> cancel(b, o, Reason.FOK_UNFILLED, nowMs);
            case FILL_AND_KILL -> cancel(b, o, Reason.FAK_REMAINDER, nowMs);
            case GTC -> {
                // the remainder rests at the limit price, behind the size recorded there now and behind
                // the strategy's own orders already resting at that price (first come, first served)
                RestingOrder rest = new RestingOrder(o, restSeq++);
                o.rest();
                queue.onRest(rest, runner, b.resting);
                b.resting.add(rest);
            }
        }
    }

    /** A cancel's arrival is due: cancels what is still PENDING or RESTING; otherwise a no-op. */
    public void onCancelArrival(long orderId, long nowMs) {
        Order o = find(new OrderId(orderId));
        if (o == null || !o.status().isOpen()) {
            return;
        }
        cancel(books.get(o.request().marketId()), o, Reason.BY_STRATEGY, nowMs);
    }

    /** Order events raised since the last drain, in the order raised. */
    public List<Raised> drain() {
        if (raised.isEmpty()) {
            return List.of();
        }
        List<Raised> out = List.copyOf(raised);
        raised.clear();
        return out;
    }

    // ---- end of the run ----------------------------------------------------------------------

    /**
     * The terminal pass (4.7), after the last event and before {@code onEnd}: it calls no
     * strategy and raises nothing. Markets in id order.
     */
    public void finish(long lastTapeMs) {
        checkRunning();
        finished = true;
        for (Book b : books.values()) {
            for (Order o : b.open) {
                if (o.status() == OrderStatus.PENDING) {
                    throw new IllegalStateException(o + " is still PENDING at the end of the run: its market's tape"
                            + " ended without a coverage loss or a result");
                }
            }
            long lastMs = b.lastRecordMs >= 0 ? b.lastRecordMs : lastTapeMs;
            // still RESTING (possible only under KEEP_NO_CREDIT): cancelled, silently, at the last record
            for (RestingOrder r : List.copyOf(b.resting)) {
                r.order().finish(OrderStatus.CANCELLED, Reason.RUN_END, lastMs);
                b.open.remove(r.order());
                b.resting.remove(r);
            }
            for (Map.Entry<Integer, Account> e : b.accounts.entrySet()) {
                Account a = e.getValue();
                if (a.result != null || a.position.isEmpty()) {
                    continue;
                }
                a.result = unsettled(b, e.getKey(), a, lastMs);
            }
        }
    }

    /** Every strategy's results, by strategy then market id. */
    public List<MarketResult> results() {
        List<MarketResult> out = new ArrayList<>();
        for (int s = 0; s < strategyNames.size(); s++) {
            for (Book b : books.values()) {
                Account a = b.accounts.get(s);
                if (a != null && a.result != null) {
                    out.add(a.result);
                }
            }
        }
        return out;
    }

    /** Every order of the run, by id. */
    public List<Order> orders() {
        return ordersView;
    }

    /** Every fill of the run, in the order they happened. */
    public List<Fill> fills() {
        return fillsView;
    }

    /** The order with that id, or null. */
    public Order find(OrderId id) {
        long i = id.value() - 1;
        return i >= 0 && i < orders.size() ? orders.get((int) i) : null;
    }

    public List<String> strategyNames() {
        return strategyNames;
    }

    // ---- internals ---------------------------------------------------------------------------

    private void settle(Book b, long nowMs) {
        MarketState s = b.state;
        long winner = s.winner().orElse(-1);
        for (Map.Entry<Integer, Account> e : b.accounts.entrySet()) {
            Account a = e.getValue();
            if (a.position.isEmpty() || a.result != null) {
                continue;
            }
            List<Bet> bets = a.position.bets();
            long gross = Settlement.grossE4(bets, s.readOnly());
            Outcome outcome = Settlement.allVoid(bets, s.readOnly()) ? Outcome.VOID : Outcome.SETTLED;
            a.result = result(b, e.getKey(), a, nowMs, gross, winner, outcome);
        }
    }

    private MarketResult unsettled(Book b, int strategy, Account a, long lastMs) {
        Long supplied = suppliedResults.get(b.marketId);
        if (supplied != null) {
            long gross = Settlement.grossIfWinsE4(a.position.bets(), supplied);
            return result(b, strategy, a, lastMs, gross, supplied, Outcome.SETTLED);
        }
        long worst = a.position.worstE4();
        long best = a.position.bestE4();
        if (config.unsettledPolicy() == UnsettledPolicy.SETTLE_IF_FLAT && best - worst <= 100) {
            return result(b, strategy, a, lastMs, worst, -1, Outcome.FLAT);
        }
        return new MarketResult(strategyNames.get(strategy), b.marketId, b.state.kickoffMs(), lastMs,
                Settlement.bets(a.matched), Settlement.stakedPence(a.matched), worst, best, 0, 0, 0, -1,
                Outcome.UNSETTLED);
    }

    private MarketResult result(Book b, int strategy, Account a, long settledMs, long grossE4, long winner,
                                Outcome outcome) {
        long commission = Pnl.commissionPence(grossE4, config.commissionBps());
        return new MarketResult(strategyNames.get(strategy), b.marketId, b.state.kickoffMs(), settledMs,
                Settlement.bets(a.matched), Settlement.stakedPence(a.matched), a.position.worstE4(),
                a.position.bestE4(), grossE4, commission, grossE4 - commission * 100, winner, outcome);
    }

    private void losePending(Book b, Reason reason, long nowMs) {
        for (Order o : List.copyOf(b.open)) {
            if (o.status() == OrderStatus.PENDING) {
                o.finish(OrderStatus.LOST_IN_DELAY, reason, nowMs);
                b.open.remove(o);
                raise(o, new OrderEvent.LostInDelay(nowMs, reason));
            }
        }
    }

    private void recordFill(Account a, Order o, Fill f) {
        o.addFill(f.sizePence());
        fills.add(f);
        Settlement.Matched m = new Settlement.Matched(o, f);
        a.matched.add(m);
        a.position.add(m.bet());
        raise(o, new OrderEvent.Filled(f));
    }

    /** A maker fill the queue model made (the resting order's own remainder is already reduced). */
    private void recordMakerFill(Book b, Fill f) {
        Order o = find(f.order());
        recordFill(b.accounts.get(o.strategy()), o, f);
    }

    /** Resting orders the model filled in full become FILLED. */
    private void closeFilled(Book b, long nowMs) {
        for (RestingOrder r : List.copyOf(b.resting)) {
            if (r.remainingPence() == 0) {
                close(b, r.order(), OrderStatus.FILLED, Reason.NONE, nowMs);
            }
        }
    }

    /** Closes the resting orders that pass {@code which}, in arrival order. */
    private void closeResting(Book b, java.util.function.Predicate<RestingOrder> which, OrderStatus status,
                              Reason reason, long nowMs) {
        for (RestingOrder r : List.copyOf(b.resting)) {
            if (which.test(r)) {
                close(b, r.order(), status, reason, nowMs);
            }
        }
    }

    private void cancel(Book b, Order o, Reason reason, long nowMs) {
        close(b, o, OrderStatus.CANCELLED, reason, nowMs);
    }

    private void close(Book b, Order o, OrderStatus status, Reason reason, long nowMs) {
        o.finish(status, reason, nowMs);
        b.open.remove(o);
        b.resting.removeIf(r -> r.order() == o);
        switch (status) {
            case CANCELLED -> raise(o, new OrderEvent.Cancelled(nowMs, reason));
            case LAPSED -> raise(o, new OrderEvent.Lapsed(nowMs, reason));
            default -> {
                // FILLED: the last Filled event says it
            }
        }
    }

    private void raise(Order o, OrderEvent e) {
        raised.add(new Raised(o.strategy(), o, e));
    }

    private Book book(MarketState state) {
        Book b = books.computeIfAbsent(state.marketId(), Book::new);
        b.state = state;
        return b;
    }

    private Account account(Book b, int strategy) {
        return b.accounts.computeIfAbsent(strategy, k -> new Account(b.state.readOnly()));
    }

    private void checkRunning() {
        if (finished) {
            throw new IllegalStateException("the run has finished");
        }
    }

    /** Orders by id (the loop's delivery order within one drain). */
    public static final Comparator<Raised> DELIVERY_ORDER = Comparator.comparing(r -> r.order().id());
}
