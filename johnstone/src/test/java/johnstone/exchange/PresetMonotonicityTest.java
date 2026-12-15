package johnstone.exchange;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Stream;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.report.Ledger;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.TimeInForce;
import johnstone.testing.Scripted;
import johnstone.testing.TestTapes;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;

/**
 * On a random pre-match tape with random resting orders submitted at random times between its
 * records, so that they come to rest against different books (DESIGN.md 4.3), two properties:
 * <ul>
 *   <li>fills(HARSH) <= fills(NOTE) <= fills(KIND), order by order;</li>
 *   <li>under each preset, one strategy's orders on one runner, side and price fill first come,
 *       first served: no order gets a resting fill while an order that came to rest earlier at the
 *       same price still has a remainder (every preset has partial fills on).</li>
 * </ul>
 * Orders submitted before the first delta may take liquidity on arrival: nothing has filled yet,
 * so their taker parts are the same under every preset. A later order gets a limit that takes
 * nothing on arrival (no opposite size at or through it), so it is a pure maker. A later taker
 * could legitimately take less under NOTE than under HARSH: NOTE's crossing fills enter the
 * own-consumption ledger (4.1), and HARSH has none.
 */
class PresetMonotonicityTest {
    private static final String M = "1.99";
    private static final int BASE = PriceLadder.tickOfText("3");
    private static final int RECORDS = 40;
    private static final List<QueueConfig> PRESETS = List.of(QueueConfig.harsh(), QueueConfig.note(), QueueConfig.kind());

    @Property(tries = 100)
    void harsherPresetsNeverFillMore(@ForAll long seed) throws IOException {
        check(seed, false, false);
    }

    /**
     * Every order on one runner and side, at mixed prices, so they are one group and share each
     * print as one pool (DESIGN.md 4.3 step 1): the ordering still holds order by order.
     */
    @Property(tries = 100)
    void harsherPresetsNeverFillMoreWhenOneSideSharesEachPrint(@ForAll long seed) throws IOException {
        check(seed, true, false);
    }

    /** DESIGN.md 4.3: under every preset, first come, first served at one price. */
    @Property(tries = 100)
    void ownOrdersAtOnePriceFillInTheOrderTheyRested(@ForAll long seed) throws IOException {
        check(seed, true, true);
    }

    /** {@code fifo}: check first come, first served under each preset; otherwise the preset ordering. */
    private static void check(long seed, boolean oneSide, boolean fifo) throws IOException {
        Path dir = Files.createTempDirectory("johnstone-presets");
        try {
            Random r = new Random(seed);
            List<Book> books = writeTape(dir, r);
            List<Timed> orders = orders(r, oneSide, books);
            List<Ledger> ledgers = new ArrayList<>();
            for (QueueConfig q : PRESETS) {
                Ledger l = run(dir, orders, q);
                if (fifo) {
                    assertFirstComeFirstServed(l, "seed " + seed + " " + q);
                }
                ledgers.add(l);
            }
            for (int i = 0; i < orders.size() && !fifo; i++) {
                String where = "seed " + seed + " order " + (i + 1) + " " + orders.get(i);
                long harsh = ledgers.get(0).orders().get(i).filledPence();
                long note = ledgers.get(1).orders().get(i).filledPence();
                long kind = ledgers.get(2).orders().get(i).filledPence();
                assertTrue(harsh <= note, "HARSH " + harsh + " > NOTE " + note + " " + where);
                assertTrue(note <= kind, "NOTE " + note + " > KIND " + kind + " " + where);
            }
        } finally {
            try (Stream<Path> paths = Files.walk(dir)) {
                paths.sorted(Comparator.reverseOrder()).forEach(p -> {
                    try {
                        Files.delete(p);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                });
            }
        }
    }

    /**
     * Walks the fills in the order they happened: a resting fill (not TAKER) of an order is a
     * failure while an order of the same strategy, runner, side and price that came to rest
     * earlier (an earlier arrival, or the same arrival and a lower id) has a remainder.
     */
    private static void assertFirstComeFirstServed(Ledger l, String where) {
        Map<OrderId, Long> filled = new HashMap<>();
        for (Fill f : l.fills()) {
            Order o = l.order(f);
            if (f.liquidity() != Liquidity.TAKER) {
                for (Order a : l.orders()) {
                    boolean earlier = a.arrivalMs() < o.arrivalMs()
                            || a.arrivalMs() == o.arrivalMs() && a.id().value() < o.id().value();
                    if (earlier && a.strategy() == o.strategy() && a.request().selectionId() == o.request().selectionId()
                            && a.request().side() == o.request().side()
                            && a.request().limitTick() == o.request().limitTick()
                            && a.request().tif() == TimeInForce.GTC) {
                        long aFilled = filled.getOrDefault(a.id(), 0L);
                        assertTrue(aFilled == a.request().sizePence(), where + ": " + o.id() + " filled "
                                + Money.pounds(f.sizePence()) + " at " + f.timeMs() + " while " + a.id()
                                + ", resting earlier at the same price, had " + Money.pounds(a.request().sizePence()
                                - aFilled) + " left");
                    }
                }
            }
            filled.merge(o.id(), f.sizePence(), Long::sum);
        }
    }

    /** The recorded book of runner 11 after one record: {@code atb} and {@code atl}, tick to pence. */
    private record Book(TreeMap<Integer, Long> atb, TreeMap<Integer, Long> atl) {
        Book copy() {
            return new Book(new TreeMap<>(atb), new TreeMap<>(atl));
        }

        /** A limit that takes something on arrival: opposite size at or through it. */
        boolean marketable(Side side, int limit) {
            return side == Side.BACK ? !atb.tailMap(limit, true).isEmpty() : !atl.headMap(limit, true).isEmpty();
        }
    }

    /** An order submitted after record {@code slot - 1} (slot 0: before the first delta). */
    private record Timed(int slot, OrderRequest request) {
        long timeMs() {
            return slot == 0 ? 1500 : 2000 + 1000L * (slot - 1) + 500;
        }
    }

    /**
     * An image with a few levels each side of 3.0, then 40 records of level changes and prints
     * near it, one a second from 2000. Returns the book after record k - 1 at index k (index 0: the image).
     */
    private static List<Book> writeTape(Path dir, Random r) {
        List<String> lines = new ArrayList<>();
        List<Book> books = new ArrayList<>();
        Book book = new Book(new TreeMap<>(), new TreeMap<>());
        String def = definition("OPEN", false, 0, "1970-01-01T05:00:00.000Z");
        lines.add(rec(M, 1000, 1000, true, def + ",\"rc\":[{\"id\":11,\"atb\":" + levels(r, -5, -1, book.atb())
                + ",\"atl\":" + levels(r, 1, 5, book.atl()) + "}]"));
        books.add(book.copy());
        TreeMap<Integer, Long> traded = new TreeMap<>();
        for (int i = 0; i < RECORDS; i++) {
            StringBuilder rc = new StringBuilder("{\"id\":11");
            if (r.nextBoolean()) {
                rc.append(",\"atb\":").append(levels(r, -4, 2, book.atb()));
            }
            if (r.nextBoolean()) {
                rc.append(",\"atl\":").append(levels(r, -2, 4, book.atl()));
            }
            if (r.nextInt(3) > 0) {
                StringBuilder trd = new StringBuilder("[");
                int first = BASE - 4 + r.nextInt(9);
                int n = 1 + r.nextInt(2);
                for (int k = 0; k < n; k++) {
                    int tick = k == 0 ? first : first == BASE + 4 ? BASE - 4 : first + 1; // distinct in one record
                    long cum = traded.merge(tick, 100L + r.nextInt(4000), Long::sum);
                    trd.append(k == 0 ? "" : ",").append('[').append(PriceLadder.format(tick)).append(',')
                            .append(Money.pounds(cum)).append(']');
                }
                rc.append(",\"trd\":").append(trd).append(']');
            }
            long t = 2000 + 1000L * i;
            lines.add(rec(M, t, t, false, "\"rc\":[" + rc.append('}') + "]"));
            books.add(book.copy());
        }
        TestTapes.writeSegment(dir, M, 0, 1, lines);
        return books;
    }

    /**
     * {@code [[price,size],...]} for random ticks BASE+from..BASE+to, sizes 0 (delete) to £50,
     * applied to {@code side} as the replay will.
     */
    private static String levels(Random r, int from, int to, TreeMap<Integer, Long> side) {
        StringBuilder b = new StringBuilder("[");
        int n = 1 + r.nextInt(3);
        for (int k = 0; k < n; k++) {
            int tick = BASE + from + r.nextInt(to - from + 1);
            long size = r.nextInt(4) == 0 ? 0 : 100 + r.nextInt(5000);
            if (size == 0) {
                side.remove(tick);
            } else {
                side.put(tick, size);
            }
            b.append(k == 0 ? "" : ",").append('[').append(PriceLadder.format(tick)).append(',')
                    .append(Money.pounds(size)).append(']');
        }
        return b.append(']').toString();
    }

    /**
     * One to six GTC orders, by submit time. Half of them reuse the previous order's side and
     * price, so several of a strategy's orders often rest at one price against different books.
     */
    private static List<Timed> orders(Random r, boolean oneSide, List<Book> books) {
        List<Timed> out = new ArrayList<>();
        int n = 1 + r.nextInt(6);
        Side only = r.nextBoolean() ? Side.BACK : Side.LAY;
        for (int i = 0; i < n; i++) {
            Side side;
            int limit;
            if (!out.isEmpty() && r.nextBoolean()) {
                OrderRequest prev = out.getLast().request();
                side = prev.side();
                limit = prev.limitTick();
            } else {
                side = oneSide ? only : r.nextBoolean() ? Side.BACK : Side.LAY;
                limit = BASE + r.nextInt(7) - 3;
            }
            int slot = r.nextInt(4) == 0 ? 0 : 1 + r.nextInt(RECORDS - 1); // before the last record
            if (slot > 0 && books.get(slot).marketable(side, limit)) {
                List<Integer> makers = new ArrayList<>();
                for (int t = BASE - 3; t <= BASE + 3; t++) {
                    if (!books.get(slot).marketable(side, t)) {
                        makers.add(t);
                    }
                }
                if (makers.isEmpty()) {
                    slot = 0;
                } else {
                    limit = makers.get(r.nextInt(makers.size()));
                }
            }
            out.add(new Timed(slot, new OrderRequest(M, 11, side, limit, 100 + r.nextInt(3000), TimeInForce.GTC,
                    Persistence.LAPSE, null)));
        }
        out.sort(Comparator.comparingInt(Timed::slot)); // stable: the ledger's ids follow this order
        return out;
    }

    private static Ledger run(Path dir, List<Timed> orders, QueueConfig q) {
        Scripted s = new Scripted();
        for (Timed o : orders) {
            s.submitAt(o.timeMs(), o.request());
        }
        EventLoop loop = new EventLoop(Tape.open(dir), MarketFilter.all(), List.of(s),
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0).withQueue(q)));
        loop.run();
        return loop.ledger();
    }
}
