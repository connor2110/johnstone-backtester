package johnstone.market;

import java.util.List;
import java.util.OptionalLong;
import johnstone.data.MarketStatus;

/** A market that has not started on the tape (or is unknown): it shows nothing, not even kick-off. */
record EmptyMarketView(String marketId) implements MarketView {
    @Override
    public MarketStatus status() {
        return MarketStatus.INACTIVE;
    }

    @Override
    public boolean inPlay() {
        return false;
    }

    @Override
    public int betDelaySec() {
        return -1;
    }

    @Override
    public long kickoffMs() {
        return -1;
    }

    @Override
    public boolean covered() {
        return false;
    }

    @Override
    public long lastUpdateMs() {
        return -1;
    }

    @Override
    public List<? extends RunnerView> runners() {
        return List.of();
    }

    @Override
    public RunnerView runner(long selectionId) {
        return null;
    }

    @Override
    public OptionalLong winner() {
        return OptionalLong.empty();
    }

    @Override
    public String eventName() {
        return null;
    }

    @Override
    public String competition() {
        return null;
    }

    @Override
    public String marketType() {
        return null;
    }
}
