package johnstone.cli;

import java.io.PrintStream;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import johnstone.data.MarketChange;
import johnstone.data.MarketCursor;
import johnstone.data.MarketDef;
import johnstone.data.Tape;
import johnstone.data.TapeItem;

/** {@code tape-stats tape=DIR}: reads every segment of every market and prints the counts of section 2. */
public final class TapeStatsCommand {
    private TapeStatsCommand() {}

    public static void run(Args args, PrintStream out) {
        Path dir = args.path("tape");
        long bridge = args.longValue("bridge_gap_ms", MarketCursor.DEFAULT_BRIDGE_GAP_MS);
        args.rejectUnused();
        count(Tape.open(dir), bridge).forEach((k, v) -> out.println(k + "=" + v));
    }

    /** The counts, in a fixed order. */
    public static Map<String, Long> count(Tape tape, long bridgeGapMs) {
        long records = 0, truncated = 0, badLines = 0, offLadder = 0, partial = 0;
        long images = 0, synthetic = 0, definitions = 0, withDefinition = 0, withResult = 0;
        long clamped = 0, leadingDeltas = 0, boundaries = 0, gaps = 0, overlaps = 0, ends = 0;
        for (String id : tape.marketIds()) {
            boolean hasDefinition = false;
            boolean hasResult = false;
            try (MarketCursor cursor = tape.cursor(id, bridgeGapMs)) {
                while (cursor.hasNext()) {
                    if (!(cursor.next() instanceof TapeItem.Change change)) {
                        continue;
                    }
                    MarketChange c = change.change();
                    MarketDef d = c.definition();
                    if (c.image()) {
                        images++;
                        if (c.syntheticImage()) {
                            synthetic++;
                        }
                    }
                    if (d != null && !d.synthetic()) {
                        definitions++;
                        hasDefinition = true;
                        hasResult |= d.winnerOrMinusOne() >= 0;
                    }
                }
                MarketCursor.CursorStats s = cursor.stats();
                records += s.read().records();
                badLines += s.read().badLines();
                partial += s.read().partialLines();
                offLadder += s.read().offLadderLevels();
                truncated += s.truncatedSegments();
                clamped += s.ptClamped();
                leadingDeltas += s.deltasBeforeImage();
                boundaries += s.boundaries();
                gaps += s.coverageGaps();
                ends += s.tapeEnds();
                overlaps += s.overlaps();
            }
            withDefinition += hasDefinition ? 1 : 0;
            withResult += hasResult ? 1 : 0;
        }
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("segments", (long) tape.segmentCount());
        m.put("markets", (long) tape.marketIds().size());
        m.put("records", records);
        m.put("truncated_segments", truncated);
        m.put("bad_lines", badLines);
        m.put("partial_lines", partial);
        m.put("images", images);
        m.put("synthetic_images", synthetic);
        m.put("definitions", definitions);
        m.put("markets_with_definition", withDefinition);
        m.put("markets_with_result", withResult);
        m.put("pt_clamped", clamped);
        m.put("deltas_before_image", leadingDeltas);
        m.put("segment_boundaries", boundaries);
        m.put("coverage_gaps", gaps);
        m.put("tape_ends", ends);
        m.put("segment_overlaps", overlaps);
        m.put("off_ladder_levels", offLadder);
        return m;
    }
}
