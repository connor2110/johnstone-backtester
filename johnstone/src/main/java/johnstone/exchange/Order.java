package johnstone.exchange;

import johnstone.strategy.OrderRequest;

/**
 * The exchange's record of one order. Strategies see it only as an {@link OrderView}; every
 * mutator is package-private.
 */
public final class Order implements OrderView {
    private final OrderId id;
    private final int strategy;
    private final OrderRequest request;
    private final long submittedMs;
    private long arrivalMs = -1;
    private OrderStatus status = OrderStatus.PENDING;
    private Reason reason = Reason.NONE;
    private long finishedMs = -1;
    private long filledPence;

    Order(OrderId id, int strategy, OrderRequest request, long submittedMs) {
        this.id = id;
        this.strategy = strategy;
        this.request = request;
        this.submittedMs = submittedMs;
    }

    @Override
    public OrderId id() {
        return id;
    }

    /** The index of the strategy that owns it, in the run's strategy list. */
    public int strategy() {
        return strategy;
    }

    @Override
    public OrderRequest request() {
        return request;
    }

    @Override
    public OrderStatus status() {
        return status;
    }

    @Override
    public String reason() {
        return reason.word();
    }

    public Reason reasonCode() {
        return reason;
    }

    @Override
    public long submittedMs() {
        return submittedMs;
    }

    @Override
    public long arrivalMs() {
        return arrivalMs;
    }

    /** When it reached its final status; -1 while open. */
    public long finishedMs() {
        return finishedMs;
    }

    @Override
    public long filledPence() {
        return filledPence;
    }

    @Override
    public long remainingPence() {
        return status.isOpen() ? request.sizePence() - filledPence : 0;
    }

    /** Size not filled, whatever the status. */
    long unfilledPence() {
        return request.sizePence() - filledPence;
    }

    void setArrivalMs(long ms) {
        arrivalMs = ms;
    }

    void addFill(long pence) {
        if (pence <= 0 || filledPence + pence > request.sizePence()) {
            throw new IllegalStateException("fill of " + pence + " overfills " + this);
        }
        filledPence += pence;
    }

    void rest() {
        status = OrderStatus.RESTING;
    }

    void finish(OrderStatus s, Reason r, long timeMs) {
        if (!status.isOpen()) {
            throw new IllegalStateException(this + " is already finished");
        }
        if (s.isOpen()) {
            throw new IllegalArgumentException(s + " is not a final status");
        }
        status = s;
        reason = r;
        finishedMs = timeMs;
    }

    @Override
    public String toString() {
        return "Order" + id + "[" + request.side() + " " + request.selectionId() + " " + status
                + (reason == Reason.NONE ? "" : " " + reason) + " filled " + filledPence + "/" + request.sizePence() + "]";
    }
}
