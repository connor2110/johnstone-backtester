package johnstone.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.stream.Stream;
import johnstone.data.MarketChange;
import johnstone.data.MarketCursor;
import johnstone.data.RecordParser;
import johnstone.data.SegmentFile;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.testing.RecordingStrategy;
import johnstone.testing.TestTapes;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Example;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;

/**
 * The look-ahead guard (DESIGN.md 3.5 item 6). For a cut time T, a run over the tape truncated at T
 * (every segment keeps its lines with event time <= T) must see what a run over the full tape saw.
 * The strategy sets random timers and submits and cancels random orders, logging every order
 * event, so its log depends on everything it was shown, the order and fill log included.
 *
 * <p>Two things stamp knowledge of the future on purpose and the comparison steps round them. A
 * hole's coverage loss is stamped at the last record before the hole; a cut inside the hole now
 * yields the same loss as the truncated tape's end, so cuts in holes are allowed. A truncated
 * tape ends where the full one goes on: a market's end is <em>artificial</em> when, in the full
 * run, the cursor does not yield a coverage loss straight after the market's last kept record.
 * Let E be the position in the truncated log of the first coverage-lost entry for an artificial
 * end (the log's length if none). Then (a) the truncated log before E equals the full log's first
 * E entries, and (b) every full-log entry stamped before T* lies before E, where T* is the
 * earliest artificial end, or one millisecond past the truncated run's last tape event.
 */
class PrefixInvarianceTest {
    /** One line of a fixture segment, with the event time the cursor gives it. */
    private record Line(SegmentFile segment, String text, long eventMs) {}

    private static final List<Line> LINES = new ArrayList<>();
    private static final List<Long> CUTS;
    /** Times either side of every segment boundary and tape end: where the stamping rules bite. */
    private static final List<Long> EDGE_CUTS;
    /** Each market's full cursor items. */
    private static final Map<String, List<TapeItem>> ITEMS = new HashMap<>();

    static {
        Tape tape = Tape.open(TestTapes.FIXTURE_TAPE);
        RecordParser parser = new RecordParser();
        TreeSet<Long> times = new TreeSet<>();
        TreeSet<Long> edges = new TreeSet<>();
        for (String id : tape.marketIds()) {
            long last = Long.MIN_VALUE;
            for (SegmentFile s : tape.segments(id)) {
                boolean seenImage = false;
                long first = Long.MIN_VALUE;
                for (String text : TestTapes.rawLines(s.path())) {
                    byte[] b = text.getBytes(StandardCharsets.UTF_8);
                    MarketChange c = parser.parse(b, 0, b.length);
                    seenImage |= c.image();
                    if (!seenImage) {
                        LINES.add(new Line(s, text, c.ptMs()));
                        continue;
                    }
                    last = Math.max(last, c.ptMs());
                    if (first == Long.MIN_VALUE) {
                        first = last;
                    }
                    times.add(last);
                    LINES.add(new Line(s, text, last));
                }
                edges.addAll(List.of(first - 1, first, last - 1, last, last + 1));
            }
            List<TapeItem> items = new ArrayList<>();
            try (MarketCursor c = tape.cursor(id, MarketCursor.DEFAULT_BRIDGE_GAP_MS)) {
                while (c.hasNext()) {
                    items.add(c.next());
                }
            }
            ITEMS.put(id, items);
        }
        CUTS = List.copyOf(times);
        EDGE_CUTS = List.copyOf(edges);
    }

    @Provide
    Arbitrary<Long> cuts() {
        return Arbitraries.of(CUTS);
    }

    @Property(tries = 40)
    void whatAStrategySeesUpToACutDoesNotDependOnTheTapeAfterIt(@ForAll("cuts") long cut, @ForAll long seed)
            throws IOException {
        check(cut, seed);
    }

    /** Every cut next to a segment boundary or a tape end, so a mutation of the stamping rules cannot slip by. */
    @Example
    void cutsAtEverySegmentEdge() throws IOException {
        for (long cut : EDGE_CUTS) {
            check(cut, cut * 31 + 7);
        }
    }

    private static void check(long cut, long seed) throws IOException {
        RecordingStrategy full = new RecordingStrategy(seed);
        new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(), List.of(full), EngineConfig.defaults())
                .run();

        Path dir = Files.createTempDirectory("johnstone-prefix");
        try {
            if (!writeTruncated(dir, cut)) {
                return; // nothing of the tape is left
            }
            RecordingStrategy truncated = new RecordingStrategy(seed);
            RunSummary s = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(truncated),
                    EngineConfig.defaults()).run();
            assertEquals(truncated.log(), truncated.logUpTo(cut), "nothing after the cut");

            Map<String, Long> artificial = artificialEnds(cut);
            int e = truncated.log().size();
            for (int i = 0; i < truncated.log().size(); i++) {
                RecordingStrategy.Entry entry = truncated.log().get(i);
                boolean isArtificialEnd = artificial.entrySet().stream().anyMatch(a -> entry.timeMs() == a.getValue()
                        && entry.text().startsWith("coverage-lost " + a.getKey() + " "));
                if (isArtificialEnd) {
                    e = i;
                    break;
                }
            }
            long tStar = artificial.values().stream().min(Long::compare).orElse(s.lastEventMs() + 1);
            String where = "cut " + cut + " seed " + seed + " E " + e + " T* " + tStar;
            assertTrue(full.log().size() >= e, where);
            assertEquals(full.log().subList(0, e), truncated.log().subList(0, e), "(a) " + where);
            for (int i = e; i < full.log().size(); i++) {
                assertFalse(full.log().get(i).timeMs() < tStar, "(b) missing " + full.log().get(i) + " " + where);
            }
        } finally {
            deleteTree(dir);
        }
    }

    /**
     * Market id to the time of its artificial end in the tape truncated at {@code cut}: its last
     * kept record is not followed, in the full cursor, by a coverage loss.
     */
    private static Map<String, Long> artificialEnds(long cut) {
        Map<String, Long> out = new HashMap<>();
        ITEMS.forEach((id, items) -> {
            int k = -1;
            for (int i = 0; i < items.size(); i++) {
                if (items.get(i) instanceof TapeItem.Change c && c.timeMs() <= cut) {
                    k = i;
                }
            }
            if (k >= 0 && !(k + 1 < items.size() && items.get(k + 1) instanceof TapeItem.CoverageLost)) {
                out.put(id, items.get(k).timeMs());
            }
        });
        return out;
    }

    /** Every segment keeps its lines with event time <= cut; segments left empty are not written. */
    private static boolean writeTruncated(Path dir, long cut) {
        List<SegmentFile> segments = LINES.stream().map(Line::segment).distinct().toList();
        boolean any = false;
        for (SegmentFile s : segments) {
            List<String> kept = LINES.stream().filter(l -> l.segment().equals(s) && l.eventMs() <= cut)
                    .map(Line::text).toList();
            if (!kept.isEmpty()) {
                TestTapes.writeSegment(dir, s.marketId(), s.openedMs(), s.seq(), kept);
                any = true;
            }
        }
        return any;
    }

    private static void deleteTree(Path dir) throws IOException {
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.delete(p);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
    }
}
