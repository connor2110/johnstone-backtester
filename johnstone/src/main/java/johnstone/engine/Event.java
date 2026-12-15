package johnstone.engine;

import java.util.Comparator;
import johnstone.data.TapeItem;
import johnstone.strategy.Timer;

/**
 * Something that happens at one millisecond. The queue orders events by
 * (timeMs, rank, marketId, seq): at one millisecond the tape comes first, then coverage, order
 * arrivals, cancel arrivals and timers, so an order or a timer at t sees every market event
 * stamped t. {@code seq} is a global counter assigned at enqueue.
 */
public sealed interface Event permits Event.Tape, Event.Coverage, Event.OrderArrival, Event.CancelArrival,
        Event.TimerDue {
    int RANK_TAPE = 0;
    int RANK_COVERAGE = 1;
    int RANK_ORDER_ARRIVAL = 2;
    int RANK_CANCEL_ARRIVAL = 3;
    int RANK_TIMER = 4;

    Comparator<Event> ORDER = Comparator.comparingLong(Event::timeMs)
            .thenComparingInt(Event::rank)
            .thenComparing(Event::marketKey)
            .thenComparingLong(Event::seq);

    long timeMs();

    int rank();

    long seq();

    /** The market the event belongs to, "" for none. */
    String marketKey();

    /** A tape record of one market. */
    record Tape(long timeMs, long seq, TapeItem.Change item) implements Event {
        @Override
        public int rank() {
            return RANK_TAPE;
        }

        @Override
        public String marketKey() {
            return item.marketId();
        }
    }

    /** A recording hole began in one market, or ({@code tapeEnd}) its tape ended. */
    record Coverage(long timeMs, long seq, String marketId, boolean tapeEnd) implements Event {
        @Override
        public int rank() {
            return RANK_COVERAGE;
        }

        @Override
        public String marketKey() {
            return marketId;
        }
    }

    /** An order reaches the exchange after latency and bet delay (the simulated exchange). */
    record OrderArrival(long timeMs, long seq, String marketId, long orderId) implements Event {
        @Override
        public int rank() {
            return RANK_ORDER_ARRIVAL;
        }

        @Override
        public String marketKey() {
            return marketId;
        }
    }

    /** A cancel reaches the exchange after latency (the simulated exchange). */
    record CancelArrival(long timeMs, long seq, String marketId, long orderId) implements Event {
        @Override
        public int rank() {
            return RANK_CANCEL_ARRIVAL;
        }

        @Override
        public String marketKey() {
            return marketId;
        }
    }

    /** A strategy's timer is due. */
    record TimerDue(long timeMs, long seq, int strategy, Timer timer) implements Event {
        @Override
        public int rank() {
            return RANK_TIMER;
        }

        @Override
        public String marketKey() {
            return timer.marketId() == null ? "" : timer.marketId();
        }
    }
}
