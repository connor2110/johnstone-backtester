package johnstone.exchange;

/** How a fill happened. */
public enum Liquidity {
    /** The order took resting size from the recorded book. */
    TAKER,
    /** A resting order was reached by a print (queue traded off, or traded through). */
    MAKER_QUEUE,
    /** A resting order was crossed by the opposite side of the recorded book. */
    MAKER_CROSSED
}
