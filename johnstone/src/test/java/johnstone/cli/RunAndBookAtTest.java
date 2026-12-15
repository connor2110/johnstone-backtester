package johnstone.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RunAndBookAtTest {
    private static String main(String... argv) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = Main.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        return TestTapes.lines(out);
    }

    /** The counts over the two fixture markets; the same twice. */
    @Test
    void runOverTheFixtureTape() {
        String out = main("run", "strategy=count", "tape=" + TestTapes.FIXTURE_TAPE);
        assertTrue(out.startsWith("""
                markets=2
                tape_events=664
                prints=284
                print_volume=32762.22
                negative_trd=33
                zeroed_trd=4
                closed_with_result=1
                prints_backer=145
                prints_layer=139
                prints_unknown=0
                coverage_lost=7
                tape_ends=2
                """), out);
        // tape_events: the 665 lines less the delta before the second market's first image
        // the first market's four holes, the second's hole and tape end; the first's tape ends after its result
        assertTrue(out.contains("count.coverage_lost=6\n"), out);
        assertEquals(out, main("run", "strategy=count", "tape=" + TestTapes.FIXTURE_TAPE));
    }

    @Test
    void bookAtOnTheFixtureTape() {
        String out = main("book-at", "tape=" + TestTapes.FIXTURE_TAPE, "market=" + TestTapes.F1,
                "at=2030-03-02T16:12:00Z");
        assertTrue(out.contains("kickoff=2030-03-02T15:00:00Z\n"), out);
        assertTrue(out.contains("in_play=true\n"), out);
        assertTrue(out.contains("bet_delay=5\n"), out);
        assertEquals(11, out.lines().count(), out); // eight header lines and three runners
    }

    /** depth=N prints the best N levels a side: the book bet 2 of the fixture bets walks (DESIGN.md 4.4). */
    @Test
    void bookAtWithDepthOnTheFixtureTape() {
        String out = main("book-at", "tape=" + TestTapes.FIXTURE_TAPE, "market=" + TestTapes.F1,
                "at=2030-03-02T16:12:05Z", "depth=3");
        assertTrue(out.endsWith("""
                900101  back 1.02 x 1200.00 lay 1.03 x 640.00 matched 65329.24
                        back 1.01 x 6000.00 lay 1.04 x 2300.00
                900102  back 190  x 3.00    lay 300  x 1.20   matched 45.00
                        back 170  x 8.50    lay 400  x 4.00
                900103  back 60   x 4.20    lay 70   x 3.00   matched 5700.00
                        back 55   x 3.10    lay 75   x 2.00
                        back 50   x 2.75    lay 80   x 2.00
                """), out);
    }

    /** The example strategy over the league tape: one bet a market it can enter, and a reason for each other. */
    @Test
    void favouriteHoldOnTheLeagueTape(@TempDir Path out) throws IOException {
        String o = main("run", "strategy=favourite-hold", "tape=" + TestTapes.LEAGUE_TAPE,
                "catalogue=" + TestTapes.LEAGUE_TAPE.resolve("catalogue.csv"), "latency_ms=0", "out=" + out);
        assertTrue(o.startsWith("markets=16\n"), o);
        for (String line : List.of("favourite-hold.bets=14", "favourite-hold.skip_not_covered=1",
                "favourite-hold.skip_opened_late=1")) {
            assertTrue(o.contains(line + "\n"), line + " in\n" + o);
        }
        List<String> markets = Files.readAllLines(out.resolve("markets.csv"));
        assertEquals(15, markets.size()); // a header and 14 markets, one of them unsettled (its tape ends first)
        assertEquals(1, markets.stream().filter(l -> l.contains(",UNSETTLED,")).count());
        assertEquals(List.of("strategy,market_id,reason", "favourite-hold,9.000000102,NOT_COVERED",
                "favourite-hold,9.000000103,OPENED_LATE", "favourite-hold,9.000000110,UNSETTLED"),
                Files.readAllLines(out.resolve("skipped.csv")));
        assertTrue(Files.readString(out.resolve("summary.txt")).contains("favourite-hold"));
    }
}
