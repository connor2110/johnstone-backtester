package johnstone.exchange;

/** What a coverage loss does to resting orders (PENDING orders are always lost, 4.2). */
public enum GapPolicy {
    /** Resting orders are cancelled at the loss ({@code COVERAGE_LOST}). */
    CANCEL,
    /**
     * Resting orders stay, get no credit for the hole, and are re-queued behind the size shown
     * when coverage resumes; at a tape end the terminal pass closes them ({@code RUN_END}).
     */
    KEEP_NO_CREDIT
}
