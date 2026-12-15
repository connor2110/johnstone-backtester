package johnstone.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * A directory of gemmell raw-stream segments. Only {@code *.jsonl.gz} (and plain {@code *.jsonl})
 * files with a segment name are read; anything else (derived caches, a bets file) is ignored.
 */
public final class Tape implements TapeSource {
    private final Path dir;
    private final Map<String, List<SegmentFile>> segments;
    private final List<String> marketIds;
    private final Map<String, Long> startTimes = new HashMap<>();

    private Tape(Path dir, Map<String, List<SegmentFile>> segments) {
        this.dir = dir;
        this.segments = segments;
        this.marketIds = List.copyOf(segments.keySet());
    }

    public static Tape open(Path dir) {
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("not a directory: " + dir);
        }
        TreeMap<String, List<SegmentFile>> byMarket = new TreeMap<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".jsonl.gz")
                            || p.getFileName().toString().endsWith(".jsonl"))
                    .map(SegmentFile::parse)
                    .flatMap(Optional::stream)
                    .forEach(s -> byMarket.computeIfAbsent(s.marketId(), k -> new ArrayList<>()).add(s));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + dir, e);
        }
        TreeMap<String, List<SegmentFile>> sorted = new TreeMap<>();
        byMarket.forEach((id, list) -> sorted.put(id, list.stream().sorted().toList()));
        return new Tape(dir, sorted);
    }

    public Path dir() {
        return dir;
    }

    @Override
    public DataCapabilities capabilities() {
        return DataCapabilities.FULL;
    }

    /** Market ids, sorted. */
    @Override
    public List<String> marketIds() {
        return marketIds;
    }

    /** A market's segments in file-name (time) order; empty for an unknown market. */
    public List<SegmentFile> segments(String marketId) {
        return segments.getOrDefault(marketId, List.of());
    }

    public int segmentCount() {
        return segments.values().stream().mapToInt(List::size).sum();
    }

    /**
     * The pt of the first record of the market's first segment (one line is read, then cached).
     * Long.MAX_VALUE if the market has no readable record.
     */
    @Override
    public long startTimeMs(String marketId) {
        Long cached = startTimes.get(marketId);
        if (cached != null) {
            return cached;
        }
        long t = Long.MAX_VALUE;
        for (SegmentFile s : segments(marketId)) {
            try (SegmentReader r = new SegmentReader(s)) {
                MarketChange first = r.next();
                if (first != null) {
                    t = first.ptMs();
                    break;
                }
            }
        }
        startTimes.put(marketId, t);
        return t;
    }

    /**
     * What identifies the tape read, for config.json: {@code source}, {@code files} (segments),
     * {@code bytes} (their total size) and {@code name_hash} (sha256 hex of the sorted file names
     * joined by a newline). No path, no time: two runs over the same files give the same text.
     */
    @Override
    public Map<String, String> fingerprint() {
        List<Path> files = new ArrayList<>();
        segments.values().forEach(list -> list.forEach(seg -> files.add(seg.path())));
        return fingerprint("gemmell", files);
    }

    /** The fingerprint of a list of files (any source). */
    public static Map<String, String> fingerprint(String source, List<Path> files) {
        List<String> names = files.stream().map(p -> p.getFileName().toString()).sorted().toList();
        long bytes = 0;
        for (Path p : files) {
            try {
                bytes += Files.size(p);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot read the size of " + p, e);
            }
        }
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("source", source);
        m.put("files", Integer.toString(names.size()));
        m.put("bytes", Long.toString(bytes));
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(String.join("\n", names).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            m.put("name_hash", java.util.HexFormat.of().formatHex(h));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        return m;
    }

    /** The market's cursor, with the bridge gap of the engine's settings. */
    @Override
    public MarketFeed open(String marketId, long bridgeGapMs) {
        return cursor(marketId, bridgeGapMs);
    }

    /** gemmell's tape carries no names: a catalogue CSV supplies them. */
    @Override
    public Catalogue catalogue() {
        return Catalogue.EMPTY;
    }

    public MarketCursor cursor(String marketId, long bridgeGapMs) {
        return new MarketCursor(marketId, segments(marketId), bridgeGapMs);
    }
}
