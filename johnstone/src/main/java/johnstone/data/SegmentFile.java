package johnstone.data;

import java.nio.file.Path;
import java.util.Comparator;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One recording session of one market: {@code <marketId>.<unixNanos, 19 digits>-<seq>.jsonl.gz}.
 * {@code openedNanos} is gemmell's local clock when the file was opened. Sorting a market's
 * files by name sorts them in time. The same name ending {@code .jsonl} (not compressed) is
 * accepted too: hand-made test tapes are committed that way; gemmell never writes one.
 */
public record SegmentFile(String marketId, long openedNanos, int seq, Path path) implements Comparable<SegmentFile> {
    private static final Pattern NAME = Pattern.compile("^(\\d+\\.\\d+)\\.(\\d{19})-(\\d+)\\.jsonl(\\.gz)?$");
    private static final Comparator<SegmentFile> ORDER = Comparator.comparing(SegmentFile::marketId)
            .thenComparingLong(SegmentFile::openedNanos)
            .thenComparingInt(SegmentFile::seq);

    /** Empty for anything that is not a segment file name (derived caches, other files). */
    public static Optional<SegmentFile> parse(Path p) {
        Path name = p.getFileName();
        if (name == null) {
            return Optional.empty();
        }
        Matcher m = NAME.matcher(name.toString());
        if (!m.matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(new SegmentFile(m.group(1), Long.parseLong(m.group(2)), Integer.parseInt(m.group(3)), p));
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    /** True for a gzip segment ({@code .jsonl.gz}), false for plain text ({@code .jsonl}). */
    public boolean gzipped() {
        return path.getFileName().toString().endsWith(".gz");
    }

    /** The time the recorder opened the file, unix milliseconds on gemmell's clock. */
    public long openedMs() {
        return openedNanos / 1_000_000L;
    }

    @Override
    public int compareTo(SegmentFile o) {
        return ORDER.compare(this, o);
    }
}
