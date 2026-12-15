package johnstone.exchange;

/** What the exchange tells a strategy about one of its orders, delivered after the event's own callback (3.2). */
public sealed interface OrderEvent permits OrderEvent.Accepted, OrderEvent.Filled, OrderEvent.Cancelled,
        OrderEvent.Lapsed, OrderEvent.LostInDelay, OrderEvent.Rejected {
    long timeMs();

    /** The reason word, NONE for Accepted and Filled. */
    default Reason reason() {
        return Reason.NONE;
    }

    /** The order reached the exchange (after latency and bet delay). */
    record Accepted(long timeMs) implements OrderEvent {}

    record Filled(Fill fill) implements OrderEvent {
        @Override
        public long timeMs() {
            return fill.timeMs();
        }
    }

    record Cancelled(long timeMs, Reason reason) implements OrderEvent {}

    record Lapsed(long timeMs, Reason reason) implements OrderEvent {}

    record LostInDelay(long timeMs, Reason reason) implements OrderEvent {}

    record Rejected(long timeMs, Reason reason) implements OrderEvent {}
}
