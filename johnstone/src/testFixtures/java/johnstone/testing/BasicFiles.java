package johnstone.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;

/**
 * Hand-made Betfair historical BASIC files (DESIGN.md 2.5), compressed here: no Betfair file is
 * committed. Runners are 11 (home), 22 (away) and 58805 (the draw).
 */
public final class BasicFiles {
    private BasicFiles() {}

    /** A historical file name ending {@code _<marketId>.bz2}. */
    public static String fileName(String marketId) {
        return "_xds_nfs_edp_processed_BASIC_2030_Jan_01_12345_" + marketId + ".bz2";
    }

    public static byte[] bz2(List<String> lines) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (BZip2CompressorOutputStream out = new BZip2CompressorOutputStream(bytes)) {
            out.write(String.join("", lines.stream().map(l -> l + "\n").toList()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return bytes.toByteArray();
    }

    /** One market's file of {@code mcm} lines. */
    public static Path write(Path dir, String marketId, List<String> lines) {
        return write(dir, fileName(marketId), bz2(lines));
    }

    public static Path write(Path dir, String name, byte[] content) {
        try {
            return Files.write(dir.resolve(name), content);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** {@code complete} as one bzip2 stream, then {@code cut} as a second stream cut off half-way. */
    public static Path writeTruncated(Path dir, String marketId, List<String> complete, List<String> cut) {
        byte[] first = bz2(complete);
        byte[] second = bz2(cut);
        int keep = second.length / 2;
        byte[] both = Arrays.copyOf(first, first.length + keep);
        System.arraycopy(second, 0, both, first.length, keep);
        return write(dir, fileName(marketId), both);
    }

    /** {@code {"op":"mcm","clk":"1","pt":pt,"mc":[elements]}}. */
    public static String mcm(long pt, String... elements) {
        return "{\"op\":\"mcm\",\"clk\":\"1\",\"pt\":" + pt + ",\"mc\":[" + String.join(",", elements) + "]}";
    }

    /** An mc element with a definition carrying names; {@code winner} null, or 11, 22, 58805 when CLOSED. */
    public static String def(String marketId, String status, boolean inPlay, String marketTime, String eventName,
                             String home, String away, Long winner) {
        return "{\"id\":\"" + marketId + "\",\"marketDefinition\":{\"bspMarket\":false,\"numberOfWinners\":1,"
                + "\"bettingType\":\"ODDS\",\"marketType\":\"MATCH_ODDS\",\"marketTime\":\"" + marketTime + "\","
                + "\"inPlay\":" + inPlay + ",\"betDelay\":" + (inPlay ? 5 : 0) + ",\"status\":\"" + status + "\","
                + "\"runners\":[" + runner(11, 1, home, winner) + "," + runner(22, 2, away, winner) + ","
                + runner(58805, 3, "The Draw", winner) + "],\"name\":\"Match Odds\",\"eventName\":\"" + eventName
                + "\"}}";
    }

    private static String runner(long id, int sortPriority, String name, Long winner) {
        String status = winner == null ? "ACTIVE" : winner == id ? "WINNER" : "LOSER";
        return "{\"status\":\"" + status + "\",\"sortPriority\":" + sortPriority + ",\"id\":" + id + ",\"name\":\""
                + name + "\"}";
    }

    /** An mc element with one runner's last traded price. */
    public static String ltp(String marketId, long selectionId, String price) {
        return "{\"id\":\"" + marketId + "\",\"rc\":[{\"ltp\":" + price + ",\"id\":" + selectionId + "}]}";
    }
}
