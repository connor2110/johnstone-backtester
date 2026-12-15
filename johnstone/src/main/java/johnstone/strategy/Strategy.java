package johnstone.strategy;

import johnstone.data.DataCapabilities;
import johnstone.exchange.OrderEvent;
import johnstone.exchange.OrderView;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;

/**
 * A strategy is driven by the event loop, one callback at a time, and sees only events at or
 * before {@link Context#nowMs()}. Views passed in are valid only during the callback.
 */
public interface Strategy {
    String name();

    /**
     * What the source must offer. Before {@code onStart} the loop refuses a strategy the run's
     * source does not cover, naming the missing capabilities (no partial run).
     */
    default DataCapabilities requires() {
        return DataCapabilities.NONE;
    }

    default void onStart(Context ctx) {}

    /** The market's first real definition has been applied (kick-off and runner order known). */
    default void onMarketOpen(Context ctx, MarketView m) {}

    /** Every record of an open market, after it has been applied. */
    void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u);

    default void onTimer(Context ctx, Timer t) {}

    /** A recording hole began: the book is stale until the next image. */
    default void onCoverageLost(Context ctx, MarketView m) {}

    /** A CLOSED definition with a result was applied: the winner is now visible. */
    default void onMarketClosed(Context ctx, MarketView m) {}

    /**
     * Something happened to one of this strategy's orders. Delivered after the callbacks of the
     * event that caused it, by order id and, within one order, in the order raised.
     */
    default void onOrderUpdate(Context ctx, OrderView o, OrderEvent e) {}

    default void onEnd(Context ctx) {}
}
