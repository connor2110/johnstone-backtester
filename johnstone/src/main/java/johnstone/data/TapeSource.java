package johnstone.data;

import java.util.List;
import java.util.Map;

/**
 * A source of recorded markets the loop can replay: gemmell's raw stream ({@link Tape}) or
 * Betfair's historical BASIC files ({@link HistoricalBasicTape}). A run has one source.
 */
public interface TapeSource {
    DataCapabilities capabilities();

    /** Sorted. */
    List<String> marketIds();

    /** The event time of the market's first readable record; Long.MAX_VALUE if there is none. */
    long startTimeMs(String marketId);

    /**
     * The market's feed, opened when the clock reaches its start.
     *
     * @param bridgeGapMs the engine's bridge gap (quirk 7); a source without segment files ignores it
     */
    MarketFeed open(String marketId, long bridgeGapMs);

    /** What the source itself knows of names and kick-offs; {@link Catalogue#EMPTY} if nothing. */
    Catalogue catalogue();

    /** For config.json: source, files, bytes, name_hash. */
    Map<String, String> fingerprint();
}
