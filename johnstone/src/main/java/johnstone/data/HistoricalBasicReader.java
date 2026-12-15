package johnstone.data;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;

/**
 * One historical BASIC file as a market's feed (DESIGN.md 2.5). Each line is a whole
 * {@code mcm}; every element of its {@code mc} for this file's market becomes one change with
 * {@code ptMs = recvMs = pt}, the first of the file an image, and only {@code id} and {@code ltp}
 * kept of each runner change. Event time = max(pt, the previous event time) (quirk 4). A
 * truncated or corrupt bzip2 stream ends the file at its last complete line, counted, never an
 * error. The feed ends with a {@code CoverageLost(tapeEnd = true)} at the last event time: there
 * are no holes inside a file.
 */
final class HistoricalBasicReader implements MarketFeed {
    private final Path path;
    private final String marketId;
    private final HistoricalBasicTape.Counts counts;
    private List<TapeItem> items;
    private int next;

    HistoricalBasicReader(Path path, String marketId, HistoricalBasicTape.Counts counts) {
        this.path = path;
        this.marketId = marketId;
        this.counts = counts;
    }

    @Override
    public String marketId() {
        return marketId;
    }

    @Override
    public boolean hasNext() {
        load();
        return next < items.size();
    }

    @Override
    public TapeItem next() {
        if (!hasNext()) {
            throw new NoSuchElementException(marketId + " is exhausted");
        }
        return items.get(next++);
    }

    @Override
    public void close() {
        items = List.of();
        next = 0;
    }

    private void load() {
        if (items != null) {
            return;
        }
        items = new ArrayList<>();
        RecordParser parser = new RecordParser();
        long last = Long.MIN_VALUE;
        boolean first = true;
        for (byte[] line : lines(path, counts, false)) {
            List<MarketChange> changes;
            try {
                changes = parser.parseMcm(line, 0, line.length, marketId);
            } catch (MalformedRecordException e) {
                counts.badLines++;
                continue;
            }
            for (MarketChange c : changes) {
                if (first) {
                    c = new MarketChange(c.marketId(), c.ptMs(), c.recvMs(), true, c.conflated(), c.definition(),
                            c.runners());
                    first = false;
                }
                last = Math.max(c.ptMs(), last);
                items.add(new TapeItem.Change(c, last));
            }
        }
        if (!items.isEmpty()) {
            items.add(new TapeItem.CoverageLost(marketId, last, true));
        }
    }

    /** The file's first change for the market, or null; reads only as far as it needs. */
    static MarketChange first(Path path, String marketId, HistoricalBasicTape.Counts counts) {
        RecordParser parser = new RecordParser();
        for (byte[] line : lines(path, counts, true)) {
            try {
                List<MarketChange> changes = parser.parseMcm(line, 0, line.length, marketId);
                if (!changes.isEmpty()) {
                    return changes.getFirst();
                }
            } catch (MalformedRecordException e) {
                // counted when the file is replayed
            }
        }
        return null;
    }

    /**
     * The complete lines of a file. A stream that ends cleanly keeps an unterminated last line; a
     * truncated or corrupt one drops it and is counted. {@code firstOnly} stops after one line.
     */
    static List<byte[]> lines(Path path, HistoricalBasicTape.Counts counts, boolean firstOnly) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        boolean clean = true;
        try (InputStream raw = Files.newInputStream(path);
             BZip2CompressorInputStream in = new BZip2CompressorInputStream(new java.io.BufferedInputStream(raw),
                     true)) {
            byte[] buf = new byte[64 * 1024];
            while (true) {
                long before = in.getBytesRead();
                int n;
                try {
                    n = in.read(buf);
                } catch (IOException e) {
                    // read(byte[]) throws away what it had already copied into buf before the stream
                    // broke; the stream counts every byte it hands out, so keep those
                    bytes.write(buf, 0, (int) (in.getBytesRead() - before));
                    throw e;
                }
                if (n <= 0) {
                    break;
                }
                bytes.write(buf, 0, n);
                if (firstOnly && indexOf(buf, n) >= 0) {
                    break;
                }
            }
        } catch (IOException e) {
            clean = false;
            if (!firstOnly) {
                counts.truncatedFiles++;
            }
        }
        byte[] data = bytes.toByteArray();
        List<byte[]> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < data.length; i++) {
            if (data[i] == '\n') {
                add(out, data, start, i);
                start = i + 1;
                if (firstOnly) {
                    return out;
                }
            }
        }
        if (start < data.length && clean && !firstOnly) {
            add(out, data, start, data.length);
        } else if (start < data.length && clean && out.isEmpty()) {
            add(out, data, start, data.length);
        }
        return out;
    }

    private static void add(List<byte[]> out, byte[] data, int from, int to) {
        int end = to > from && data[to - 1] == '\r' ? to - 1 : to;
        boolean blank = true;
        for (int i = from; i < end && blank; i++) {
            blank = Character.isWhitespace(data[i]);
        }
        if (!blank) {
            out.add(java.util.Arrays.copyOfRange(data, from, end));
        }
    }

    private static int indexOf(byte[] buf, int n) {
        for (int i = 0; i < n; i++) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return -1;
    }
}
