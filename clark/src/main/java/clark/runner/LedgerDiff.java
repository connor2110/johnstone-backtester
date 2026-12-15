package clark.runner;

import java.util.ArrayList;
import java.util.List;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.report.Ledger;

/**
 * Where two ledgers of the same strategies differ: strategy names, then every order (id, strategy,
 * request, status, reason, submit/arrival/finish times, matched size), every fill and every
 * per-market result, in order. Empty when they are the same: the shadow runner's parity check
 * against a backtest of the tape it was fed.
 */
public final class LedgerDiff {
    private static final int MAX = 10;

    private LedgerDiff() {}

    public static List<String> diff(Ledger expected, Ledger actual) {
        List<String> out = new ArrayList<>();
        if (!expected.strategies().equals(actual.strategies())) {
            out.add("strategies: " + expected.strategies() + " vs " + actual.strategies());
            return out;
        }
        compare(out, "order", expected.orders().stream().map(LedgerDiff::order).toList(),
                actual.orders().stream().map(LedgerDiff::order).toList());
        compare(out, "fill", expected.fills().stream().map(Fill::toString).toList(),
                actual.fills().stream().map(Fill::toString).toList());
        compare(out, "market", expected.markets().stream().map(MarketResult::toString).toList(),
                actual.markets().stream().map(MarketResult::toString).toList());
        return out;
    }

    static String order(Order o) {
        return o.id() + " s" + o.strategy() + " " + o.request() + " " + o.status() + " " + o.reason() + " sub "
                + o.submittedMs() + " arr " + o.arrivalMs() + " fin " + o.finishedMs() + " filled " + o.filledPence();
    }

    private static void compare(List<String> out, String what, List<String> a, List<String> b) {
        if (a.size() != b.size()) {
            out.add(what + "s: " + a.size() + " vs " + b.size());
        }
        int shown = 0;
        for (int i = 0; i < Math.min(a.size(), b.size()) && shown < MAX; i++) {
            if (!a.get(i).equals(b.get(i))) {
                out.add(what + " " + i + ":\n  expected " + a.get(i) + "\n  actual   " + b.get(i));
                shown++;
            }
        }
    }
}
