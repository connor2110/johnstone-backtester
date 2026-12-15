package johnstone.exchange;

import johnstone.core.PriceLadder;
import johnstone.core.Side;

/**
 * Bet arithmetic in integers (DESIGN.md 3.1, 4.1, 4.5). Stakes are pence (the backer's stake, for
 * lays too), prices are ticks, P&L is E4 (£0.0001): pence x hundredths is exactly E4.
 */
public final class Pnl {
    private Pnl() {}

    /** BACK: +S x (P - 1). LAY: -S x (P - 1). */
    public static long ifWinsE4(Side side, long stakePence, int tick) {
        long win = stakePence * (PriceLadder.hundredths(tick) - 100L);
        return side == Side.BACK ? win : -win;
    }

    /** BACK: -S. LAY: +S. */
    public static long ifLosesE4(Side side, long stakePence, int tick) {
        PriceLadder.hundredths(tick); // range check
        long s = stakePence * 100L;
        return side == Side.BACK ? -s : s;
    }

    /**
     * Commission on a market's net, in pence: {@code roundHalfUp(max(0, net) x bps / 10000)}, the
     * net being E4 (so pence = E4 / 100). Never per bet.
     */
    public static long commissionPence(long marketNetE4, int bps) {
        if (marketNetE4 <= 0) {
            return 0;
        }
        return (marketNetE4 * bps + 500_000L) / 1_000_000L;
    }

    /** E4 as pounds with four decimals: 116891 is "11.6891", -50000 is "-5.0000". */
    public static String formatE4(long e4) {
        String sign = e4 < 0 ? "-" : "";
        long abs = Math.abs(e4);
        return sign + (abs / 10_000) + "." + String.format("%04d", abs % 10_000);
    }
}
