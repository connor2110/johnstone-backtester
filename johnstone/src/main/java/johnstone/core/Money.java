package johnstone.core;

/** Money helpers. Sizes and stakes are pence ({@code long}); doubles appear only while parsing. */
public final class Money {
    private Money() {}

    /** Pounds as parsed from JSON to pence, rounded to the nearest penny. */
    public static long pence(double pounds) {
        return Math.round(pounds * 100.0);
    }

    /**
     * Pounds written as text ("10.00", "2000", "0.5") to pence, exactly: no floating point.
     *
     * @throws IllegalArgumentException if it is not a number or has more than two decimals
     */
    public static long parsePence(String pounds) {
        try {
            return new java.math.BigDecimal(pounds.trim()).movePointRight(2).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw new IllegalArgumentException("not an amount in pounds with at most two decimals: '" + pounds + "'", e);
        }
    }

    /** Pence as pounds with two decimals: 1209 is "12.09", -5 is "-0.05". */
    public static String pounds(long pence) {
        String sign = pence < 0 ? "-" : "";
        long abs = Math.abs(pence);
        return sign + (abs / 100) + "." + String.format("%02d", abs % 100);
    }
}
