package johnstone.strategies;

import java.util.List;
import johnstone.cli.Args;
import johnstone.strategy.Strategy;

/**
 * Adds strategies to {@code run strategy=NAME} from outside this project. Implement it, list the
 * class in {@code META-INF/services/johnstone.strategies.StrategyFactory} on the classpath, and
 * {@link StrategyRegistry} finds it with {@link java.util.ServiceLoader}. A strategy kept in a
 * separate (say, private) module plugs in this way without a change here.
 */
public interface StrategyFactory {
    /** The names this factory builds, as {@code strategy=NAME} gives them. */
    List<String> names();

    /**
     * Builds the strategy called {@code name}, reading its parameters from {@code args} (the
     * helpers on {@link StrategyRegistry} parse money, numbers and choices). A parameter it does not
     * read is rejected as unused by the caller.
     *
     * @throws Args.UsageException for a bad parameter
     */
    Strategy create(String name, Args args);
}
