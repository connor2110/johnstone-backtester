package clark.replay;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.PriorityQueue;
import java.util.function.Predicate;
import johnstone.data.MarketFeed;
import johnstone.data.TapeItem;
import johnstone.data.TapeSource;
import johnstone.engine.Event;

/**
 * A tape as Johnstone's event loop sees it, one item at a time: each market's own cursor (its
 * reading quirks applied: clamped event times, records before a segment's first image dropped,
 * coverage holes at unbridged segment boundaries, newest segment wins, the tape-end loss), the
 * markets opened when the clock reaches their start, and the items merged in the loop's order,
 * (time, rank: the tape before coverage, market id). Publishing this rather than the raw lines is
 * what lets the shadow runner see exactly what a backtest of the same tape sees.
 */
public final class CursorMerge implements Iterator<CursorMerge.Item>, AutoCloseable {
    /** One item of one market: a record ({@code change} set) or a coverage loss. */
    public record Item(String marketId, long timeMs, TapeItem item) {
        public int rank() {
            return item instanceof TapeItem.Change ? Event.RANK_TAPE : Event.RANK_COVERAGE;
        }
    }

    /** A market to replay and its first recorded time. */
    public record Planned(String marketId, long startMs) {}

    private static final Comparator<Live> ORDER = Comparator.<Live>comparingLong(l -> l.head.timeMs())
            .thenComparingInt(l -> l.head.rank())
            .thenComparing(l -> l.feed.marketId());

    private final TapeSource source;
    private final long bridgeGapMs;
    private final List<Planned> plan = new ArrayList<>();
    private final PriorityQueue<Live> live = new PriorityQueue<>(ORDER);
    private int nextPlanned;

    private static final class Live {
        final MarketFeed feed;
        Item head;

        Live(MarketFeed feed) {
            this.feed = feed;
        }

        boolean advance() {
            if (!feed.hasNext()) {
                feed.close();
                head = null;
                return false;
            }
            TapeItem i = feed.next();
            head = new Item(feed.marketId(), i.timeMs(), i);
            return true;
        }
    }

    /**
     * @param accepts which markets to replay, by id and first recorded time (as Johnstone's
     *                {@code market=}, {@code from=} and {@code to=} choose them)
     */
    public CursorMerge(TapeSource source, long bridgeGapMs, Predicate<Planned> accepts) {
        this.source = source;
        this.bridgeGapMs = bridgeGapMs;
        for (String id : source.marketIds()) {
            long start = source.startTimeMs(id);
            Planned p = new Planned(id, start);
            if (start != Long.MAX_VALUE && accepts.test(p)) {
                plan.add(p);
            }
        }
        plan.sort(Comparator.comparingLong(Planned::startMs).thenComparing(Planned::marketId));
    }

    /** Markets chosen by id (none: all) and by first recorded time in [fromMs, toMs). */
    public static CursorMerge of(TapeSource source, long bridgeGapMs, java.util.Set<String> ids, long fromMs,
                                 long toMs) {
        return new CursorMerge(source, bridgeGapMs, p -> (ids.isEmpty() || ids.contains(p.marketId()))
                && p.startMs() >= fromMs && p.startMs() < toMs);
    }

    /** The markets this merge will replay, in the order it opens them. */
    public List<String> marketIds() {
        return plan.stream().map(Planned::marketId).toList();
    }

    /**
     * Opens every planned market whose start the clock has reached, and the next one when nothing
     * is live. Opening early would not change the order (items are merged by time); opening late
     * keeps only the markets in play open, a few file handles rather than a tape's worth.
     */
    private void openDue() {
        while (nextPlanned < plan.size()
                && (live.isEmpty() || plan.get(nextPlanned).startMs() <= live.peek().head.timeMs())) {
            Live l = new Live(source.open(plan.get(nextPlanned++).marketId(), bridgeGapMs));
            if (l.advance()) {
                live.add(l); // the loop then re-checks the next planned start against the new head
            }
        }
    }

    @Override
    public boolean hasNext() {
        openDue();
        return !live.isEmpty();
    }

    @Override
    public Item next() {
        if (!hasNext()) {
            throw new NoSuchElementException();
        }
        Live l = live.poll();
        Item out = l.head;
        if (l.advance()) {
            live.add(l);
        }
        return out;
    }

    @Override
    public void close() {
        live.forEach(l -> l.feed.close());
        live.clear();
    }
}
