package johnstone.strategies;

import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import johnstone.data.DataCapabilities;
import johnstone.exchange.OrderEvent;
import johnstone.exchange.OrderView;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.Strategy;
import johnstone.strategy.Timer;

/**
 * One labelled variant of a strategy in a multi-variant run ({@code run ... variants=FILE}): the
 * strategy itself, under the name {@code <strategy>@<label>}, so that several settings of one
 * strategy can share a pass over the tape. Every callback goes straight through. The exchange keeps
 * each strategy its own account, orders, queue groups and own-consumption ledger, so a variant
 * trades as it would alone; {@code VariantsTest} holds a shared run to the solo ones.
 */
public final class Variant implements CountedStrategy {
    /** Labels name output rows and count lines: letters, digits and {@code . _ -} only. */
    public static final Pattern LABEL = Pattern.compile("[A-Za-z0-9._-]+");

    private final Strategy inner;
    private final String name;

    public Variant(Strategy inner, String label) {
        this.inner = Objects.requireNonNull(inner);
        if (label == null || !LABEL.matcher(label).matches()) {
            throw new IllegalArgumentException("a variant label is letters, digits and . _ - only, got '" + label + "'");
        }
        this.name = inner.name() + "@" + label;
    }

    public Strategy inner() {
        return inner;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public DataCapabilities requires() {
        return inner.requires();
    }

    @Override
    public void onStart(Context ctx) {
        inner.onStart(ctx);
    }

    @Override
    public void onMarketOpen(Context ctx, MarketView m) {
        inner.onMarketOpen(ctx, m);
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
        inner.onMarketUpdate(ctx, m, u);
    }

    @Override
    public void onTimer(Context ctx, Timer t) {
        inner.onTimer(ctx, t);
    }

    @Override
    public void onCoverageLost(Context ctx, MarketView m) {
        inner.onCoverageLost(ctx, m);
    }

    @Override
    public void onMarketClosed(Context ctx, MarketView m) {
        inner.onMarketClosed(ctx, m);
    }

    @Override
    public void onOrderUpdate(Context ctx, OrderView o, OrderEvent e) {
        inner.onOrderUpdate(ctx, o, e);
    }

    @Override
    public void onEnd(Context ctx) {
        inner.onEnd(ctx);
    }

    /** The inner strategy's counts, or none. */
    @Override
    public Map<String, ?> counts() {
        return inner instanceof CountedStrategy c ? c.counts() : Map.of();
    }
}
