package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.strategy.TimeInForce;
import johnstone.testing.ArrayLadder;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class TakerMatcherTest {
    private static final OrderId ID = new OrderId(1);
    private static final long SEL = 101;

    private static int t(String price) {
        return PriceLadder.tickOfText(price);
    }

    /** Case A's book: atb 2.00 £30, 1.99 £50, 1.98 £100. */
    private static ArrayLadder caseA() {
        return new ArrayLadder(true).set(t("2"), 3000).set(t("1.99"), 5000).set(t("1.98"), 10000);
    }

    private static String show(List<Fill> fills) {
        return fills.stream().map(f -> PriceLadder.format(f.tick()) + "x" + f.sizePence()).toList().toString();
    }

    @Test
    void caseABackWalksTheBookDownToItsLimit() {
        ConsumedLedger ledger = new ConsumedLedger();
        List<Fill> fills = TakerMatcher.match(ID, 5, SEL, Side.BACK, t("1.98"), 10000, TimeInForce.FILL_AND_KILL,
                caseA(), ledger);
        assertEquals("[2x3000, 1.99x5000, 1.98x2000]", show(fills));
        assertEquals(3000, ledger.consumed(SEL, Side.BACK, t("2")));
        assertEquals(2000, ledger.consumed(SEL, Side.BACK, t("1.98")));
        assertEquals(Liquidity.TAKER, fills.getFirst().liquidity());
        assertEquals(5, fills.getFirst().timeMs());
    }

    @Test
    void caseAFillOrKillFor200FillsNothingWithOnly180WithinTheLimit() {
        ConsumedLedger ledger = new ConsumedLedger();
        assertEquals(List.of(), TakerMatcher.match(ID, 5, SEL, Side.BACK, t("1.98"), 20000, TimeInForce.FILL_OR_KILL,
                caseA(), ledger));
        assertEquals(0, ledger.consumed(SEL, Side.BACK, t("2")));
        assertEquals(3, TakerMatcher.match(ID, 5, SEL, Side.BACK, t("1.98"), 18000, TimeInForce.FILL_OR_KILL,
                caseA(), ledger).size()); // exactly what is there fills
    }

    @Test
    void layWalksAtlUpwardAndStopsAtItsLimit() {
        ArrayLadder atl = new ArrayLadder(false).set(t("2.02"), 1000).set(t("2.04"), 1000).set(t("2.1"), 1000);
        List<Fill> fills = TakerMatcher.match(ID, 5, SEL, Side.LAY, t("2.04"), 5000, TimeInForce.FILL_AND_KILL, atl,
                new ConsumedLedger());
        assertEquals("[2.02x1000, 2.04x1000]", show(fills));
    }

    @Test
    void twoTakersCannotTakeTheSamePound() {
        ConsumedLedger ledger = new ConsumedLedger();
        ArrayLadder atb = new ArrayLadder(true).set(t("3"), 500);
        assertEquals("[3x400]", show(TakerMatcher.match(ID, 1, SEL, Side.BACK, t("3"), 400, TimeInForce.FILL_AND_KILL,
                atb, ledger)));
        assertEquals("[3x100]", show(TakerMatcher.match(new OrderId(2), 1, SEL, Side.BACK, t("3"), 400,
                TimeInForce.FILL_AND_KILL, atb, ledger)));
        assertEquals("[]", show(TakerMatcher.match(new OrderId(3), 1, SEL, Side.BACK, t("3"), 400,
                TimeInForce.FILL_AND_KILL, atb, ledger)));
        // the other side's ledger is separate, and so is another runner's
        assertEquals(0, ledger.consumed(SEL, Side.LAY, t("3")));
        assertEquals(0, ledger.consumed(SEL + 1, Side.BACK, t("3")));
    }

    // ---- properties --------------------------------------------------------------------------

    /** A random book side, a random own consumption of it, and a random order against it. */
    record Scenario(Map<Integer, Long> levels, Map<Integer, Long> consumed, Side side, int limit, long size,
                    TimeInForce tif) {
        ArrayLadder ladder() {
            ArrayLadder l = new ArrayLadder(side == Side.BACK);
            levels.forEach(l::set);
            return l;
        }

        ConsumedLedger ledger() {
            ConsumedLedger c = new ConsumedLedger();
            consumed.forEach((t, p) -> c.add(SEL, side, t, Math.min(p, levels.getOrDefault(t, 0L))));
            return c;
        }

        long availableAt(int tick) {
            long size = levels.getOrDefault(tick, 0L);
            return size - Math.min(consumed.getOrDefault(tick, 0L), size);
        }

        long availableWithinLimit() {
            long total = 0;
            for (int t : levels.keySet()) {
                if (TakerMatcher.within(side, t, limit)) {
                    total += availableAt(t);
                }
            }
            return total;
        }
    }

    @Provide
    Arbitrary<Scenario> scenarios() {
        Arbitrary<Integer> tick = Arbitraries.integers().between(0, PriceLadder.TICKS - 1);
        Arbitrary<Map<Integer, Long>> levels = Arbitraries.maps(tick, Arbitraries.longs().between(1, 20_000))
                .ofMaxSize(12);
        Arbitrary<Map<Integer, Long>> consumed = Arbitraries.maps(tick, Arbitraries.longs().between(0, 20_000))
                .ofMaxSize(6);
        return Combinators.combine(levels, consumed, Arbitraries.of(Side.class), tick,
                Arbitraries.longs().between(1, 60_000), Arbitraries.of(TimeInForce.class)).as(Scenario::new);
    }

    @Property
    void aTakerNeverBreaksItsLimitItsSizeOrTheDisplayedSizeAndTakesBestPriceFirst(@ForAll("scenarios") Scenario s) {
        List<Fill> fills = TakerMatcher.match(ID, 7, SEL, s.side(), s.limit(), s.size(), s.tif(), s.ladder(),
                s.ledger());
        long total = 0;
        Map<Integer, Long> byTick = new HashMap<>();
        int previous = -1;
        for (Fill f : fills) {
            assertTrue(TakerMatcher.within(s.side(), f.tick(), s.limit()), "beyond the limit: " + f);
            assertTrue(f.sizePence() > 0);
            if (previous >= 0) {
                assertTrue(s.side() == Side.BACK ? f.tick() < previous : f.tick() > previous, "not best first");
            }
            previous = f.tick();
            total += f.sizePence();
            byTick.merge(f.tick(), f.sizePence(), Long::sum);
        }
        assertTrue(total <= s.size(), "more than its size");
        byTick.forEach((tick, p) -> assertTrue(p <= s.availableAt(tick), "more than displayed less consumed"));
        // and no better level was skipped while it still had size
        if (total < s.size() && s.tif() != TimeInForce.FILL_OR_KILL) {
            assertEquals(s.availableWithinLimit(), total, "left size within the limit");
        }
    }

    @Property
    void fillOrKillFillsAllOrNothing(@ForAll("scenarios") Scenario s) {
        List<Fill> fills = TakerMatcher.match(ID, 7, SEL, s.side(), s.limit(), s.size(), TimeInForce.FILL_OR_KILL,
                s.ladder(), s.ledger());
        long total = fills.stream().mapToLong(Fill::sizePence).sum();
        assertTrue(total == 0 || total == s.size(), "partial fill-or-kill: " + total);
        assertEquals(s.availableWithinLimit() >= s.size(), total == s.size());
    }
}
