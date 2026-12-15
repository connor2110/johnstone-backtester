package johnstone.exchange;

import java.util.List;
import johnstone.core.PriceLadder;
import johnstone.core.Side;

/**
 * Taker fills on a source with no book, only a last traded price (DESIGN.md 4.8). A BACK fills at
 * the LTP moved down {@code backSlipTicks}, a LAY at the LTP moved up {@code laySlipTicks}, both
 * clamped to the ladder; the whole order fills there, in one fill, or nothing does: there is no
 * LTP, or the slipped price is beyond the order's limit. The limit only decides whether: the
 * price is always the slipped LTP, the only price the model has. The LTP is not aged.
 */
final class LtpFillModel {
    private LtpFillModel() {}

    /** No fill, or one TAKER fill of the whole size at the slipped LTP. */
    static List<Fill> match(OrderId id, long timeMs, Side side, int limitTick, long sizePence, int ltpTick,
                            LtpFillConfig config) {
        if (ltpTick < 0 || sizePence <= 0) {
            return List.of();
        }
        int fillTick = side == Side.BACK
                ? Math.max(0, ltpTick - config.backSlipTicks())
                : Math.min(PriceLadder.TICKS - 1, ltpTick + config.laySlipTicks());
        boolean fills = side == Side.BACK ? fillTick >= limitTick : fillTick <= limitTick;
        return fills ? List.of(new Fill(id, timeMs, fillTick, sizePence, Liquidity.TAKER)) : List.of();
    }
}
