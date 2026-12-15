package johnstone.strategies;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.io.PrintStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import johnstone.cli.MainAccess;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The example strategy's rule, on hand-made markets with three runners (11, 22 and the draw). */
class FavouriteHoldTest {
    private static final String KO = "2030-01-01T15:00:00.000Z";
    private static final long K = Instant.parse(KO).toEpochMilli();
    private static final long MIN = 60_000;

    /** A book: each runner's best back price (what a BACK takes) with £100 there, and a lay a tick or so above. */
    private static String book(String b11, String b22, String bDraw) {
        StringBuilder s = new StringBuilder("\"rc\":[");
        String[][] rows = {{"11", b11}, {"22", b22}, {"58805", bDraw}};
        for (int i = 0; i < rows.length; i++) {
            s.append(i == 0 ? "" : ",").append("{\"id\":").append(rows[i][0]);
            if (rows[i][1] != null) {
                s.append(",\"atb\":[[").append(rows[i][1]).append(",100]]");
            }
            s.append(",\"atl\":[[1000,5]]}");
        }
        return s.append("]").toString();
    }

    private static String open(String market, long t, String marketTime, String book) {
        return rec(market, t, t, true, definition("OPEN", false, 0, marketTime) + "," + book);
    }

    private static String[] run(Path tape, Path out, String... more) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        ByteArrayOutputStream e = new ByteArrayOutputStream();
        String[] argv = new String[4 + more.length];
        argv[0] = "run";
        argv[1] = "strategy=favourite-hold";
        argv[2] = "tape=" + tape;
        argv[3] = "out=" + out;
        System.arraycopy(more, 0, argv, 4, more.length);
        int code = MainAccess.run(argv, new PrintStream(o, true, StandardCharsets.UTF_8),
                new PrintStream(e, true, StandardCharsets.UTF_8));
        assertEquals(0, code, e.toString(StandardCharsets.UTF_8));
        return new String[] {o.toString(StandardCharsets.UTF_8)};
    }

    /** order_id,market,selection,side,limit,size,tif,submitted for each order. */
    private static List<String> orders(Path out) throws IOException {
        return Files.readAllLines(out.resolve("orders.csv")).stream().skip(1).map(l -> {
            String[] f = l.split(",", -1);
            return String.join(" ", f[2], f[3], f[4], f[5], f[6], f[7], f[10]);
        }).toList();
    }

    @Test
    void backsTheShortestPriceAtItsTimeAndSaysWhyItLeftTheRest(@TempDir Path dir) throws IOException {
        Path tape = Files.createDirectory(dir.resolve("tape"));
        // 9.1: the favourite is 22 at 1.8 (11 at 2.5, the draw 3.6)
        TestTapes.writeSegment(tape, "9.1", K - 60 * MIN, 1, List.of(open("9.1", K - 60 * MIN, KO, book("2.5", "1.8", "3.6")),
                rec("9.1", K - 10 * MIN, K - 10 * MIN, false, book("2.5", "1.8", "3.6"))));
        // 9.2: a tie at 2.2 goes to 11, the runner listed first
        TestTapes.writeSegment(tape, "9.2", K - 60 * MIN, 2, List.of(open("9.2", K - 60 * MIN, KO, book("2.2", "2.2", "3.6")),
                rec("9.2", K - 10 * MIN, K - 10 * MIN, false, book("2.2", "2.2", "3.6"))));
        // 9.3: first recorded 20 minutes before the off
        TestTapes.writeSegment(tape, "9.3", K - 20 * MIN, 3, List.of(open("9.3", K - 20 * MIN, KO, book("2", "4", "3.5")),
                rec("9.3", K - 10 * MIN, K - 10 * MIN, false, book("2", "4", "3.5"))));
        // 9.4: the kick-off moves a quarter of an hour later, an hour before the old one
        TestTapes.writeSegment(tape, "9.4", K - 90 * MIN, 4, List.of(open("9.4", K - 90 * MIN, KO, book("2", "4", "3.5")),
                rec("9.4", K - 60 * MIN, K - 60 * MIN, false, definition("OPEN", false, 0, "2030-01-01T15:15:00.000Z")),
                rec("9.4", K - 10 * MIN, K - 10 * MIN, false, book("2", "4", "3.5"))));
        // 9.5: nothing to back on the draw
        TestTapes.writeSegment(tape, "9.5", K - 60 * MIN, 5, List.of(open("9.5", K - 60 * MIN, KO, book("2", "4", null)),
                rec("9.5", K - 10 * MIN, K - 10 * MIN, false, book("2", "4", null))));
        // 9.6: the recording stops at minus 40: no book at minus 30
        TestTapes.writeSegment(tape, "9.6", K - 60 * MIN, 6, List.of(open("9.6", K - 60 * MIN, KO, book("2", "4", "3.5")),
                rec("9.6", K - 40 * MIN, K - 40 * MIN, false, book("2", "4", "3.5"))));

        Path out = dir.resolve("out");
        run(tape, out, "latency_ms=0");
        assertEquals(List.of("9.1 22 BACK 1.8 2.00 FILL_AND_KILL 2030-01-01T14:30:00.000Z",
                "9.2 11 BACK 2.2 2.00 FILL_AND_KILL 2030-01-01T14:30:00.000Z",
                "9.4 11 BACK 2 2.00 FILL_AND_KILL 2030-01-01T14:45:00.000Z"), orders(out));
        assertEquals(List.of("strategy,market_id,reason", "favourite-hold,9.1,UNSETTLED", "favourite-hold,9.2,UNSETTLED",
                "favourite-hold,9.3,OPENED_LATE", "favourite-hold,9.4,UNSETTLED", "favourite-hold,9.5,NO_PRICE",
                "favourite-hold,9.6,NOT_COVERED"), Files.readAllLines(out.resolve("skipped.csv")));
    }

    @Test
    void anEntryTheTapeNeverReachesIsTapeEnded(@TempDir Path dir) throws IOException {
        Path tape = Files.createDirectory(dir.resolve("tape"));
        TestTapes.writeSegment(tape, "9.7", K - 60 * MIN, 1, List.of(open("9.7", K - 60 * MIN, KO, book("2", "4", "3.5")),
                rec("9.7", K - 45 * MIN, K - 45 * MIN, false, book("2", "4", "3.5"))));
        Path out = dir.resolve("out");
        run(tape, out, "mins_before=10", "stake=5");
        assertEquals(List.of(), orders(out));
        assertEquals(List.of("strategy,market_id,reason", "favourite-hold,9.7,TAPE_ENDED"),
                Files.readAllLines(out.resolve("skipped.csv")));
    }

    @Test
    void badParametersAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> new FavouriteHold(0, 30));
        assertThrows(IllegalArgumentException.class, () -> new FavouriteHold(200, -1));
    }
}
