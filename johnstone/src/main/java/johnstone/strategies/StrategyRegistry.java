package johnstone.strategies;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import johnstone.cli.Args;
import johnstone.core.Money;
import johnstone.strategy.Strategy;

/**
 * The strategies {@code run strategy=NAME} knows, each built from its own {@code key=value}
 * parameters. A parameter a strategy does not ask for stays unused, so the command line rejects
 * it. Three are built in: {@code count} and {@code fixed-bets} (tools for checking the engine)
 * and {@code favourite-hold} (the example). Any {@link StrategyFactory} on the classpath adds
 * its own.
 */
public final class StrategyRegistry {
    private static final List<String> BUILT_IN = List.of("count", "fixed-bets", "favourite-hold");

    private StrategyRegistry() {}

    /** Every name, the built-in ones first, then each factory's in the order the classpath gives them. */
    public static List<String> names() {
        List<String> all = new ArrayList<>(BUILT_IN);
        factories().keySet().stream().filter(n -> !all.contains(n)).forEach(all::add);
        return all;
    }

    private static Map<String, StrategyFactory> factories() {
        Map<String, StrategyFactory> byName = new LinkedHashMap<>();
        for (StrategyFactory f : ServiceLoader.load(StrategyFactory.class)) {
            for (String n : f.names()) {
                byName.putIfAbsent(n, f);
            }
        }
        return byName;
    }

    /**
     * @throws Args.UsageException for an unknown name (the message lists the known ones) or a bad parameter
     */
    public static Strategy create(String name, Args args) {
        return switch (name) {
            case "count" -> new CountStrategy();
            case "fixed-bets" -> {
                try {
                    yield FixedBets.fromFile(args.path("bets"));
                } catch (FixedBets.BadBets | UncheckedIOException e) {
                    throw new Args.UsageException(e.getMessage());
                }
            }
            case "favourite-hold" -> {
                try {
                    yield new FavouriteHold(pence(args, "stake", "2"), args.longValue("mins_before", 30));
                } catch (IllegalArgumentException e) {
                    throw new Args.UsageException("favourite-hold: " + e.getMessage());
                }
            }
            default -> {
                StrategyFactory f = factories().get(name);
                if (f == null) {
                    throw new Args.UsageException(
                            "unknown strategy '" + name + "' (known: " + String.join(", ", names()) + ")");
                }
                yield f.create(name, args);
            }
        };
    }

    /** A number parameter, or a usage error naming it. */
    public static double number(Args args, String key, String fallback) {
        String v = args.string(key, fallback);
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            throw new Args.UsageException(key + " must be a number, got '" + v + "'");
        }
    }

    /** One of an enum's values, any case, or a usage error naming the parameter. */
    public static <E extends Enum<E>> E choice(Args args, String key, String fallback, Class<E> type) {
        String v = args.string(key, fallback);
        try {
            return Enum.valueOf(type, v.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException(key + ": unknown value '" + v + "'");
        }
    }

    /** A positive amount in pounds, at most two decimals, as pence. */
    public static long pence(Args args, String key, String fallback) {
        String v = args.string(key, fallback);
        try {
            long p = Money.parsePence(v);
            if (p <= 0) {
                throw new IllegalArgumentException("must be positive");
            }
            return p;
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException(key + ": " + e.getMessage() + " (got '" + v + "')");
        }
    }
}
