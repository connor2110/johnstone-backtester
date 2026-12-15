package johnstone.report;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Times;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.exchange.Outcome;
import johnstone.exchange.Pnl;
import johnstone.strategy.OrderRequest;

/**
 * Writes every file of DESIGN.md section 5 to an output directory: a header row, {@code \n} line
 * ends, no quoting; times ISO-8601 UTC with milliseconds; prices as Betfair shows them; pence with
 * two decimals, E4 with four; an empty cell where a value does not exist. Nothing written is a
 * timestamp, a host name or a git SHA, so two runs with the same inputs write identical bytes.
 */
public final class ReportWriter {
    public static final String ORDERS_HEADER = "order_id,strategy,market_id,selection_id,side,limit_price,size,tif,"
            + "persistence,trade_id,submitted_utc,arrival_utc,status,reason,finished_utc,filled";
    public static final String FILLS_HEADER = "time_utc,order_id,strategy,market_id,selection_id,side,price,size,liquidity";
    public static final String MARKETS_HEADER = "strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,"
            + "worst,best,gross,commission,net";
    public static final String TRADES_HEADER = "strategy,market_id,trade_id,selection_id,entry_side,entry_utc,entry_price,"
            + "entry_stake,exit_utc,exit_price,exit_stake,fills,gross";
    public static final String DAILY_HEADER = "strategy,date_utc,markets,net,cumulative,drawdown";
    public static final String SKIPPED_HEADER = "strategy,market_id,reason";
    public static final String COVERAGE_HEADER = "market_id,kind,lost_utc,resumed_utc,length_ms";

    private final SplitSpec split;
    private final Map<String, String> config;
    private final Map<String, String> tape;
    private Map<String, ? extends Map<String, ?>> counts = Map.of();

    /**
     * @param config every key=value the run was started with, defaults applied (for config.json and the caveats)
     */
    public ReportWriter(SplitSpec split, Map<String, String> config) {
        this(split, config, Map.of());
    }

    /** @param tape the tape fingerprint for config.json: source, files, bytes, name_hash */
    public ReportWriter(SplitSpec split, Map<String, String> config, Map<String, String> tape) {
        this.split = split;
        this.config = new TreeMap<>(config);
        this.tape = new TreeMap<>(tape);
    }

    /** Each strategy's own counts (signals, bets, ...), by strategy name, for summary.txt. */
    public ReportWriter withCounts(Map<String, ? extends Map<String, ?>> byStrategy) {
        this.counts = Map.copyOf(byStrategy);
        return this;
    }

    /** Every file of section 5. */
    public void write(Path outDir, RunResult result) throws IOException {
        Files.createDirectories(outDir);
        Ledger ledger = result.ledger();
        write(outDir, "orders.csv", orders(ledger));
        write(outDir, "fills.csv", fills(ledger));
        write(outDir, "markets.csv", markets(ledger));
        write(outDir, "trades.csv", trades(TradeResult.of(ledger)));
        write(outDir, "daily.csv", daily(dailyRows(result)));
        write(outDir, "skipped.csv", skipped(result.skipped()));
        write(outDir, "coverage.csv", coverage(result.coverage()));
        SummaryText summary = new SummaryText(split, config, result).withCounts(counts);
        write(outDir, "summary.json", summary.json());
        write(outDir, "summary.txt", summary.text());
        write(outDir, "config.json", configJson());
    }

    private static void write(Path dir, String name, String text) throws IOException {
        Files.writeString(dir.resolve(name), text, StandardCharsets.UTF_8);
    }

    /** Rows by order id. */
    public static String orders(Ledger ledger) {
        StringBuilder b = new StringBuilder(ORDERS_HEADER).append('\n');
        for (Order o : ledger.orders()) {
            OrderRequest r = o.request();
            b.append(o.id().value()).append(',')
                    .append(ledger.strategies().get(o.strategy())).append(',')
                    .append(r.marketId()).append(',')
                    .append(r.selectionId()).append(',')
                    .append(r.side()).append(',')
                    .append(PriceLadder.isTick(r.limitTick()) ? PriceLadder.format(r.limitTick()) : "").append(',')
                    .append(Money.pounds(r.sizePence())).append(',')
                    .append(r.tif()).append(',')
                    .append(r.persistence()).append(',')
                    .append(r.tradeId()).append(',')
                    .append(Times.iso(o.submittedMs())).append(',')
                    .append(o.arrivalMs() < 0 ? "" : Times.iso(o.arrivalMs())).append(',')
                    .append(o.status()).append(',')
                    .append(o.reason()).append(',')
                    .append(o.finishedMs() < 0 ? "" : Times.iso(o.finishedMs())).append(',')
                    .append(Money.pounds(o.filledPence())).append('\n');
        }
        return b.toString();
    }

    /** Rows in the order the fills happened. */
    public static String fills(Ledger ledger) {
        StringBuilder b = new StringBuilder(FILLS_HEADER).append('\n');
        for (Fill f : ledger.fills()) {
            Order o = ledger.order(f);
            b.append(Times.iso(f.timeMs())).append(',')
                    .append(f.order().value()).append(',')
                    .append(ledger.strategies().get(o.strategy())).append(',')
                    .append(o.request().marketId()).append(',')
                    .append(o.request().selectionId()).append(',')
                    .append(o.request().side()).append(',')
                    .append(PriceLadder.format(f.tick())).append(',')
                    .append(Money.pounds(f.sizePence())).append(',')
                    .append(f.liquidity()).append('\n');
        }
        return b.toString();
    }

    /** Rows by strategy, then market id. An UNSETTLED row leaves winner, gross, commission and net empty. */
    public static String markets(Ledger ledger) {
        StringBuilder b = new StringBuilder(MARKETS_HEADER).append('\n');
        for (MarketResult m : ledger.markets()) {
            boolean unsettled = m.outcome() == Outcome.UNSETTLED;
            b.append(m.strategy()).append(',')
                    .append(m.marketId()).append(',')
                    .append(m.kickoffMs() < 0 ? "" : Times.iso(m.kickoffMs())).append(',')
                    .append(Times.iso(m.settledMs())).append(',')
                    .append(m.outcome()).append(',')
                    .append(m.winner() < 0 ? "" : Long.toString(m.winner())).append(',')
                    .append(m.bets()).append(',')
                    .append(Money.pounds(m.stakedPence())).append(',')
                    .append(Pnl.formatE4(m.worstE4())).append(',')
                    .append(Pnl.formatE4(m.bestE4())).append(',')
                    .append(unsettled ? "" : Pnl.formatE4(m.grossE4())).append(',')
                    .append(unsettled ? "" : Money.pounds(m.commissionPence())).append(',')
                    .append(unsettled ? "" : Pnl.formatE4(m.netE4())).append('\n');
        }
        return b.toString();
    }

    /** One row per strategy x market x trade id with a fill. The exit cells are empty with no exit fill. */
    public static String trades(List<TradeResult> trades) {
        StringBuilder b = new StringBuilder(TRADES_HEADER).append('\n');
        for (TradeResult t : trades) {
            boolean exit = t.exitMs() >= 0;
            b.append(t.strategy()).append(',')
                    .append(t.marketId()).append(',')
                    .append(t.tradeId()).append(',')
                    .append(t.selectionId()).append(',')
                    .append(t.entrySide()).append(',')
                    .append(Times.iso(t.entryMs())).append(',')
                    .append(Pnl.formatE4(t.entryPriceE4())).append(',')
                    .append(Money.pounds(t.entryStakePence())).append(',')
                    .append(exit ? Times.iso(t.exitMs()) : "").append(',')
                    .append(exit ? Pnl.formatE4(t.exitPriceE4()) : "").append(',')
                    .append(exit ? Money.pounds(t.exitStakePence()) : "").append(',')
                    .append(t.fills()).append(',')
                    .append(t.grossKnown() ? Pnl.formatE4(t.grossE4()) : "").append('\n');
        }
        return b.toString();
    }

    /** The daily rows of every strategy, in the run's order, from its markets in the statistics. */
    public static List<DailyRow> dailyRows(RunResult result) {
        List<DailyRow> rows = new ArrayList<>();
        for (String s : result.ledger().strategies()) {
            rows.addAll(DailyRow.of(s, SummaryText.inStatistics(result, s)));
        }
        return rows;
    }

    public static String daily(List<DailyRow> rows) {
        StringBuilder b = new StringBuilder(DAILY_HEADER).append('\n');
        for (DailyRow d : rows) {
            b.append(d.strategy()).append(',')
                    .append(d.dateUtc()).append(',')
                    .append(d.markets()).append(',')
                    .append(Pnl.formatE4(d.netE4())).append(',')
                    .append(Pnl.formatE4(d.cumulativeE4())).append(',')
                    .append(Pnl.formatE4(d.drawdownE4())).append('\n');
        }
        return b.toString();
    }

    public static String skipped(List<SkipRow> rows) {
        StringBuilder b = new StringBuilder(SKIPPED_HEADER).append('\n');
        for (SkipRow r : rows) {
            b.append(r.strategy()).append(',').append(r.marketId()).append(',').append(r.reason()).append('\n');
        }
        return b.toString();
    }

    public static String coverage(List<CoverageRow> rows) {
        StringBuilder b = new StringBuilder(COVERAGE_HEADER).append('\n');
        for (CoverageRow r : rows) {
            boolean resumed = !r.tapeEnd() && r.resumedMs() >= 0;
            b.append(r.marketId()).append(',')
                    .append(r.kind()).append(',')
                    .append(Times.iso(r.lostMs())).append(',')
                    .append(resumed ? Times.iso(r.resumedMs()) : "").append(',')
                    .append(resumed ? Long.toString(r.lengthMs()) : "").append('\n');
        }
        return b.toString();
    }

    /** Every setting in key order, then the tape fingerprint. */
    String configJson() {
        StringBuilder b = new StringBuilder("{\n");
        for (Map.Entry<String, String> e : config.entrySet()) {
            b.append("  ").append(Json.string(e.getKey())).append(": ").append(Json.string(e.getValue())).append(",\n");
        }
        b.append("  \"tape\": {");
        boolean first = true;
        for (String k : List.of("source", "files", "bytes", "name_hash")) {
            String v = tape.get(k);
            if (v == null) {
                continue;
            }
            b.append(first ? "" : ", ").append(Json.string(k)).append(": ")
                    .append(k.equals("files") || k.equals("bytes") ? v : Json.string(v));
            first = false;
        }
        return b.append("}\n}\n").toString();
    }
}
