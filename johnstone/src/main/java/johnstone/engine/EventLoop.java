package johnstone.engine;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import johnstone.data.Catalogue;
import johnstone.data.CatalogueEntry;
import johnstone.data.DataCapabilities;
import johnstone.data.MarketChange;
import johnstone.data.MarketFeed;
import johnstone.data.TapeItem;
import johnstone.data.TapeSource;
import johnstone.exchange.EventSink;
import johnstone.exchange.Order;
import johnstone.exchange.OrderId;
import johnstone.exchange.OrderStatus;
import johnstone.exchange.OrderView;
import johnstone.exchange.PositionView;
import johnstone.exchange.Raised;
import johnstone.exchange.SimExchange;
import johnstone.market.Aggressor;
import johnstone.market.MarketState;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.TradePrint;
import johnstone.report.CoverageRow;
import johnstone.report.Ledger;
import johnstone.report.RunResult;
import johnstone.report.SkipRow;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Strategy;
import johnstone.strategy.Timer;

/**
 * The single-threaded replay: one priority queue, one clock, one simulated exchange.
 *
 * <p>Pull-based: each open market has exactly one record in the queue (its next one), and a
 * market's cursor is opened only when the clock reaches its first recorded time, so nothing
 * later than the current event is reachable by a strategy and open files are bounded by the
 * markets recorded at once. A market's tape ends with a coverage loss (quirk 7). The replay ends
 * with the tape: events after the last tape event are dropped and counted.
 *
 * <p>Order events are delivered after the callbacks of the event that raised them, sorted by
 * order id; whatever a delivery callback raises at once is drained the same way before the next
 * event. Two runs over the same inputs make the same callbacks in the same order: nothing
 * depends on hash order or the wall clock.
 */
public final class EventLoop {
    private final TapeSource source;
    private final Catalogue catalogue;
    private final MarketFilter filter;
    private final List<StrategyContext> contexts = new ArrayList<>();
    private final EngineConfig config;
    private final SimExchange exchange;

    private final EventQueue queue = new EventQueue();
    private final Map<String, Live> live = new HashMap<>();
    /** Every market opened, open to strategies or not, by id. */
    private final Map<String, MarketState> states = new HashMap<>();
    /** Markets open to strategies (first real definition applied, supported). */
    private final Map<String, MarketState> openToStrategies = new HashMap<>();
    private final List<MarketState> opened = new ArrayList<>();
    private final TreeMap<String, String> skipped = new TreeMap<>();
    /** The market ids the filter accepts (DESIGN.md section 5's "markets replayed"). */
    private final List<String> replayed = new ArrayList<>();
    /** One row per coverage loss processed, in the order processed. */
    private final List<CoverageRow> coverageRows = new ArrayList<>();
    /** Market id to the index of its coverage row still waiting for the record that ends the hole. */
    private final Map<String, Integer> awaitingResume = new HashMap<>();
    private RunResult result;

    private long now = Long.MIN_VALUE;
    private long nextTimerId;
    private boolean ran;
    private boolean ending;

    private long tapeEvents;
    private long closedWithResult;
    private long coverageLost;
    private long tapeEnds;
    private long timersFired;
    private long openClamps;
    private long firstEventMs = -1;
    private long lastTapeMs = Long.MIN_VALUE;

    /** The source's own catalogue (empty for the gemmell tape). */
    public EventLoop(TapeSource source, MarketFilter filter, List<Strategy> strategies, EngineConfig config) {
        this(source, source.catalogue(), filter, strategies, config);
    }

    /**
     * @param catalogue names and kick-offs known before kick-off: the {@code catalogue=FILE} of the
     *                  run, or the source's own; it names markets and runners and feeds the
     *                  kick-off, competition and team filters, and never replaces the state's kick-off
     */
    public EventLoop(TapeSource source, Catalogue catalogue, MarketFilter filter, List<Strategy> strategies,
                     EngineConfig config) {
        this.source = source;
        this.catalogue = catalogue;
        this.filter = filter;
        this.config = config;
        List<String> names = new ArrayList<>();
        for (int i = 0; i < strategies.size(); i++) {
            contexts.add(new StrategyContext(i, strategies.get(i)));
            names.add(strategies.get(i).name());
        }
        this.exchange = new SimExchange(config.exchange(), new Sink(), names, source.capabilities());
    }

    /** A strategy needs something the run's source does not carry: a usage error, before anything runs. */
    public static final class MissingCapability extends IllegalStateException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        public MissingCapability(String message) {
            super(message);
        }
    }

    /** One market being replayed. */
    private static final class Live {
        final MarketState state;
        final MarketFeed cursor;
        boolean usable;
        boolean closedNotified;
        boolean resultCounted;

        Live(MarketState state, MarketFeed cursor) {
            this.state = state;
            this.cursor = cursor;
        }
    }

    private record Planned(String marketId, long startMs) {}

    /** The exchange of this run (for results supplied from outside, and for reports). */
    public SimExchange exchange() {
        return exchange;
    }

    /**
     * Everything the reports need: the summary, the ledger, the markets replayed, the finished
     * {@code skipped.csv} rows and one row per coverage loss.
     *
     * @throws IllegalStateException before {@link #run()}
     */
    public RunResult result() {
        if (result == null) {
            throw new IllegalStateException("the loop has not run");
        }
        return result;
    }

    /** What the run traded; valid after {@link #run()}. */
    public Ledger ledger() {
        if (!ran) {
            throw new IllegalStateException("the loop has not run");
        }
        return Ledger.of(exchange);
    }

    public RunSummary run() {
        if (ran) {
            throw new IllegalStateException("an EventLoop runs once");
        }
        ran = true;
        DataCapabilities offered = source.capabilities();
        for (StrategyContext c : contexts) {
            List<String> missing = offered.missing(c.strategy.requires());
            if (!missing.isEmpty()) {
                throw new MissingCapability("strategy " + c.strategy.name() + " needs " + String.join(" and ", missing)
                        + ", which this source does not carry");
            }
        }
        if (filter.usesCatalogue() && catalogue.isEmpty()) {
            throw new MissingCapability("the kick-off, competition and team filters need a catalogue");
        }
        List<Planned> plan = plan();
        now = plan.isEmpty() ? 0 : plan.getFirst().startMs();
        for (StrategyContext c : contexts) {
            c.call(() -> c.strategy.onStart(c));
        }
        deliverOrderEvents();
        int nextMarket = 0;
        while (true) {
            while (nextMarket < plan.size() && plan.get(nextMarket).startMs() <= queue.peekTimeMs()) {
                open(plan.get(nextMarket++).marketId());
            }
            Event e = queue.peek();
            if (e == null) {
                break;
            }
            if (live.isEmpty() && nextMarket == plan.size() && e.timeMs() > lastTapeMs) {
                break; // the tape is over
            }
            queue.poll();
            if (e.timeMs() < now) {
                throw new IllegalStateException("clock would go backwards: " + e + " at " + now);
            }
            now = e.timeMs();
            switch (e) {
                case Event.Tape t -> onTape(t);
                case Event.Coverage c -> onCoverage(c);
                case Event.TimerDue d -> onTimer(d);
                case Event.OrderArrival a -> exchange.onArrival(a.orderId(), states.get(a.marketId()), now);
                case Event.CancelArrival a -> exchange.onCancelArrival(a.orderId(), now);
            }
            deliverOrderEvents();
        }
        long dropped = queue.size();
        checkDropped();
        exchange.finish(lastTapeMs == Long.MIN_VALUE ? now : lastTapeMs);
        ending = true;
        for (StrategyContext c : contexts) {
            c.call(() -> c.strategy.onEnd(c));
        }
        for (Live m : List.copyOf(live.values())) {
            m.cursor.close();
        }
        RunSummary summary = summary(dropped);
        Ledger ledger = Ledger.of(exchange);
        List<String> names = new ArrayList<>();
        List<Map<String, String>> strategySkips = new ArrayList<>();
        List<Map<String, String>> strategyExcluded = new ArrayList<>();
        for (StrategyContext c : contexts) {
            names.add(c.strategy.name());
            strategySkips.add(c.skips);
            strategyExcluded.add(c.excluded);
        }
        List<CoverageRow> coverage = new ArrayList<>(coverageRows);
        coverage.sort(CoverageRow.ORDER);
        result = new RunResult(summary, ledger, replayed,
                SkipRow.build(replayed, skipped, names, strategySkips, strategyExcluded, ledger.markets()), coverage);
        return summary;
    }

    /** A dropped event is a timer, or an arrival or cancel for an order already finished (3.2). */
    private void checkDropped() {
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
                    throw new IllegalStateException("the tape ended with " + o + " still PENDING");
                }
            }
        }
    }

    /** The filtered markets in the order the clock reaches them. Filtered markets are never opened. */
    private List<Planned> plan() {
        List<Planned> plan = new ArrayList<>();
        for (String id : source.marketIds()) {
            if (!filter.acceptsId(id)) {
                continue;
            }
            long start = source.startTimeMs(id);
            if (start != Long.MAX_VALUE && !filter.acceptsStart(start)) {
                continue;
            }
            if (filter.usesCatalogue()) {
                CatalogueEntry entry = catalogue.get(id);
                if (entry == null) {
                    skipped.put(id, "NOT_IN_CATALOGUE"); // accepted by id and time, unknown to the catalogue
                    replayed.add(id);
                    continue;
                }
                if (!filter.acceptsEntry(entry)) {
                    continue;
                }
            }
            if (start != Long.MAX_VALUE) {
                plan.add(new Planned(id, start));
                replayed.add(id);
            } else {
                skipped.put(id, "EMPTY");
                replayed.add(id);
            }
        }
        plan.sort(Comparator.comparingLong(Planned::startMs).thenComparing(Planned::marketId));
        return plan;
    }

    private void open(String marketId) {
        MarketState state = new MarketState(marketId);
        CatalogueEntry entry = catalogue.get(marketId);
        if (entry != null) {
            state.setCatalogue(entry);
        }
        Live m = new Live(state, source.open(marketId, config.bridgeGapMs()));
        live.put(marketId, m);
        states.put(marketId, state);
        opened.add(state);
        enqueueNext(m);
    }

    /** Puts the market's next item in the queue, or ends the market when its tape is done. */
    private void enqueueNext(Live m) {
        if (!m.cursor.hasNext()) {
            closeMarket(m);
            if (!m.usable) {
                skipped.putIfAbsent(m.state.marketId(), m.state.lastUpdateMs() < 0 ? "EMPTY" : "NO_DEFINITION");
            }
            return;
        }
        TapeItem item = m.cursor.next();
        long t = item.timeMs();
        if (t < now) {
            // a guard, not an expected path: a market opens before any event later than its start, its first
            // item is stamped at or after that start, and the cursor never goes back in time, so neither
            // source does this today; if one ever stamps an item before the clock, it is moved up to now and
            // counted in open_clamps rather than ending the run
            t = now;
            openClamps++;
        }
        queue.add(switch (item) {
            case TapeItem.Change c -> new Event.Tape(t, queue.nextSeq(), c);
            case TapeItem.CoverageLost l -> new Event.Coverage(t, queue.nextSeq(), l.marketId(), l.tapeEnd());
        });
    }

    private void closeMarket(Live m) {
        m.cursor.close();
        live.remove(m.state.marketId());
    }

    private void onTape(Event.Tape e) {
        Live m = live.get(e.marketKey());
        MarketState s = m.state;
        MarketChange c = e.item().change();
        if (firstEventMs < 0) {
            firstEventMs = now;
        }
        lastTapeMs = now;
        tapeEvents++;
        Integer hole = awaitingResume.remove(s.marketId());
        if (hole != null) {
            coverageRows.set(hole, coverageRows.get(hole).resumedAt(now));
        }
        List<TradePrint> prints = s.diffTrades(c);
        exchange.onPrints(s, prints, now);
        MarketUpdate u = s.apply(c, now, prints);
        exchange.onRecordApplied(s, c, now);
        if (!m.resultCounted && s.winner().isPresent()) {
            m.resultCounted = true;
            closedWithResult++;
        }
        if (!m.usable && s.hasDefinition()) {
            // this record carries the market's first real definition: judge it once (3.3)
            String unsupported = c.definition().unsupportedReason();
            if (unsupported != null) {
                skipped.put(s.marketId(), unsupported);
                closeMarket(m);
                return;
            }
            m.usable = true;
            openToStrategies.put(s.marketId(), s);
            for (StrategyContext x : contexts) {
                x.call(() -> x.strategy.onMarketOpen(x, s.readOnly()));
            }
        }
        if (m.usable) {
            for (StrategyContext x : contexts) {
                x.call(() -> x.strategy.onMarketUpdate(x, s.readOnly(), u));
            }
            if (!m.closedNotified && s.winner().isPresent()) {
                m.closedNotified = true;
                for (StrategyContext x : contexts) {
                    x.call(() -> x.strategy.onMarketClosed(x, s.readOnly()));
                }
            }
        }
        enqueueNext(m);
    }

    /**
     * Every coverage loss is applied to the state; the exchange and the strategies hear of it only
     * while the market is open to strategies and its result is not visible (3.2).
     */
    private void onCoverage(Event.Coverage e) {
        Live m = live.get(e.marketKey());
        lastTapeMs = now;
        coverageLost++;
        if (e.tapeEnd()) {
            tapeEnds++;
        }
        MarketState s = m.state;
        s.coverageLost(now);
        if (!e.tapeEnd()) {
            awaitingResume.put(s.marketId(), coverageRows.size());
        }
        coverageRows.add(new CoverageRow(s.marketId(), e.tapeEnd(), now, -1));
        if (m.usable && !s.resultVisible()) {
            exchange.onCoverageLost(s, now);
            for (StrategyContext x : contexts) {
                x.call(() -> x.strategy.onCoverageLost(x, s.readOnly()));
            }
        }
        enqueueNext(m);
    }

    private void onTimer(Event.TimerDue d) {
        timersFired++;
        StrategyContext x = contexts.get(d.strategy());
        x.call(() -> x.strategy.onTimer(x, d.timer()));
    }

    /** Delivers what the exchange raised, by order id, until nothing more is raised. */
    private void deliverOrderEvents() {
        while (true) {
            List<Raised> raised = exchange.drain();
            if (raised.isEmpty()) {
                return;
            }
            List<Raised> sorted = new ArrayList<>(raised);
            sorted.sort(SimExchange.DELIVERY_ORDER); // stable: within one order, in the order raised
            for (Raised r : sorted) {
                StrategyContext x = contexts.get(r.strategy());
                x.call(() -> x.strategy.onOrderUpdate(x, r.order(), r.event()));
            }
        }
    }

    private RunSummary summary(long dropped) {
        long prints = 0, volume = 0, negative = 0, zeroed = 0, backer = 0, layer = 0, unknown = 0;
        for (MarketState s : opened) {
            MarketState.Counters k = s.counters();
            prints += k.prints();
            volume += k.printVolumePence();
            negative += k.negativeTrd();
            zeroed += k.zeroedTrd();
            backer += k.prints(Aggressor.BACKER);
            layer += k.prints(Aggressor.LAYER);
            unknown += k.prints(Aggressor.UNKNOWN);
        }
        return new RunSummary(opened.size(), tapeEvents, prints, volume, negative, zeroed, backer, layer, unknown,
                closedWithResult, coverageLost, tapeEnds, timersFired, dropped, openClamps, skipped, firstEventMs,
                lastTapeMs == Long.MIN_VALUE ? -1 : lastTapeMs);
    }

    /** How the exchange schedules arrivals: straight into the loop's queue. */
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

    /** One strategy's window onto the engine. */
    private final class StrategyContext implements Context {
        final int index;
        final Strategy strategy;
        /** Market id to the reason of the strategy's last {@link #skip} call for it. */
        final TreeMap<String, String> skips = new TreeMap<>();
        /** Market id to the reason of the strategy's last {@link #exclude} call for it. */
        final TreeMap<String, String> excluded = new TreeMap<>();
        boolean inCallback;

        StrategyContext(int index, Strategy strategy) {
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
            skips.put(checkReason("skip", marketId, reason), reason);
        }

        @Override
        public void exclude(String marketId, String reason) {
            excluded.put(checkReason("exclude", marketId, reason), reason);
        }

        private String checkReason(String call, String marketId, String reason) {
            if (!inCallback) {
                throw new IllegalStateException(call + " only from a callback");
            }
            if (marketId == null) {
                throw new IllegalArgumentException(call + " needs a market id");
            }
            SkipRow.checkStrategyReason(reason);
            return marketId;
        }
    }
}
