package johnstone.strategy;

/** What happens to a resting order when the market turns in-play. */
public enum Persistence {
    /** Lapsed at the turn in-play. */
    LAPSE,
    /** Stays, keeping its queue position. */
    PERSIST
}
