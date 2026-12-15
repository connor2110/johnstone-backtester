package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.RunnerChange;
import johnstone.market.MarketState;
import org.junit.jupiter.api.Test;

/** The eager own-consumption clamp of DESIGN.md 4.1. */
class ConsumedLedgerTest {
    private static final int P3 = PriceLadder.tickOfText("3");
    private static final int P4 = PriceLadder.tickOfText("4");

    private static MarketChange delta(long selection, int[] atbTicks, long[] atbSizes, int[] atlTicks, long[] atlSizes) {
        return new MarketChange("1.1", 0, 0, false, false, null, List.of(new RunnerChange(selection,
                new LevelChanges(atbTicks, atbSizes), new LevelChanges(atlTicks, atlSizes), LevelChanges.EMPTY, -1, -1)));
    }

    private static MarketChange atb(long selection, int tick, long size) {
        return delta(selection, new int[] {tick}, new long[] {size}, new int[0], new long[0]);
    }

    private final MarketState book = new MarketState("1.1");

    /** Applies the record to the book, then clamps the ledger with it, as the exchange does. */
    private void record(ConsumedLedger l, MarketChange c) {
        book.apply(c, 0);
        l.onRecord(c, book);
    }

    @Test
    void theLedgerShrinksWithTheLevelAndResetsWhenItIsDeleted() {
        ConsumedLedger l = new ConsumedLedger();
        l.add(1, Side.BACK, P3, 500);
        record(l, atb(1, P3, 700)); // grew: consumption stays
        assertEquals(500, l.consumed(1, Side.BACK, P3));
        record(l, atb(1, P3, 300)); // shrank below it
        assertEquals(300, l.consumed(1, Side.BACK, P3));
        record(l, atb(1, P3, 0)); // deleted
        assertEquals(0, l.consumed(1, Side.BACK, P3));
    }

    @Test
    void aLevelThatDipsAndRecoversHoldsNewOrders() {
        // case G in miniature: £5.10 taken, the level goes to 4.07, 5.92, 4.07, 0, then shows 10.25
        ConsumedLedger l = new ConsumedLedger();
        l.add(1, Side.BACK, P3, 510);
        for (long size : new long[] {407, 592, 407, 0, 300, 1025}) {
            record(l, atb(1, P3, size));
        }
        assertEquals(0, l.consumed(1, Side.BACK, P3)); // a lazy min(510, 1025) would still say 510
    }

    @Test
    void onlyTheLevelsARecordNamesAreClampedAndEachSideSeparately() {
        ConsumedLedger l = new ConsumedLedger();
        l.add(1, Side.BACK, P3, 500);
        l.add(1, Side.BACK, P4, 500);
        l.add(1, Side.LAY, P3, 500);
        l.add(2, Side.BACK, P3, 500);
        record(l, delta(1, new int[] {P3}, new long[] {100}, new int[] {P4}, new long[] {0}));
        assertEquals(100, l.consumed(1, Side.BACK, P3)); // atb at 3 named
        assertEquals(500, l.consumed(1, Side.BACK, P4)); // atb at 4 not named
        assertEquals(500, l.consumed(1, Side.LAY, P3)); // atl at 3 not named (atl at 4 was)
        assertEquals(500, l.consumed(2, Side.BACK, P3)); // another runner
    }

    /**
     * DESIGN.md 4.1: an image clamps every level against the book it leaves,
     * so what was taken stays taken while the level still shows that much. It used to clear the
     * ledger, which let a strategy take the same pound twice across a resync image.
     */
    @Test
    void anImageClampsEveryLevelToWhatItShowsAndZeroWhereItShowsNone() {
        ConsumedLedger l = new ConsumedLedger();
        record(l, delta(1, new int[] {P3, P4}, new long[] {1000, 1000}, new int[] {P3}, new long[] {800}));
        record(l, delta(2, new int[] {P3}, new long[] {600}, new int[0], new long[0]));
        l.add(1, Side.BACK, P3, 500); // took £5 of the £10 at 3 in atb
        l.add(1, Side.BACK, P4, 500);
        l.add(1, Side.LAY, P3, 500);
        l.add(2, Side.BACK, P3, 500);
        // the resync image: runner 1 atb 3 still £10, atb 4 now £2, atl 3 gone; runner 2 not in the image
        record(l, new MarketChange("1.1", 0, 0, true, false, null, List.of(new RunnerChange(1,
                new LevelChanges(new int[] {P3, P4}, new long[] {1000, 200}), LevelChanges.EMPTY, LevelChanges.EMPTY,
                -1, -1))));
        assertEquals(500, l.consumed(1, Side.BACK, P3)); // still taken: the same £10 is still there
        assertEquals(200, l.consumed(1, Side.BACK, P4)); // capped at what the image shows
        assertEquals(0, l.consumed(1, Side.LAY, P3)); // the level is gone
        assertEquals(0, l.consumed(2, Side.BACK, P3)); // the image cleared runner 2's book
    }
}
