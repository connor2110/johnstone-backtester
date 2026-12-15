package johnstone.report;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import johnstone.core.Money;
import johnstone.core.Times;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.exchange.OrderStatus;
import johnstone.exchange.Outcome;
import johnstone.exchange.Pnl;
import johnstone.strategy.TimeInForce;

/**
 * {@code summary.json} and {@code summary.txt} (DESIGN.md section 5): per strategy, the market
 * counts, the split and its cut, the statistics for ALL and the two parts, the order figures, and
 * a fixed list of caveats. Money carries the decimals of its unit, ratios six, undefined values
 * are {@code null} (JSON) or {@code n/a} (text), never 0.
 */
public final class SummaryText {
    private final SplitSpec split;
    private final Map<String, String> config;
    private final RunResult result;
    private Map<String, ? extends Map<String, ?>> counts = Map.of();

    public SummaryText(SplitSpec split, Map<String, String> config, RunResult result) {
        this.split = split;
        this.config = config;
        this.result = result;
    }

    /** Each strategy's own counts, printed in its block of summary.txt (summary.json keeps its fixed shape). */
    public SummaryText withCounts(Map<String, ? extends Map<String, ?>> byStrategy) {
        this.counts = byStrategy;
        return this;
    }

    /**
     * A strategy's SETTLED and FLAT markets that it did not exclude: the ones every statistic is
     * over. An excluded market is one with a result and a {@code skipped.csv} row of the strategy.
     */
    public static List<MarketResult> inStatistics(RunResult result, String strategy) {
        Set<String> excluded = result.skipped().stream().filter(r -> r.strategy().equals(strategy))
                .map(SkipRow::marketId).collect(Collectors.toSet());
        return result.ledger().markets().stream()
                .filter(m -> m.strategy().equals(strategy)
                        && (m.outcome() == Outcome.SETTLED || m.outcome() == Outcome.FLAT)
                        && !excluded.contains(m.marketId()))
                .toList();
    }

    /** A strategy's markets with a result that it took out of the statistics ({@code Context.exclude}). */
    public static List<MarketResult> excluded(RunResult result, String strategy) {
        Set<MarketResult> in = new HashSet<>(inStatistics(result, strategy));
        return result.ledger().markets().stream()
                .filter(m -> m.strategy().equals(strategy)
                        && (m.outcome() == Outcome.SETTLED || m.outcome() == Outcome.FLAT) && !in.contains(m))
                .toList();
    }

    private static long netE4(List<MarketResult> markets) {
        return markets.stream().mapToLong(MarketResult::netE4).sum();
    }

    private static long stakedPence(List<MarketResult> markets) {
        return markets.stream().mapToLong(MarketResult::stakedPence).sum();
    }

    /** One strategy's figures, computed once for both files. */
    public record Block(String strategy, Map<String, Long> marketCounts, Map<String, Integer> skipped,
                        SplitSpec.Split split, Stats all, Stats first, Stats second, OrderFigures orders,
                        List<MarketResult> excluded, Bootstrap allCi, Bootstrap firstCi, Bootstrap secondCi) {}

    /** {@code bootstrap=N} from the run's settings: the resamples behind each interval, 0 for none. */
    int resamples() {
        return Integer.parseInt(config.getOrDefault("bootstrap", Integer.toString(Bootstrap.DEFAULT_RESAMPLES)));
    }

    /** The order figures of section 5, over every order of one strategy. */
    public record OrderFigures(int orders, int rejected, int submitted, int lostInDelay, int withFill,
                               long sizeSubmittedPence, long sizeFilledPence, int fills, long takerPence,
                               long makerQueuePence, long makerCrossedPence, int gtcOrders, int gtcOrdersWithFill) {
        public static OrderFigures of(Ledger ledger, int strategy) {
            int orders = 0, rejected = 0, lost = 0, withFill = 0, gtc = 0, gtcFilled = 0;
            long sizeSubmitted = 0, sizeFilled = 0;
            for (Order o : ledger.orders()) {
                if (o.strategy() != strategy) {
                    continue;
                }
                orders++;
                if (o.status() == OrderStatus.REJECTED) {
                    rejected++;
                    continue;
                }
                sizeSubmitted += o.request().sizePence();
                sizeFilled += o.filledPence();
                lost += o.status() == OrderStatus.LOST_IN_DELAY ? 1 : 0;
                withFill += o.filledPence() > 0 ? 1 : 0;
                if (o.request().tif() == TimeInForce.GTC) {
                    gtc++;
                    gtcFilled += o.filledPence() > 0 ? 1 : 0;
                }
            }
            int fills = 0;
            long[] byLiquidity = new long[3];
            for (Fill f : ledger.fills()) {
                if (ledger.order(f).strategy() == strategy) {
                    fills++;
                    byLiquidity[f.liquidity().ordinal()] += f.sizePence();
                }
            }
            return new OrderFigures(orders, rejected, orders - rejected, lost, withFill, sizeSubmitted, sizeFilled,
                    fills, byLiquidity[0], byLiquidity[1], byLiquidity[2], gtc, gtcFilled);
        }

        public double orderFillRate() {
            return submitted == 0 ? Double.NaN : (double) withFill / submitted;
        }

        public double fillRate() {
            return share(sizeFilledPence);
        }

        /** A pence amount over the size of the submitted orders: the one denominator. */
        public double share(long pence) {
            return sizeSubmittedPence == 0 ? Double.NaN : (double) pence / sizeSubmittedPence;
        }
    }

    public List<Block> blocks() {
        Ledger ledger = result.ledger();
        List<Block> out = new ArrayList<>();
        for (int s = 0; s < ledger.strategies().size(); s++) {
            String name = ledger.strategies().get(s);
            List<MarketResult> stats = inStatistics(result, name);
            Map<String, Long> counts = new java.util.LinkedHashMap<>();
            counts.put("replayed", (long) result.replayedMarketIds().size());
            counts.put("in_statistics", (long) stats.size());
            for (Outcome o : Outcome.values()) {
                counts.put(o.name().toLowerCase(Locale.ROOT), ledger.markets().stream()
                        .filter(m -> m.strategy().equals(name) && m.outcome() == o).count());
            }
            Map<String, Integer> skipped = new TreeMap<>();
            for (SkipRow r : result.skipped()) {
                if (r.strategy().isEmpty()) {
                    skipped.merge("", 1, Integer::sum);
                } else if (r.strategy().equals(name)) {
                    skipped.merge(r.reason(), 1, Integer::sum);
                }
            }
            SplitSpec.Split sp = split.apply(stats);
            int b = resamples();
            out.add(new Block(name, counts, skipped, sp, Stats.of(stats), Stats.of(sp.first()), Stats.of(sp.second()),
                    OrderFigures.of(ledger, s), excluded(result, name), Bootstrap.of(stats, b),
                    Bootstrap.of(sp.first(), b), Bootstrap.of(sp.second(), b)));
        }
        return out;
    }

    /** The fixed sentences of both summary files. */
    public List<String> caveats() {
        List<String> c = new ArrayList<>();
        c.add("Recorded orders do not react to ours: the fill model assumes nobody sees or follows our orders.");
        c.add("The book is real orders only (no cross-matched virtual prices), a little thinner than the website shows.");
        c.add("Fill preset " + config.getOrDefault("fill_preset", "note").toUpperCase(Locale.ROOT) + ", latency "
                + config.getOrDefault("latency_ms", "200") + " ms.");
        if ("bf-basic".equals(config.get("source"))) {
            c.add("This source has no book: fills are at the last traded price moved by the slip (back "
                    + config.getOrDefault("back_slip_ticks", "1") + ", lay " + config.getOrDefault("lay_slip_ticks", "1")
                    + " ticks), however old that price is.");
        }
        return c;
    }

    public String json() {
        StringBuilder b = new StringBuilder("{\n  \"strategies\": [");
        List<Block> blocks = blocks();
        for (int i = 0; i < blocks.size(); i++) {
            Block k = blocks.get(i);
            b.append(i == 0 ? "\n" : ",\n").append("    {\n");
            b.append("      \"strategy\": ").append(Json.string(k.strategy())).append(",\n");
            b.append("      \"markets\": {");
            k.marketCounts().forEach((key, v) -> b.append(Json.string(key)).append(": ").append(v).append(", "));
            b.append("\"skipped\": {");
            List<String> sk = new ArrayList<>();
            k.skipped().forEach((key, v) -> sk.add(Json.string(key) + ": " + v));
            b.append(String.join(", ", sk)).append("}},\n");
            if (!k.excluded().isEmpty()) {
                b.append("      \"excluded\": {\"markets\": ").append(k.excluded().size())
                        .append(", \"total_net\": ").append(Pnl.formatE4(netE4(k.excluded())))
                        .append(", \"total_stake\": ").append(Money.pounds(stakedPence(k.excluded())))
                        .append("},\n");
            }
            b.append("      \"split\": {\"kind\": ").append(Json.string(split.kind())).append(", \"cut_utc\": ")
                    .append(k.split().cutMs() < 0 && split instanceof SplitSpec.Halves ? "null"
                            : Json.string(Times.iso(k.split().cutMs())))
                    .append("},\n");
            List<String> names = split.partNames();
            b.append("      \"all\": ").append(statsJson(k.all(), k.allCi())).append(",\n");
            b.append("      \"").append(names.get(0)).append("\": ").append(statsJson(k.first(), k.firstCi()))
                    .append(",\n");
            b.append("      \"").append(names.get(1)).append("\": ").append(statsJson(k.second(), k.secondCi()))
                    .append(",\n");
            b.append("      \"orders\": ").append(ordersJson(k.orders())).append("\n    }");
        }
        b.append("\n  ],\n  \"run\": {");
        List<String> run = new ArrayList<>();
        result.summary().lines().forEach((key, v) -> run.add(Json.string(key) + ": " + Json.string(v)));
        b.append(String.join(", ", run)).append("},\n  \"caveats\": [");
        List<String> cs = caveats().stream().map(Json::string).toList();
        b.append(String.join(", ", cs)).append("]\n}\n");
        return b.toString();
    }

    private static String statsJson(Stats s, Bootstrap ci) {
        return "{\"markets\": " + s.markets() + ", \"bets\": " + s.bets()
                + ", \"total_net\": " + Json.number(s.totalNet(), 4)
                + ", \"total_stake\": " + Json.number(s.totalStake(), 2)
                + ", \"commission\": " + Json.number(s.commission(), 2)
                + ", \"avg_stake\": " + Json.number(s.avgStake(), 2)
                + ", \"roi_per_stake\": " + Json.number(s.roiPerStake(), 6)
                + ", \"roi_per_trade\": " + Json.number(s.roiPerTrade(), 6)
                + ", \"hit_rate\": " + Json.number(s.hitRate(), 6)
                + ", \"t_stat\": " + Json.number(s.tStat(), 6)
                + ", \"max_drawdown\": " + Json.number(s.maxDrawdown(), 4)
                + ", \"sharpe_daily\": " + Json.number(s.sharpeDaily(), 6)
                + ", \"sharpe_annualised\": " + Json.number(s.sharpeAnnualised(), 6)
                + ", \"bootstrap\": {\"resamples\": " + ci.resamples() + ", \"days\": " + ci.days()
                + ", \"roi_per_stake_low\": " + Json.number(ci.roiLow(), 6)
                + ", \"roi_per_stake_high\": " + Json.number(ci.roiHigh(), 6)
                + ", \"total_net_low\": " + Json.number(ci.netLow(), 4)
                + ", \"total_net_high\": " + Json.number(ci.netHigh(), 4)
                + ", \"loss_share\": " + Json.number(ci.lossShare(), 6) + "}}";
    }

    private static String ordersJson(OrderFigures o) {
        return "{\"orders\": " + o.orders() + ", \"orders_rejected\": " + o.rejected()
                + ", \"orders_submitted\": " + o.submitted() + ", \"orders_lost_in_delay\": " + o.lostInDelay()
                + ", \"orders_with_fill\": " + o.withFill()
                + ", \"order_fill_rate\": " + Json.number(o.orderFillRate(), 6)
                + ", \"size_submitted\": " + Money.pounds(o.sizeSubmittedPence())
                + ", \"size_filled\": " + Money.pounds(o.sizeFilledPence())
                + ", \"fill_rate\": " + Json.number(o.fillRate(), 6)
                + ", \"fills\": " + o.fills()
                + ", \"filled_taker\": " + Money.pounds(o.takerPence())
                + ", \"filled_maker_queue\": " + Money.pounds(o.makerQueuePence())
                + ", \"filled_maker_crossed\": " + Money.pounds(o.makerCrossedPence())
                + ", \"share_taker\": " + Json.number(o.share(o.takerPence()), 6)
                + ", \"share_maker_queue\": " + Json.number(o.share(o.makerQueuePence()), 6)
                + ", \"share_maker_crossed\": " + Json.number(o.share(o.makerCrossedPence()), 6)
                + ", \"gtc_orders\": " + o.gtcOrders() + ", \"gtc_orders_with_fill\": " + o.gtcOrdersWithFill() + "}";
    }

    public String text() {
        StringBuilder b = new StringBuilder();
        for (Block k : blocks()) {
            String cut = k.split().cutMs() < 0 && split instanceof SplitSpec.Halves ? "n/a"
                    : Times.iso(k.split().cutMs());
            b.append("strategy ").append(k.strategy()).append("   split ").append(split.kind()).append("   cut ")
                    .append(cut).append('\n');
            b.append(String.format(Locale.ROOT, "%-7s %7s %5s %11s %10s %9s %10s %13s %13s %9s %10s %12s %12s %12s%n",
                    "", "markets", "bets", "total_net", "stake", "commiss.", "avg_stake", "roi_per_stake",
                    "roi_per_trade", "hit_rate", "t_stat", "max_drawdown", "sharpe_daily", "sharpe_ann."));
            List<String> names = split.partNames();
            row(b, "ALL", k.all());
            row(b, names.get(0).toUpperCase(Locale.ROOT), k.first());
            row(b, names.get(1).toUpperCase(Locale.ROOT), k.second());
            int resamples = resamples();
            if (resamples > 0) {
                b.append(String.format(Locale.ROOT, "95%% interval, bootstrap by day (%d resamples):%n", resamples));
                b.append(String.format(Locale.ROOT, "  %-7s %-24s %-24s %s%n", "", "roi_per_stake", "total_net",
                        "draws losing money"));
                ci(b, "ALL", k.allCi());
                ci(b, names.get(0).toUpperCase(Locale.ROOT), k.firstCi());
                ci(b, names.get(1).toUpperCase(Locale.ROOT), k.secondCi());
            }
            if (!k.excluded().isEmpty()) {
                b.append(String.format(Locale.ROOT,
                        "not in these figures: %d market(s) the strategy excluded, net %s on %s staked%n",
                        k.excluded().size(), Pnl.formatE4(netE4(k.excluded())),
                        Money.pounds(stakedPence(k.excluded()))));
            }
            OrderFigures o = k.orders();
            b.append(String.format(Locale.ROOT,
                    "orders %d (rejected %d, submitted %d, lost in delay %d, with a fill %d, order fill rate %s)%n",
                    o.orders(), o.rejected(), o.submitted(), o.lostInDelay(), o.withFill(), text(o.orderFillRate(), 6)));
            b.append(String.format(Locale.ROOT,
                    "size submitted %s, filled %s, fill rate %s, fills %d: taker %s (%s), maker queue %s (%s),"
                            + " maker crossed %s (%s); GTC orders %d, with a fill %d%n",
                    Money.pounds(o.sizeSubmittedPence()), Money.pounds(o.sizeFilledPence()), text(o.fillRate(), 6),
                    o.fills(), Money.pounds(o.takerPence()), text(o.share(o.takerPence()), 6),
                    Money.pounds(o.makerQueuePence()), text(o.share(o.makerQueuePence()), 6),
                    Money.pounds(o.makerCrossedPence()), text(o.share(o.makerCrossedPence()), 6), o.gtcOrders(),
                    o.gtcOrdersWithFill()));
            List<String> counts = new ArrayList<>();
            k.marketCounts().forEach((key, v) -> counts.add(key + " " + v));
            b.append("markets: ").append(String.join(", ", counts)).append('\n');
            List<String> sk = new ArrayList<>();
            k.skipped().forEach((key, v) -> sk.add((key.isEmpty() ? "(market-level)" : key) + " " + v));
            b.append("skipped: ").append(String.join(", ", sk)).append('\n');
            Map<String, ?> own = this.counts.get(k.strategy());
            if (own != null && !own.isEmpty()) {
                List<String> cs = new ArrayList<>();
                own.forEach((key, v) -> cs.add(key + " " + v));
                b.append("strategy counts: ").append(String.join(", ", cs)).append('\n');
            }
            b.append('\n');
        }
        b.append("caveats:\n");
        for (String c : caveats()) {
            b.append("- ").append(c).append('\n');
        }
        return b.toString();
    }

    private static void row(StringBuilder b, String label, Stats s) {
        b.append(String.format(Locale.ROOT, "%-7s %7d %5d %11s %10s %9s %10s %13s %13s %9s %10s %12s %12s %12s%n",
                label, s.markets(), s.bets(), text(s.totalNet(), 4), text(s.totalStake(), 2), text(s.commission(), 2),
                text(s.avgStake(), 2), text(s.roiPerStake(), 6), text(s.roiPerTrade(), 6), text(s.hitRate(), 6),
                text(s.tStat(), 6), text(s.maxDrawdown(), 4), text(s.sharpeDaily(), 6), text(s.sharpeAnnualised(), 6)));
    }

    private static void ci(StringBuilder b, String label, Bootstrap c) {
        if (c.resamples() == 0) {
            b.append(String.format(Locale.ROOT, "  %-7s n/a: %d day(s), the bootstrap needs two%n", label, c.days()));
            return;
        }
        b.append(String.format(Locale.ROOT, "  %-7s %-24s %-24s %-8s (%d days)%n", label,
                "[" + text(c.roiLow(), 6) + ", " + text(c.roiHigh(), 6) + "]",
                "[" + text(c.netLow(), 4) + ", " + text(c.netHigh(), 4) + "]",
                text(c.lossShare(), 4), c.days()));
    }

    private static String text(double x, int decimals) {
        String s = Json.number(x, decimals);
        return s.equals("null") ? "n/a" : s;
    }
}
