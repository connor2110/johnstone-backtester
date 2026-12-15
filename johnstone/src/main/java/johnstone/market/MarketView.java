package johnstone.market;

import java.util.List;
import java.util.OptionalLong;
import johnstone.data.MarketStatus;

/**
 * A market as a strategy may see it: a live window onto the engine's state, read-only and valid
 * only during a callback. A view kept and read later still shows only the present.
 */
public interface MarketView {
    String marketId();

    MarketStatus status();

    boolean inPlay();

    /** -1 when unknown (in-play after a synthetic image with no in-play definition before it). */
    int betDelaySec();

    /**
     * Scheduled kick-off, -1 unknown: the marketTime of the latest real pre-match definition, or of
     * the latest real definition while none has been pre-match (quirk 13). It can move while the
     * market is pre-match (postponements) and is frozen once it has been seen pre-match and then
     * in-play, so an in-play rewrite to the actual start does not move it.
     */
    long kickoffMs();

    /** False after a recording hole until the next image. */
    boolean covered();

    /** Event time of the last record applied, -1 if none. */
    long lastUpdateMs();

    /** By sortPriority, then selectionId. */
    List<? extends RunnerView> runners();

    /** Null if the market has no such runner. */
    RunnerView runner(long selectionId);

    /** Empty until a CLOSED definition with a result has been processed. */
    OptionalLong winner();

    /** "Home v Away", from the catalogue or a definition that carries it; null when unknown. */
    String eventName();

    /** From the catalogue; null when unknown. */
    String competition();

    /** "MATCH_ODDS" on the local data; null when no definition carried it. */
    String marketType();

    /** What a strategy sees of a market it may not know about yet: nothing. */
    static MarketView empty(String marketId) {
        return new EmptyMarketView(marketId);
    }
}
