package johnstone.report;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import johnstone.exchange.MarketResult;

/**
 * One row of {@code skipped.csv}: a market, for one strategy, that is in no statistic, and why
 * (DESIGN.md section 5).
 *
 * @param strategy "" for a row about the market itself, which no strategy was shown
 */
public record SkipRow(String strategy, String marketId, String reason) {
    /** The words the engine writes; a strategy may not use them for its own reasons. */
    public static final Set<String> ENGINE_REASONS = Set.of("EMPTY", "NO_DEFINITION", "NOT_CLASSIC", "NOT_ODDS",
            "MULTI_WINNER", "NOT_IN_CATALOGUE", "UNSETTLED", "VOID", "NO_BET");
    private static final Pattern WORD = Pattern.compile("[A-Z][A-Z0-9_]*");

    /**
     * A reason a strategy may give to {@code Context.skip}.
     *
     * @throws IllegalArgumentException if it does not match {@code [A-Z][A-Z0-9_]*} or is an engine word
     */
    public static void checkStrategyReason(String reason) {
        if (reason == null || !WORD.matcher(reason).matches()) {
            throw new IllegalArgumentException("a skip reason must match [A-Z][A-Z0-9_]*, got '" + reason + "'");
        }
        if (ENGINE_REASONS.contains(reason)) {
            throw new IllegalArgumentException("'" + reason + "' is a reason the engine writes");
        }
    }

    /**
     * Section 5's rule, one fate for every strategy and market. For each replayed market: if the
     * engine never showed it to a strategy, one market-level row with its reason; otherwise, for
     * each strategy, the first that applies: a SETTLED or FLAT result (no row, or a row with the
     * reason the strategy gave to exclude it from the statistics), UNSETTLED or VOID (a row with
     * that word), the strategy's own last skip reason, else NO_BET. Market-level rows
     * come first, by market id; then by strategy (in the order given), then market id.
     *
     * @param engineSkips   market id to reason for the markets no strategy was shown
     * @param strategySkips per strategy (same order as {@code strategies}), market id to its last skip reason
     * @param strategyExcluded per strategy, market id to the reason it took that market out of its statistics
     * @param results       every market result of the run
     */
    public static List<SkipRow> build(List<String> replayedMarketIds, Map<String, String> engineSkips,
                                      List<String> strategies, List<? extends Map<String, String>> strategySkips,
                                      List<? extends Map<String, String>> strategyExcluded,
                                      List<MarketResult> results) {
        TreeSet<String> replayed = new TreeSet<>(replayedMarketIds);
        List<SkipRow> rows = new ArrayList<>();
        for (String id : replayed) {
            String r = engineSkips.get(id);
            if (r != null) {
                rows.add(new SkipRow("", id, r));
            }
        }
        for (int s = 0; s < strategies.size(); s++) {
            String name = strategies.get(s);
            Map<String, MarketResult> byMarket = new HashMap<>();
            for (MarketResult m : results) {
                if (m.strategy().equals(name)) {
                    byMarket.put(m.marketId(), m);
                }
            }
            Map<String, String> own = strategySkips.get(s);
            Map<String, String> excluded = strategyExcluded.get(s);
            for (String id : replayed) {
                if (engineSkips.containsKey(id)) {
                    continue;
                }
                MarketResult m = byMarket.get(id);
                String reason;
                if (m != null) {
                    reason = switch (m.outcome()) {
                        case SETTLED, FLAT -> excluded.get(id);
                        case UNSETTLED -> "UNSETTLED";
                        case VOID -> "VOID";
                    };
                } else {
                    reason = own.getOrDefault(id, "NO_BET");
                }
                if (reason != null) {
                    rows.add(new SkipRow(name, id, reason));
                }
            }
        }
        return rows;
    }
}
