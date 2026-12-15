package johnstone.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * A directory of Betfair's historical BASIC files (DESIGN.md 2.5): bzip2 NDJSON of whole
 * {@code mcm} messages, one file per market, definitions with names, and the last traded price as
 * the only market data. No ladders, no traded volume: capabilities
 * {@code (false, false, true, true)}, so fills come from the LTP fill model (4.8).
 *
 * <p>Files are the {@code *.bz2} directly in the directory whose name ends {@code _<marketId>.bz2};
 * anything else is ignored and counted, as is a second file for a market id already seen (in file
 * name order). At open the first record of each file is read once, for its start time and its
 * catalogue entry.
 */
public final class HistoricalBasicTape implements TapeSource {
    public static final DataCapabilities CAPABILITIES = new DataCapabilities(false, false, true, true);
    private static final Pattern NAME = Pattern.compile("_(1\\.\\d+)\\.bz2$");

    private final TreeMap<String, Path> files;
    private final Map<String, Long> startTimes;
    private final Catalogue catalogue;
    private final int ignoredFiles;
    private final int duplicateFiles;
    private final Counts counts = new Counts();

    /** What the readers met: truncated or corrupt streams, and lines that would not parse. */
    static final class Counts {
        int truncatedFiles;
        long badLines;
    }

    /**
     * @param files          market files read
     * @param ignoredFiles   files in the directory that are not a market file
     * @param duplicateFiles a second file for a market id already seen
     * @param truncatedFiles streams that ended early or were corrupt, so far
     * @param badLines       lines that would not parse, so far
     */
    public record BasicStats(int files, int ignoredFiles, int duplicateFiles, int truncatedFiles, long badLines) {}

    private HistoricalBasicTape(TreeMap<String, Path> files, Map<String, Long> startTimes, Catalogue catalogue,
                                int ignoredFiles, int duplicateFiles) {
        this.files = files;
        this.startTimes = startTimes;
        this.catalogue = catalogue;
        this.ignoredFiles = ignoredFiles;
        this.duplicateFiles = duplicateFiles;
    }

    public static HistoricalBasicTape open(Path dir) {
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("not a directory: " + dir);
        }
        List<Path> all;
        try (Stream<Path> s = Files.list(dir)) {
            // By the name itself: a Path's own order is case-blind on Windows, so the duplicate
            // that wins would differ from Linux (there 'Z' sorts before '_').
            all = s.filter(Files::isRegularFile).sorted(Comparator.comparing((Path p) -> p.getFileName().toString()))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("cannot list " + dir, e);
        }
        TreeMap<String, Path> files = new TreeMap<>();
        int ignored = 0;
        int duplicates = 0;
        for (Path p : all) {
            Matcher m = NAME.matcher(p.getFileName().toString());
            if (!m.find()) {
                ignored++;
            } else if (files.putIfAbsent(m.group(1), p) != null) {
                duplicates++;
            }
        }
        Map<String, Long> starts = new TreeMap<>();
        List<CatalogueEntry> entries = new ArrayList<>();
        Counts scratch = new Counts();
        for (Map.Entry<String, Path> e : files.entrySet()) {
            MarketChange first = HistoricalBasicReader.first(e.getValue(), e.getKey(), scratch);
            starts.put(e.getKey(), first == null ? Long.MAX_VALUE : first.ptMs());
            if (first != null && first.definition() != null && !first.definition().synthetic()) {
                entries.add(entry(e.getKey(), first.definition()));
            }
        }
        return new HistoricalBasicTape(files, starts, Catalogue.of(entries), ignored, duplicates);
    }

    /** From a file's first definition: kick-off, event name, and sortPriority 1, 2, 3 as home, away, draw. */
    static CatalogueEntry entry(String marketId, MarketDef d) {
        long[] ids = {-1, -1, -1};
        String[] names = new String[3];
        for (RunnerDef r : d.runners()) {
            if (r.sortPriority() >= 1 && r.sortPriority() <= 3) {
                ids[r.sortPriority() - 1] = r.selectionId();
                names[r.sortPriority() - 1] = r.name();
            }
        }
        return new CatalogueEntry(marketId, d.marketTimeMs(), null, d.eventName(), ids[0], names[0], ids[1], names[1],
                ids[2]);
    }

    @Override
    public DataCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<String> marketIds() {
        return List.copyOf(files.keySet());
    }

    @Override
    public long startTimeMs(String marketId) {
        return startTimes.getOrDefault(marketId, Long.MAX_VALUE);
    }

    @Override
    public MarketFeed open(String marketId, long bridgeGapMs) {
        Path p = files.get(marketId);
        if (p == null) {
            throw new IllegalArgumentException("no file for market " + marketId);
        }
        return new HistoricalBasicReader(p, marketId, counts);
    }

    @Override
    public Catalogue catalogue() {
        return catalogue;
    }

    @Override
    public Map<String, String> fingerprint() {
        return Tape.fingerprint("bf-basic", List.copyOf(files.values()));
    }

    public BasicStats stats() {
        return new BasicStats(files.size(), ignoredFiles, duplicateFiles, counts.truncatedFiles, counts.badLines);
    }
}
