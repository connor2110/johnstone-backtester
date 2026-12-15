package clark.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.zip.GZIPOutputStream;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CursorMerge} on hand-made segments: Johnstone's cursor rules per market, the markets merged
 * in the event loop's order. Segment file times are nanoseconds; {@code r} is the receive time the
 * bridge rule compares the next file's opening with.
 */
class CursorMergeTest {
    private static final long BRIDGE_MS = 10_000;
    /** Times in the tests are offsets from here: segment names need a 19-digit nanosecond time. */
    private static final long B = 1_786_000_000_000L;

    @TempDir
    Path dir;

    private static String rec(String market, long pt, boolean img) {
        return "{\"r\":" + (B + pt) + ",\"pt\":" + (B + pt) + ",\"img\":" + img + ",\"mc\":{\"id\":\"" + market + "\"}}";
    }

    private void segment(String market, long openedMs, int seq, String... lines) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(b)) {
            z.write((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Files.write(dir.resolve(market + "." + ((B + openedMs) * 1_000_000L) + "-" + seq + ".jsonl.gz"), b.toByteArray());
    }

    private List<String> items(long fromMs, long toMs) {
        List<String> out = new ArrayList<>();
        try (CursorMerge m = CursorMerge.of(Tape.open(dir), BRIDGE_MS, Set.of(), B + fromMs, B + toMs)) {
            while (m.hasNext()) {
                CursorMerge.Item i = m.next();
                out.add((i.timeMs() - B) + " " + i.marketId() + (i.item() instanceof TapeItem.CoverageLost l
                        ? (l.tapeEnd() ? " END" : " HOLE") : ""));
            }
        }
        return out;
    }

    /**
     * 1.10: a delta before the first image (dropped), then 1000 and 3000; a second file opened 60 s
     * after the last receive time is a hole at 3000, and its records resume. 1.20 starts at 1000 too.
     * At 3000 the tape records of every market come before the coverage loss.
     */
    @Test
    void cursorRulesPerMarketAndTheLoopsOrderAcrossThem() throws IOException {
        segment("1.10", 900, 1, rec("1.10", 950, false), rec("1.10", 1000, true), rec("1.10", 3000, false));
        segment("1.10", 63_000, 2, rec("1.10", 63_000, true));
        segment("1.20", 900, 1, rec("1.20", 1000, true), rec("1.20", 3000, false));
        assertEquals(List.of("1000 1.10", "1000 1.20", "3000 1.10", "3000 1.20", "3000 1.10 HOLE", "3000 1.20 END",
                "63000 1.10", "63000 1.10 END"), items(-B, Long.MAX_VALUE - B));
    }

    /** A second file opened within the bridge gap is no hole. */
    @Test
    void aBridgedSegmentBoundaryIsNoHole() throws IOException {
        segment("1.10", 900, 1, rec("1.10", 1000, true));
        segment("1.10", 5_000, 2, rec("1.10", 5_000, true));
        assertEquals(List.of("1000 1.10", "5000 1.10", "5000 1.10 END"), items(-B, Long.MAX_VALUE - B));
    }

    /** from/to choose whole markets by their first recorded time, as Johnstone's run does. */
    @Test
    void fromAndToChooseMarketsByTheirFirstRecordedTime() throws IOException {
        segment("1.10", 900, 1, rec("1.10", 1000, true), rec("1.10", 9000, false));
        segment("1.20", 4900, 1, rec("1.20", 5000, true));
        assertEquals(List.of("5000 1.20", "5000 1.20 END"), items(2000, 6000));
        assertEquals(List.of("1000 1.10", "9000 1.10", "9000 1.10 END"), items(0, 2000));   // whole, 9000 included
    }
}
