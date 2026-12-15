package johnstone.exchange;

/** Why an order was rejected, lost, cancelled or lapsed (DESIGN.md 4.2). What {@code orders.csv} prints. */
public enum Reason {
    NONE,
    // rejected at submit, first failing test in this order
    UNKNOWN_MARKET,
    UNKNOWN_RUNNER,
    MARKET_NOT_OPEN,
    NOT_COVERED,
    BELOW_MIN_STAKE,
    BAD_PRICE,
    UNSUPPORTED,
    // lost in the delay, or cancelled
    SUSPENDED,
    CLOSED,
    COVERAGE_LOST,
    FOK_UNFILLED,
    FAK_REMAINDER,
    BY_STRATEGY,
    IN_PLAY_SUSPEND,
    TURN_IN_PLAY,
    RUN_END;

    /** The word a report prints: empty for NONE. */
    public String word() {
        return this == NONE ? "" : name();
    }
}
