package johnstone.exchange;

import johnstone.strategy.OrderRequest;

/** An order as its strategy sees it: live and read-only. */
public interface OrderView {
    OrderId id();

    OrderRequest request();

    OrderStatus status();

    /** "" or a word of {@link Reason}. */
    String reason();

    long submittedMs();

    /** When it is due at the exchange, or was; -1 for a rejected order. */
    long arrivalMs();

    long filledPence();

    /** The size still to fill while the order is open; 0 once it is finished. */
    long remainingPence();
}
