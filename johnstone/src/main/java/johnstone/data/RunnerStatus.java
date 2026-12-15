package johnstone.data;

/** Betfair runner status as streamed in a market definition. */
public enum RunnerStatus {
    ACTIVE,
    WINNER,
    LOSER,
    PLACED,
    REMOVED_VACANT,
    REMOVED,
    HIDDEN
}
