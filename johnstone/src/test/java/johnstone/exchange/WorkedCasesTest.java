package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import johnstone.cli.MainAccess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Worked cases A, E and F of DESIGN.md 4.4 on the hand-made tapes under
 * {@code src/test/resources/cases/}, replayed through the command line exactly as a user would.
 */
class WorkedCasesTest {
    @TempDir
    Path out;

    private String run(String kase, String latency) throws IOException {
        String dir = "src/test/resources/cases/" + kase;
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        int code = MainAccess.run(new String[] {"run", "strategy=fixed-bets", "bets=" + dir + "/bets.csv", "tape=" + dir,
            "latency_ms=" + latency, "out=" + out}, new PrintStream(stdout, true, StandardCharsets.UTF_8),
                new PrintStream(stderr, true, StandardCharsets.UTF_8));
        assertEquals(0, code, stderr.toString(StandardCharsets.UTF_8));
        return stdout.toString(StandardCharsets.UTF_8);
    }

    private String file(String name) throws IOException {
        return Files.readString(out.resolve(name), StandardCharsets.UTF_8);
    }

    /**
     * A: BACK £100 limit 1.98 FILL_AND_KILL takes £30 @ 2.00, £50 @ 1.99, £20 @ 1.98; if it wins,
     * gross £99.10, commission £1.98, net £97.12; if it loses, -£100.00 and no commission.
     * FILL_OR_KILL for £200 fills nothing (only £180 within the limit). Pre-match: no delay.
     */
    @Test
    void caseATakerWalksTheBook() throws IOException {
        run("A", "0");
        assertEquals("""
                order_id,strategy,market_id,selection_id,side,limit_price,size,tif,persistence,trade_id,submitted_utc,arrival_utc,status,reason,finished_utc,filled
                1,fixed-bets,9.000000001,101,BACK,1.98,200.00,FILL_OR_KILL,LAPSE,9.000000001:101,2030-01-01T13:00:30.000Z,2030-01-01T13:00:30.000Z,CANCELLED,FOK_UNFILLED,2030-01-01T13:00:30.000Z,0.00
                2,fixed-bets,9.000000001,101,BACK,1.98,100.00,FILL_AND_KILL,LAPSE,9.000000001:101,2030-01-01T13:00:30.000Z,2030-01-01T13:00:30.000Z,FILLED,,2030-01-01T13:00:30.000Z,100.00
                3,fixed-bets,9.000000002,101,BACK,1.98,100.00,FILL_AND_KILL,LAPSE,9.000000002:101,2030-01-01T13:00:30.000Z,2030-01-01T13:00:30.000Z,FILLED,,2030-01-01T13:00:30.000Z,100.00
                """, file("orders.csv"));
        assertEquals("""
                time_utc,order_id,strategy,market_id,selection_id,side,price,size,liquidity
                2030-01-01T13:00:30.000Z,2,fixed-bets,9.000000001,101,BACK,2,30.00,TAKER
                2030-01-01T13:00:30.000Z,2,fixed-bets,9.000000001,101,BACK,1.99,50.00,TAKER
                2030-01-01T13:00:30.000Z,2,fixed-bets,9.000000001,101,BACK,1.98,20.00,TAKER
                2030-01-01T13:00:30.000Z,3,fixed-bets,9.000000002,101,BACK,2,30.00,TAKER
                2030-01-01T13:00:30.000Z,3,fixed-bets,9.000000002,101,BACK,1.99,50.00,TAKER
                2030-01-01T13:00:30.000Z,3,fixed-bets,9.000000002,101,BACK,1.98,20.00,TAKER
                """, file("fills.csv"));
        assertEquals("""
                strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net
                fixed-bets,9.000000001,2030-01-01T15:00:00.000Z,2030-01-01T13:01:00.000Z,SETTLED,101,1,100.00,-100.0000,99.1000,99.1000,1.98,97.1200
                fixed-bets,9.000000002,2030-01-01T15:00:00.000Z,2030-01-01T13:01:00.000Z,SETTLED,102,1,100.00,-100.0000,99.1000,-100.0000,0.00,-100.0000
                """, file("markets.csv"));
    }

    /**
     * E: in-play, bet delay 5, latency 200. Submitted at 100.000 s, due 105.200 s. A suspension at
     * 103 s loses it although the market is OPEN again at 104 s. Without the suspension it meets the
     * book as it stands at 105.200 s (a record stamped then is applied first; one a millisecond
     * later is not).
     */
    @Test
    void caseELostInTheDelay() throws IOException {
        run("E", "200");
        assertEquals("""
                order_id,strategy,market_id,selection_id,side,limit_price,size,tif,persistence,trade_id,submitted_utc,arrival_utc,status,reason,finished_utc,filled
                1,fixed-bets,9.000000011,101,BACK,1.99,10.00,FILL_AND_KILL,LAPSE,9.000000011:101,2030-01-01T13:01:40.000Z,2030-01-01T13:01:45.200Z,LOST_IN_DELAY,SUSPENDED,2030-01-01T13:01:43.000Z,0.00
                2,fixed-bets,9.000000012,101,BACK,1.99,10.00,FILL_AND_KILL,LAPSE,9.000000012:101,2030-01-01T13:01:40.000Z,2030-01-01T13:01:45.200Z,FILLED,,2030-01-01T13:01:45.200Z,10.00
                """, file("orders.csv"));
        assertEquals("""
                time_utc,order_id,strategy,market_id,selection_id,side,price,size,liquidity
                2030-01-01T13:01:45.200Z,2,fixed-bets,9.000000012,101,BACK,2,8.00,TAKER
                2030-01-01T13:01:45.200Z,2,fixed-bets,9.000000012,101,BACK,1.99,2.00,TAKER
                """, file("fills.csv"));
        // neither tape settles: the matched one is UNSETTLED (not flat)
        assertEquals("""
                strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net
                fixed-bets,9.000000012,2030-01-01T12:00:00.000Z,2030-01-01T13:01:50.000Z,UNSETTLED,,1,10.00,-10.0000,9.9800,,,
                """, file("markets.csv"));
    }

    /**
     * F: back A £10 @ 3.0 and B £15 @ 4.0 in one market; A wins: gross +£5.00, commission £0.10
     * (not £0.40 on the winning bet), net +£4.90. The same bets when the draw wins: -£25.00, no
     * commission.
     */
    @Test
    void caseFCommissionIsPerMarket() throws IOException {
        run("F", "0");
        assertEquals("""
                strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net
                fixed-bets,9.000000021,2030-01-01T15:00:00.000Z,2030-01-01T13:01:00.000Z,SETTLED,101,2,25.00,-25.0000,35.0000,5.0000,0.10,4.9000
                fixed-bets,9.000000022,2030-01-01T15:00:00.000Z,2030-01-01T13:01:00.000Z,SETTLED,58805,2,25.00,-25.0000,35.0000,-25.0000,0.00,-25.0000
                """, file("markets.csv"));
    }
}
