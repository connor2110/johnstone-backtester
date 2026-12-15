package johnstone.market;

import java.util.List;

/**
 * What one tape record changed.
 *
 * @param image             the book was replaced (no prints are inferred from an image)
 * @param definitionChanged the record carried a market definition
 * @param touchedSelections the runners named in the record, in record order
 */
public record MarketUpdate(long timeMs, boolean image, boolean definitionChanged, List<TradePrint> prints,
                           long[] touchedSelections) {
    public MarketUpdate {
        prints = List.copyOf(prints);
    }
}
