package johnstone.data;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;

/**
 * Reads one segment's records in file order. A segment cut when gemmell stopped has no gzip
 * trailer (quirk 1): every complete line is returned, the end of input is swallowed, a partial
 * last line is dropped and counted, and the segment is marked truncated. Lines have no length
 * cap (an image can be hundreds of kilobytes).
 */
public final class SegmentReader implements AutoCloseable {
    private static final int BUFFER = 64 * 1024;

    private final SegmentFile file;
    private final RecordParser parser = new RecordParser();
    private InputStream in;
    private final byte[] buf = new byte[BUFFER];
    private int pos;
    private int limit;
    private boolean eof;

    /** A line that spans buffer refills is assembled here. */
    private byte[] carry = new byte[BUFFER];
    private int carryLen;

    private long records;
    private long badLines;
    private boolean truncated;
    private long partialLines;

    public SegmentReader(SegmentFile f) {
        this.file = f;
        try {
            this.in = f.gzipped() ? new GZIPInputStream(Files.newInputStream(f.path()), BUFFER)
                    : Files.newInputStream(f.path());
        } catch (EOFException | ZipException e) {
            truncated = true;
            eof = true;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot open " + f.path(), e);
        }
    }

    public SegmentFile file() {
        return file;
    }

    /** The next record, or null at the end of the segment. */
    public MarketChange next() {
        while (true) {
            int nl = indexOfNewline();
            if (nl >= 0) {
                MarketChange c;
                if (carryLen == 0) {
                    c = parseOrNull(buf, pos, nl - pos);
                } else {
                    append(buf, pos, nl - pos);
                    c = parseOrNull(carry, 0, carryLen);
                    carryLen = 0;
                }
                pos = nl + 1;
                if (c != null) {
                    return c;
                }
                continue;
            }
            // No newline in what is buffered: keep it and read more.
            append(buf, pos, limit - pos);
            pos = limit;
            if (!fill()) {
                return lastLine();
            }
        }
    }

    public ReadStats stats() {
        return new ReadStats(records, badLines, truncated, partialLines, parser.offLadderLevels());
    }

    @Override
    public void close() {
        if (in != null) {
            try {
                in.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            } finally {
                in = null;
                eof = true;
            }
        }
    }

    private MarketChange lastLine() {
        if (carryLen == 0) {
            return null;
        }
        int len = carryLen;
        carryLen = 0;
        if (truncated) {
            // gemmell writes whole lines; an unterminated tail of a cut segment is incomplete.
            partialLines++;
            return null;
        }
        return parseOrNull(carry, 0, len);
    }

    private MarketChange parseOrNull(byte[] b, int off, int len) {
        if (isBlank(b, off, len)) {
            return null;
        }
        try {
            MarketChange c = parser.parse(b, off, len);
            records++;
            return c;
        } catch (MalformedRecordException e) {
            badLines++;
            return null;
        }
    }

    private int indexOfNewline() {
        for (int i = pos; i < limit; i++) {
            if (buf[i] == '\n') {
                return i;
            }
        }
        return -1;
    }

    /** Refills the buffer; false at the end of input, including a truncated end. */
    private boolean fill() {
        if (eof) {
            return false;
        }
        try {
            int n = in.read(buf, 0, buf.length);
            if (n < 0) {
                eof = true;
                return false;
            }
            pos = 0;
            limit = n;
            return true;
        } catch (EOFException | ZipException e) {
            truncated = true;
            eof = true;
            return false;
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + file.path(), e);
        }
    }

    private void append(byte[] b, int off, int len) {
        if (len == 0) {
            return;
        }
        if (carryLen + len > carry.length) {
            carry = Arrays.copyOf(carry, Math.max(carry.length * 2, carryLen + len));
        }
        System.arraycopy(b, off, carry, carryLen, len);
        carryLen += len;
    }

    private static boolean isBlank(byte[] b, int off, int len) {
        for (int i = off; i < off + len; i++) {
            byte c = b[i];
            if (c != ' ' && c != '\r' && c != '\t') {
                return false;
            }
        }
        return true;
    }
}
