package johnstone.exchange;

import java.util.ArrayList;
import java.util.List;
import johnstone.core.Side;
import johnstone.market.Ladder;
import johnstone.strategy.TimeInForce;

/**
 * Takes size from the recorded book (DESIGN.md 4.1). A BACK walks {@code atb} from the highest
 * price down to its limit, a LAY walks {@code atl} from the lowest up; each slice fills at the
 * level's own price. Available at a level = recorded size - the strategy's own consumption.
 * FILL_OR_KILL takes nothing unless the whole size is available within the limit. The fills
 * returned are added to the ledger.
 */
public final class TakerMatcher {
    private TakerMatcher() {}

    /**
     * @param opposite {@code atb} for a BACK, {@code atl} for a LAY
     */
    public static List<Fill> match(OrderId id, long timeMs, long selectionId, Side side, int limitTick, long sizePence,
                                   TimeInForce tif, Ladder opposite, ConsumedLedger consumed) {
        if (sizePence <= 0) {
            return List.of();
        }
        if (tif == TimeInForce.FILL_OR_KILL
                && available(selectionId, side, limitTick, sizePence, opposite, consumed) < sizePence) {
            return List.of();
        }
        List<Fill> fills = new ArrayList<>(2);
        long remaining = sizePence;
        for (int t = opposite.bestTick(); t >= 0 && remaining > 0 && within(side, t, limitTick); t = opposite.nextTick(t)) {
            long avail = opposite.sizePenceAt(t) - consumed.consumed(selectionId, side, t);
            if (avail <= 0) {
                continue;
            }
            long take = Math.min(avail, remaining);
            fills.add(new Fill(id, timeMs, t, take, Liquidity.TAKER));
            consumed.add(selectionId, side, t, take);
            remaining -= take;
        }
        return fills;
    }

    /** Size available to this strategy within the limit, capped at {@code cap} (stops walking there). */
    public static long available(long selectionId, Side side, int limitTick, long cap, Ladder opposite,
                                 ConsumedLedger consumed) {
        long total = 0;
        for (int t = opposite.bestTick(); t >= 0 && total < cap && within(side, t, limitTick); t = opposite.nextTick(t)) {
            total += Math.max(0, opposite.sizePenceAt(t) - consumed.consumed(selectionId, side, t));
        }
        return total;
    }

    /** A BACK accepts prices at or above its limit, a LAY at or below. */
    static boolean within(Side side, int tick, int limitTick) {
        return side == Side.BACK ? tick >= limitTick : tick <= limitTick;
    }
}
