package johnstone.data;

import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MarketCursorTest {
    private static final String M = "1.7";

    @TempDir
    Path dir;

    /** Items as "C<time>/<pt>" for a change and "L<time>" for coverage lost. */
    private static List<String> drain(MarketCursor c) {
        List<String> out = new ArrayList<>();
        while (c.hasNext()) {
            out.add(switch (c.next()) {
                case TapeItem.Change ch -> "C" + ch.timeMs() + "/" + ch.change().ptMs();
                case TapeItem.CoverageLost l -> "L" + l.timeMs();
            });
        }
        return out;
    }

    private MarketCursor cursor() {
        return Tape.open(dir).cursor(M, MarketCursor.DEFAULT_BRIDGE_GAP_MS);
    }

    @Test
    void backwardsPublishTimeIsClampedNotSorted() {
        TestTapes.writeSegment(dir, M, 0, 1, List.of(
                rec(M, 100, 100, true, ""), rec(M, 200, 200, false, ""), rec(M, 150, 210, false, ""),
                rec(M, 300, 300, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C100/100", "C200/200", "C200/150", "C300/300", "L300"), drain(c));
            assertEquals(1, c.stats().ptClamped());
        }
    }

    @Test
    void recordsBeforeTheFirstImageAreDropped() {
        TestTapes.writeSegment(dir, M, 0, 1, List.of(
                rec(M, 50, 50, false, ""), rec(M, 60, 60, true, ""), rec(M, 70, 70, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C60/60", "C70/70", "L70"), drain(c));
            assertEquals(1, c.stats().deltasBeforeImage());
        }
    }

    @Test
    void segmentBoundaryIsAHoleAtTheLastRecordsEventTime() {
        TestTapes.writeSegment(dir, M, 1_000, 1, List.of(rec(M, 1_000, 1_000, true, ""), rec(M, 5_000, 5_000, false, "")));
        // opened 15 s after the last receive time: more than the 10 s bridge
        TestTapes.writeSegment(dir, M, 20_000, 2, List.of(
                rec(M, 19_000, 20_001, false, ""), rec(M, 20_002, 20_002, true, ""), rec(M, 20_003, 20_003, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C1000/1000", "C5000/5000", "L5000", "C20002/20002", "C20003/20003", "L20003"), drain(c));
            MarketCursor.CursorStats s = c.stats();
            assertEquals(1, s.boundaries());
            assertEquals(1, s.coverageGaps());
            assertEquals(1, s.deltasBeforeImage()); // the new segment's leading delta
        }
    }

    @Test
    void shortGapIsBridged() {
        TestTapes.writeSegment(dir, M, 1_000, 1, List.of(rec(M, 1_000, 1_000, true, ""), rec(M, 5_000, 5_000, false, "")));
        TestTapes.writeSegment(dir, M, 15_000, 2, List.of(rec(M, 15_001, 15_001, true, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C1000/1000", "C5000/5000", "C15001/15001", "L15001"), drain(c));
            assertEquals(1, c.stats().boundaries());
            assertEquals(0, c.stats().coverageGaps());
        }
    }

    @Test
    void theEndOfTheLastSegmentIsACoverageLossForGood() {
        TestTapes.writeSegment(dir, M, 0, 1, List.of(rec(M, 10, 10, true, ""), rec(M, 20, 20, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C10/10", "C20/20", "L20"), drain(c));
            assertEquals(Long.MAX_VALUE, c.peekTimeMs());
            assertThrows(NoSuchElementException.class, c::next);
            assertEquals(1, c.stats().tapeEnds());
            assertEquals(0, c.stats().coverageGaps()); // a tape end is not a hole
        }
    }

    @Test
    void theTapeEndIsMarkedAndAHoleIsNot() {
        TestTapes.writeSegment(dir, M, 1_000, 1, List.of(rec(M, 1_000, 1_000, true, "")));
        TestTapes.writeSegment(dir, M, 60_000, 2, List.of(rec(M, 60_001, 60_001, true, "")));
        try (MarketCursor c = cursor()) {
            List<TapeItem> items = new ArrayList<>();
            while (c.hasNext()) {
                items.add(c.next());
            }
            assertEquals(List.of(new TapeItem.CoverageLost(M, 1_000, false), new TapeItem.CoverageLost(M, 60_001, true)),
                    items.stream().filter(i -> i instanceof TapeItem.CoverageLost).toList());
        }
    }

    @Test
    void aMarketNotCoveredWhenItsTapeEndsYieldsNoSecondLoss() {
        // after the hole the last segment never shows an image: coverage was lost at the hole already
        TestTapes.writeSegment(dir, M, 1_000, 1, List.of(rec(M, 1_000, 1_000, true, "")));
        TestTapes.writeSegment(dir, M, 60_000, 2, List.of(rec(M, 60_001, 60_001, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C1000/1000", "L1000"), drain(c));
            assertEquals(0, c.stats().tapeEnds());
            assertEquals(1, c.stats().coverageGaps());
        }
    }

    @Test
    void overlappingSegmentNewestWins() {
        TestTapes.writeSegment(dir, M, 0, 1, List.of(
                rec(M, 100, 100, true, ""), rec(M, 200, 200, false, ""), rec(M, 300, 300, false, ""),
                rec(M, 400, 400, false, "")));
        TestTapes.writeSegment(dir, M, 240, 2, List.of(rec(M, 250, 250, true, ""), rec(M, 260, 260, false, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C100/100", "C200/200", "C250/250", "C260/260", "L260"), drain(c));
            assertEquals(1, c.stats().overlaps());
            assertEquals(0, c.stats().coverageGaps());
        }
    }

    @Test
    void overlapAtTheSameMillisecondSwitchesToo() {
        TestTapes.writeSegment(dir, M, 0, 1, List.of(rec(M, 100, 100, true, ""), rec(M, 250, 250, false, "")));
        TestTapes.writeSegment(dir, M, 240, 2, List.of(rec(M, 250, 251, true, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C100/100", "C250/250", "L250"), drain(c));
            assertEquals(1, c.stats().overlaps());
        }
    }

    @Test
    void laterSegmentWhoseFirstRecordIsEarlierReplacesTheWholeEarlierOne() {
        // so time cannot go backwards across a boundary: the overlap rule catches it first
        TestTapes.writeSegment(dir, M, 0, 1, List.of(rec(M, 30_000, 1_000, true, "")));
        TestTapes.writeSegment(dir, M, 60_000, 2, List.of(rec(M, 29_000, 60_001, true, "")));
        try (MarketCursor c = cursor()) {
            assertEquals(List.of("C29000/29000", "L29000"), drain(c));
            assertEquals(1, c.stats().overlaps());
            assertEquals(0, c.stats().ptClamped());
        }
    }

    @Test
    void segmentsOfAnotherMarketAreRefused() {
        Path p = TestTapes.writeSegment(dir, "1.8", 0, 1, List.of(rec("1.8", 1, 1, true, "")));
        assertThrows(IllegalArgumentException.class,
                () -> new MarketCursor(M, List.of(SegmentFile.parse(p).orElseThrow()), 10_000));
    }

    @Test
    void emptyMarketIsExhaustedAtOnce() {
        try (MarketCursor c = new MarketCursor(M, List.of(), 10_000)) {
            assertFalse(c.hasNext());
        }
    }
}
