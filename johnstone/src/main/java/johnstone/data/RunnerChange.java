package johnstone.data;

/**
 * One runner's part of a record. {@code atb} are resting lay orders (available to back,
 * best = highest price), {@code atl} resting back orders (best = lowest), {@code trd} the
 * cumulative double-counted traded volume per price. Absent ladders are {@link LevelChanges#EMPTY}.
 *
 * @param ltpTick           last traded price tick, -1 when absent
 * @param totalMatchedPence runner total matched ({@code tv} or {@code tV}), -1 when absent
 */
public record RunnerChange(long selectionId, LevelChanges atb, LevelChanges atl, LevelChanges trd,
                           int ltpTick, long totalMatchedPence) {}
