package johnstone.strategy;

import java.util.List;
import johnstone.exchange.OrderId;
import johnstone.exchange.OrderView;
import johnstone.exchange.PositionView;
import johnstone.market.MarketView;

/**
 * What the engine offers a strategy during a callback. Each strategy has its own context and is
 * its own account: its own orders, positions and commission.
 */
public interface Context {
    /** The event time being processed, unix ms. Never decreases. */
    long nowMs();

    /**
     * Sets a timer. {@code timeMs} must not be before {@link #nowMs()}; a timer at the current
     * millisecond fires after the event being handled.
     *
     * @throws IllegalArgumentException if {@code timeMs < nowMs()}
     */
    Timer scheduleAt(long timeMs, String marketId, String key);

    /**
     * The live view of a market once it has opened to strategies (its first real definition has
     * been applied); for any other id, an empty view (no status, no kick-off), so a strategy
     * cannot learn which markets are still to come.
     */
    MarketView market(String marketId);

    /**
     * Submits an order. It reaches the exchange after the latency and, in-play, the bet delay.
     * Always returns an id; a rejection arrives as an order event when the callback returns.
     *
     * @throws IllegalStateException outside a callback, or from {@code onEnd}
     */
    OrderId submit(OrderRequest r);

    /**
     * Cancels an order after the latency; whatever is still PENDING or RESTING then is cancelled.
     * An unknown, foreign or finished order is a no-op.
     *
     * @throws IllegalStateException outside a callback, or from {@code onEnd}
     */
    void cancel(OrderId id);

    /** This strategy's PENDING and RESTING orders in a market, by order id. */
    List<OrderView> openOrders(String marketId);

    /** This strategy's matched position in a market; never null, all zero with no bets. */
    PositionView position(String marketId);

    /**
     * Records why this strategy did not trade a market, for {@code skipped.csv} (DESIGN.md section
     * 5). Allowed from any callback, {@code onStart} and {@code onEnd} included; the last call for
     * a market wins. It has no effect on the replay: the strategy may still bet the market, and a
     * market it bets is then not listed. The market need not be open or even known.
     *
     * @throws IllegalStateException    outside a callback
     * @throws IllegalArgumentException if {@code marketId} is null, or {@code reason} does not match
     *                                  {@code [A-Z][A-Z0-9_]*} or is one of the words the engine writes
     */
    void skip(String marketId, String reason);

    /**
     * Takes a market this strategy bet out of its statistics (and lists it in {@code skipped.csv}
     * under {@code reason}): its bets, trades and market result are still written, but the summary,
     * the split and the daily figures leave it out. For a result that says nothing about the
     * strategy, such as a position the strategy meant to close and could not. It has no effect on
     * the replay or on a market with no result; the same rules as {@link #skip} apply, and the last
     * call for a market wins.
     */
    void exclude(String marketId, String reason);
}
