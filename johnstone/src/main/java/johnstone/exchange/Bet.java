package johnstone.exchange;

import johnstone.core.Side;

/** A matched bet: one fill, as settlement and positions see it. */
public record Bet(long selectionId, Side side, int tick, long stakePence) {
    public long ifWinsE4() {
        return Pnl.ifWinsE4(side, stakePence, tick);
    }

    public long ifLosesE4() {
        return Pnl.ifLosesE4(side, stakePence, tick);
    }
}
