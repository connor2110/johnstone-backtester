package johnstone.market;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.TreeMap;
import johnstone.core.PriceLadder;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;

class LadderBookTest {
    private static List<Integer> walk(Ladder l) {
        List<Integer> ticks = new ArrayList<>();
        for (int t = l.bestTick(); t >= 0; t = l.nextTick(t)) {
            ticks.add(t);
        }
        return ticks;
    }

    @Test
    void backSideIsBestAtTheHighestPrice() {
        LadderBook atb = new LadderBook(true);
        atb.set(10, 500);
        atb.set(30, 100);
        atb.set(20, 300);
        assertEquals(30, atb.bestTick());
        assertEquals(List.of(30, 20, 10), walk(atb));
        atb.set(30, 0);
        assertEquals(20, atb.bestTick());
        assertEquals(2, atb.levels());
    }

    @Test
    void laySideIsBestAtTheLowestPrice() {
        LadderBook atl = new LadderBook(false);
        atl.set(10, 500);
        atl.set(30, 100);
        assertEquals(10, atl.bestTick());
        assertEquals(List.of(10, 30), walk(atl));
        atl.set(10, 0);
        atl.set(30, 0);
        assertEquals(-1, atl.bestTick());
        assertEquals(0, atl.levels());
    }

    @Test
    void resizingALevelKeepsItAndDeletingAnAbsentLevelIsHarmless() {
        LadderBook atb = new LadderBook(true);
        atb.set(5, 100);
        atb.set(5, 250);
        atb.set(7, 0);
        assertEquals(1, atb.levels());
        assertEquals(250, atb.sizePenceAt(5));
        atb.clear();
        assertEquals(-1, atb.bestTick());
        assertEquals(0, atb.sizePenceAt(5));
    }

    record Change(int tick, long size) {}

    @Provide
    Arbitrary<List<Change>> changes() {
        Arbitrary<Integer> ticks = Arbitraries.integers().between(0, PriceLadder.TICKS - 1);
        Arbitrary<Long> sizes = Arbitraries.oneOf(Arbitraries.just(0L), Arbitraries.longs().between(1, 1_000_000));
        return Combinators.combine(ticks, sizes).as(Change::new).list().ofMaxSize(400);
    }

    /** After every change the cached best tick, level count and walk agree with a sorted map. */
    @Property(tries = 300)
    void agreesWithASortedMapModel(@ForAll("changes") List<Change> changes, @ForAll boolean highestIsBest) {
        LadderBook book = new LadderBook(highestIsBest);
        TreeMap<Integer, Long> model = new TreeMap<>();
        for (Change c : changes) {
            book.set(c.tick(), c.size());
            if (c.size() == 0) {
                model.remove(c.tick());
            } else {
                model.put(c.tick(), c.size());
            }
            NavigableMap<Integer, Long> ordered = highestIsBest ? model.descendingMap() : model;
            assertEquals(model.isEmpty() ? -1 : ordered.firstKey(), book.bestTick());
            assertEquals(model.size(), book.levels());
        }
        NavigableMap<Integer, Long> ordered = highestIsBest ? model.descendingMap() : model;
        assertEquals(List.copyOf(ordered.keySet()), walk(book));
        for (var e : model.entrySet()) {
            assertEquals(e.getValue(), book.sizePenceAt(e.getKey()));
        }
    }
}
