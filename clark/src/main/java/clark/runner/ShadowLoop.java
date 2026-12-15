package clark.runner;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import johnstone.data.Catalogue;
import johnstone.data.CatalogueEntry;
import johnstone.data.DataCapabilities;
import johnstone.data.MarketChange;
import johnstone.data.TapeItem;
import johnstone.engine.Event;
import johnstone.engine.EventQueue;
import johnstone.exchange.EventSink;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.Order;
import johnstone.exchange.OrderId;
import johnstone.exchange.OrderStatus;
import johnstone.exchange.OrderView;
import johnstone.exchange.PositionView;
import johnstone.exchange.Raised;
import johnstone.exchange.SimExchange;
import johnstone.market.MarketState;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.TradePrint;
import johnstone.report.Ledger;
import johnstone.report.SkipRow;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Strategy;
import johnstone.strategy.Timer;

/**
 * Johnstone's strategies and simulated exchange, driven one item at a time as items arrive (from
 * Kafka, or anything else), instead of by a batch loop that owns the whole tape. Each handler does
 * what {@code johnstone.engine.EventLoop}'s does, with Johnstone's own {@link MarketState},
 * {@link SimExchange}, {@link EventQueue} and {@link Event#ORDER}: an arriving item goes into the
 * queue beside the loop's own timers and order arrivals, and everything that sorts before it is
 * handled first. Fed a replay of a tape, it must therefore trade exactly as a backtest of that tape
 * does ({@code ShadowParityTest}).
 *
 * <p>What streaming changes. The batch loop knows the whole tape: it stops reading a market it has
 * refused, and stops at the tape's end. Here a refused market's later items still arrive, and are
 * ignored; and the end is a call ({@link #end}) made when the feed says so.
 *
 * <p>Not thread-safe: one thread feeds it.
 */
public final class ShadowLoop {
    private final List<Ctx> contexts = new ArrayList<>();
    private final SimExchange exchange;
    private final Catalogue catalogue;
    private final EventQueue queue = new EventQueue();
    private final Map<String, Market> markets = new HashMap<>();
    private final Map<String, MarketState> openToStrategies = new HashMap<>();
    /** Markets the loop has closed (an unsupported definition): their later items are ignored. */
    private final Set<String> closed = new HashSet<>();
    private final TreeMap<String, String> skipped = new TreeMap<>();
    private final List<String> seen = new ArrayList<>();

    private long now = Long.MIN_VALUE;
    private long nextTimerId;
    private long lastTapeMs = Long.MIN_VALUE;
    private boolean started;
    private boolean ending;
    private boolean ended;
    private long items;
    private long ignored;

    private static final class Market {
        final MarketState state;
        boolean usable;
        boolean closedNotified;

        Market(MarketState state) {
            this.state = state;
        }
    }

    public ShadowLoop(List<Strategy> strategies, ExchangeConfig exchangeConfig, Catalogue catalogue) {
        this.catalogue = catalogue;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < strategies.size(); i++) {
            contexts.add(new Ctx(i, strategies.get(i)));
            names.add(strategies.get(i).name());
        }
        // a live feed carries what gemmell records: the full book, the traded tape, market status
        this.exchange = new SimExchange(exchangeConfig, new Sink(), names, DataCapabilities.FULL);
        for (Ctx c : contexts) {
            if (!DataCapabilities.FULL.missing(c.strategy.requires()).isEmpty()) {
                throw new IllegalArgumentException("strategy " + c.strategy.name() + " needs more than the feed carries");
            }
        }
    }

    /** The clock: the time of the last thing handled. */
    public long nowMs() {
        return now;
    }

    /** Items received, and those ignored (a closed market's). */
    public long items() {
        return items;
    }

    public long ignored() {
        return ignored;
    }

    /** One item of the feed, in the feed's order: a record of a market, or a coverage loss. */
    public void accept(String marketId, long timeMs, TapeItem item) {
        if (ended) {
            throw new IllegalStateException("the loop has ended");
        }
        start(timeMs);
        items++;
        if (closed.contains(marketId)) {
            ignored++; // the batch loop stops reading a market it closed; here its items still come
            return;
        }
        long t = Math.max(timeMs, now); // the batch loop's open clamp; never needed on a merged feed
        Event e = switch (item) {
            case TapeItem.Change c -> new Event.Tape(t, queue.nextSeq(), new TapeItem.Change(c.change(), t));
            case TapeItem.CoverageLost l -> new Event.Coverage(t, queue.nextSeq(), marketId, l.tapeEnd());
        };
        queue.add(e);
        // everything that sorts before this item (timers, order arrivals) happens first, then the item
        while (true) {
            Event head = queue.poll();
            handle(head);
            if (head == e) {
                return;
            }
        }
    }

    /**
     * The feed is over (a replay's end): what is left at or before the last item's time happens,
     * the rest is dropped as the batch loop drops it, the exchange settles, and strategies hear onEnd.
     */
    public Ledger end() {
        if (ended) {
            throw new IllegalStateException("the loop has ended");
        }
        if (!started) {
            start(0);
        }
        while (!queue.isEmpty() && queue.peekTimeMs() <= lastTapeMs) {
            handle(queue.poll());
        }
        while (!queue.isEmpty()) {
            Event e = queue.poll();
            long orderId = switch (e) {
                case Event.OrderArrival a -> a.orderId();
                case Event.CancelArrival a -> a.orderId();
                default -> -1;
            };
            if (orderId >= 0) {
                Order o = exchange.find(new OrderId(orderId));
                if (o != null && o.status() == OrderStatus.PENDING) {
                    throw new IllegalStateException("the feed ended with " + o + " still PENDING");
                }
            }
        }
        exchange.finish(lastTapeMs == Long.MIN_VALUE ? now : lastTapeMs);
        ending = true;
        for (Ctx c : contexts) {
            c.call(() -> c.strategy.onEnd(c));
        }
        ended = true;
        return Ledger.of(exchange);
    }

    /** What has traded so far (every order and fill; per-market results once {@link #end} has run). A copy. */
    public Ledger ledger() {
        return Ledger.of(exchange);
    }

    /** Every order so far, by id: the exchange's live view, no copy (for publishing as they come). */
    public List<Order> orders() {
        return exchange.orders();
    }

    /** Every fill so far, in the order they happened: the exchange's live view, no copy. */
    public List<johnstone.exchange.Fill> fills() {
        return exchange.fills();
    }

    /** The name of the strategy with that index. */
    public String strategyName(int index) {
        return exchange.strategyNames().get(index);
    }

    /** Why each market seen is in no statistic, as the reports word it (where the loop itself decided). */
    public Map<String, String> skipped() {
        return Map.copyOf(skipped);
    }

    public List<String> marketsSeen() {
        return List.copyOf(seen);
    }

    private void start(long firstMs) {
        if (started) {
            return;
        }
        started = true;
        now = firstMs;
        for (Ctx c : contexts) {
            c.call(() -> c.strategy.onStart(c));
        }
        deliverOrderEvents();
    }

    private void handle(Event e) {
        if (e.timeMs() < now) {
            throw new IllegalStateException("clock would go backwards: " + e + " at " + now);
        }
        now = e.timeMs();
        switch (e) {
            case Event.Tape t -> onTape(t);
            case Event.Coverage c -> onCoverage(c);
            case Event.TimerDue d -> {
                Ctx x = contexts.get(d.strategy());
                x.call(() -> x.strategy.onTimer(x, d.timer()));
            }
            case Event.OrderArrival a -> exchange.onArrival(a.orderId(), stateOrNull(a.marketId()), now);
            case Event.CancelArrival a -> exchange.onCancelArrival(a.orderId(), now);
        }
        deliverOrderEvents();
    }

    private MarketState stateOrNull(String marketId) {
        Market m = markets.get(marketId);
        return m == null ? null : m.state;
    }

    private Market market(String marketId) {
        return markets.computeIfAbsent(marketId, id -> {
            MarketState s = new MarketState(id);
            CatalogueEntry entry = catalogue.get(id);
            if (entry != null) {
                s.setCatalogue(entry);
            }
            seen.add(id);
            return new Market(s);
        });
    }

    private void onTape(Event.Tape e) {
        MarketChange c = e.item().change();
        Market m = market(c.marketId());
        MarketState s = m.state;
        lastTapeMs = now;
        List<TradePrint> prints = s.diffTrades(c);
        exchange.onPrints(s, prints, now);
        MarketUpdate u = s.apply(c, now, prints);
        exchange.onRecordApplied(s, c, now);
        if (!m.usable && s.hasDefinition()) {
            String unsupported = c.definition().unsupportedReason();
            if (unsupported != null) {
                skipped.put(s.marketId(), unsupported);
                closed.add(s.marketId());
                return;
            }
            m.usable = true;
            openToStrategies.put(s.marketId(), s);
            for (Ctx x : contexts) {
                x.call(() -> x.strategy.onMarketOpen(x, s.readOnly()));
            }
        }
        if (m.usable) {
            for (Ctx x : contexts) {
                x.call(() -> x.strategy.onMarketUpdate(x, s.readOnly(), u));
            }
            if (!m.closedNotified && s.winner().isPresent()) {
                m.closedNotified = true;
                for (Ctx x : contexts) {
                    x.call(() -> x.strategy.onMarketClosed(x, s.readOnly()));
                }
            }
        }
    }

    private void onCoverage(Event.Coverage e) {
        Market m = market(e.marketKey());
        lastTapeMs = now;
        MarketState s = m.state;
        s.coverageLost(now);
        if (m.usable && !s.resultVisible()) {
            exchange.onCoverageLost(s, now);
            for (Ctx x : contexts) {
                x.call(() -> x.strategy.onCoverageLost(x, s.readOnly()));
            }
        }
    }

    private void deliverOrderEvents() {
        while (true) {
            List<Raised> raised = exchange.drain();
            if (raised.isEmpty()) {
                return;
            }
            List<Raised> sorted = new ArrayList<>(raised);
            sorted.sort(SimExchange.DELIVERY_ORDER);
            for (Raised r : sorted) {
                Ctx x = contexts.get(r.strategy());
                x.call(() -> x.strategy.onOrderUpdate(x, r.order(), r.event()));
            }
        }
    }

    private final class Sink implements EventSink {
        @Override
        public void orderArrival(long timeMs, String marketId, long orderId) {
            queue.add(new Event.OrderArrival(timeMs, queue.nextSeq(), marketId, orderId));
        }

        @Override
        public void cancelArrival(long timeMs, String marketId, long orderId) {
            queue.add(new Event.CancelArrival(timeMs, queue.nextSeq(), marketId, orderId));
        }
    }

    /** One strategy's window onto the loop: {@code johnstone.engine.EventLoop}'s, rule for rule. */
    private final class Ctx implements Context {
        final int index;
        final Strategy strategy;
        boolean inCallback;

        Ctx(int index, Strategy strategy) {
            this.index = index;
            this.strategy = strategy;
        }

        void call(Runnable callback) {
            inCallback = true;
            try {
                callback.run();
            } finally {
                inCallback = false;
            }
        }

        private void checkMayOrder() {
            if (!inCallback || ending) {
                throw new IllegalStateException(
                        ending ? "orders cannot be placed or cancelled from onEnd" : "orders only from a callback");
            }
        }

        @Override
        public long nowMs() {
            return now;
        }

        @Override
        public Timer scheduleAt(long timeMs, String marketId, String key) {
            if (timeMs < now) {
                throw new IllegalArgumentException("timer at " + timeMs + " is before now (" + now + ")");
            }
            Timer t = new Timer(nextTimerId++, timeMs, marketId, key);
            queue.add(new Event.TimerDue(timeMs, queue.nextSeq(), index, t));
            return t;
        }

        @Override
        public MarketView market(String marketId) {
            MarketState s = openToStrategies.get(marketId);
            return s == null ? MarketView.empty(marketId) : s.readOnly();
        }

        @Override
        public OrderId submit(OrderRequest r) {
            checkMayOrder();
            return exchange.submit(index, r, openToStrategies.get(r.marketId()), now);
        }

        @Override
        public void cancel(OrderId id) {
            checkMayOrder();
            exchange.cancel(index, id, now);
        }

        @Override
        public List<OrderView> openOrders(String marketId) {
            return exchange.openOrders(index, marketId);
        }

        @Override
        public PositionView position(String marketId) {
            return exchange.position(index, marketId);
        }

        @Override
        public void skip(String marketId, String reason) {
            check(marketId, reason);
        }

        @Override
        public void exclude(String marketId, String reason) {
            check(marketId, reason);
        }

        private void check(String marketId, String reason) {
            if (!inCallback) {
                throw new IllegalStateException("only from a callback");
            }
            if (marketId == null) {
                throw new IllegalArgumentException("needs a market id");
            }
            SkipRow.checkStrategyReason(reason);
        }
    }
}
