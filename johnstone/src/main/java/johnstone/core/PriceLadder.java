package johnstone.core;

import java.util.Arrays;

/**
 * Betfair's classic price ladder as tick indices 0..349.
 *
 * <p>1.01-2 by 0.01, 2-3 by 0.02, 3-4 by 0.05, 4-6 by 0.1, 6-10 by 0.2, 10-20 by 0.5,
 * 20-30 by 1, 30-50 by 2, 50-100 by 5, 100-1000 by 10. Prices are held as hundredths
 * (1.94 is 194) so the money path never touches floating point.
 */
public final class PriceLadder {
    public static final int TICKS = 350;

    private static final int MAX_HUNDREDTHS = 100_000;
    private static final double TOLERANCE = 1e-9;

    /** {from, to, step} in hundredths; each band starts one step above {@code from}. */
    private static final int[][] BANDS = {
        {100, 200, 1}, {200, 300, 2}, {300, 400, 5}, {400, 600, 10}, {600, 1000, 20},
        {1000, 2000, 50}, {2000, 3000, 100}, {3000, 5000, 200}, {5000, 10000, 500}, {10000, 100000, 1000},
    };

    private static final int[] HUNDREDTHS = new int[TICKS];
    private static final short[] TICK_BY_HUNDREDTHS = new short[MAX_HUNDREDTHS + 1];

    static {
        Arrays.fill(TICK_BY_HUNDREDTHS, (short) -1);
        int tick = 0;
        for (int[] band : BANDS) {
            for (int h = band[0] + band[2]; h <= band[1]; h += band[2]) {
                HUNDREDTHS[tick] = h;
                TICK_BY_HUNDREDTHS[h] = (short) tick;
                tick++;
            }
        }
        if (tick != TICKS) {
            throw new AssertionError("classic ladder has " + tick + " ticks");
        }
    }

    private PriceLadder() {}

    /** The tick of a decimal price, or -1 if it is not on the ladder (tolerance 1e-9). */
    public static int tickOf(double price) {
        if (!(price >= 1.0 && price <= 1000.0)) {
            return -1;
        }
        long h = Math.round(price * 100.0);
        if (Math.abs(price - h / 100.0) > TOLERANCE) {
            return -1;
        }
        return tickOfHundredths((int) h);
    }

    /** The tick of a price given in hundredths (194 for 1.94), or -1 if it is not on the ladder. */
    public static int tickOfHundredths(int h) {
        if (h < 0 || h > MAX_HUNDREDTHS) {
            return -1;
        }
        return TICK_BY_HUNDREDTHS[h];
    }

    /** The tick of a price written as text ("1.01", "46", "17.5"), exactly; -1 if it is not on the ladder. */
    public static int tickOfText(String price) {
        try {
            return tickOfHundredths(new java.math.BigDecimal(price.trim()).movePointRight(2).intValueExact());
        } catch (NumberFormatException | ArithmeticException e) {
            return -1;
        }
    }

    /** The price of a tick times 100. */
    public static int hundredths(int tick) {
        return HUNDREDTHS[checkTick(tick)];
    }

    /** The decimal price of a tick. For display and parsing only, never for money. */
    public static double price(int tick) {
        return HUNDREDTHS[checkTick(tick)] / 100.0;
    }

    /** True if {@code tick} is a valid index. */
    public static boolean isTick(int tick) {
        return tick >= 0 && tick < TICKS;
    }

    /** The price of a tick as text with no trailing zeros: 1.94, 4.3, 1000. */
    public static String format(int tick) {
        int h = hundredths(tick);
        if (h % 100 == 0) {
            return Integer.toString(h / 100);
        }
        if (h % 10 == 0) {
            return (h / 100) + "." + (h % 100) / 10;
        }
        return String.format("%d.%02d", h / 100, h % 100);
    }

    private static int checkTick(int tick) {
        if (!isTick(tick)) {
            throw new IllegalArgumentException("tick out of range: " + tick);
        }
        return tick;
    }
}
