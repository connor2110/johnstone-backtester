package johnstone.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.exchange.OrderEvent;
import johnstone.exchange.OrderId;
import johnstone.exchange.OrderView;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.Strategy;
import johnstone.strategy.TimeInForce;
import johnstone.strategy.Timer;

/**
 * A strategy that runs actions at set times (one timer each, set in onStart) and logs, one line
 * per callback, "time what": timers, order events and, if asked, market callbacks.
 */
public final class Scripted implements Strategy {
    private record Step(long timeMs, String marketId, Consumer<Context> action) {}

    private final String name;
    private final List<Step> steps = new ArrayList<>();
    public final List<String> log = new ArrayList<>();
    public final List<OrderId> ids = new ArrayList<>();
    public boolean logMarkets;
    /** Run from onEnd, to check what a strategy may still do there. */
    public Consumer<Context> atEnd;
    /** Run from onOrderUpdate. */
    public OrderHook onOrder;

    /** A reaction to an order event. */
    public interface OrderHook {
        void on(Context ctx, OrderView o, OrderEvent e);
    }

    public Scripted() {
        this("scripted");
    }

    public Scripted(String name) {
        this.name = name;
    }

    public Scripted at(long timeMs, String marketId, Consumer<Context> action) {
        steps.add(new Step(timeMs, marketId, action));
        return this;
    }

    /** Submits {@code r} at {@code timeMs}; its id goes to {@link #ids}. */
    public Scripted submitAt(long timeMs, OrderRequest r) {
        return at(timeMs, r.marketId(), ctx -> ids.add(ctx.submit(r)));
    }

    /** An order request from text: price as Betfair shows it, stake in pounds. */
    public static OrderRequest req(String marketId, long selectionId, Side side, String price, String pounds,
                                   TimeInForce tif) {
        return req(marketId, selectionId, side, price, pounds, tif, Persistence.LAPSE);
    }

    public static OrderRequest req(String marketId, long selectionId, Side side, String price, String pounds,
                                   TimeInForce tif, Persistence persistence) {
        int tick = PriceLadder.tickOfText(price);
        if (tick < 0) {
            throw new IllegalArgumentException(price);
        }
        return new OrderRequest(marketId, selectionId, side, tick, Money.parsePence(pounds), tif, persistence, null);
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public void onStart(Context ctx) {
        for (int i = 0; i < steps.size(); i++) {
            ctx.scheduleAt(steps.get(i).timeMs(), null, Integer.toString(i)); // no market: equal times fire in step order
        }
    }

    @Override
    public void onMarketOpen(Context ctx, MarketView m) {
        if (logMarkets) {
            log.add(ctx.nowMs() + " open " + m.marketId());
        }
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
        if (logMarkets) {
            log.add(ctx.nowMs() + " update " + m.marketId());
        }
    }

    @Override
    public void onCoverageLost(Context ctx, MarketView m) {
        if (logMarkets) {
            log.add(ctx.nowMs() + " coverage-lost " + m.marketId());
        }
    }

    @Override
    public void onMarketClosed(Context ctx, MarketView m) {
        if (logMarkets) {
            log.add(ctx.nowMs() + " closed " + m.marketId());
        }
    }

    @Override
    public void onTimer(Context ctx, Timer t) {
        log.add(ctx.nowMs() + " timer " + t.key());
        steps.get(Integer.parseInt(t.key())).action().accept(ctx);
    }

    @Override
    public void onOrderUpdate(Context ctx, OrderView o, OrderEvent e) {
        log.add(ctx.nowMs() + " " + o.id() + " " + describe(e) + " " + o.status());
        if (onOrder != null) {
            onOrder.on(ctx, o, e);
        }
    }

    @Override
    public void onEnd(Context ctx) {
        log.add("end");
        if (atEnd != null) {
            atEnd.accept(ctx);
        }
    }

    /** "Accepted", "Filled 2x30.00 TAKER", "Cancelled FAK_REMAINDER", ... with the event's own time if it differs. */
    public static String describe(OrderEvent e) {
        return switch (e) {
            case OrderEvent.Filled f -> "Filled " + PriceLadder.format(f.fill().tick()) + "x"
                    + Money.pounds(f.fill().sizePence()) + " " + f.fill().liquidity();
            case OrderEvent.Accepted a -> "Accepted";
            default -> e.getClass().getSimpleName() + " " + e.reason();
        };
    }
}
