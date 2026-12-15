package johnstone.exchange;

/** An order's id: one counter per run, from 1, in submit order. */
public record OrderId(long value) implements Comparable<OrderId> {
    @Override
    public int compareTo(OrderId o) {
        return Long.compare(value, o.value);
    }

    @Override
    public String toString() {
        return "#" + value;
    }
}
