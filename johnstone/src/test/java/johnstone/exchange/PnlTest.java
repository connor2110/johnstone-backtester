package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.market.MarketView;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.From;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.constraints.IntRange;
import net.jqwik.api.constraints.LongRange;
import net.jqwik.api.constraints.Size;
import org.junit.jupiter.api.Test;

class PnlTest {
    private static final long[] RUNNERS = {101, 102, 58805};

    private static int t(String price) {
        return PriceLadder.tickOfText(price);
    }

    @Test
    void backAndLayArithmeticIsExactInE4() {
        assertEquals(3000 * 100, Pnl.ifWinsE4(Side.BACK, 3000, t("2"))); // £30 @ 2.00 wins £30
        assertEquals(4950 * 100, Pnl.ifWinsE4(Side.BACK, 5000, t("1.99"))); // £50 @ 1.99 wins £49.50
        assertEquals(-3000 * 100, Pnl.ifLosesE4(Side.BACK, 3000, t("2")));
        assertEquals(-5000L * 3, Pnl.ifWinsE4(Side.LAY, 5000, t("1.03"))); // £50 lay @ 1.03: -£1.50
        assertEquals(5000 * 100, Pnl.ifLosesE4(Side.LAY, 5000, t("1.03")));
    }

    @Test
    void caseACommissionIsRoundedHalfUpOncePerMarket() {
        long gross = 3000L * 100 + 5000L * 99 + 2000L * 98; // 30.00 + 49.50 + 19.60 = 99.10
        assertEquals(991_000, gross);
        assertEquals(198, Pnl.commissionPence(gross, 200)); // 1.982 -> 1.98
        assertEquals("97.1200", Pnl.formatE4(gross - 198 * 100));
        assertEquals(0, Pnl.commissionPence(-1_000_000, 200));
        assertEquals(0, Pnl.commissionPence(0, 200));
        assertEquals(1, Pnl.commissionPence(2_500, 200)); // 0.5p rounds up
        assertEquals(0, Pnl.commissionPence(2_499, 200));
    }

    @Test
    void caseFCommissionIsOnTheMarketNotTheWinningBet() {
        List<Bet> bets = List.of(new Bet(101, Side.BACK, t("3"), 1000), new Bet(102, Side.BACK, t("4"), 1500));
        long gross = Settlement.grossIfWinsE4(bets, 101);
        assertEquals("5.0000", Pnl.formatE4(gross));
        assertEquals(10, Pnl.commissionPence(gross, 200)); // not 40 on the winning bet's £20
        assertEquals("4.9000", Pnl.formatE4(gross - 10 * 100));
        assertEquals(0, Pnl.commissionPence(Settlement.grossIfWinsE4(bets, 58805), 200));
    }

    @Test
    void formatsE4() {
        assertEquals("11.6891", Pnl.formatE4(116_891));
        assertEquals("-1972.2800", Pnl.formatE4(-19_722_800));
        assertEquals("0.0000", Pnl.formatE4(0));
        assertEquals("-0.0001", Pnl.formatE4(-1));
    }

    @Test
    void greenStake() {
        assertEquals(1000, Hedge.greenStake(1000, t("2"), t("2")));
        assertEquals(1500, Hedge.greenStake(1000, t("3"), t("2")));
        assertEquals(1007, Hedge.greenStake(1000, t("3"), t("2.98"))); // 1006.71 rounds to 1007
    }

    // ---- properties --------------------------------------------------------------------------

    @Provide
    Arbitrary<Bet> bets() {
        return Combinators.combine(Arbitraries.of(101L, 102L, 58805L), Arbitraries.of(Side.class),
                Arbitraries.integers().between(0, PriceLadder.TICKS - 1), Arbitraries.longs().between(1, 1_000_000))
                .as(Bet::new);
    }

    @Property
    void aBackAndALayOfEqualStakeAndPriceNetToZero(@ForAll @Size(max = 8) List<@From("bets") Bet> others,
                                                   @ForAll("bets") Bet b) {
        List<Bet> with = new ArrayList<>(others);
        with.add(new Bet(b.selectionId(), Side.BACK, b.tick(), b.stakePence()));
        with.add(new Bet(b.selectionId(), Side.LAY, b.tick(), b.stakePence()));
        for (long winner : RUNNERS) {
            assertEquals(Settlement.grossIfWinsE4(others, winner), Settlement.grossIfWinsE4(with, winner));
        }
    }

    @Property
    void positionAgreesWithSettlementForEveryWinner(@ForAll @Size(max = 10) List<@From("bets") Bet> bets) {
        Position p = new Position(MarketView.empty("1.1"));
        bets.forEach(p::add);
        long worst = Long.MAX_VALUE, best = Long.MIN_VALUE;
        for (long w : RUNNERS) {
            assertEquals(Settlement.grossIfWinsE4(bets, w), p.ifWinsE4(w));
        }
        for (Bet b : bets) { // the empty view lists no runners: the range is over the runners bet on
            worst = Math.min(worst, p.ifWinsE4(b.selectionId()));
            best = Math.max(best, p.ifWinsE4(b.selectionId()));
        }
        assertEquals(bets.isEmpty() ? 0 : worst, p.worstE4());
        assertEquals(bets.isEmpty() ? 0 : best, p.bestE4());
        assertEquals(bets.stream().mapToLong(Bet::stakePence).sum(), p.matchedStakePence());
    }

    /**
     * The green stake is the whole-penny stake that comes nearest to flat: the outcomes differ by
     * at most half a penny of stake at the exit price (exitPrice / 2 pence), and a penny more or
     * less is never flatter. (Read literally, "flat within one penny per bet" fails for exit
     * prices above 4.0: rounding the stake by up to half a penny moves the winning outcome by up
     * to exitPrice / 2 pence.)
     */
    @Property
    void greenStakeMakesThePositionFlatAsNearlyAsWholePenniesAllow(
            @ForAll @LongRange(min = 100, max = 1_000_000) long stake,
            @ForAll @IntRange(min = 0, max = PriceLadder.TICKS - 1) int entry,
            @ForAll @IntRange(min = 0, max = PriceLadder.TICKS - 1) int exit, @ForAll boolean backFirst) {
        Side in = backFirst ? Side.BACK : Side.LAY;
        long green = Hedge.greenStake(stake, entry, exit);
        long spread = spread(stake, entry, exit, in, green);
        assertTrue(2 * spread <= PriceLadder.hundredths(exit), "spread " + spread + " at exit " + exit);
        assertTrue(spread <= spread(stake, entry, exit, in, green + 1));
        assertTrue(green == 0 || spread <= spread(stake, entry, exit, in, green - 1));
    }

    /** best - worst of entry plus green, E4. */
    private static long spread(long stake, int entry, int exit, Side in, long green) {
        List<Bet> bets = List.of(new Bet(101, in, entry, stake), new Bet(101, in.opposite(), exit, green));
        long win = Settlement.grossIfWinsE4(bets, 101);
        long lose = Settlement.grossIfWinsE4(bets, 102);
        return Math.abs(win - lose);
    }

    @Property
    void commissionIsZeroOnALossAndAtMostTwoPercentPlusHalfAPenny(@ForAll @LongRange(min = -10_000_000_000L,
            max = 10_000_000_000L) long netE4) {
        long c = Pnl.commissionPence(netE4, 200);
        if (netE4 <= 0) {
            assertEquals(0, c);
        } else {
            // c pence vs 2% of net: c * 100 E4 vs netE4 * 0.02; compare in units of E4 x 10_000
            assertTrue(c * 100 * 10_000 <= netE4 * 200 + 50 * 10_000, "more than 2% + half a penny");
            assertTrue(c * 100 * 10_000 >= netE4 * 200 - 50 * 10_000, "less than 2% - half a penny");
        }
    }

    /**
     * Per-market commission is never dearer than per-bet commission: exactly before rounding, and
     * by at most the one half-penny of the market's own rounding after it (per-bet amounts that
     * each round down to nothing can add up to a penny on the market).
     */
    @Property
    void commissionPerMarketIsNoMoreThanPerBet(@ForAll @Size(min = 1, max = 10) List<@From("bets") Bet> bets) {
        for (long winner : RUNNERS) {
            long market = Math.max(0, Settlement.grossIfWinsE4(bets, winner));
            long perBetExact = 0;
            for (Bet b : bets) {
                long net = Settlement.grossIfWinsE4(List.of(b), winner);
                perBetExact += Math.max(0, net);
            }
            assertTrue(market <= perBetExact, "exact");
            assertTrue(Pnl.commissionPence(market, 200) * 1_000_000 <= perBetExact * 200 + 500_000, "rounded");
        }
    }
}
