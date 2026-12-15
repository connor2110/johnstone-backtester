package johnstone.report;

import java.util.List;
import johnstone.engine.RunSummary;

/**
 * What one replay produced, for the writers.
 *
 * @param replayedMarketIds the market ids the filter accepted, sorted
 * @param skipped           the finished {@code skipped.csv} rows ({@link SkipRow#build})
 * @param coverage          one row per coverage loss, by market id then loss time
 */
public record RunResult(RunSummary summary, Ledger ledger, List<String> replayedMarketIds, List<SkipRow> skipped,
                        List<CoverageRow> coverage) {
    public RunResult {
        replayedMarketIds = List.copyOf(replayedMarketIds);
        skipped = List.copyOf(skipped);
        coverage = List.copyOf(coverage);
    }
}
