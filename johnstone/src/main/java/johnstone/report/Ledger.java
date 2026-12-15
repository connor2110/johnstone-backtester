package johnstone.report;

import java.util.List;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.exchange.SimExchange;

/**
 * Everything a run traded, for the writers: strategy names (by index), every order by id, every
 * fill in the order it happened, and the per-market results by strategy then market.
 */
public record Ledger(List<String> strategies, List<Order> orders, List<Fill> fills, List<MarketResult> markets) {
    public Ledger {
        strategies = List.copyOf(strategies);
        orders = List.copyOf(orders);
        fills = List.copyOf(fills);
        markets = List.copyOf(markets);
    }

    /** A snapshot of a finished exchange. */
    public static Ledger of(SimExchange exchange) {
        return new Ledger(exchange.strategyNames(), exchange.orders(), exchange.fills(), exchange.results());
    }

    /** The order a fill belongs to. */
    public Order order(Fill f) {
        return orders.get((int) (f.order().value() - 1));
    }

    /** Total net (E4) over the settled markets of every strategy. */
    public long totalNetE4() {
        return markets.stream().filter(MarketResult::settled).mapToLong(MarketResult::netE4).sum();
    }
}
