package johnstone.exchange;

/** How a strategy's bets in one market ended (DESIGN.md 4.7). */
public enum Outcome {
    /** Settled on the recorded result. */
    SETTLED,
    /** No result, but the position was flat within a penny: settled at its worst outcome. */
    FLAT,
    /** Every bet was on a removed runner. */
    VOID,
    /** No result and not flat: excluded from every statistic. */
    UNSETTLED
}
