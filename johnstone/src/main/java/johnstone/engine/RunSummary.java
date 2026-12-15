package johnstone.engine;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.SortedMap;
import java.util.TreeMap;
import johnstone.core.Money;

/**
 * What one replay processed.
 *
 * @param markets          markets whose cursor was opened
 * @param tapeEvents       records delivered (dropped leading deltas excluded)
 * @param printVolumePence tape volume of the prints, double-counted as recorded
 * @param negativeTrd      traded levels that shrank on a delta (rebased, no print)
 * @param zeroedTrd        traded levels set to 0 on a delta (deleted, no print)
 * @param closedWithResult markets whose winner became known
 * @param coverageLost     every coverage loss processed: holes and tape ends
 * @param tapeEnds         markets whose tape ended while covered (a coverage loss for good)
 * @param eventsDropped    timers or other events after the last tape event, never fired
 * @param openClamps       markets whose first record was stamped before the clock when opened
 * @param skipped          market id to reason, for markets no strategy saw (NO_DEFINITION, NOT_CLASSIC,
 *                         NOT_ODDS, MULTI_WINNER, BSP, EMPTY)
 */
public record RunSummary(int markets, long tapeEvents, long prints, long printVolumePence, long negativeTrd,
                         long zeroedTrd, long backerPrints, long layerPrints, long unknownPrints,
                         long closedWithResult, long coverageLost, long tapeEnds, long timersFired, long eventsDropped,
                         long openClamps, SortedMap<String, String> skipped, long firstEventMs, long lastEventMs) {
    public RunSummary {
        skipped = new TreeMap<>(skipped);
    }

    /** The figures as ordered key=value pairs. */
    public Map<String, String> lines() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("markets", Integer.toString(markets));
        m.put("tape_events", Long.toString(tapeEvents));
        m.put("prints", Long.toString(prints));
        m.put("print_volume", Money.pounds(printVolumePence));
        m.put("negative_trd", Long.toString(negativeTrd));
        m.put("zeroed_trd", Long.toString(zeroedTrd));
        m.put("closed_with_result", Long.toString(closedWithResult));
        m.put("prints_backer", Long.toString(backerPrints));
        m.put("prints_layer", Long.toString(layerPrints));
        m.put("prints_unknown", Long.toString(unknownPrints));
        m.put("coverage_lost", Long.toString(coverageLost));
        m.put("tape_ends", Long.toString(tapeEnds));
        m.put("timers_fired", Long.toString(timersFired));
        m.put("events_dropped", Long.toString(eventsDropped));
        m.put("open_clamps", Long.toString(openClamps));
        Map<String, Integer> byReason = new TreeMap<>();
        skipped.values().forEach(r -> byReason.merge(r, 1, Integer::sum));
        m.put("skipped", Integer.toString(skipped.size()));
        byReason.forEach((r, n) -> m.put("skipped_" + r.toLowerCase(java.util.Locale.ROOT), Integer.toString(n)));
        return m;
    }
}
