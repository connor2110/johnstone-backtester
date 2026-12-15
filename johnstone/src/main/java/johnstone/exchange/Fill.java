package johnstone.exchange;

/** One slice of an order matched at one price. */
public record Fill(OrderId order, long timeMs, int tick, long sizePence, Liquidity liquidity) {
    public Fill {
        if (sizePence <= 0) {
            throw new IllegalArgumentException("a fill has a positive size: " + sizePence);
        }
    }
}
