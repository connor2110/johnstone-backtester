package johnstone.cli;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import johnstone.core.PriceLadder;
import johnstone.testing.ArrayLadder;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DepthCommandTest {
    @TempDir
    Path dir;

    /** Case A's book: 2.00 £30, 1.99 £50, 1.98 £100 to back into. */
    private static ArrayLadder caseA() {
        return new ArrayLadder(true).set(PriceLadder.tickOf(2.0), 3000).set(PriceLadder.tickOf(1.99), 5000)
                .set(PriceLadder.tickOf(1.98), 10000);
    }

    @Test
    void aTakerWalksTheBookAndPaysByTheTick() {
        ArrayLadder atb = caseA();
        // £100: £30 at the touch, £50 one tick in, £20 two ticks in: 0.9 ticks a pound, average 1.991
        DepthCommand.Walk w = DepthCommand.walk(atb, 10000);
        assertEquals(0.9, w.ticks(), 1e-12);
        assertEquals(2, w.worst());
        assertEquals(0.45, w.pct(), 1e-9);
        assertEquals(new DepthCommand.Walk(0, 0, 0), DepthCommand.walk(atb, 200));
        assertNull(DepthCommand.walk(atb, 18001));   // more than the whole side
        assertEquals(3000, DepthCommand.within(atb, 0));
        assertEquals(8000, DepthCommand.within(atb, 1));
        assertEquals(18000, DepthCommand.within(atb, 2));
        // all of the first two levels (cost 50 tick-pounds on 80), then 30 of the third keeps the average at one tick
        assertEquals(11000, DepthCommand.capVwap1(atb));
        DepthCommand.Walk atCap = DepthCommand.walk(atb, 11000);
        assertEquals(1.0, atCap.ticks(), 1e-12);
        // the lay side walks up from the lowest price
        ArrayLadder atl = new ArrayLadder(false).set(PriceLadder.tickOf(2.02), 1000).set(PriceLadder.tickOf(2.1), 1000);
        DepthCommand.Walk lay = DepthCommand.walk(atl, 2000);
        assertEquals(2.0, lay.ticks(), 1e-12);   // 2.02 -> 2.10 is four ticks, half the stake there
        assertEquals(4, lay.worst());
        assertEquals(100 * (2.06 - 2.02) / 2.02, lay.pct(), 1e-9);
    }

    @Test
    void theCommandWritesOneRowARunnerAtEachTime() throws IOException {
        String ko = "1970-01-02T15:00:00.000Z";
        long k = Instant.parse(ko).toEpochMilli();
        String m = "1.95";
        TestTapes.writeSegment(dir, m, 0, 1, List.of(
                rec(m, 100_000_000, 100_000_000, true, definition("OPEN", false, 0, ko)
                        + ",\"rc\":[{\"id\":11,\"atb\":[[2,30],[1.99,50],[1.98,100]],\"atl\":[[2.02,40]],\"tv\":500},"
                        + "{\"id\":22,\"atb\":[[3.2,100]],\"atl\":[[3.3,100]]}]"),
                // after T-74:30, before T-10: the touch moves and £100 more is matched on 11
                rec(m, k - 3_000_000, k - 3_000_000, false, "\"rc\":[{\"id\":11,\"atb\":[[2,0]],\"tv\":600}]")));
        Path out = dir.resolve("out/depth.csv");
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"depth", "tape=" + dir, "out=" + out, "before_s=4470,600", "stakes=2,100"},
                new PrintStream(text, true, StandardCharsets.UTF_8), System.err);
        assertEquals(0, code);
        assertTrue(text.toString(StandardCharsets.UTF_8).contains("rows=6"), text.toString(StandardCharsets.UTF_8));
        List<String> lines = Files.readAllLines(out);
        assertEquals("market_id,event,before_s,kickoff_utc,at_utc,status,in_play,covered,last_update_age_s,tape_ended,"
                + "selection_id,ltp,total_matched,traded,back_price,back_size,lay_price,lay_size,spread_ticks,"
                + "back_cap0,back_cap1,back_cap2,back_cap_vwap1,back_2_ticks,back_2_worst,back_2_pct,"
                + "back_100_ticks,back_100_worst,back_100_pct,"
                + "lay_cap0,lay_cap1,lay_cap2,lay_cap_vwap1,lay_2_ticks,lay_2_worst,lay_2_pct,"
                + "lay_100_ticks,lay_100_worst,lay_100_pct", lines.getFirst());
        String first = lines.get(1);
        assertTrue(first.startsWith("1.95,,4470,1970-01-02T15:00:00Z,1970-01-02T13:45:30Z,OPEN,false,true,"), first);
        // 2.00 to 2.02 is one tick
        assertTrue(first.contains(",11,,500.00,0.00,2,30.00,2.02,40.00,1,30.00,80.00,180.00,110.00,0.0000,0,0.0000,"
                + "0.9000,2,0.4500,40.00,40.00,40.00,40.00,0.0000,0,0.0000,,,"), first);
        // at T-10 the touch is 1.99 and the £100 back costs (50 x 0 + 50 x 1) / 100 = 0.5 ticks
        String late = lines.get(4);
        assertTrue(late.contains(",600,") && late.contains(",11,,600.00,0.00,1.99,50.00,2.02,"), late);
        assertTrue(late.contains(",0.5000,1,"), late);
        assertTrue(lines.get(3).contains(",58805,"), lines.get(3));
    }

    @Test
    void aRecordingThatStartsAfterASnapshotHasNoRowThere() throws IOException {
        String ko = "1970-01-02T15:00:00.000Z";
        long k = Instant.parse(ko).toEpochMilli();
        String m = "1.96";
        TestTapes.writeSegment(dir, m, 0, 1, List.of(
                rec(m, k - 1_800_000, k - 1_800_000, true, definition("OPEN", false, 0, ko)
                        + ",\"rc\":[{\"id\":11,\"atb\":[[2,30]],\"atl\":[[2.02,40]]}]")));
        Path out = dir.resolve("late.csv");
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        int code = Main.run(new String[] {"depth", "tape=" + dir, "out=" + out, "before_s=4470,600", "stakes=2"},
                new PrintStream(text, true, StandardCharsets.UTF_8), System.err);
        assertEquals(0, code);
        assertTrue(text.toString(StandardCharsets.UTF_8).contains("not_recorded_yet=1"),
                text.toString(StandardCharsets.UTF_8));
        List<String> lines = Files.readAllLines(out);
        assertEquals(4, lines.size(), lines.toString());
        assertTrue(lines.stream().skip(1).allMatch(l -> l.contains(",600,")), lines.toString());
    }
}
