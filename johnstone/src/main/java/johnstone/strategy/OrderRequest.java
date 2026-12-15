package johnstone.strategy;

import java.util.Objects;
import johnstone.core.Side;

/**
 * An order a strategy submits. The stake is always the backer's stake, for lays too.
 *
 * @param limitTick   for a BACK the lowest price accepted, for a LAY the highest (a classic-ladder tick)
 * @param sizePence   the stake
 * @param persistence what happens to a resting order at the turn in-play; null means LAPSE
 * @param tradeId     groups an entry with its exit for reporting; null means {@code marketId:selectionId}
 */
public record OrderRequest(String marketId, long selectionId, Side side, int limitTick, long sizePence,
                           TimeInForce tif, Persistence persistence, String tradeId) {
    public OrderRequest {
        Objects.requireNonNull(marketId, "marketId");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(tif, "tif");
        if (persistence == null) {
            persistence = Persistence.LAPSE;
        }
        if (tradeId == null) {
            tradeId = marketId + ":" + selectionId;
        }
    }
}
