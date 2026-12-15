package johnstone.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import johnstone.core.Money;
import johnstone.data.Catalogue;
import johnstone.data.HistoricalBasicTape;
import johnstone.data.MarketCursor;
import johnstone.data.Tape;
import johnstone.data.TapeSource;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.engine.RunSummary;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.FillPresets;
import johnstone.exchange.GapPolicy;
import johnstone.exchange.LtpFillConfig;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.exchange.Pnl;
import johnstone.exchange.QueueConfig;
import johnstone.exchange.UnsettledPolicy;
import johnstone.report.Ledger;
import johnstone.report.ReportWriter;
import johnstone.report.RunResult;
import johnstone.report.SplitSpec;
import johnstone.exchange.MarketResult;
import johnstone.report.Bootstrap;
import johnstone.report.Optimise;
import johnstone.report.SummaryText;
import johnstone.strategies.CountedStrategy;
import johnstone.strategies.FixedBets;
import johnstone.strategies.StrategyRegistry;
import johnstone.strategy.Strategy;

/**
 * {@code run strategy=NAME tape=DIR [source=gemmell|bf-basic] [catalogue=FILE] [strategy parameters]
 * [market=ID,ID] [from=DATE] [to=DATE] [ko_from=DATE] [ko_to=DATE] [competition=TEXT,TEXT]
 * [team=TEXT,TEXT] [bridge_gap_ms=N] [latency_ms=200] [in_play_delay_default=5] [commission_bps=200]
 * [min_stake=1.00] [gap_policy=cancel|keep_no_credit] [unsettled_policy=settle_if_flat|leave_unsettled]
 * [fill_preset=note|harsh|kind] [back_slip_ticks=1] [lay_slip_ticks=1] [results=FILE]
 * [split=half | holdout_from=YYYY-MM-DD] [bootstrap=2000] [variants=FILE] [out=DIR]}.
 *
 * <p>{@code bootstrap=N}: the resamples behind summary's 95% intervals (by day; 0 for none).
 *
 * <p>{@code variants=FILE} runs several settings of the strategy in one pass over the tape: a line
 * {@code label key=value ...} per variant, its settings over the shared ones; each is reported as
 * {@code <strategy>@<label>}, in the same files, as if it had run alone.
 */
public final class RunCommand {
    private RunCommand() {}

    public static void run(Args args, PrintStream out) {
        run(args, out, false);
    }

    /**
     * {@code optimise}: {@code run} with {@code variants=FILE} required, then walk-forward selection
     * over the variants' results ({@link Optimise}): {@code folds=4 select=roi_low min_markets=10}.
     */
    public static void optimise(Args args, PrintStream out) {
        run(args, out, true);
    }

    private static void run(Args args, PrintStream out, boolean optimise) {
        String strategyName = args.required("strategy");
        String sourceName = args.string("source", "gemmell");
        TapeSource source = switch (sourceName) {
            case "gemmell" -> Tape.open(args.path("tape"));
            case "bf-basic" -> HistoricalBasicTape.open(args.path("tape"));
            default -> throw new Args.UsageException("source must be gemmell or bf-basic, got '" + sourceName + "'");
        };
        String catalogueFile = args.string("catalogue", null);
        Catalogue catalogue;
        try {
            catalogue = catalogueFile == null ? source.catalogue() : Catalogue.read(Path.of(catalogueFile));
        } catch (IllegalArgumentException | UncheckedIOException e) {
            throw new Args.UsageException("catalogue: " + e.getMessage());
        }
        String markets = args.string("market", null);
        Set<String> ids = markets == null || markets.isEmpty() ? Set.of()
                : Arrays.stream(markets.split(",")).map(String::trim).collect(Collectors.toSet());
        MarketFilter filter = new MarketFilter(ids, args.instantMs("from", Long.MIN_VALUE),
                args.instantMs("to", Long.MAX_VALUE), args.instantMs("ko_from", Long.MIN_VALUE), koTo(args),
                list(args.string("competition", null)), list(args.string("team", null)));
        if (filter.usesCatalogue() && catalogue.isEmpty()) {
            throw new Args.UsageException("ko_from, ko_to, competition and team need a catalogue (catalogue=FILE)");
        }
        EngineConfig config = new EngineConfig(args.longValue("bridge_gap_ms", MarketCursor.DEFAULT_BRIDGE_GAP_MS),
                exchangeConfig(args));
        String outDir = args.string("out", null);
        SplitSpec split = split(args);
        long resamples = args.longValue("bootstrap", Bootstrap.DEFAULT_RESAMPLES);
        if (resamples < 0 || resamples > 100_000) {
            throw new Args.UsageException("bootstrap must be 0 (none) to 100000 resamples, got " + resamples);
        }
        int folds = 0;
        Optimise.Rule rule = Optimise.Rule.ROI_LOW;
        int minMarkets = 0;
        if (optimise) {
            if (!args.has("variants")) {
                throw new Args.UsageException("optimise needs variants=FILE: the grid to choose from");
            }
            folds = (int) args.longValue("folds", 4);
            if (folds < 1 || folds > 100) {
                throw new Args.UsageException("folds must be 1 to 100, got " + folds);
            }
            try {
                rule = Optimise.Rule.parse(args.string("select", "roi_low"));
            } catch (IllegalArgumentException e) {
                throw new Args.UsageException(e.getMessage());
            }
            if (rule == Optimise.Rule.ROI_LOW && resamples == 0) {
                throw new Args.UsageException("select=roi_low needs the bootstrap: give bootstrap above 0");
            }
            minMarkets = (int) args.longValue("min_markets", 10);
            if (minMarkets < 1) {
                throw new Args.UsageException("min_markets must be at least 1, got " + minMarkets);
            }
        }
        String resultsFile = args.string("results", null);
        Map<String, Long> supplied = resultsFile == null ? Map.of() : readResults(Path.of(resultsFile));
        String variantsFile = args.string("variants", null);
        List<Strategy> strategies;
        List<String> variantLines = List.of();
        Map<String, String> variantSettings = Map.of();
        if (variantsFile == null) {
            strategies = List.of(StrategyRegistry.create(strategyName, args));
        } else {
            variantLines = readVariantLines(Path.of(variantsFile));
            Variants v = variants(strategyName, args, variantLines);
            strategies = v.strategies();
            variantSettings = v.settings();
        }
        args.rejectUnused();

        EventLoop loop = new EventLoop(source, catalogue, filter, strategies, config);
        loop.exchange().setSuppliedResults(supplied);
        RunSummary summary;
        try {
            summary = loop.run();
        } catch (FixedBets.BadBets | EventLoop.MissingCapability e) {
            throw new Args.UsageException(e.getMessage());
        }
        summary.lines().forEach((k, v) -> out.println(k + "=" + v));
        if (source instanceof HistoricalBasicTape basic) {
            HistoricalBasicTape.BasicStats b = basic.stats();
            out.println("bf_basic.files=" + b.files());
            out.println("bf_basic.ignored_files=" + b.ignoredFiles());
            out.println("bf_basic.duplicate_files=" + b.duplicateFiles());
            out.println("bf_basic.truncated_files=" + b.truncatedFiles());
            out.println("bf_basic.bad_lines=" + b.badLines());
        }
        for (Strategy strategy : strategies) {
            if (strategy instanceof CountedStrategy c) {
                c.counts().forEach((k, v) -> out.println(c.name() + "." + k + "=" + v));
            }
        }
        Ledger ledger = loop.ledger();
        if (!ledger.orders().isEmpty()) {
            exchangeLines(loop.result()).forEach((k, v) -> out.println(k + "=" + v));
        }
        if (outDir != null) {
            Map<String, String> settings = new TreeMap<>(args.effective());
            // where the files go and where the tape sits are not settings of the run: the tape is
            // identified by its fingerprint, so a copy of it elsewhere gives the same bytes
            settings.remove("out");
            settings.remove("tape");
            // the variants themselves, not where their file sat: label and settings, one per line
            if (settings.remove("variants") != null) {
                settings.put("variants", String.join(" | ", variantLines));
                // and what each variant ran with, its strategy's defaults included, as a solo run records them
                variantSettings.forEach((label, set) -> settings.put("variant." + label, set));
            }
            try {
                ReportWriter writer = new ReportWriter(split, settings, source.fingerprint());
                Map<String, Map<String, ?>> counts = new java.util.LinkedHashMap<>();
                for (Strategy strategy : strategies) {
                    if (strategy instanceof CountedStrategy c) {
                        counts.put(c.name(), c.counts());
                    }
                }
                if (!counts.isEmpty()) {
                    writer.withCounts(counts);
                }
                writer.write(Path.of(outDir), loop.result());
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write " + outDir, e);
            }
        }
        if (optimise) {
            Map<String, List<MarketResult>> byVariant = new java.util.LinkedHashMap<>();
            for (String name : ledger.strategies()) {
                byVariant.put(name, SummaryText.inStatistics(loop.result(), name));
            }
            Optimise.Result r;
            try {
                r = Optimise.of(byVariant, folds, rule, minMarkets, (int) resamples);
            } catch (IllegalArgumentException e) {
                throw new Args.UsageException("optimise: " + e.getMessage());
            }
            String text = Optimise.text(r, byVariant.size());
            out.print(text);
            if (outDir != null) {
                try {
                    java.nio.file.Files.writeString(Path.of(outDir, "optimise.txt"), text,
                            java.nio.charset.StandardCharsets.UTF_8);
                    java.nio.file.Files.writeString(Path.of(outDir, "optimise.csv"), Optimise.csv(r),
                            java.nio.charset.StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new UncheckedIOException("cannot write " + outDir, e);
                }
            }
        }
    }

    /**
     * Keys that set up the run itself (the tape, the filter, the exchange, the report): one engine
     * serves every variant, so a variant may not change them.
     */
    static final Set<String> ENGINE_KEYS = Set.of("strategy", "variants", "tape", "source", "catalogue", "market",
            "from", "to", "ko_from", "ko_to", "competition", "team", "bridge_gap_ms", "latency_ms",
            "in_play_delay_default", "commission_bps", "min_stake", "gap_policy", "unsettled_policy", "fill_preset",
            "back_slip_ticks", "lay_slip_ticks", "results", "split", "holdout_from", "bootstrap", "folds", "select", "min_markets", "out");

    /** U+FEFF, the byte-order mark. */
    private static final char BOM = (char) 0xFEFF;

    /**
     * The variants file's lines: blank lines and {@code #} comments dropped, the rest trimmed. A
     * byte-order mark at the very start of the file is dropped: Windows PowerShell 5's
     * {@code Set-Content -Encoding utf8} writes one, and it would hide a first-line comment.
     * Anywhere else the character is left in the line, for the label and key checks to judge.
     */
    static List<String> readVariantLines(Path file) {
        try {
            List<String> lines = new java.util.ArrayList<>(java.nio.file.Files.readAllLines(file));
            if (!lines.isEmpty() && !lines.getFirst().isEmpty() && lines.getFirst().charAt(0) == BOM) {
                lines.set(0, lines.getFirst().substring(1));
            }
            return lines.stream().map(String::strip).filter(l -> !l.isEmpty() && !l.startsWith("#")).toList();
        } catch (IOException e) {
            throw new Args.UsageException("variants: cannot read " + file + ": " + e.getMessage());
        }
    }

    /**
     * One labelled strategy a line: {@code label key=value ...}, each line's settings over the shared
     * ones on the command line. A line may not set an engine key, two lines may not share a label,
     * and every key a line gives must be one its strategy reads (as the command line's must).
     */
    /**
     * The variants' strategies, and for each label the settings it ran with: every strategy setting
     * it read, the shared ones, its own and its strategy's defaults, as {@code key=value ...}.
     */
    record Variants(List<Strategy> strategies, Map<String, String> settings) {}

    static Variants variants(String strategyName, Args shared, List<String> lines) {
        if (lines.isEmpty()) {
            throw new Args.UsageException("variants: the file has no variants");
        }
        List<Strategy> out = new java.util.ArrayList<>();
        Map<String, String> recorded = new java.util.LinkedHashMap<>();
        Set<String> labels = new java.util.HashSet<>();
        for (String line : lines) {
            String[] parts = line.split("\\s+");
            String label = parts[0];
            if (!labels.add(label)) {
                throw new Args.UsageException("variants: label '" + label + "' given twice");
            }
            Map<String, String> own = new java.util.LinkedHashMap<>();
            for (int i = 1; i < parts.length; i++) {
                int eq = parts[i].indexOf('=');
                if (eq <= 0) {
                    throw new Args.UsageException("variants: " + label + ": expected key=value, got '" + parts[i] + "'");
                }
                String key = parts[i].substring(0, eq);
                if (ENGINE_KEYS.contains(key)) {
                    throw new Args.UsageException("variants: " + label + ": " + key
                            + " sets up the run, so it is the same for every variant: give it on the command line");
                }
                if (own.put(key, parts[i].substring(eq + 1)) != null) {
                    throw new Args.UsageException("variants: " + label + ": '" + key + "' given twice");
                }
            }
            Args mine = shared.overlay(own);
            Strategy s;
            try {
                s = new johnstone.strategies.Variant(StrategyRegistry.create(strategyName, mine), label);
            } catch (IllegalArgumentException e) {
                throw new Args.UsageException("variants: " + e.getMessage());
            }
            Set<String> unused = new java.util.TreeSet<>(own.keySet());
            unused.removeAll(mine.used());
            if (!unused.isEmpty()) {
                throw new Args.UsageException("variants: " + label + ": unknown argument(s) for " + strategyName + ": "
                        + String.join(", ", unused));
            }
            shared.markUsed(mine.used()); // the shared strategy settings the variants read
            out.add(s);
            recorded.put(label, mine.effective().entrySet().stream()
                    .filter(e -> !ENGINE_KEYS.contains(e.getKey()))
                    .map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(" ")));
        }
        return new Variants(out, recorded);
    }

    /** Comma-separated alternatives, or none. */
    private static List<String> list(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    /** {@code ko_to} is inclusive: a date alone means the end of that day. */
    private static long koTo(Args args) {
        String v = args.string("ko_to", null);
        if (v == null) {
            return Long.MAX_VALUE;
        }
        long ms = args.instantMs("ko_to");
        return v.length() == 10 ? ms + 86_400_000L - 1 : ms;
    }

    /** {@code split=half} (the default) or {@code holdout_from=YYYY-MM-DD}; both is a usage error. */
    static SplitSpec split(Args args) {
        boolean holdout = args.has("holdout_from");
        if (holdout && args.has("split")) {
            throw new Args.UsageException("give split=half or holdout_from=DATE, not both");
        }
        if (holdout) {
            String d = args.string("holdout_from", null);
            if (d.length() != 10) {
                throw new Args.UsageException("holdout_from must be a date YYYY-MM-DD, got '" + d + "'");
            }
            return new SplitSpec.HoldoutFrom(args.instantMs("holdout_from"));
        }
        String s = args.string("split", "half");
        if (!s.equals("half")) {
            throw new Args.UsageException("split must be half (or give holdout_from=DATE), got '" + s + "'");
        }
        return new SplitSpec.Halves();
    }

    /**
     * {@code market_id,winner_selection_id} after a header row: results for markets whose result
     * the tape never shows (DESIGN.md 4.7). A malformed row or a repeated market id is a usage error.
     */
    static Map<String, Long> readResults(Path csv) {
        List<String> lines;
        try {
            lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new Args.UsageException("cannot read results file " + csv + ": " + e.getMessage());
        }
        Map<String, Long> out = new LinkedHashMap<>();
        boolean header = true;
        int n = 0;
        for (String raw : lines) {
            n++;
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (header) {
                header = false;
                if (!line.equals("market_id,winner_selection_id")) {
                    throw new Args.UsageException(csv + ":" + n + ": expected the header market_id,winner_selection_id");
                }
                continue;
            }
            String[] f = line.split(",", -1);
            if (f.length != 2 || f[0].isBlank()) {
                throw new Args.UsageException(csv + ":" + n + ": expected market_id,winner_selection_id");
            }
            long winner;
            try {
                winner = Long.parseLong(f[1].trim());
            } catch (NumberFormatException e) {
                throw new Args.UsageException(csv + ":" + n + ": bad selection id '" + f[1] + "'");
            }
            if (out.put(f[0].trim(), winner) != null) {
                throw new Args.UsageException(csv + ":" + n + ": market " + f[0].trim() + " given twice");
            }
        }
        return out;
    }

    /** The exchange settings of `run` (latency, fill preset, gaps, commission, ...), for other drivers of the engine. */
    public static ExchangeConfig exchangeConfig(Args args) {
        ExchangeConfig d = ExchangeConfig.defaults();
        String minStake = args.string("min_stake", Money.pounds(d.minStakePence()));
        long minStakePence;
        try {
            minStakePence = Money.parsePence(minStake);
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException("min_stake: " + e.getMessage());
        }
        QueueConfig queue;
        try {
            queue = FillPresets.byName(args.string("fill_preset", "note"));
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException("fill_preset: " + e.getMessage());
        }
        LtpFillConfig ltp;
        try {
            ltp = new LtpFillConfig((int) args.longValue("back_slip_ticks", d.ltpFill().backSlipTicks()),
                    (int) args.longValue("lay_slip_ticks", d.ltpFill().laySlipTicks()));
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException(e.getMessage());
        }
        return new ExchangeConfig(
                args.longValue("latency_ms", d.latencyMs()),
                (int) args.longValue("in_play_delay_default", d.defaultInPlayDelaySec()),
                minStakePence,
                (int) args.longValue("commission_bps", d.commissionBps()),
                d.cancelRestingOnInPlaySuspend(),
                enumValue(GapPolicy.class, "gap_policy", args.string("gap_policy", lower(d.gapPolicy())), d.gapPolicy()),
                enumValue(UnsettledPolicy.class, "unsettled_policy",
                        args.string("unsettled_policy", lower(d.unsettledPolicy())), d.unsettledPolicy()),
                queue, ltp);
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    static <E extends Enum<E>> E enumValue(Class<E> type, String key, String text, E fallback) {
        if (text == null) {
            return fallback;
        }
        try {
            return Enum.valueOf(type, text.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new Args.UsageException(key + " must be one of " + Arrays.toString(type.getEnumConstants())
                    .toLowerCase(Locale.ROOT) + ", got '" + text + "'");
        }
    }

    /**
     * Orders by final status, fills, market results by outcome, the total net of the markets in the
     * statistics (as in summary.json) and, when a strategy excluded some, their number and net.
     */
    static Map<String, String> exchangeLines(RunResult result) {
        Ledger ledger = result.ledger();
        Map<String, String> m = new LinkedHashMap<>();
        m.put("orders", Integer.toString(ledger.orders().size()));
        Map<String, Integer> byStatus = new TreeMap<>();
        for (Order o : ledger.orders()) {
            byStatus.merge(o.status().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        byStatus.forEach((k, v) -> m.put("orders_" + k, Integer.toString(v)));
        m.put("fills", Integer.toString(ledger.fills().size()));
        m.put("market_results", Integer.toString(ledger.markets().size()));
        Map<String, Integer> byOutcome = new TreeMap<>();
        for (MarketResult r : ledger.markets()) {
            byOutcome.merge(r.outcome().name().toLowerCase(Locale.ROOT), 1, Integer::sum);
        }
        byOutcome.forEach((k, v) -> m.put("markets_" + k, Integer.toString(v)));
        long in = 0;
        long out = 0;
        int excluded = 0;
        for (String s : ledger.strategies()) {
            in += SummaryText.inStatistics(result, s).stream().mapToLong(MarketResult::netE4).sum();
            List<MarketResult> left = SummaryText.excluded(result, s);
            excluded += left.size();
            out += left.stream().mapToLong(MarketResult::netE4).sum();
        }
        m.put("total_net", Pnl.formatE4(in));
        if (excluded > 0) {
            m.put("excluded_markets", Integer.toString(excluded));
            m.put("excluded_net", Pnl.formatE4(out));
        }
        return m;
    }
}
