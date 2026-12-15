package johnstone.data;

/** A runner in a market definition. {@code name} is null on gemmell's tape (names are not streamed). */
public record RunnerDef(long selectionId, int sortPriority, RunnerStatus status, String name) {}
