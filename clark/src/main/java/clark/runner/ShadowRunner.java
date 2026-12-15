package clark.runner;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import johnstone.cli.Args;
import johnstone.cli.RunCommand;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.data.Catalogue;
import johnstone.data.MarketCursor;
import johnstone.data.RecordParser;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.exchange.ExchangeConfig;
import johnstone.exchange.Fill;
import johnstone.exchange.MarketResult;
import johnstone.exchange.Order;
import johnstone.report.Ledger;
import johnstone.strategies.StrategyRegistry;
import johnstone.strategy.Strategy;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import clark.Wire;

/**
 * Feeds the {@code market-changes} topic to a {@link ShadowLoop} running a Johnstone strategy, and
 * publishes what it would do to {@code orders-shadow}: every new order and every fill, as JSON, as
 * they happen. Nothing reaches Betfair. The strategy and the simulated exchange are set the way
 * Johnstone's {@code run} sets them, from the same words ({@code strategy=favourite-hold stake=2
 * mins_before=30 latency_ms=200 fill_preset=note ...}), so a backtest and a shadow run of one tape
 * compare like for like.
 *
 * <p>A replay ends with an {@code end} message: the runner settles, writes {@code summary.txt} and
 * {@code orders.csv} to {@code out}, and, given the tape the replay came from, runs Johnstone's batch
 * loop on the same markets and reports any difference ({@link LedgerDiff}): the parity check. A live
 * feed has no end; the runner keeps going.
 */
public final class ShadowRunner {
    private static final Logger log = LoggerFactory.getLogger(ShadowRunner.class);

    /**
     * @param parity          the differences from the batch loop (empty: none), or null if not checked
     * @param skippedMessages messages that could not be read, skipped
     * @param failedSends     messages to the orders topic that failed
     */
    public record Result(long items, Ledger ledger, List<String> parity, long skippedMessages, long failedSends) {}

    private final String runArgs;
    private final String ordersTopic;
    private final KafkaTemplate<String, String> kafka;
    private final Path out;
    private final Path parityTape;
    private final java.util.concurrent.atomic.AtomicLong failedSends = new java.util.concurrent.atomic.AtomicLong();
    private long skippedMessages;

    /**
     * @param runArgs    the strategy and exchange, in Johnstone's {@code run} words
     * @param out        where a replay's report goes; null for none
     * @param parityTape the tape the replay came from, to check parity against; null for none
     */
    public ShadowRunner(String runArgs, String ordersTopic, KafkaTemplate<String, String> kafka, Path out,
                        Path parityTape) {
        this.runArgs = runArgs;
        this.ordersTopic = ordersTopic;
        this.kafka = kafka;
        this.out = out;
        this.parityTape = parityTape;
        settings(); // a bad setting fails at start, not at the first message
    }

    private record Settings(Supplier<Strategy> strategy, ExchangeConfig exchange, long bridgeGapMs) {}

    /** Johnstone's run words: the strategy (made fresh each call) and the exchange. */
    private Settings settings() {
        String[] argv = ("run " + runArgs).trim().split("\\s+");
        Args args = Args.parse(argv);
        String name = args.required("strategy");
        ExchangeConfig exchange = RunCommand.exchangeConfig(args);
        long bridge = args.longValue("bridge_gap_ms", MarketCursor.DEFAULT_BRIDGE_GAP_MS);
        StrategyRegistry.create(name, args); // reads the strategy's settings, so unknown ones are caught
        args.rejectUnused();
        return new Settings(() -> StrategyRegistry.create(name, Args.parse(argv)), exchange, bridge);
    }

    /** Consumes until the feed's end (a replay), or forever (live, or until interrupted). */
    public Result run(Consumer<String, String> consumer, String topic) {
        Settings s = settings();
        ShadowLoop loop = new ShadowLoop(List.of(s.strategy().get()), s.exchange(), Catalogue.EMPTY);
        RecordParser parser = new RecordParser();
        consumer.subscribe(List.of(topic));
        int ordersSent = 0;
        int fillsSent = 0;
        long t0 = System.nanoTime();
        while (!Thread.currentThread().isInterrupted()) {
            ConsumerRecords<String, String> batch = consumer.poll(Duration.ofSeconds(1));
            for (ConsumerRecord<String, String> r : batch) {
                String kind = Wire.header(r.headers(), Wire.KIND);
                if (kind == null) {
                    continue; // not ours (an older message on the topic)
                }
                if (Wire.END.equals(kind)) {
                    Ledger ledger = loop.end();
                    publish(loop, ordersSent, fillsSent);
                    List<String> parity = parityTape == null ? null : parity(s, loop, ledger);
                    report(loop, ledger, parity, (System.nanoTime() - t0) / 1_000_000_000L);
                    if (failedSends.get() > 0) {
                        throw new IllegalStateException(failedSends.get() + " message(s) to " + ordersTopic
                                + " failed: the topic is missing what the run did (see the warnings above)");
                    }
                    return new Result(loop.items(), ledger, parity, skippedMessages, failedSends.get());
                }
                // A message the runner cannot read is skipped and counted, never the end of the run: a
                // live feed must survive one bad message.
                TapeItem item;
                long t;
                try {
                    t = Long.parseLong(Wire.header(r.headers(), Wire.TIME));
                    if (Wire.CHANGE.equals(kind)) {
                        byte[] line = r.value().getBytes(StandardCharsets.UTF_8);
                        item = new TapeItem.Change(parser.parse(line, 0, line.length), t);
                    } else if (Wire.COVERAGE.equals(kind)) {
                        boolean end = Boolean.parseBoolean(Wire.header(r.headers(), Wire.TAPE_END));
                        item = new TapeItem.CoverageLost(r.key(), t, end);
                    } else {
                        throw new IllegalArgumentException("unknown kind " + kind);
                    }
                } catch (RuntimeException e) { // a missing or bad t, an unreadable record, an unknown kind
                    if (++skippedMessages <= 10) {
                        log.warn("skipping message at offset {} ({}): {}", r.offset(), r.key(), e.toString());
                    }
                    continue;
                }
                loop.accept(r.key(), t, item);
                if (kafka != null) { // the exchange's live views: no copy per message
                    ordersSent = publishOrders(loop, ordersSent);
                    fillsSent = publishFills(loop, fillsSent);
                }
            }
        }
        return new Result(loop.items(), loop.ledger(), null, skippedMessages, failedSends.get());
    }

    /** Sends one message to the orders topic; a failure is logged and counted, never silently lost. */
    private void send(ProducerRecord<String, String> message) {
        kafka.send(message).whenComplete((sent, error) -> {
            if (error != null) {
                failedSends.incrementAndGet();
                log.warn("could not send to {}: {}", ordersTopic, error.toString());
            }
        });
    }

    private void publish(ShadowLoop loop, int ordersSent, int fillsSent) {
        if (kafka != null) {
            publishOrders(loop, ordersSent);
            publishFills(loop, fillsSent);
            kafka.flush();
        }
    }

    private int publishOrders(ShadowLoop l, int from) {
        List<Order> orders = l.orders();
        for (int i = from; i < orders.size(); i++) {
            Order o = orders.get(i);
            String json = String.format(Locale.ROOT,
                    "{\"type\":\"order\",\"id\":%d,\"strategy\":\"%s\",\"market\":\"%s\",\"selection\":%d,"
                            + "\"side\":\"%s\",\"price\":%s,\"size\":%s,\"tif\":\"%s\",\"submittedMs\":%d}",
                    o.id().value(), l.strategyName(o.strategy()), o.request().marketId(),
                    o.request().selectionId(), o.request().side(), PriceLadder.format(o.request().limitTick()),
                    Money.pounds(o.request().sizePence()), o.request().tif(), o.submittedMs());
            send(new ProducerRecord<>(ordersTopic, o.request().marketId(), json));
        }
        return orders.size();
    }

    private int publishFills(ShadowLoop l, int from) {
        List<Fill> fills = l.fills();
        for (int i = from; i < fills.size(); i++) {
            Fill f = fills.get(i);
            Order o = l.orders().get((int) (f.order().value() - 1));
            String json = String.format(Locale.ROOT,
                    "{\"type\":\"fill\",\"order\":%d,\"market\":\"%s\",\"timeMs\":%d,\"price\":%s,\"size\":%s,"
                            + "\"liquidity\":\"%s\"}",
                    f.order().value(), o.request().marketId(), f.timeMs(), PriceLadder.format(f.tick()),
                    Money.pounds(f.sizePence()), f.liquidity());
            send(new ProducerRecord<>(ordersTopic, o.request().marketId(), json));
        }
        return fills.size();
    }

    /** Johnstone's batch loop on the same markets of the tape the replay came from, and the difference. */
    private List<String> parity(Settings s, ShadowLoop loop, Ledger shadow) {
        EventLoop batch = new EventLoop(Tape.open(parityTape),
                new MarketFilter(new LinkedHashSet<>(loop.marketsSeen()), Long.MIN_VALUE, Long.MAX_VALUE),
                List.of(s.strategy().get()), new EngineConfig(s.bridgeGapMs(), s.exchange()));
        batch.run();
        return LedgerDiff.diff(batch.ledger(), shadow);
    }

    private void report(ShadowLoop loop, Ledger ledger, List<String> parity, long seconds) {
        List<String> lines = new ArrayList<>();
        lines.add("shadow run: " + runArgs);
        lines.add(String.format(Locale.ROOT, "items %d (ignored %d, unreadable %d), markets %d, %d s", loop.items(),
                loop.ignored(), skippedMessages, loop.marketsSeen().size(), seconds));
        if (failedSends.get() > 0) {
            lines.add("FAILED SENDS to " + ordersTopic + ": " + failedSends.get());
        }
        for (String strategy : ledger.strategies()) {
            List<MarketResult> ms = ledger.markets().stream().filter(m -> m.strategy().equals(strategy)).toList();
            long net = ms.stream().filter(MarketResult::settled).mapToLong(MarketResult::netE4).sum();
            long staked = ms.stream().mapToLong(MarketResult::stakedPence).sum();
            int bets = ms.stream().mapToInt(MarketResult::bets).sum();
            lines.add(String.format(Locale.ROOT, "%s: markets %d, bets %d, staked %s, net %.4f, per staked %.4f%%",
                    strategy, ms.size(), bets, Money.pounds(staked), net / 10_000.0,
                    staked == 0 ? 0.0 : 100.0 * net / 100.0 / staked));
        }
        lines.add(String.format(Locale.ROOT, "orders %d, fills %d", ledger.orders().size(), ledger.fills().size()));
        if (parity != null) {
            lines.add(parity.isEmpty() ? "parity with Johnstone's batch loop on the same markets: SAME"
                    : "parity with Johnstone's batch loop: " + parity.size() + " DIFFERENCES");
            lines.addAll(parity);
        }
        lines.forEach(log::info);
        if (out != null) {
            try {
                Files.createDirectories(out);
                Files.write(out.resolve("summary.txt"), lines);
                List<String> csv = new ArrayList<>(List.of("id,strategy,market,selection,side,price,size,tif,status,"
                        + "submitted_ms,filled"));
                for (Order o : ledger.orders()) {
                    csv.add(o.id().value() + "," + ledger.strategies().get(o.strategy()) + "," + o.request().marketId()
                            + "," + o.request().selectionId() + "," + o.request().side() + ","
                            + PriceLadder.format(o.request().limitTick()) + "," + Money.pounds(o.request().sizePence())
                            + "," + o.request().tif() + "," + o.status() + "," + o.submittedMs() + ","
                            + Money.pounds(o.filledPence()));
                }
                Files.write(out.resolve("orders.csv"), csv);
            } catch (IOException e) {
                throw new UncheckedIOException("cannot write " + out, e);
            }
        }
    }
}
