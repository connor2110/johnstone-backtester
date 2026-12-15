package johnstone.exchange;

/** A strategy's matched bets in one market. Open orders are not in it (4.6). */
public interface PositionView {
    /** P&L of the matched bets if that runner wins, before commission, in E4 (£0.0001). */
    long ifWinsE4(long selectionId);

    /** The minimum of {@link #ifWinsE4} over the market's runners; 0 with no bets. */
    long worstE4();

    /** The maximum of {@link #ifWinsE4} over the market's runners; 0 with no bets. */
    long bestE4();

    /** Sum of the matched stakes (backer's stakes), both sides. */
    long matchedStakePence();
}
