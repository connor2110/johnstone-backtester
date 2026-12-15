package johnstone.exchange;

/** What the terminal pass does with matched bets in a market whose result never became visible (4.7). */
public enum UnsettledPolicy {
    /** Settle at the worst outcome when the position is flat within a penny (FLAT); otherwise UNSETTLED. */
    SETTLE_IF_FLAT,
    /** Always UNSETTLED. */
    LEAVE_UNSETTLED
}
