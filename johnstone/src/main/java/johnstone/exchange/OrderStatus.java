package johnstone.exchange;

/** Where an order is in its life (DESIGN.md 4.2). Every status but PENDING and RESTING is final. */
public enum OrderStatus {
    /** Submitted, not yet at the exchange (latency plus bet delay). */
    PENDING,
    /** In the book, waiting for a fill. */
    RESTING,
    FILLED,
    CANCELLED,
    LAPSED,
    LOST_IN_DELAY,
    REJECTED;

    public boolean isOpen() {
        return this == PENDING || this == RESTING;
    }
}
