package johnstone.exchange;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import johnstone.core.Side;
import johnstone.data.RunnerStatus;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;

/** Settlement arithmetic (DESIGN.md 4.7 and section 5's stake). */
public final class Settlement {
    private Settlement() {}

    /** A fill with the order it belongs to, in fill order. */
    public record Matched(Order order, Fill fill) {
        public Bet bet() {
            return new Bet(order.request().selectionId(), order.request().side(), fill.tick(), fill.sizePence());
        }
    }

    /** How a bet on a runner settles once the result is visible. */
    enum Result { WIN, LOSE, VOID }

    /**
     * WINNER (or PLACED) wins; REMOVED / REMOVED_VACANT voids (P&L 0, no reduction factor: not
     * needed for match odds); anything else loses. A runner the market no longer lists loses.
     */
    static Result resultOf(MarketView market, long selectionId) {
        RunnerView r = market.runner(selectionId);
        if (r == null) {
            return Result.LOSE;
        }
        RunnerStatus s = r.status();
        return switch (s) {
            case WINNER, PLACED -> Result.WIN;
            case REMOVED, REMOVED_VACANT -> Result.VOID;
            default -> Result.LOSE;
        };
    }

    /** Gross P&L of the bets on the visible result, E4. */
    public static long grossE4(List<Bet> bets, MarketView market) {
        long g = 0;
        for (Bet b : bets) {
            g += switch (resultOf(market, b.selectionId())) {
                case WIN -> b.ifWinsE4();
                case LOSE -> b.ifLosesE4();
                case VOID -> 0;
            };
        }
        return g;
    }

    /** True if every bet is on a removed runner. */
    public static boolean allVoid(List<Bet> bets, MarketView market) {
        for (Bet b : bets) {
            if (resultOf(market, b.selectionId()) != Result.VOID) {
                return false;
            }
        }
        return !bets.isEmpty();
    }

    /** Gross P&L if {@code winner} wins and every other runner loses, E4. */
    public static long grossIfWinsE4(List<Bet> bets, long winner) {
        long g = 0;
        for (Bet b : bets) {
            g += b.selectionId() == winner ? b.ifWinsE4() : b.ifLosesE4();
        }
        return g;
    }

    /**
     * Matched entry stakes: for each tradeId the entry is the side of its earliest fill, and every
     * fill on that side counts (section 5).
     */
    public static long stakedPence(List<Matched> matched) {
        Map<String, Side> entry = new HashMap<>();
        long staked = 0;
        for (Matched m : matched) {
            Side side = entry.computeIfAbsent(m.order().request().tradeId(), k -> m.order().request().side());
            if (side == m.order().request().side()) {
                staked += m.fill().sizePence();
            }
        }
        return staked;
    }

    /** Orders with at least one fill. */
    public static int bets(List<Matched> matched) {
        return (int) matched.stream().map(m -> m.order().id()).distinct().count();
    }
}
