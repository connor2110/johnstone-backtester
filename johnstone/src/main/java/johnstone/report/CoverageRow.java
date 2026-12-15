package johnstone.report;

import java.util.Comparator;

/**
 * One coverage loss the loop processed, for {@code coverage.csv} (DESIGN.md section 5): a recording
 * hole, or the end of a market's tape.
 *
 * @param tapeEnd   the market's tape ended here: coverage never resumes
 * @param lostMs    the loss's event time (the last record before it)
 * @param resumedMs the event time of the market's next record (the image that ends the hole); -1
 *                  for a tape end, or a hole no record ever ends
 */
public record CoverageRow(String marketId, boolean tapeEnd, long lostMs, long resumedMs) {
    /** By market id, then loss time. */
    public static final Comparator<CoverageRow> ORDER = Comparator.comparing(CoverageRow::marketId)
            .thenComparingLong(CoverageRow::lostMs);

    /** HOLE or TAPE_END. */
    public String kind() {
        return tapeEnd ? "TAPE_END" : "HOLE";
    }

    /** {@code resumed - lost}, or -1 when coverage did not resume. */
    public long lengthMs() {
        return resumedMs < 0 ? -1 : resumedMs - lostMs;
    }

    public CoverageRow resumedAt(long ms) {
        return new CoverageRow(marketId, tapeEnd, lostMs, ms);
    }
}
