package johnstone.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.market.Ladder;
import johnstone.market.MarketState;
import johnstone.market.RunnerView;

/**
 * {@code depth tape=DIR out=FILE [before_s=4500,4470,600] [stakes=2,10,20,50,100,200]}: the book a
 * taker would meet, at fixed times before kick-off, for every runner of every market on the tape.
 *
 * <p>For each market it replays the tape once and, at each {@code before_s} seconds before the
 * kick-off known at that moment, writes one row a runner: the market's state (status, in-play,
 * covered, how old its last record is), the best back and lay (price, size), the last traded
 * price, total matched ({@code tv}) and the sum of the traded ladder ({@code trd}, tape volume), and
 * for each side a taker would take (BACK walks {@code atb} from the
 * highest price down, LAY walks {@code atl} from the lowest up): the size at the touch, within one
 * tick and within two ticks of it; the largest stake whose stake-weighted cost is at most one tick;
 * and for each stake the cost of filling it by walking the book (stake-weighted ticks beyond the
 * touch, the deepest level reached in ticks, and the average price's distance from the touch in %
 * of the touch price), empty when the whole side cannot fill it. Our own orders play no part: it is
 * the recorded book. A market whose recording starts after a snapshot time has no book for it, so it
 * gets no row there ({@code not_recorded_yet} counts those snapshots), nor does one whose kick-off
 * moved earlier than the records already read ({@code kickoff_moved_earlier}).
 */
public final class DepthCommand {
    private DepthCommand() {}

    public static void run(Args args, PrintStream out) {
        Tape tape = Tape.open(args.path("tape"));
        Path file = args.path("out");
        long[] before = longs(args.string("before_s", "4500,4470,600"), "before_s");
        long[] stakes = Arrays.stream(args.string("stakes", "2,10,20,50,100,200").split(","))
                .mapToLong(s -> {
                    try {
                        long p = Money.parsePence(s.trim());
                        if (p <= 0) {
                            throw new IllegalArgumentException("must be positive");
                        }
                        return p;
                    } catch (IllegalArgumentException e) {
                        throw new Args.UsageException("stakes: " + e.getMessage() + " (got '" + s + "')");
                    }
                }).toArray();
        long bridge = args.longValue("bridge_gap_ms", MarketCursor.DEFAULT_BRIDGE_GAP_MS);
        args.rejectUnused();
        long[] sorted = Arrays.stream(before).boxed().sorted((a, b) -> Long.compare(b, a)).mapToLong(Long::longValue)
                .toArray();
        List<String> rows = new ArrayList<>();
        rows.add(header(stakes));
        int markets = 0;
        int[] noRow = new int[2];   // not recorded yet, kick-off moved earlier
        for (String id : tape.marketIds()) {
            markets++;
            rows.addAll(market(tape, id, sorted, stakes, bridge, noRow));
        }
        try {
            if (file.getParent() != null) {
                Files.createDirectories(file.getParent());
            }
            Files.write(file, (String.join("\n", rows) + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("cannot write " + file, e);
        }
        out.println("markets=" + markets);
        out.println("rows=" + (rows.size() - 1));
        out.println("not_recorded_yet=" + noRow[0]);
        out.println("kickoff_moved_earlier=" + noRow[1]);
    }

    private static long[] longs(String text, String key) {
        try {
            long[] v = Arrays.stream(text.split(",")).map(String::trim).mapToLong(Long::parseLong).toArray();
            for (long x : v) {
                if (x < 0) {
                    throw new NumberFormatException();
                }
            }
            return v;
        } catch (NumberFormatException e) {
            throw new Args.UsageException(key + " must be whole seconds, not negative, comma-separated; got '" + text + "'");
        }
    }

    static String header(long[] stakes) {
        List<String> h = new ArrayList<>(List.of("market_id", "event", "before_s", "kickoff_utc", "at_utc", "status",
                "in_play", "covered", "last_update_age_s", "tape_ended", "selection_id", "ltp", "total_matched", "traded",
                "back_price", "back_size", "lay_price", "lay_size", "spread_ticks"));
        for (String side : List.of("back", "lay")) {
            h.addAll(List.of(side + "_cap0", side + "_cap1", side + "_cap2", side + "_cap_vwap1"));
            for (long s : stakes) {
                String k = side + "_" + Money.pounds(s).replace(".00", "");
                h.addAll(List.of(k + "_ticks", k + "_worst", k + "_pct"));
            }
        }
        return String.join(",", h);
    }

    /** The rows of one market: each snapshot time (latest first in {@code beforeS}, i.e. earliest in time). */
    static List<String> market(Tape tape, String marketId, long[] beforeS, long[] stakes, long bridgeGapMs,
                               int[] noRow) {
        List<String> rows = new ArrayList<>();
        MarketState state = new MarketState(marketId);
        long firstMs = -1;
        try (MarketCursor cursor = tape.cursor(marketId, bridgeGapMs)) {
            for (long b : beforeS) {
                // apply everything at or before kick-off minus b, the kick-off being the one known as we go
                boolean ended = false;
                while (true) {
                    if (!cursor.hasNext()) {
                        ended = true;
                        break;
                    }
                    long k = state.kickoffMs();
                    if (k >= 0 && cursor.peekTimeMs() > k - b * 1000) {
                        break;
                    }
                    switch (cursor.next()) {
                        case TapeItem.Change c -> {
                            state.apply(c.change(), c.timeMs());
                            firstMs = firstMs < 0 ? c.timeMs() : firstMs;
                        }
                        case TapeItem.CoverageLost l -> state.coverageLost(l.timeMs());
                    }
                }
                long k = state.kickoffMs();
                if (k < 0) {
                    continue;   // no kick-off ever known: nothing to measure against
                }
                long at = k - b * 1000;
                if (state.lastUpdateMs() > at) {
                    noRow[firstMs > at ? 0 : 1]++;   // the book held is later than this snapshot
                    continue;
                }
                for (RunnerView r : state.runners()) {
                    rows.add(row(state, r, b, at, ended, stakes));
                }
            }
        }
        return rows;
    }

    private static String row(MarketState m, RunnerView r, long beforeS, long atMs, boolean ended, long[] stakes) {
        List<String> f = new ArrayList<>();
        f.add(m.marketId());
        String event = m.eventName() == null ? "" : m.eventName().replace(",", " ");
        f.add(event);
        f.add(Long.toString(beforeS));
        f.add(Instant.ofEpochMilli(m.kickoffMs()).toString());
        f.add(Instant.ofEpochMilli(atMs).toString());
        f.add(m.status() == null ? "" : m.status().name());
        f.add(Boolean.toString(m.inPlay()));
        f.add(Boolean.toString(m.covered()));
        f.add(m.lastUpdateMs() < 0 ? "" : fmt((atMs - m.lastUpdateMs()) / 1000.0));
        f.add(Boolean.toString(ended));
        f.add(Long.toString(r.selectionId()));
        f.add(r.ltpTick() < 0 ? "" : PriceLadder.format(r.ltpTick()));
        f.add(Money.pounds(r.totalMatchedPence()));
        long traded = 0;
        for (int t = 0; t < PriceLadder.TICKS; t++) {
            traded += r.tradedPenceAt(t);
        }
        f.add(Money.pounds(traded));
        Ladder atb = r.availableToBack();
        Ladder atl = r.availableToLay();
        int b = atb.bestTick();
        int l = atl.bestTick();
        f.add(b < 0 ? "" : PriceLadder.format(b));
        f.add(b < 0 ? "" : Money.pounds(atb.sizePenceAt(b)));
        f.add(l < 0 ? "" : PriceLadder.format(l));
        f.add(l < 0 ? "" : Money.pounds(atl.sizePenceAt(l)));
        f.add(b < 0 || l < 0 ? "" : Integer.toString(l - b));
        for (Ladder side : List.of(atb, atl)) {
            int best = side.bestTick();
            for (int k = 0; k <= 2; k++) {
                f.add(best < 0 ? "" : Money.pounds(within(side, k)));
            }
            f.add(best < 0 ? "" : Money.pounds(capVwap1(side)));
            for (long s : stakes) {
                Walk w = walk(side, s);
                if (w == null) {
                    f.addAll(List.of("", "", ""));
                } else {
                    f.addAll(List.of(fmt(w.ticks()), Integer.toString(w.worst()), fmt(w.pct())));
                }
            }
        }
        return String.join(",", f);
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.4f", v);
    }

    /** Stake-weighted ticks beyond the touch, the deepest level in ticks, the average price's distance in % of the touch. */
    record Walk(double ticks, int worst, double pct) {}

    /** The cost of a taker of {@code stakePence} walking {@code side} from its best level; null if it cannot fill. */
    static Walk walk(Ladder side, long stakePence) {
        int best = side.bestTick();
        if (best < 0) {
            return null;
        }
        long left = stakePence;
        long tickPence = 0;
        long priceE = 0;   // pence x hundredths
        int worst = 0;
        for (int t = best; t >= 0 && left > 0; t = side.nextTick(t)) {
            long take = Math.min(left, side.sizePenceAt(t));
            if (take <= 0) {
                continue;
            }
            left -= take;
            int d = Math.abs(t - best);
            tickPence += take * d;
            priceE += take * PriceLadder.hundredths(t);
            worst = d;
        }
        if (left > 0) {
            return null;
        }
        double vwap = priceE / (double) stakePence;
        double touch = PriceLadder.hundredths(best);
        return new Walk(tickPence / (double) stakePence, worst, 100.0 * Math.abs(vwap - touch) / touch);
    }

    /** Size on the levels at most {@code ticks} ticks from the best. */
    static long within(Ladder side, int ticks) {
        int best = side.bestTick();
        long sum = 0;
        for (int t = best; t >= 0 && Math.abs(t - best) <= ticks; t = side.nextTick(t)) {
            sum += side.sizePenceAt(t);
        }
        return sum;
    }

    /**
     * The largest stake (pence) whose stake-weighted cost is at most one tick beyond the touch: all
     * of the touch and the next tick, then as much of each deeper level d as keeps
     * {@code sum(size x depth) <= stake}, that is {@code x <= (stake - tickPence) / (d - 1)}.
     */
    static long capVwap1(Ladder side) {
        int best = side.bestTick();
        long stake = 0;
        long tickPence = 0;
        for (int t = best; t >= 0; t = side.nextTick(t)) {
            int d = Math.abs(t - best);
            long size = side.sizePenceAt(t);
            if (d <= 1) {
                stake += size;
                tickPence += size * d;
                continue;
            }
            long room = (stake - tickPence) / (d - 1);
            long take = Math.min(size, room);
            stake += take;
            tickPence += take * d;
            if (take < size) {
                break;
            }
        }
        return stake;
    }
}
