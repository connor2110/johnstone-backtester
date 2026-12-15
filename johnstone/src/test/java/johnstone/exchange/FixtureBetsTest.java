package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Times;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.report.ReportWriter;
import johnstone.report.Ledger;
import johnstone.strategies.FixedBets;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Twelve fixed bets (cases A2, E2, G and H of DESIGN.md 4.4) on the two scripted markets of the
 * synthetic fixture tape, latency 0. The tape is written by {@code tools/tapegen.py} around these
 * bets, and its comments say what each should meet; the golden {@code expected_*.csv} files are
 * written by the independent Python reference ({@code parity/parity.py}), which shares no code with
 * the engine.
 */
class FixtureBetsTest {
    private static final Path PARITY = Path.of("src/test/resources/parity");
    private static Ledger ledger;

    @BeforeAll
    static void run() {
        EventLoop loop = new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(),
                List.of(FixedBets.fromFile(PARITY.resolve("bets.csv"))),
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0)));
        loop.run();
        ledger = loop.ledger();
    }

    private static Order order(int id) {
        return ledger.orders().get(id - 1);
    }

    /** "1.48 @ 17.5, 0.15 @ 15" for an order's fills. */
    private static String fills(int id) {
        return ledger.fills().stream().filter(f -> f.order().value() == id)
                .map(f -> Money.pounds(f.sizePence()) + " @ " + PriceLadder.format(f.tick()))
                .collect(Collectors.joining(", "));
    }

    private static void row(int id, OrderStatus status, String reason, String finished, String fills) {
        Order o = order(id);
        assertEquals(status, o.status(), "order " + id);
        assertEquals(reason, o.reason(), "order " + id);
        assertEquals(finished, Times.iso(o.finishedMs()).substring(11, 23), "order " + id);
        assertEquals(fills, fills(id), "order " + id);
    }

    @Test
    void everyOrderEndsAsTheScriptSays() {
        assertEquals(12, ledger.orders().size());
        row(1, OrderStatus.LOST_IN_DELAY, "SUSPENDED", "16:05:42.000", "");                    // suspended in the delay
        row(2, OrderStatus.FILLED, "", "16:12:05.000", "4.20 @ 60, 3.10 @ 55, 2.70 @ 50");      // walks three levels
        row(3, OrderStatus.FILLED, "", "16:12:05.000", "1200.00 @ 1.02, 300.00 @ 1.01");
        row(4, OrderStatus.FILLED, "", "16:14:05.000", "50.00 @ 1.03");
        row(5, OrderStatus.CANCELLED, "FOK_UNFILLED", "16:14:05.000", "");                    // only 8.00 at 200+
        row(6, OrderStatus.FILLED, "", "16:17:05.000", "7.00 @ 60");                            // the refilled level
        row(7, OrderStatus.CANCELLED, "FAK_REMAINDER", "16:17:05.000", "2.60 @ 60, 1.85 @ 50"); // what 6 left
        row(8, OrderStatus.REJECTED, "MARKET_NOT_OPEN", "16:21:05.000", "");
        row(9, OrderStatus.LOST_IN_DELAY, "COVERAGE_LOST", "16:24:02.079", "");               // a hole in the delay
        row(10, OrderStatus.REJECTED, "NOT_COVERED", "16:25:00.000", "");                     // inside the hole
        row(11, OrderStatus.REJECTED, "UNKNOWN_MARKET", "16:53:30.000", "");                  // no real definition yet
        row(12, OrderStatus.FILLED, "", "16:56:05.000", "1.60 @ 18, 0.40 @ 15, 3.00 @ 7.6");
    }

    @Test
    void everyBetOnTheInPlayFixturesCarriesTheFiveSecondDelay() {
        for (Order o : ledger.orders()) {
            if (o.status() != OrderStatus.REJECTED) {
                assertEquals(o.submittedMs() + 5_000, o.arrivalMs(), o.toString());
            }
        }
    }

    @Test
    void marketTotals() {
        MarketResult settled = ledger.markets().get(0);
        assertEquals(TestTapes.F1, settled.marketId());
        assertEquals(Outcome.SETTLED, settled.outcome());
        assertEquals(900101, settled.winner());
        assertEquals(5, settled.bets());
        assertEquals(152_145, settled.stakedPence()); // the lay closes the home back: not stake
        // -10.00 + 27.00 - 1.50 - 7.00 - 4.45
        assertEquals("4.0500", Pnl.formatE4(settled.grossE4()));
        assertEquals(8, settled.commissionPence());
        assertEquals("3.9700", Pnl.formatE4(settled.netE4()));
        assertEquals("-1471.4500", Pnl.formatE4(settled.worstE4())); // if the away side had won
        MarketResult unsettled = ledger.markets().get(1);
        assertEquals(TestTapes.F2, unsettled.marketId());
        assertEquals(Outcome.UNSETTLED, unsettled.outcome());
        assertEquals("-5.0000", Pnl.formatE4(unsettled.worstE4()));
        assertEquals("52.6000", Pnl.formatE4(unsettled.bestE4())); // 1.60 x 17 + 0.40 x 14 + 3.00 x 6.6
    }

    @Test
    void theThreeFilesMatchTheGoldenFiles() throws IOException {
        assertEquals(read("expected_orders.csv"), ReportWriter.orders(ledger));
        assertEquals(read("expected_fills.csv"), ReportWriter.fills(ledger));
        assertEquals(read("expected_markets.csv"), ReportWriter.markets(ledger));
    }

    @Test
    void theMarketsFileIsExactlyTheseRows() {
        assertEquals("""
                strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net
                fixed-bets,9.000000001,2030-03-02T15:00:00.000Z,2030-03-02T17:03:15.000Z,SETTLED,900101,5,1521.45,-1471.4500,4.0500,4.0500,0.08,3.9700
                fixed-bets,9.000000002,2030-03-03T15:00:00.000Z,2030-03-03T17:03:30.000Z,UNSETTLED,,1,5.00,-5.0000,52.6000,,,
                """, ReportWriter.markets(ledger));
    }

    /** Golden files are committed with LF line ends (.gitattributes); a CRLF checkout is read the same. */
    private static String read(String name) throws IOException {
        return Files.readString(PARITY.resolve(name), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }
}
