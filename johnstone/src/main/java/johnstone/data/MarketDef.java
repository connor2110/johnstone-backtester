package johnstone.data;

import java.util.List;

/**
 * A market definition. A <em>synthetic</em> one comes from gemmell's own image (quirk 2):
 * it carries only {@code status} and {@code inPlay}, every other field is unknown and
 * {@code runners} is empty.
 *
 * @param betDelaySec     -1 when unknown
 * @param marketTimeMs    scheduled kick-off, -1 when unknown
 * @param bettingType     {@code ODDS} on match odds; null when absent
 * @param numberOfWinners -1 when absent
 * @param bspMarket       false when absent
 * @param classicLadder   false only when a price ladder type other than CLASSIC is given
 */
public record MarketDef(boolean synthetic, MarketStatus status, boolean inPlay, int betDelaySec,
                        long marketTimeMs, String marketType, String bettingType, int numberOfWinners,
                        boolean bspMarket, String eventId, String eventName, long version, boolean classicLadder,
                        List<RunnerDef> runners) {
    public MarketDef {
        runners = List.copyOf(runners);
    }

    /** The winner, if this is a CLOSED definition with a WINNER runner. */
    public long winnerOrMinusOne() {
        if (status != MarketStatus.CLOSED) {
            return -1;
        }
        for (RunnerDef r : runners) {
            if (r.status() == RunnerStatus.WINNER) {
                return r.selectionId();
            }
        }
        return -1;
    }

    /**
     * Why the engine does not replay a market with this (first real) definition, or null if it
     * is supported (DESIGN.md 3.3). The first failing test names the reason; an absent key passes.
     */
    public String unsupportedReason() {
        if (!classicLadder) {
            return "NOT_CLASSIC";
        }
        if (bettingType != null && !bettingType.equals("ODDS")) {
            return "NOT_ODDS";
        }
        if (numberOfWinners >= 0 && numberOfWinners != 1) {
            return "MULTI_WINNER";
        }
        // a BSP market is supported: its book and last traded price are ordinary
        return null;
    }
}
