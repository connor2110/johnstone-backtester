package johnstone.market;

/**
 * One side of a runner's book, read-only. Walk it best first with
 * {@code for (int t = l.bestTick(); t >= 0; t = l.nextTick(t))}.
 */
public interface Ladder {
    /** The best populated tick, -1 if the side is empty. */
    int bestTick();

    /** Size at a tick, 0 when the level is empty. */
    long sizePenceAt(int tick);

    /** The next populated tick further from the best than {@code tick}; -1 if none. */
    int nextTick(int tick);

    /** Number of populated levels. */
    int levels();
}
