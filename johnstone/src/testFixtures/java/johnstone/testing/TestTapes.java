package johnstone.testing;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** Writes hand-made tapes (gzip NDJSON segments with gemmell's file names) and finds the synthetic ones. */
public final class TestTapes {
    /**
     * The repository's {@code testdata/} directory: the build passes it as the system property
     * {@code testdata}; run from a project directory, it is {@code ../testdata}.
     */
    public static final Path TESTDATA = Path.of(System.getProperty("testdata", "../testdata"));

    /**
     * The synthetic fixture tape (two scripted markets, {@code tools/tapegen.py}): market
     * {@value #F1} in-play from its first record, five segments and four holes, settled; market
     * {@value #F2} invisible until its first real definition, one hole, unsettled.
     */
    public static final Path FIXTURE_TAPE = TESTDATA.resolve("fixture");

    /** The synthetic league tape: sixteen made-up matches over four days, with a catalogue. */
    public static final Path LEAGUE_TAPE = TESTDATA.resolve("league");

    public static final String F1 = "9.000000001";
    public static final String F2 = "9.000000002";

    private TestTapes() {}

    /** A segment file name: {@code <marketId>.<openedMs as 19-digit nanos>-<seq>.jsonl.gz}. */
    public static String segmentName(String marketId, long openedMs, int seq) {
        return String.format("%s.%019d-%d.jsonl.gz", marketId, openedMs * 1_000_000L, seq);
    }

    /** Writes a complete segment (with its gzip trailer). */
    public static Path writeSegment(Path dir, String marketId, long openedMs, int seq, List<String> lines) {
        Path p = dir.resolve(segmentName(marketId, openedMs, seq));
        try {
            Files.write(p, gzip(String.join("", lines.stream().map(l -> l + "\n").toList())));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return p;
    }

    /**
     * Writes a segment the way gemmell leaves one when it stops: the lines so far are
     * sync-flushed, then the stream is cut with no trailer, part-way into {@code tail}.
     */
    public static Path writeTruncatedSegment(Path dir, String marketId, long openedMs, int seq, List<String> lines,
                                             String tail) {
        Path p = dir.resolve(segmentName(marketId, openedMs, seq));
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            GZIPOutputStream gz = new GZIPOutputStream(bytes, true);
            for (String l : lines) {
                gz.write((l + "\n").getBytes(StandardCharsets.UTF_8));
            }
            gz.write(tail.getBytes(StandardCharsets.UTF_8));
            gz.flush(); // sync flush: everything so far is decodable, but there is no trailer
            Files.write(p, bytes.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return p;
    }

    /**
     * The newline-terminated lines of a segment, read the way gemmell's reader does: a missing
     * trailer ends the stream and an unterminated tail is dropped.
     */
    public static List<String> rawLines(Path segment) {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(Files.newInputStream(segment))) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) {
                text.write(buf, 0, n);
            }
        } catch (EOFException e) {
            // truncated: keep what was inflated
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        String s = text.toString(StandardCharsets.UTF_8);
        int end = s.lastIndexOf('\n');
        return end < 0 ? List.of() : List.of(s.substring(0, end).split("\n", -1));
    }

    /**
     * What a command printed, with its lines ended by {@code \n}: {@code println} ends them with
     * the platform's separator, which is {@code \r\n} on Windows.
     */
    public static String lines(ByteArrayOutputStream printed) {
        return printed.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** The bytes of a complete gzip file cut off {@code dropBytes} before its end. */
    public static byte[] cut(byte[] gz, int dropBytes) {
        return Arrays.copyOf(gz, gz.length - dropBytes);
    }

    public static byte[] gzip(String text) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (OutputStream gz = new GZIPOutputStream(bytes)) {
            gz.write(text.getBytes(StandardCharsets.UTF_8));
        }
        return bytes.toByteArray();
    }

    /** A record line: {@code {"r":recv,"pt":pt,"img":img,"mc":{"id":market<,body>}}}. */
    public static String rec(String marketId, long pt, long recv, boolean img, String mcBody) {
        String body = mcBody.isEmpty() ? "" : "," + mcBody;
        return "{\"r\":" + recv + ",\"pt\":" + pt + ",\"img\":" + img + ",\"mc\":{\"id\":\"" + marketId + "\"" + body + "}}";
    }

    /** A definition with three runners (11 home, 22 away, 58805 the draw). */
    public static String definition(String status, boolean inPlay, int betDelay, String marketTime) {
        return "\"marketDefinition\":{\"status\":\"" + status + "\",\"inPlay\":" + inPlay + ",\"betDelay\":" + betDelay
                + ",\"marketTime\":\"" + marketTime + "\",\"marketType\":\"MATCH_ODDS\",\"version\":1,"
                + "\"priceLadderDefinition\":{\"type\":\"CLASSIC\"},\"runners\":["
                + "{\"status\":\"ACTIVE\",\"sortPriority\":1,\"id\":11},"
                + "{\"status\":\"ACTIVE\",\"sortPriority\":2,\"id\":22},"
                + "{\"status\":\"ACTIVE\",\"sortPriority\":3,\"id\":58805}]}";
    }
}
