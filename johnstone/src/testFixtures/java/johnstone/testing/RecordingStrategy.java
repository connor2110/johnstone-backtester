package johnstone.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.exchange.OrderEvent;
import johnstone.exchange.OrderView;
import johnstone.exchange.PositionView;
import johnstone.market.Ladder;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;
import johnstone.market.TradePrint;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.Strategy;
import johnstone.strategy.TimeInForce;
import johnstone.strategy.Timer;

/**
 * Logs everything it sees, one line per callback, each stamped with the event time: the market's
 * status and every runner's top of book, tape and status, and every order event with the order's
 * state and the position. With a seed it also sets random timers and submits and cancels random
 * orders, so the log depends on what it saw and when. It checks the clock never goes back.
 */
public final class RecordingStrategy implements Strategy {
    /** One line of the log. */
    public record Entry(long timeMs, String text) {}

    private static final TimeInForce[] TIFS = TimeInForce.values();

    private final List<Entry> log = new ArrayList<>();
    private final Random random;
    private final boolean resting;
    private long lastNow = Long.MIN_VALUE;

    /** Records only. */
    public RecordingStrategy() {
        this.random = null;
        this.resting = false;
    }

    /** Records, and sets random timers and places random FILL_OR_KILL / FILL_AND_KILL / GTC orders drawn from {@code seed}. */
    public RecordingStrategy(long seed) {
        this(seed, true);
    }

    /** As {@link #RecordingStrategy(long)}; {@code withGtc} false keeps to FILL_OR_KILL and FILL_AND_KILL. */
    public RecordingStrategy(long seed, boolean withGtc) {
        this.random = new Random(seed);
        this.resting = withGtc;
    }

    public List<Entry> log() {
        return log;
    }

    public List<Entry> logUpTo(long timeMs) {
        return log.stream().filter(e -> e.timeMs() <= timeMs).toList();
    }

    @Override
    public String name() {
        return "recording";
    }

    private void add(Context ctx, String text) {
        long now = ctx.nowMs();
        if (now < lastNow) {
            throw new AssertionError("clock went back from " + lastNow + " to " + now);
        }
        lastNow = now;
        log.add(new Entry(now, text));
    }

    @Override
    public void onMarketOpen(Context ctx, MarketView m) {
        add(ctx, "open " + digest(m));
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
        StringBuilder prints = new StringBuilder();
        for (TradePrint p : u.prints()) {
            prints.append(' ').append(p.selectionId()).append('@').append(p.tick()).append('x').append(p.tapePence())
                    .append(p.aggressor().name().charAt(0));
        }
        add(ctx, "update " + (u.image() ? "img " : "") + (u.definitionChanged() ? "def " : "") + digest(m) + prints);
        if (random != null && random.nextInt(20) == 0) {
            ctx.scheduleAt(ctx.nowMs() + random.nextInt(300_000), m.marketId(), "r" + random.nextInt(1000));
        }
        trade(ctx, m);
    }

    @Override
    public void onTimer(Context ctx, Timer t) {
        MarketView m = t.marketId() == null ? null : ctx.market(t.marketId());
        add(ctx, "timer " + t.key() + "@" + t.timeMs() + (m == null ? "" : " " + digest(m)));
        if (random != null && random.nextInt(3) == 0) {
            ctx.scheduleAt(ctx.nowMs() + random.nextInt(60_000), t.marketId(), "again");
        }
        if (m != null) {
            trade(ctx, m);
        }
    }

    /** Now and then: submit an order near the touch, or cancel an open one. */
    private void trade(Context ctx, MarketView m) {
        if (random == null) {
            return;
        }
        if (random.nextInt(25) == 0 && !m.runners().isEmpty()) {
            RunnerView r = m.runners().get(random.nextInt(m.runners().size()));
            Side side = random.nextBoolean() ? Side.BACK : Side.LAY;
            Ladder opposite = side == Side.BACK ? r.availableToBack() : r.availableToLay();
            int touch = opposite.bestTick() >= 0 ? opposite.bestTick() : random.nextInt(PriceLadder.TICKS);
            int limit = Math.clamp(touch + random.nextInt(7) - 3, 0, PriceLadder.TICKS - 1);
            long size = random.nextInt(12) == 0 ? 50 : 100 + random.nextInt(3000);
            TimeInForce tif = TIFS[random.nextInt(resting ? TIFS.length : 2)];
            Persistence persistence = random.nextBoolean() ? Persistence.LAPSE : Persistence.PERSIST;
            ctx.submit(new OrderRequest(m.marketId(), r.selectionId(), side, limit, size, tif, persistence, null));
        }
        if (random.nextInt(10) == 0) {
            List<OrderView> open = ctx.openOrders(m.marketId());
            if (!open.isEmpty()) {
                ctx.cancel(open.get(random.nextInt(open.size())).id());
            }
        }
    }

    @Override
    public void onCoverageLost(Context ctx, MarketView m) {
        add(ctx, "coverage-lost " + digest(m));
    }

    @Override
    public void onMarketClosed(Context ctx, MarketView m) {
        add(ctx, "closed " + digest(m));
    }

    @Override
    public void onOrderUpdate(Context ctx, OrderView o, OrderEvent e) {
        PositionView p = ctx.position(o.request().marketId());
        add(ctx, "order " + o.id() + " " + e + " " + o.status() + " " + o.reason() + " filled=" + o.filledPence()
                + " rem=" + o.remainingPence() + " arr=" + o.arrivalMs() + " open=" + ctx.openOrders(o.request().marketId()).size()
                + " pos=" + p.worstE4() + "/" + p.bestE4() + "/" + p.matchedStakePence());
    }

    /** Everything a strategy can read about a market, in one line. */
    public static String digest(MarketView m) {
        StringBuilder b = new StringBuilder(m.marketId()).append(' ').append(m.status())
                .append(m.inPlay() ? " inplay" : "").append(" delay=").append(m.betDelaySec())
                .append(" ko=").append(m.kickoffMs()).append(m.covered() ? " covered" : " gap")
                .append(" last=").append(m.lastUpdateMs()).append(" winner=").append(m.winner());
        for (RunnerView r : m.runners()) {
            b.append(" | ").append(r.selectionId()).append(':').append(r.sortPriority()).append(':').append(r.status())
                    .append(" b").append(top(r.availableToBack())).append(" l").append(top(r.availableToLay()))
                    .append(" ltp").append(r.ltpTick()).append(" tv").append(r.totalMatchedPence());
        }
        return b.toString();
    }

    private static String top(Ladder l) {
        int t = l.bestTick();
        return t < 0 ? "-" : t + "x" + l.sizePenceAt(t) + "/" + l.levels();
    }
}
