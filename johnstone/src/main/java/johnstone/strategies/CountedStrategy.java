package johnstone.strategies;

import java.util.Map;
import johnstone.strategy.Strategy;

/** A strategy that prints its own counts after a run, as {@code <name>.<key>=<value>} lines. */
public interface CountedStrategy extends Strategy {
    /** Ordered key to value. */
    Map<String, ?> counts();
}
