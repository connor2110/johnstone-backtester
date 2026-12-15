package johnstone.engine;

import java.util.PriorityQueue;

/** The loop's one priority queue, ordered by {@link Event#ORDER}. Hands out the global sequence numbers. */
public final class EventQueue {
    private final PriorityQueue<Event> queue = new PriorityQueue<>(Event.ORDER);
    private long seq;

    /** The sequence number for the next event to be enqueued. */
    public long nextSeq() {
        return seq++;
    }

    public void add(Event e) {
        queue.add(e);
    }

    /** The earliest event, or null. */
    public Event peek() {
        return queue.peek();
    }

    /** Long.MAX_VALUE when empty. */
    public long peekTimeMs() {
        Event e = queue.peek();
        return e == null ? Long.MAX_VALUE : e.timeMs();
    }

    public Event poll() {
        return queue.poll();
    }

    public boolean isEmpty() {
        return queue.isEmpty();
    }

    public int size() {
        return queue.size();
    }
}
