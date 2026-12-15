package johnstone.cli;

import java.io.PrintStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.market.Ladder;
import johnstone.market.MarketState;
import johnstone.market.RunnerView;

/**
 * {@code book-at tape=DIR market=ID at=INSTANT [depth=N]}: replays one market up to and including
 * {@code at} and prints its state and each runner's best {@code depth} levels a side (default 1),
 * one line per level.
 */
public final class BookAtCommand {
    private BookAtCommand() {}

    public static void run(Args args, PrintStream out) {
        Tape tape = Tape.open(args.path("tape"));
        String marketId = args.required("market");
        long at = args.instantMs("at");
        long depth = args.longValue("depth", 1);
        long bridge = args.longValue("bridge_gap_ms", MarketCursor.DEFAULT_BRIDGE_GAP_MS);
        args.rejectUnused();
        if (tape.segments(marketId).isEmpty()) {
            throw new Args.UsageException("market " + marketId + " is not on the tape");
        }
        if (depth < 1 || depth > PriceLadder.TICKS) {
            throw new Args.UsageException("depth must be 1.." + PriceLadder.TICKS);
        }

        MarketState state = replay(tape, marketId, at, bridge);
        out.println("market=" + marketId);
        out.println("at=" + Instant.ofEpochMilli(at));
        out.println("kickoff=" + (state.kickoffMs() < 0 ? "unknown" : Instant.ofEpochMilli(state.kickoffMs())));
        out.println("status=" + state.status());
        out.println("in_play=" + state.inPlay());
        out.println("bet_delay=" + state.betDelaySec());
        out.println("covered=" + state.covered());
        out.println("last_update=" + (state.lastUpdateMs() < 0 ? "none" : Instant.ofEpochMilli(state.lastUpdateMs())));
        for (RunnerView r : state.runners()) {
            rows(r, (int) depth).forEach(out::println);
        }
    }

    /** The market's state after every tape item with event time at or before {@code atMs}. */
    public static MarketState replay(Tape tape, String marketId, long atMs, long bridgeGapMs) {
        MarketState state = new MarketState(marketId);
        try (MarketCursor cursor = tape.cursor(marketId, bridgeGapMs)) {
            while (cursor.peekTimeMs() <= atMs) {
                switch (cursor.next()) {
                    case TapeItem.Change c -> state.apply(c.change(), c.timeMs());
                    case TapeItem.CoverageLost l -> state.coverageLost(l.timeMs());
                }
            }
        }
        return state;
    }

    /** {@code 184325  back 1.94 x 0.66    lay 1.95 x 3.00   matched 12047.52}. */
    static String row(RunnerView r) {
        return rows(r, 1).getFirst();
    }

    /**
     * The best {@code depth} levels of each side, one line per level: the first line carries the
     * selection id and total matched, the others only prices and sizes ("-" where a side has no
     * more levels).
     */
    static List<String> rows(RunnerView r, int depth) {
        Ladder back = r.availableToBack();
        Ladder lay = r.availableToLay();
        List<String> out = new ArrayList<>();
        int b = back.bestTick();
        int l = lay.bestTick();
        for (int level = 0; level < depth; level++) {
            if (level > 0 && b < 0 && l < 0) {
                break;
            }
            String line = String.format("back %-4s x %-7s lay %-4s x %-6s", price(b), size(back, b), price(l),
                    size(lay, l));
            out.add(level == 0
                    ? String.format("%-7d %s matched %s", r.selectionId(), line, Money.pounds(r.totalMatchedPence()))
                    : String.format("%-7s %s", "", line).stripTrailing());
            b = b < 0 ? -1 : back.nextTick(b);
            l = l < 0 ? -1 : lay.nextTick(l);
        }
        return out;
    }

    private static String price(int tick) {
        return tick < 0 ? "-" : PriceLadder.format(tick);
    }

    private static String size(Ladder ladder, int tick) {
        return tick < 0 ? "-" : Money.pounds(ladder.sizePenceAt(tick));
    }
}
