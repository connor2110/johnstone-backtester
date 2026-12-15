package johnstone.data;

/**
 * What the loop uses of one market's tape: its items in order. The last item is a
 * {@link TapeItem.CoverageLost} with {@code tapeEnd} set if the market was covered (quirk 7).
 */
public interface MarketFeed extends AutoCloseable {
    String marketId();

    boolean hasNext();

    TapeItem next();

    @Override
    void close();
}
