package johnstone.market;

import java.util.Arrays;
import johnstone.core.PriceLadder;
import johnstone.data.LevelChanges;
import johnstone.data.RunnerChange;
import johnstone.data.RunnerStatus;

/** One runner's mutable state. Package-private: only {@link MarketState} changes it. */
final class RunnerState implements RunnerView {
    private final MarketState market;
    private final long selectionId;
    private int sortPriority = Integer.MAX_VALUE;
    private String name;
    private RunnerStatus status = RunnerStatus.ACTIVE;
    private final LadderBook atb = new LadderBook(true);
    private final LadderBook atl = new LadderBook(false);
    private final long[] traded = new long[PriceLadder.TICKS];
    private int ltpTick = -1;
    private long totalMatchedPence;

    RunnerState(MarketState market, long selectionId) {
        this.market = market;
        this.selectionId = selectionId;
    }

    /** An image: everything goes, the image then rebuilds it. */
    void clear() {
        atb.clear();
        atl.clear();
        Arrays.fill(traded, 0);
        ltpTick = -1;
        totalMatchedPence = 0;
    }

    /** Applies a runner change; counts negative and zeroed traded levels on a delta. */
    void apply(RunnerChange c, boolean image, MarketState.Counters counters) {
        setAll(atb, c.atb());
        setAll(atl, c.atl());
        LevelChanges trd = c.trd();
        for (int i = 0; i < trd.size(); i++) {
            int tick = trd.tick(i);
            long size = trd.sizePence(i);
            if (!image) {
                if (size == 0) {
                    counters.zeroedTrd++;
                } else if (size < traded[tick]) {
                    counters.negativeTrd++;
                }
            }
            traded[tick] = size; // absolute: growth was a print, a fall rebases, 0 deletes
        }
        if (c.ltpTick() >= 0) {
            ltpTick = c.ltpTick();
        }
        if (c.totalMatchedPence() >= 0) {
            totalMatchedPence = c.totalMatchedPence();
        }
    }

    private static void setAll(LadderBook book, LevelChanges levels) {
        for (int i = 0; i < levels.size(); i++) {
            book.set(levels.tick(i), levels.sizePence(i));
        }
    }

    void define(int sortPriority, RunnerStatus status, String name) {
        if (sortPriority >= 0) {
            this.sortPriority = sortPriority;
        }
        this.status = status;
        if (name != null) {
            this.name = name;
        }
    }

    /** The recorded status, unmasked. */
    RunnerStatus recordedStatus() {
        return status;
    }

    @Override
    public long selectionId() {
        return selectionId;
    }

    @Override
    public int sortPriority() {
        return sortPriority;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public RunnerStatus status() {
        if (market.resultVisible()) {
            return status;
        }
        return switch (status) {
            case WINNER, LOSER, PLACED -> RunnerStatus.ACTIVE;
            default -> status;
        };
    }

    @Override
    public Ladder availableToBack() {
        return atb;
    }

    @Override
    public Ladder availableToLay() {
        return atl;
    }

    @Override
    public int ltpTick() {
        return ltpTick;
    }

    @Override
    public long totalMatchedPence() {
        return totalMatchedPence;
    }

    @Override
    public long tradedPenceAt(int tick) {
        return traded[tick];
    }
}
