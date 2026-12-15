package johnstone.exchange;

import java.util.HashMap;
import java.util.Map;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.RunnerChange;
import johnstone.market.Ladder;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;

/**
 * One strategy's own consumption of one market's recorded book (DESIGN.md 4.1): the pence its own
 * taker and crossing fills have taken from each level, so it cannot take the same pound twice.
 * Available to the strategy = recorded size - consumed.
 *
 * <p>Kept eagerly from each record: every level a delta names gets {@code consumed = min(consumed,
 * new size)} (a size of 0 resets it). A level that dips and recovers therefore holds new orders,
 * which a lazy clamp at match time would charge with the old consumption. An image clamps every
 * level the same way against the book it leaves ({@code 0} where it shows no level): it does not
 * clear the ledger, or a strategy could take the same pound again across a resync image (as fixed
 * after review).
 */
public final class ConsumedLedger {
    /** Per selection: [0] = taken from atb (by BACK takers), [1] = taken from atl (by LAY takers). */
    private final Map<Long, long[][]> bySelection = new HashMap<>();

    /** Pence this strategy has taken from the level a {@code takerSide} order matches against. */
    public long consumed(long selectionId, Side takerSide, int tick) {
        long[][] s = bySelection.get(selectionId);
        return s == null ? 0 : s[index(takerSide)][tick];
    }

    public void add(long selectionId, Side takerSide, int tick, long pence) {
        if (pence < 0) {
            throw new IllegalArgumentException("negative consumption");
        }
        bySelection.computeIfAbsent(selectionId, k -> new long[2][PriceLadder.TICKS])[index(takerSide)][tick] += pence;
    }

    /**
     * The eager clamp: call with every record of the market, after it is applied to {@code after}
     * (an image is clamped against the whole of the book it leaves; a delta needs only its own levels).
     */
    public void onRecord(MarketChange change, MarketView after) {
        if (bySelection.isEmpty()) {
            return;
        }
        if (change.image()) {
            bySelection.entrySet().removeIf(e -> {
                RunnerView runner = after.runner(e.getKey());
                if (runner == null) {
                    return true; // the image shows no such runner, so no level: nothing taken is left
                }
                clampAll(e.getValue()[0], runner.availableToBack());
                clampAll(e.getValue()[1], runner.availableToLay());
                return false;
            });
            return;
        }
        for (RunnerChange rc : change.runners()) {
            long[][] s = bySelection.get(rc.selectionId());
            if (s != null) {
                clamp(s[0], rc.atb());
                clamp(s[1], rc.atl());
            }
        }
    }

    private static void clamp(long[] consumed, LevelChanges levels) {
        for (int i = 0; i < levels.size(); i++) {
            int t = levels.tick(i);
            consumed[t] = Math.min(consumed[t], levels.sizePence(i));
        }
    }

    /** Every level with consumption, against the size the book now shows there (0 if absent). */
    private static void clampAll(long[] consumed, Ladder ladder) {
        for (int t = 0; t < consumed.length; t++) {
            if (consumed[t] > 0) {
                consumed[t] = Math.min(consumed[t], ladder.sizePenceAt(t));
            }
        }
    }

    /** BACK takers take atb; LAY takers take atl. */
    private static int index(Side takerSide) {
        return takerSide == Side.BACK ? 0 : 1;
    }
}
