package johnstone.exchange;

import johnstone.core.Side;

/**
 * An order resting in the book at its limit price: a BACK in {@code atl}, a LAY in {@code atb}.
 * {@code queueAhead} is the recorded size the model says is still in front of it.
 */
public final class RestingOrder {
    private final Order order;
    private final long seq;
    private long remainingPence;
    private long queueAhead;
    private boolean requeueAtImage;

    RestingOrder(Order order, long seq) {
        this.order = order;
        this.seq = seq;
        this.remainingPence = order.unfilledPence();
    }

    public Order order() {
        return order;
    }

    /** Arrival order among resting orders. */
    public long seq() {
        return seq;
    }

    public Side side() {
        return order.request().side();
    }

    public int tick() {
        return order.request().limitTick();
    }

    public long selectionId() {
        return order.request().selectionId();
    }

    public long remainingPence() {
        return remainingPence;
    }

    public long queueAhead() {
        return queueAhead;
    }

    void setQueueAhead(long pence) {
        if (pence < 0) {
            throw new IllegalStateException("negative queue ahead");
        }
        queueAhead = pence;
    }

    void filled(long pence) {
        if (pence <= 0 || pence > remainingPence) {
            throw new IllegalStateException("fill of " + pence + " with " + remainingPence + " remaining");
        }
        remainingPence -= pence;
    }

    /** KEEP_NO_CREDIT: after a hole the order goes to the back of the queue shown at the next image. */
    boolean requeueAtImage() {
        return requeueAtImage;
    }

    void setRequeueAtImage(boolean b) {
        requeueAtImage = b;
    }

    @Override
    public String toString() {
        return "Resting" + order.id() + "[" + side() + " " + selectionId() + "@" + tick() + " rem " + remainingPence
                + " ahead " + queueAhead + "]";
    }
}
