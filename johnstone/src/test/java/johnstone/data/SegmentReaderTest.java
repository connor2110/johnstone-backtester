package johnstone.data;

import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentReaderTest {
    @TempDir
    Path dir;

    private static List<MarketChange> readAll(SegmentReader r) {
        List<MarketChange> out = new ArrayList<>();
        for (MarketChange c; (c = r.next()) != null; ) {
            out.add(c);
        }
        return out;
    }

    @Test
    void completeSegmentReadsEveryLine() {
        Path p = TestTapes.writeSegment(dir, "1.5", 1000, 1, List.of(
                rec("1.5", 10, 11, true, ""), "", rec("1.5", 20, 21, false, ""), rec("1.5", 30, 31, false, "")));
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(p).orElseThrow())) {
            assertEquals(List.of(10L, 20L, 30L), readAll(r).stream().map(MarketChange::ptMs).toList());
            assertNull(r.next());
            assertEquals(new ReadStats(3, 0, false, 0, 0), r.stats());
        }
    }

    @Test
    void segmentCutWithoutTrailerKeepsCompleteLinesAndDropsThePartialOne() {
        Path p = TestTapes.writeTruncatedSegment(dir, "1.5", 1000, 1,
                List.of(rec("1.5", 10, 11, true, ""), rec("1.5", 20, 21, false, "")),
                "{\"r\":31,\"pt\":30,\"img\":fal");
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(p).orElseThrow())) {
            assertEquals(List.of(10L, 20L), readAll(r).stream().map(MarketChange::ptMs).toList());
            assertEquals(new ReadStats(2, 0, true, 1, 0), r.stats());
        }
    }

    @Test
    void aFixtureSegmentCutMidMemberReturnsAPrefixOfItsLines() throws IOException {
        Path real;
        try (java.util.stream.Stream<Path> files = Files.list(TestTapes.FIXTURE_TAPE)) {
            real = files.filter(p -> p.getFileName().toString().startsWith(TestTapes.F2 + ".")).sorted().findFirst()
                    .orElseThrow();
        }
        byte[] gz = Files.readAllBytes(real);
        List<MarketChange> all;
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(real).orElseThrow())) {
            all = readAll(r);
        }
        Path cut = dir.resolve(real.getFileName());
        Files.write(cut, TestTapes.cut(gz, gz.length / 2));

        try (SegmentReader r = new SegmentReader(SegmentFile.parse(cut).orElseThrow())) {
            List<MarketChange> got = readAll(r);
            assertTrue(r.stats().truncated());
            assertTrue(got.size() > 20 && got.size() < all.size(), "read " + got.size() + " of " + all.size());
            assertEquals(all.subList(0, got.size()), got);
            assertEquals(0, r.stats().badLines());
            assertEquals(1, r.stats().partialLines());
        }
    }

    @Test
    void emptyAndHeaderlessFilesAreTruncatedNotFatal() throws IOException {
        Path empty = dir.resolve(TestTapes.segmentName("1.5", 1000, 1));
        Files.write(empty, new byte[0]);
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(empty).orElseThrow())) {
            assertNull(r.next());
            assertTrue(r.stats().truncated());
        }
    }

    @Test
    void badLinesAreCountedAndSkipped() {
        Path p = TestTapes.writeSegment(dir, "1.5", 1000, 1,
                List.of(rec("1.5", 10, 11, true, ""), "{not json", rec("1.5", 20, 21, false, "")));
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(p).orElseThrow())) {
            assertEquals(2, readAll(r).size());
            assertEquals(1, r.stats().badLines());
        }
    }

    @Test
    void imageLongerThanTheBufferIsRead() {
        StringBuilder levels = new StringBuilder();
        for (int i = 0; i < 20_000; i++) {
            levels.append(i == 0 ? "" : ",").append("[1.01,").append(i).append(".5]");
        }
        Path p = TestTapes.writeSegment(dir, "1.5", 1000, 1,
                List.of(rec("1.5", 10, 11, true, "\"rc\":[{\"id\":1,\"atb\":[" + levels + "]}]")));
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(p).orElseThrow())) {
            assertEquals(20_000, r.next().runners().getFirst().atb().size());
        }
    }

    @Test
    void segmentNamesAreParsedStrictly() {
        SegmentFile s = SegmentFile.parse(Path.of("x/9.000000001.1898697719993456789-42.jsonl.gz")).orElseThrow();
        assertEquals("9.000000001", s.marketId());
        assertEquals(1898697719993456789L, s.openedNanos());
        assertEquals(1898697719993L, s.openedMs());
        assertEquals(42, s.seq());
        assertFalse(SegmentFile.parse(Path.of("9.000000001.traded_by_price.5.json")).isPresent());
        assertFalse(SegmentFile.parse(Path.of("9.000000001.189869771999345678-42.jsonl.gz")).isPresent()); // 18 digits
        assertTrue(s.gzipped());
        SegmentFile plain = SegmentFile.parse(Path.of("9.000000001.1898697719993456789-42.jsonl")).orElseThrow();
        assertFalse(plain.gzipped()); // plain text, how hand-made test tapes are committed
        assertEquals(42, plain.seq());
        assertFalse(SegmentFile.parse(Path.of("9.000000001.1898697719993456789-42.json")).isPresent());
        assertFalse(SegmentFile.parse(Path.of("9.000000001.1898697719993456789-42.jsonl.bz2")).isPresent());
        assertFalse(SegmentFile.parse(Path.of("9.000000001.csv")).isPresent());
    }

    @Test
    void plainTextSegmentReadsEveryLine() throws IOException {
        Path p = dir.resolve(TestTapes.segmentName("1.5", 1000, 1).replace(".jsonl.gz", ".jsonl"));
        Files.writeString(p, rec("1.5", 10, 11, true, "") + "\n\n" + rec("1.5", 20, 21, false, "") + "\r\n"
                + rec("1.5", 30, 31, false, "")); // no newline at the end: not truncated, so the last line counts
        try (SegmentReader r = new SegmentReader(SegmentFile.parse(p).orElseThrow())) {
            assertEquals(List.of(10L, 20L, 30L), readAll(r).stream().map(MarketChange::ptMs).toList());
            assertEquals(new ReadStats(3, 0, false, 0, 0), r.stats());
        }
        Files.writeString(dir.resolve("bets.csv"), "market_id\n");
        Tape tape = Tape.open(dir);
        assertEquals(List.of("1.5"), tape.marketIds());
        assertEquals(10, tape.startTimeMs("1.5"));
    }

    @Test
    void tapeIgnoresFilesThatAreNotSegments() throws IOException {
        TestTapes.writeSegment(dir, "1.5", 2000, 2, List.of(rec("1.5", 50, 51, true, "")));
        TestTapes.writeSegment(dir, "1.5", 1000, 9, List.of(rec("1.5", 40, 41, true, "")));
        Files.writeString(dir.resolve("1.5.traded_by_price.5.json"), "{}");
        Files.writeString(dir.resolve("notes.jsonl.gz"), "x");
        Tape tape = Tape.open(dir);
        assertEquals(List.of("1.5"), tape.marketIds());
        assertEquals(List.of(9, 2), tape.segments("1.5").stream().map(SegmentFile::seq).toList()); // time order, not seq
        assertEquals(40, tape.startTimeMs("1.5"));
    }
}
