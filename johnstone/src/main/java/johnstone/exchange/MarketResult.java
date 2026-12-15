package johnstone.exchange;

/**
 * One strategy's result in one market where it had at least one matched bet. Money: pence for
 * stakes and commission, E4 (£0.0001) for P&L.
 *
 * @param kickoffMs   the stream's own marketTime, the last one seen; -1 unknown
 * @param settledMs   the settling record's time; for FLAT and UNSETTLED, the market's last record time
 * @param bets        orders with at least one fill
 * @param stakedPence matched entry stakes (entry = side of each tradeId's earliest fill), section 5
 * @param worstE4     the position's worst outcome over the market's runners
 * @param bestE4      its best
 * @param grossE4     0 when UNSETTLED
 * @param netE4       gross less commission; 0 when UNSETTLED
 * @param winner      the winning selection, -1 for none
 */
public record MarketResult(String strategy, String marketId, long kickoffMs, long settledMs, int bets,
                           long stakedPence, long worstE4, long bestE4, long grossE4, long commissionPence,
                           long netE4, long winner, Outcome outcome) {
    public boolean settled() {
        return outcome != Outcome.UNSETTLED;
    }
}
