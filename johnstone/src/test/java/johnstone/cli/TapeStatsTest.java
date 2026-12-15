package johnstone.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TapeStatsTest {
    private static Map<String, Long> expected(Object... kv) {
        Map<String, Long> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], ((Number) kv[i + 1]).longValue());
        }
        return m;
    }

    /** Figures for the two synthetic fixture markets. */
    @Test
    void fixtureTapeCounts() {
        Map<String, Long> got = TapeStatsCommand.count(Tape.open(TestTapes.FIXTURE_TAPE),
                MarketCursor.DEFAULT_BRIDGE_GAP_MS);
        assertEquals(expected("segments", 7, "markets", 2, "records", 665, "truncated_segments", 2, "bad_lines", 0,
                "partial_lines", 1, "images", 15, "synthetic_images", 8, "definitions", 13,
                "markets_with_definition", 2, "markets_with_result", 1, "pt_clamped", 3, "deltas_before_image", 1,
                "segment_boundaries", 5, "coverage_gaps", 5, "tape_ends", 2, "segment_overlaps", 0, "off_ladder_levels", 0),
                got);
    }

    @Test
    void commandPrintsOneKeyValuePerLine() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"tape-stats", "tape=" + TestTapes.FIXTURE_TAPE},
                new PrintStream(bytes, true, StandardCharsets.UTF_8), System.err);
        assertEquals(0, code);
        String out = TestTapes.lines(bytes);
        assertTrue(out.startsWith("segments=7\nmarkets=2\nrecords="), out);
    }

    @Test
    void unknownArgumentIsAUsageError() {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"tape-stats", "tape=x", "tapes=y"}, System.out,
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(2, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("tapes"));
    }

    /** An I/O failure (here: the out directory is under a plain file) is one line and exit code 1. */
    @Test
    void anIoFailureIsOneLineAndExitCodeOne(@TempDir Path dir) throws java.io.IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        Path file = Files.writeString(dir.resolve("plain"), "x");
        int code = Main.run(new String[] {"run", "strategy=count", "tape=" + TestTapes.FIXTURE_TAPE,
                "out=" + file.resolve("out")}, new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        String text = err.toString(StandardCharsets.UTF_8);
        assertEquals(1, code, text);
        assertTrue(text.startsWith("error: cannot write ") && text.indexOf('\n') == text.length() - 1, text);
    }
}
