package johnstone.market;

/**
 * A trade inferred from the traded ladder: the positive growth of one price's cumulative on a
 * non-image record (quirk 9).
 *
 * @param tapePence the growth as recorded: double-counted (backer's plus layer's stake), so
 *                  about twice the backer's stake that traded
 */
public record TradePrint(long selectionId, int tick, long tapePence, Aggressor aggressor) {}
