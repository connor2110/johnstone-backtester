package johnstone.data;

/** What a market's cursor yields, in order. */
public sealed interface TapeItem permits TapeItem.Change, TapeItem.CoverageLost {
    String marketId();

    long timeMs();

    /** A record, with its event time: max(pt, the previous event time of the market). */
    record Change(MarketChange change, long timeMs) implements TapeItem {
        @Override
        public String marketId() {
            return change.marketId();
        }
    }

    /**
     * The recorder stopped writing this market (quirk 7), stamped at the last record's event
     * time: a hole between segments, or the end of the market's last segment ({@code tapeEnd}),
     * after which coverage never resumes.
     */
    record CoverageLost(String marketId, long timeMs, boolean tapeEnd) implements TapeItem {}
}
