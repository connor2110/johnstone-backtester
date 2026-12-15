package johnstone.exchange;

/** Whether a level shrinking without a print moves a resting order up its queue (DESIGN.md 4.3 step 4). */
public enum CancellationCredit {
    /** No: only prints eat the queue ahead. */
    NONE,
    /** After each record, {@code queueAhead = min(queueAhead, recorded size at the order's price)}. */
    CAP_AT_LEVEL
}
