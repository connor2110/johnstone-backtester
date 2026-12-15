package johnstone.market;

import johnstone.data.RunnerStatus;

/** A runner as a strategy may see it: live, read-only, valid only during a callback. */
public interface RunnerView {
    long selectionId();

    /** 1 home, 2 away, 3 the draw on football match odds; Integer.MAX_VALUE until a definition says. */
    int sortPriority();

    /** Null unless a source carries names. */
    String name();

    /** ACTIVE for every runner until the CLOSED definition has been processed. */
    RunnerStatus status();

    /** Resting lay orders: a backer takes these, best = highest price. */
    Ladder availableToBack();

    /** Resting back orders: a layer takes these, best = lowest price. */
    Ladder availableToLay();

    /** -1 if nothing has traded since the last image. */
    int ltpTick();

    /** Runner total matched, double-counted as Betfair reports it. */
    long totalMatchedPence();

    /** Cumulative double-counted volume traded at a tick. */
    long tradedPenceAt(int tick);
}
