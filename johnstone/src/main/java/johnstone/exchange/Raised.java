package johnstone.exchange;

/** An order event raised by the exchange, waiting to be delivered to its strategy. */
public record Raised(int strategy, OrderView order, OrderEvent event) {}
