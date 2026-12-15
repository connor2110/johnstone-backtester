package johnstone.exchange;

/**
 * The LTP fill model's slips (DESIGN.md 4.8): ticks against the order, from the last traded price.
 * Used only on a source without a book.
 *
 * @param backSlipTicks a BACK fills this many ticks below the LTP
 * @param laySlipTicks  a LAY fills this many ticks above it
 */
public record LtpFillConfig(int backSlipTicks, int laySlipTicks) {
    public LtpFillConfig {
        if (backSlipTicks < 0 || laySlipTicks < 0) {
            throw new IllegalArgumentException("slips must be >= 0");
        }
    }

    /** One tick against the order on each side. */
    public static LtpFillConfig defaults() {
        return new LtpFillConfig(1, 1);
    }
}
