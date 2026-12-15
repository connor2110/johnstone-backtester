package johnstone.exchange;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;

/**
 * One strategy's matched bets in one market. {@code ifWins(x) = sum of every bet's losing P&L +
 * sum over bets on x of (win - lose)}, so a fill costs O(1) and a read O(runners).
 */
public final class Position implements PositionView {
    private final MarketView market;
    private final List<Bet> bets = new ArrayList<>();
    private final List<Bet> betsView = Collections.unmodifiableList(bets);
    private final TreeMap<Long, Long> swingBySelection = new TreeMap<>();
    private long allLoseE4;
    private long matchedStakePence;

    /** {@code market} supplies the runner list worst and best range over. */
    public Position(MarketView market) {
        this.market = market;
    }

    void add(Bet b) {
        bets.add(b);
        allLoseE4 += b.ifLosesE4();
        swingBySelection.merge(b.selectionId(), b.ifWinsE4() - b.ifLosesE4(), Long::sum);
        matchedStakePence += b.stakePence();
    }

    /** The matched bets in fill order. */
    public List<Bet> bets() {
        return betsView;
    }

    public boolean isEmpty() {
        return bets.isEmpty();
    }

    @Override
    public long ifWinsE4(long selectionId) {
        return allLoseE4 + swingBySelection.getOrDefault(selectionId, 0L);
    }

    @Override
    public long worstE4() {
        return range(true);
    }

    @Override
    public long bestE4() {
        return range(false);
    }

    private long range(boolean worst) {
        if (bets.isEmpty()) {
            return 0;
        }
        long r = worst ? Long.MAX_VALUE : Long.MIN_VALUE;
        boolean any = false;
        for (RunnerView runner : market.runners()) {
            long v = ifWinsE4(runner.selectionId());
            r = worst ? Math.min(r, v) : Math.max(r, v);
            any = true;
        }
        for (long sel : swingBySelection.keySet()) { // a runner the market no longer lists still counts
            if (market.runner(sel) == null) {
                long v = ifWinsE4(sel);
                r = worst ? Math.min(r, v) : Math.max(r, v);
                any = true;
            }
        }
        return any ? r : 0;
    }

    @Override
    public long matchedStakePence() {
        return matchedStakePence;
    }
}
