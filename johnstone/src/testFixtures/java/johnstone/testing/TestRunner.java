package johnstone.testing;

import johnstone.data.RunnerStatus;
import johnstone.market.Ladder;
import johnstone.market.RunnerView;

/** A {@link RunnerView} over two {@link ArrayLadder}s, for queue-model tests. */
public final class TestRunner implements RunnerView {
    private final long selectionId;
    public final ArrayLadder atb = new ArrayLadder(true);
    public final ArrayLadder atl = new ArrayLadder(false);

    public TestRunner(long selectionId) {
        this.selectionId = selectionId;
    }

    @Override
    public long selectionId() {
        return selectionId;
    }

    @Override
    public int sortPriority() {
        return 1;
    }

    @Override
    public String name() {
        return null;
    }

    @Override
    public RunnerStatus status() {
        return RunnerStatus.ACTIVE;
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
        return -1;
    }

    @Override
    public long totalMatchedPence() {
        return 0;
    }

    @Override
    public long tradedPenceAt(int tick) {
        return 0;
    }
}
