package johnstone.data;

import java.util.List;
import java.util.NoSuchElementException;

/**
 * One market's records across its segments, in file order, with the reading quirks applied:
 *
 * <ul>
 *   <li>4: event time = max(pt, previous event time of the market); records are never re-sorted.
 *   <li>6: records before a segment's first image are dropped.
 *   <li>7: a segment boundary is a coverage hole ({@link TapeItem.CoverageLost} at the last
 *       record's event time) unless the next file opened within {@code bridgeGapMs} of the last
 *       record's receive time. Coverage resumes at the next image.
 *   <li>8: newest segment wins: before delivering a record of segment i, if segment i+1's first
 *       record is at or before it, the rest of segment i is abandoned.
 * </ul>
 *
 * After the last segment, if the market is covered, one more {@link TapeItem.CoverageLost}
 * ({@code tapeEnd}) at the last record's event time: coverage is lost for good, so a market whose
 * recording stopped never stays tradable against its frozen last book.
 */
public final class MarketCursor implements MarketFeed {
    public static final long DEFAULT_BRIDGE_GAP_MS = 10_000;

    private final String marketId;
    private final List<SegmentFile> segments;
    private final long bridgeGapMs;

    private int index = -1;
    private SegmentReader current;
    /** A record of the current segment already read (the first one, read ahead for overlap checks). */
    private MarketChange buffered;
    private SegmentReader following;
    private MarketChange followingFirst;

    private boolean seenImage;
    private boolean covered;
    private long lastEventMs = Long.MIN_VALUE;
    private long lastRecvMs = Long.MIN_VALUE;
    private TapeItem pending;
    private boolean done;

    private ReadStats readStats = ReadStats.ZERO;
    private int truncatedSegments;
    private long ptClamped;
    private long deltasBeforeImage;
    private long coverageGaps;
    private long overlaps;
    private long boundaries;
    private long tapeEnds;

    public MarketCursor(String marketId, List<SegmentFile> segments, long bridgeGapMs) {
        this.marketId = marketId;
        this.segments = List.copyOf(segments);
        this.bridgeGapMs = bridgeGapMs;
        for (SegmentFile s : this.segments) {
            if (!s.marketId().equals(marketId)) {
                throw new IllegalArgumentException(s.path() + " is not a segment of " + marketId);
            }
        }
    }

    @Override
    public String marketId() {
        return marketId;
    }

    /** Time of the next item, Long.MAX_VALUE when exhausted. */
    public long peekTimeMs() {
        TapeItem p = peek();
        return p == null ? Long.MAX_VALUE : p.timeMs();
    }

    /** The next item without consuming it, or null when exhausted. */
    public TapeItem peek() {
        if (pending == null && !done) {
            pending = advance();
            if (pending == null) {
                done = true;
            }
        }
        return pending;
    }

    @Override
    public TapeItem next() {
        TapeItem p = peek();
        if (p == null) {
            throw new NoSuchElementException(marketId + " is exhausted");
        }
        pending = null;
        return p;
    }

    @Override
    public boolean hasNext() {
        return peek() != null;
    }

    private TapeItem advance() {
        while (true) {
            if (current == null && !startNextSegment()) {
                return null;
            }
            MarketChange c = buffered != null ? buffered : current.next();
            buffered = null;
            if (c == null) {
                TapeItem lost = finishSegment();
                if (lost != null) {
                    return lost;
                }
                continue;
            }
            if (followingFirst != null && followingFirst.ptMs() <= c.ptMs()) {
                overlaps++;
                closeCurrent();
                continue;
            }
            if (!seenImage && !c.image()) {
                deltasBeforeImage++;
                continue;
            }
            if (c.image()) {
                seenImage = true;
                covered = true;
            }
            lastRecvMs = c.recvMs();
            long t = c.ptMs();
            if (t < lastEventMs) {
                ptClamped++;
                t = lastEventMs;
            }
            lastEventMs = t;
            return new TapeItem.Change(c, t);
        }
    }

    /** The current segment ran out: a hole before the next one unless it is bridged, or the tape's end. */
    private TapeItem finishSegment() {
        closeCurrent();
        if (!covered) {
            return null;
        }
        if (index + 1 >= segments.size()) {
            tapeEnds++;
            covered = false;
            return new TapeItem.CoverageLost(marketId, lastEventMs, true);
        }
        long nextOpenMs = segments.get(index + 1).openedMs();
        if (nextOpenMs - lastRecvMs <= bridgeGapMs) {
            return null;
        }
        coverageGaps++;
        covered = false;
        return new TapeItem.CoverageLost(marketId, lastEventMs, false);
    }

    private boolean startNextSegment() {
        if (index + 1 >= segments.size()) {
            return false;
        }
        index++;
        if (index > 0) {
            boundaries++;
        }
        if (following != null) {
            current = following;
            buffered = followingFirst;
        } else {
            current = new SegmentReader(segments.get(index));
            buffered = null;
        }
        following = null;
        followingFirst = null;
        seenImage = false;
        if (index + 1 < segments.size()) {
            following = new SegmentReader(segments.get(index + 1));
            followingFirst = following.next();
        }
        return true;
    }

    private void closeCurrent() {
        if (current != null) {
            current.close();
            ReadStats s = current.stats();
            readStats = readStats.plus(s);
            if (s.truncated()) {
                truncatedSegments++;
            }
            current = null;
            buffered = null;
        }
    }

    @Override
    public void close() {
        closeCurrent();
        if (following != null) {
            following.close();
            following = null;
            followingFirst = null;
        }
        done = true;
        pending = null;
    }

    /** Reading counts so far, over the segments finished or abandoned. */
    public CursorStats stats() {
        return new CursorStats(index + 1, readStats, truncatedSegments, ptClamped, deltasBeforeImage, boundaries,
                coverageGaps, overlaps, tapeEnds);
    }

    /**
     * @param segmentsStarted segments the cursor has begun reading
     * @param read            summed over finished or abandoned segments
     * @param coverageGaps    holes between segments (not the tape end)
     * @param tapeEnds        1 once the end of a covered market's last segment has been yielded
     */
    public record CursorStats(int segmentsStarted, ReadStats read, int truncatedSegments, long ptClamped,
                              long deltasBeforeImage, long boundaries, long coverageGaps, long overlaps,
                              long tapeEnds) {}
}
