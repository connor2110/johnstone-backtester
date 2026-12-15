package johnstone.report;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.exchange.Outcome;
import johnstone.exchange.Pnl;

/**
 * One row of {@code trades.csv}: one strategy's fills in one market under one trade id (DESIGN.md
 * section 5). The entry side is the side of the trade's earliest fill; the exit is every fill on
 * the other side.
 *
 * @param selectionId     the runner of the earliest fill
 * @param entryMs         the first entry-side fill
 * @param entryPriceE4    size-weighted average price x 10000, half up, in integers
 * @param entryStakePence the sum of the entry-side fill sizes
 * @param exitMs          the LAST fill on the other side; -1 if none
 * @param exitPriceE4     -1 if none
 * @param fills           the number of fills
 * @param grossE4         the P&L of the trade's fills on the market's result
 * @param grossKnown      false when the market is FLAT or UNSETTLED (or has no result row)
 */
public record TradeResult(String strategy, String marketId, String tradeId, long selectionId, Side entrySide,
                          long entryMs, long entryPriceE4, long entryStakePence, long exitMs, long exitPriceE4,
                          long exitStakePence, int fills, long grossE4, boolean grossKnown) {
    /**
     * The trades of a run, by strategy (in the run's order), market id, entry time, trade id.
     * Gross: a SETTLED market's bets win if on its winner and lose otherwise (football match odds
     * have no removed runners), a VOID market's are 0.
     */
    public static List<TradeResult> of(Ledger ledger) {
        Map<TradeKey, List<Fill>> byTrade = new LinkedHashMap<>();
        for (Fill f : ledger.fills()) {
            Order o = ledger.order(f);
            byTrade.computeIfAbsent(new TradeKey(o.strategy(), o.request().marketId(), o.request().tradeId()),
                    k -> new ArrayList<>()).add(f);
        }
        Map<MarketKey, MarketResult> results = new HashMap<>();
        for (MarketResult m : ledger.markets()) {
            results.put(new MarketKey(m.strategy(), m.marketId()), m);
        }
        List<TradeResult> rows = new ArrayList<>();
        List<Integer> strategyOf = new ArrayList<>();
        for (Map.Entry<TradeKey, List<Fill>> e : byTrade.entrySet()) {
            int strategy = e.getKey().strategy();
            String name = ledger.strategies().get(strategy);
            String marketId = e.getKey().marketId();
            List<Fill> fills = e.getValue();
            Order first = ledger.order(fills.getFirst());
            Side entry = first.request().side();
            long entryMs = -1;
            long exitMs = -1;
            long[] entrySum = new long[2];
            long[] exitSum = new long[2];
            for (Fill f : fills) {
                boolean isEntry = ledger.order(f).request().side() == entry;
                long[] sum = isEntry ? entrySum : exitSum;
                sum[0] += f.sizePence();
                sum[1] += f.sizePence() * PriceLadder.hundredths(f.tick());
                if (isEntry && entryMs < 0) {
                    entryMs = f.timeMs();
                }
                if (!isEntry) {
                    exitMs = f.timeMs();
                }
            }
            MarketResult m = results.get(new MarketKey(name, marketId));
            boolean known = m != null && (m.outcome() == Outcome.SETTLED || m.outcome() == Outcome.VOID);
            long gross = 0;
            if (known && m.outcome() == Outcome.SETTLED) {
                for (Fill f : fills) {
                    Order o = ledger.order(f);
                    gross += o.request().selectionId() == m.winner()
                            ? Pnl.ifWinsE4(o.request().side(), f.sizePence(), f.tick())
                            : Pnl.ifLosesE4(o.request().side(), f.sizePence(), f.tick());
                }
            }
            rows.add(new TradeResult(name, marketId, first.request().tradeId(), first.request().selectionId(), entry,
                    entryMs, averageE4(entrySum), entrySum[0], exitMs, exitSum[0] == 0 ? -1 : averageE4(exitSum),
                    exitSum[0], fills.size(), gross, known));
            strategyOf.add(strategy);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.<Integer>comparingInt(strategyOf::get)
                .thenComparing(i -> rows.get(i).marketId())
                .thenComparingLong(i -> rows.get(i).entryMs())
                .thenComparing(i -> rows.get(i).tradeId()));
        return order.stream().map(rows::get).toList();
    }

    /** One strategy's fills in one market under one trade id. */
    private record TradeKey(int strategy, String marketId, String tradeId) {}

    /** One strategy's result row in one market. */
    private record MarketKey(String strategy, String marketId) {}

    /** {@code (sum(size x hundredths) x 100 + sum(size) / 2) / sum(size)}: the price x 10000, half up. */
    static long averageE4(long[] sizeAndWeighted) {
        return (sizeAndWeighted[1] * 100 + sizeAndWeighted[0] / 2) / sizeAndWeighted[0];
    }
}
