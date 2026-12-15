package johnstone.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.DoubleRange;
import net.jqwik.api.constraints.IntRange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class PriceLadderTest {
    @Test
    void hasThreeHundredAndFiftyTicksFromOneOhOneToOneThousand() {
        assertEquals(350, PriceLadder.TICKS);
        assertEquals(101, PriceLadder.hundredths(0));
        assertEquals(100_000, PriceLadder.hundredths(349));
        for (int t = 1; t < PriceLadder.TICKS; t++) {
            assertTrue(PriceLadder.hundredths(t) > PriceLadder.hundredths(t - 1), "strictly increasing at " + t);
        }
    }

    @ParameterizedTest
    @CsvSource({"1.01,0", "1.02,1", "2.0,99", "2.02,100", "3.0,149", "3.05,150", "4.0,169", "4.1,170",
        "6.0,189", "6.2,190", "10.0,209", "10.5,210", "20,229", "21,230", "30,239", "32,240", "50,249",
        "55,250", "100,259", "110,260", "1000,349"})
    void knownTicks(double price, int tick) {
        assertEquals(tick, PriceLadder.tickOf(price));
        assertEquals(price, PriceLadder.price(tick));
    }

    @ParameterizedTest
    @ValueSource(doubles = {1.0, 1.005, 2.01, 2.03, 3.02, 4.05, 6.1, 10.2, 20.5, 31, 52, 105, 1005, 1010, 0, -2,
        Double.NaN, Double.POSITIVE_INFINITY})
    void offLadderPricesAreRejected(double price) {
        assertEquals(-1, PriceLadder.tickOf(price));
    }

    @Test
    void offLadderHundredthsAreRejected() {
        assertEquals(-1, PriceLadder.tickOfHundredths(100));
        assertEquals(-1, PriceLadder.tickOfHundredths(201));
        assertEquals(-1, PriceLadder.tickOfHundredths(-1));
        assertEquals(-1, PriceLadder.tickOfHundredths(100_010));
        assertThrows(IllegalArgumentException.class, () -> PriceLadder.hundredths(350));
        assertThrows(IllegalArgumentException.class, () -> PriceLadder.hundredths(-1));
    }

    @Test
    void formatsWithoutTrailingZeros() {
        assertEquals("1.94", PriceLadder.format(PriceLadder.tickOf(1.94)));
        assertEquals("4.3", PriceLadder.format(PriceLadder.tickOf(4.3)));
        assertEquals("2", PriceLadder.format(PriceLadder.tickOf(2.0)));
        assertEquals("1000", PriceLadder.format(349));
        assertEquals("1.05", PriceLadder.format(4));
    }

    @Property
    void priceRoundTrips(@ForAll @IntRange(min = 0, max = 349) int tick) {
        assertEquals(tick, PriceLadder.tickOf(PriceLadder.price(tick)));
        assertEquals(tick, PriceLadder.tickOfHundredths(PriceLadder.hundredths(tick)));
    }

    @Property
    void anyPriceMapsToItsOwnTickOrNone(@ForAll @DoubleRange(min = 0.5, max = 1100) double price) {
        int tick = PriceLadder.tickOf(price);
        if (tick >= 0) {
            assertEquals(price, PriceLadder.price(tick), 1e-9);
        }
    }

    @Property
    void everyLadderHundredthIsFoundAndNothingElse(@ForAll @IntRange(min = 0, max = 100_000) int h) {
        int tick = PriceLadder.tickOfHundredths(h);
        if (tick >= 0) {
            assertEquals(h, PriceLadder.hundredths(tick));
        } else {
            for (int t = 0; t < PriceLadder.TICKS; t++) {
                assertTrue(PriceLadder.hundredths(t) != h);
            }
        }
    }
}
