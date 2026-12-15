package johnstone.strategy;

/** What happens to the part of an order the book cannot fill at once. */
public enum TimeInForce {
    /** All or nothing, judged on the available size within the limit. */
    FILL_OR_KILL,
    /** Take what is there; the rest is cancelled. */
    FILL_AND_KILL,
    /** Take what is there; the rest rests in the book. */
    GTC
}
