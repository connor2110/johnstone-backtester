package johnstone.report;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import johnstone.cli.MainAccess;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.Pnl;
import johnstone.strategies.FixedBets;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The report files on the synthetic fixture tape and the hand-made queue cases. */
class ReportWriterTest {
    private static final Path PARITY = Path.of("src/test/resources/parity");
    private static final Path QUEUE = Path.of("src/test/resources/queue");

    private static RunResult fixedBets(Path tape, Path bets) {
        EventLoop loop = new EventLoop(Tape.open(tape), MarketFilter.all(), List.of(FixedBets.fromFile(bets)),
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0)));
        loop.run();
        return loop.result();
    }

    private static String[] run(String... argv) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MainAccess.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        return new String[] {Integer.toString(code), out.toString(StandardCharsets.UTF_8),
            err.toString(StandardCharsets.UTF_8)};
    }

    @Test
    void tradesOnTheFixtureBetsAreOneRowPerRunnerTradedAndAddUpToTheMarket() {
        RunResult r = fixedBets(TestTapes.FIXTURE_TAPE, PARITY.resolve("bets.csv"));
        String csv = ReportWriter.trades(TradeResult.of(r.ledger()));
        assertEquals("""
                strategy,market_id,trade_id,selection_id,entry_side,entry_utc,entry_price,entry_stake,exit_utc,exit_price,exit_stake,fills,gross
                fixed-bets,9.000000001,9.000000001:900101,900101,BACK,2030-03-02T16:12:05.000Z,1.0180,1500.00,2030-03-02T16:14:05.000Z,1.0300,50.00,3,25.5000
                fixed-bets,9.000000001,9.000000001:900103,900103,BACK,2030-03-02T16:12:05.000Z,57.1562,21.45,,,,6,-21.4500
                fixed-bets,9.000000002,9.000000002:900202,900202,BACK,2030-03-03T16:56:05.000Z,11.5200,5.00,,,,3,
                """, csv);
        long sum = TradeResult.of(r.ledger()).stream().filter(t -> t.marketId().equals(TestTapes.F1))
                .mapToLong(TradeResult::grossE4).sum();
        assertEquals("4.0500", Pnl.formatE4(sum)); // the market's gross
    }

    @Test
    void theThreeLiquiditySharesAddUpToTheFillRateOnTheQueueCases() {
        RunResult r = fixedBets(QUEUE, QUEUE.resolve("bets.csv"));
        SummaryText.OrderFigures o = SummaryText.OrderFigures.of(r.ledger(), 0);
        assertEquals(3, o.submitted());
        assertEquals(3000, o.sizeSubmittedPence());
        assertEquals(2400, o.sizeFilledPence());
        assertEquals(1400, o.makerQueuePence());
        assertEquals(1000, o.makerCrossedPence());
        assertEquals(o.sizeFilledPence(), o.takerPence() + o.makerQueuePence() + o.makerCrossedPence());
        assertEquals(o.fillRate(), o.share(o.takerPence()) + o.share(o.makerQueuePence())
                + o.share(o.makerCrossedPence()), 1e-12);
        assertEquals(0.8, o.fillRate(), 1e-12);
        assertEquals(3, o.gtcOrders());
        assertEquals(3, o.gtcOrdersWithFill());
    }

    @Test
    void writingTwiceGivesIdenticalBytes(@TempDir Path a, @TempDir Path b) throws IOException {
        for (Path out : List.of(a, b)) {
            RunResult r = fixedBets(TestTapes.FIXTURE_TAPE, PARITY.resolve("bets.csv"));
            new ReportWriter(new SplitSpec.Halves(), Map.of("latency_ms", "0"),
                    Tape.open(TestTapes.FIXTURE_TAPE).fingerprint()).write(out, r);
        }
        List<String> names;
        try (Stream<Path> files = Files.list(a)) {
            names = files.map(p -> p.getFileName().toString()).sorted().toList();
        }
        assertEquals(List.of("config.json", "coverage.csv", "daily.csv", "fills.csv", "markets.csv", "orders.csv",
                "skipped.csv", "summary.json", "summary.txt", "trades.csv"), names);
        for (String n : names) {
            assertArrayEquals(Files.readAllBytes(a.resolve(n)), Files.readAllBytes(b.resolve(n)), n);
        }
        assertEquals(Files.readString(PARITY.resolve("expected_markets.csv")).replace("\r\n", "\n"),
                Files.readString(a.resolve("markets.csv")));
    }

    @Test
    void aSuppliedResultSettlesTheUnsettledFixtureMarket(@TempDir Path out) throws IOException {
        Path results = out.resolve("results.csv");
        Files.writeString(results, "market_id,winner_selection_id\n9.000000002,900202\n9.999,1\n");
        String[] r = run("run", "strategy=fixed-bets", "bets=" + PARITY.resolve("bets.csv"),
                "tape=" + TestTapes.FIXTURE_TAPE, "latency_ms=0", "results=" + results, "out=" + out.resolve("o"));
        assertEquals("0", r[0], r[2]);
        List<String> rows = Files.readAllLines(out.resolve("o/markets.csv"));
        assertEquals("fixed-bets,9.000000002,2030-03-03T15:00:00.000Z,2030-03-03T17:03:30.000Z,SETTLED,900202,1,5.00,"
                + "-5.0000,52.6000,52.6000,1.05,51.5500", rows.get(2));
        // both markets are now in the statistics: nothing is skipped
        assertEquals(List.of("strategy,market_id,reason"), Files.readAllLines(out.resolve("o/skipped.csv")));
    }

    @Test
    void badResultsFilesAndConflictingSplitsAreUsageErrors(@TempDir Path dir) throws IOException {
        Path twice = dir.resolve("twice.csv");
        Files.writeString(twice, "market_id,winner_selection_id\n9.1,5\n9.1,6\n");
        Path malformed = dir.resolve("malformed.csv");
        Files.writeString(malformed, "market_id,winner_selection_id\n9.1\n");
        String bets = "bets=" + PARITY.resolve("bets.csv");
        String tape = "tape=" + TestTapes.FIXTURE_TAPE;
        assertEquals("2", run("run", "strategy=fixed-bets", bets, tape, "results=" + twice)[0]);
        assertEquals("2", run("run", "strategy=fixed-bets", bets, tape, "results=" + malformed)[0]);
        assertEquals("2", run("run", "strategy=fixed-bets", bets, tape, "split=half", "holdout_from=2030-03-03")[0]);
        assertEquals("2", run("run", "strategy=count", tape, "stake=10")[0]); // a parameter count does not take
        String[] unknown = run("run", "strategy=nope", tape);
        assertEquals("2", unknown[0]);
        assertTrue(unknown[2].contains("count, fixed-bets, favourite-hold"), unknown[2]);
    }

    @Test
    void theSummaryCarriesTheBootstrapIntervals(@TempDir Path dir) throws IOException {
        // with the supplied result, the fixture's two markets settle on two days: an interval for ALL
        Path results = dir.resolve("results.csv");
        Files.writeString(results, "market_id,winner_selection_id\n9.000000002,900202\n");
        String bets = "bets=" + PARITY.resolve("bets.csv");
        String tape = "tape=" + TestTapes.FIXTURE_TAPE;
        String[] r = run("run", "strategy=fixed-bets", bets, tape, "latency_ms=0", "results=" + results,
                "out=" + dir.resolve("on"));
        assertEquals("0", r[0], r[2]);
        String json = Files.readString(dir.resolve("on/summary.json"));
        assertTrue(json.contains("\"bootstrap\": {\"resamples\": 2000, \"days\": 2, \"roi_per_stake_low\": "), json);
        // each half has one market, one day: no interval
        assertTrue(json.contains("\"bootstrap\": {\"resamples\": 0, \"days\": 1, \"roi_per_stake_low\": null"), json);
        String text = Files.readString(dir.resolve("on/summary.txt"));
        assertTrue(text.contains("95% interval, bootstrap by day (2000 resamples):"), text);
        assertTrue(text.contains("(2 days)"), text);
        assertTrue(text.contains("n/a: 1 day(s), the bootstrap needs two"), text);
        assertTrue(Files.readString(dir.resolve("on/config.json")).contains("\"bootstrap\": \"2000\""));

        r = run("run", "strategy=fixed-bets", bets, tape, "latency_ms=0", "results=" + results, "bootstrap=0",
                "out=" + dir.resolve("off"));
        assertEquals("0", r[0], r[2]);
        assertTrue(!Files.readString(dir.resolve("off/summary.txt")).contains("bootstrap"));
        assertTrue(Files.readString(dir.resolve("off/summary.json")).contains("\"bootstrap\": {\"resamples\": 0, \"days\": 2,"));
        assertEquals("2", run("run", "strategy=fixed-bets", bets, tape, "bootstrap=-1")[0]);
        assertEquals("2", run("run", "strategy=fixed-bets", bets, tape, "bootstrap=many")[0]);
    }

    @Test
    void optimiseWalksForwardOverTheVariants(@TempDir Path dir) throws IOException {
        // two variants of the fixture's bets (the same file twice), two days with the supplied result: one fold
        Path results = dir.resolve("results.csv");
        Files.writeString(results, "market_id,winner_selection_id\n9.000000002,900202\n");
        Path variants = dir.resolve("variants.txt");
        Files.writeString(variants, "one bets=" + PARITY.resolve("bets.csv") + "\ntwo bets=" + PARITY.resolve("bets.csv")
                + "\n");
        String tape = "tape=" + TestTapes.FIXTURE_TAPE;
        String[] r = run("optimise", "strategy=fixed-bets", tape, "latency_ms=0", "results=" + results,
                "variants=" + variants, "folds=1", "min_markets=1", "out=" + dir.resolve("o"));
        assertEquals("0", r[0], r[2]);
        assertTrue(r[1].contains("walk-forward selection: 2 variants, 1 folds, select=roi_low, min_markets=1"), r[1]);
        String text = Files.readString(dir.resolve("o/optimise.txt"));
        assertTrue(text.contains("OUT OF SAMPLE (the procedure): 0 markets"), text);
        // a single training day has no bootstrap interval, so roi_low picks nothing; roi picks the earlier line
        assertTrue(text.contains("(none qualified)"), text);
        r = run("optimise", "strategy=fixed-bets", tape, "latency_ms=0", "results=" + results,
                "variants=" + variants, "folds=1", "min_markets=1", "select=roi", "out=" + dir.resolve("p"));
        assertEquals("0", r[0], r[2]);
        assertTrue(Files.readString(dir.resolve("p/optimise.csv")).contains(",fixed-bets@one,1,"),
                Files.readString(dir.resolve("p/optimise.csv")));
        String bets = "bets=" + PARITY.resolve("bets.csv");
        assertEquals("2", run("optimise", "strategy=fixed-bets", tape, bets)[0]);                  // no variants
        assertEquals("2", run("run", "strategy=fixed-bets", tape, bets, "folds=2")[0]);           // run has no folds
        assertEquals("2", run("optimise", "strategy=fixed-bets", tape, "variants=" + variants, "folds=5")[0]); // 2 days
        assertEquals("2", run("optimise", "strategy=fixed-bets", tape, "variants=" + variants, "select=best")[0]);
        assertEquals("2", run("optimise", "strategy=fixed-bets", tape, "variants=" + variants, "bootstrap=0")[0]);
    }

    @Test
    void theHoldoutSplitIsNamedInAndOut(@TempDir Path out) throws IOException {
        String[] r = run("run", "strategy=fixed-bets", "bets=" + PARITY.resolve("bets.csv"),
                "tape=" + TestTapes.FIXTURE_TAPE, "latency_ms=0", "holdout_from=2030-03-03", "out=" + out);
        assertEquals("0", r[0], r[2]);
        String json = Files.readString(out.resolve("summary.json"));
        assertTrue(json.contains("\"split\": {\"kind\": \"holdout_from\", \"cut_utc\": \"2030-03-03T00:00:00.000Z\"}"),
                json);
        assertTrue(json.contains("\"in\": {\"markets\": 1,"), json);
        assertTrue(json.contains("\"out\": {\"markets\": 0, \"bets\": 0, \"total_net\": 0.0000, \"total_stake\": 0.00,"
                + " \"commission\": 0.00, \"avg_stake\": null, \"roi_per_stake\": null"), json);
        String config = Files.readString(out.resolve("config.json"));
        assertTrue(config.contains("\"holdout_from\": \"2030-03-03\""), config);
        assertTrue(config.contains("\"latency_ms\": \"0\""), config);
        assertTrue(config.contains("\"tape\": {\"source\": \"gemmell\", \"files\": 7,"), config);
        assertTrue(!config.contains("\"out\""), config);
    }
}
