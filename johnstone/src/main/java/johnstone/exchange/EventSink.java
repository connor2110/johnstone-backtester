package johnstone.exchange;

/** How the exchange schedules its own future events: implemented by the event loop. */
public interface EventSink {
    void orderArrival(long timeMs, String marketId, long orderId);

    void cancelArrival(long timeMs, String marketId, long orderId);
}
