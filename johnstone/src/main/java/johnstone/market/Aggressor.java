package johnstone.market;

/**
 * Who took liquidity in a print, inferred against the book before the record (quirk 10). The
 * queue model does not need it: eligibility is by price.
 */
public enum Aggressor {
    /** A backer took the bid: print price at or below the best available-to-back price. */
    BACKER,
    /** A layer took the offer: print price at or above the best available-to-lay price. */
    LAYER,
    /** Inside the spread, or no side to compare with (cross-matching, conflated batches). */
    UNKNOWN
}
