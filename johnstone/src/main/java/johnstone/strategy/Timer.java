package johnstone.strategy;

/**
 * A timer a strategy set. It fires after every tape, coverage and order event stamped with the
 * same millisecond.
 *
 * @param marketId the market it concerns, or null
 * @param key      the strategy's own label
 */
public record Timer(long id, long timeMs, String marketId, String key) {}
