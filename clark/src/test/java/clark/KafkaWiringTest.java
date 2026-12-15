package clark;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.zip.GZIPOutputStream;
import johnstone.core.PriceLadder;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.MarketCursor;
import johnstone.data.MarketDef;
import johnstone.data.MarketStatus;
import johnstone.data.RecordParser;
import johnstone.data.RunnerChange;
import johnstone.data.RunnerDef;
import johnstone.data.RunnerStatus;
import johnstone.data.Tape;
import johnstone.testing.TestTapes;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.mock.MockProducerFactory;
import org.springframework.kafka.support.SendResult;
import clark.replay.ChangeWriter;
import clark.replay.CursorMerge;
import clark.replay.ReplayPublisher;
import clark.runner.ShadowRunner;

/**
 * The Kafka wiring, without a broker: the replayer's messages through Kafka's MockProducer, and
 * the runner reading them back through a MockConsumer, as on the real topic.
 */
class KafkaWiringTest {
    private static final String TOPIC = "mc-test";
    private static final TopicPartition TP = new TopicPartition(TOPIC, 0);
    private static final long B = 1_786_000_000_000L;
    private static final Path TAPE = TestTapes.LEAGUE_TAPE;

    @TempDir
    Path dir;

    /**
     * A MockProducer that a KafkaTemplate cannot close: the template closes its producer after each
     * send unless the factory guards it (Spring's real factory hands out a close-safe wrapper), and
     * the test reads this one's history afterwards.
     */
    private static MockProducer<String, String> producer() {
        return new MockProducer<>(true, null, new StringSerializer(), new StringSerializer()) {
            @Override
            public void close() {}

            @Override
            public void close(java.time.Duration timeout) {}
        };
    }

    private static KafkaTemplate<String, String> template(MockProducer<String, String> p) {
        return new KafkaTemplate<>(new MockProducerFactory<>(() -> p));
    }

    /** A consumer that is handed these messages, in order, once the runner has subscribed. */
    private static MockConsumer<String, String> consumer(List<ProducerRecord<String, String>> messages) {
        MockConsumer<String, String> c = new MockConsumer<>("earliest");
        c.schedulePollTask(() -> {
            c.rebalance(List.of(TP));
            c.updateBeginningOffsets(Map.of(TP, 0L));
            long offset = 0;
            for (ProducerRecord<String, String> m : messages) {
                c.addRecord(new ConsumerRecord<>(TOPIC, 0, offset++, m.timestamp() == null ? 0 : m.timestamp(),
                        TimestampType.CREATE_TIME, -1, -1, m.key(), m.value(), m.headers(), java.util.Optional.empty()));
            }
        });
        return c;
    }

    private void segment(String market, long openedMs, String... lines) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(b)) {
            z.write((String.join("\n", lines) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        Files.write(dir.resolve(market + "." + ((B + openedMs) * 1_000_000L) + "-1.jsonl.gz"), b.toByteArray());
    }

    private static String rec(String market, long pt, boolean img) {
        return "{\"r\":" + (B + pt) + ",\"pt\":" + (B + pt) + ",\"img\":" + img + ",\"mc\":{\"id\":\"" + market + "\"}}";
    }

    private List<ProducerRecord<String, String>> replayHandMade() throws IOException {
        segment("1.10", 900, rec("1.10", 1000, true), rec("1.10", 3000, false));
        segment("1.20", 900, rec("1.20", 2000, true));
        MockProducer<String, String> p = producer();
        ReplayPublisher.Result r = new ReplayPublisher(template(p)).publish(dir, Set.of(), Long.MIN_VALUE,
                Long.MAX_VALUE, MarketCursor.DEFAULT_BRIDGE_GAP_MS, TOPIC, 0);
        assertEquals(3, r.changes());
        assertEquals(2, r.coverage());
        return p.history();
    }

    @Test
    void theReplayersMessagesCarryKindTimeAndTheRecordAndEndWithAnEndMessage() throws IOException {
        List<ProducerRecord<String, String>> m = replayHandMade();
        List<String> kinds = m.stream().map(x -> x.key() + " " + Wire.header(x.headers(), Wire.KIND) + " "
                + Wire.header(x.headers(), Wire.TIME)).toList();
        // each market's tape-end loss is at its own last record: 1.20's at 2000, before 1.10's 3000
        assertEquals(List.of("1.10 change " + (B + 1000), "1.20 change " + (B + 2000), "1.20 coverage " + (B + 2000),
                "1.10 change " + (B + 3000), "1.10 coverage " + (B + 3000)), kinds.subList(0, 5));
        assertEquals("true", Wire.header(m.get(2).headers(), Wire.TAPE_END));
        ProducerRecord<String, String> end = m.getLast();
        assertEquals(Wire.END_KEY, end.key());
        assertEquals(Wire.END, Wire.header(end.headers(), Wire.KIND));
        byte[] line = m.getFirst().value().getBytes(StandardCharsets.UTF_8);
        assertEquals("1.10", new RecordParser().parse(line, 0, line.length).marketId());
        assertEquals(B + 1000, m.getFirst().timestamp());
    }

    @Test
    void theRunnerReadsTheTopicToItsEnd() throws IOException {
        List<ProducerRecord<String, String>> m = replayHandMade();
        ShadowRunner runner = new ShadowRunner("strategy=count", "orders-test", template(producer()), null, null);
        ShadowRunner.Result r = runner.run(consumer(m), TOPIC);
        assertEquals(5, r.items());
        assertEquals(0, r.skippedMessages());
        assertNull(r.parity());
    }

    /** A missing t, an unreadable record and an unknown kind are skipped and counted; the run goes on. */
    @Test
    void aMessageTheRunnerCannotReadIsSkippedNotFatal() throws IOException {
        List<ProducerRecord<String, String>> m = new ArrayList<>(replayHandMade());
        ProducerRecord<String, String> noTime = new ProducerRecord<>(TOPIC, null, 1L, "1.30", m.getFirst().value(),
                new RecordHeaders().add(Wire.KIND, Wire.bytes(Wire.CHANGE)));
        ProducerRecord<String, String> garbage = new ProducerRecord<>(TOPIC, null, 1L, "1.30", "{not json",
                new RecordHeaders().add(Wire.KIND, Wire.bytes(Wire.CHANGE)).add(Wire.TIME, Wire.bytes("5")));
        ProducerRecord<String, String> unknown = new ProducerRecord<>(TOPIC, null, 1L, "1.30", "",
                new RecordHeaders().add(Wire.KIND, Wire.bytes("status")).add(Wire.TIME, Wire.bytes("5")));
        m.addAll(0, List.of(noTime, garbage, unknown));
        ShadowRunner.Result r = new ShadowRunner("strategy=count", "orders-test", template(producer()), null, null)
                .run(consumer(m), TOPIC);
        assertEquals(3, r.skippedMessages());
        assertEquals(5, r.items());
    }

    /**
     * A market built record by record for favourite-hold: open 40 minutes before the off with a book on
     * every runner, then an update 11 minutes in (the runner's timers fire as items arrive).
     */
    private static List<ProducerRecord<String, String>> quotingMarket() {
        long ko = B + 40 * 60_000L;
        MarketDef def = new MarketDef(false, MarketStatus.OPEN, false, 0, ko, "MATCH_ODDS", "ODDS", 1, false, "e1",
                "A v B", 1, true, List.of(new RunnerDef(11, 1, RunnerStatus.ACTIVE, "A"),
                new RunnerDef(22, 2, RunnerStatus.ACTIVE, "B"), new RunnerDef(58805, 3, RunnerStatus.ACTIVE, "The Draw")));
        LevelChanges back = new LevelChanges(new int[] {PriceLadder.tickOf(3.5)}, new long[] {1000});
        LevelChanges lay = new LevelChanges(new int[] {PriceLadder.tickOf(3.55)}, new long[] {1000});
        LevelChanges favourite = new LevelChanges(new int[] {PriceLadder.tickOf(1.9)}, new long[] {5000});
        LevelChanges outsider = new LevelChanges(new int[] {PriceLadder.tickOf(4.6)}, new long[] {3000});
        MarketChange image = new MarketChange("1.40", B, B, true, false, def,
                List.of(new RunnerChange(11, favourite, LevelChanges.EMPTY, LevelChanges.EMPTY, -1, 1_000_000),
                        new RunnerChange(22, outsider, LevelChanges.EMPTY, LevelChanges.EMPTY, -1, 1_000_000),
                        new RunnerChange(58805, back, lay, LevelChanges.EMPTY, -1, 1_000_000)));
        MarketChange update = new MarketChange("1.40", B + 11 * 60_000, B + 11 * 60_000, false, false, null,
                List.of(new RunnerChange(58805, new LevelChanges(new int[] {PriceLadder.tickOf(3.5)},
                        new long[] {1200}), LevelChanges.EMPTY, LevelChanges.EMPTY, -1, -1)));
        List<ProducerRecord<String, String>> out = new ArrayList<>();
        for (MarketChange c : List.of(image, update)) {
            out.add(new ProducerRecord<>(TOPIC, null, c.ptMs(), "1.40", ChangeWriter.write(c), new RecordHeaders()
                    .add(Wire.KIND, Wire.bytes(Wire.CHANGE)).add(Wire.TIME, Wire.bytes(Long.toString(c.ptMs())))));
        }
        out.add(new ProducerRecord<>(TOPIC, null, B + 11 * 60_000, Wire.END_KEY, "",
                new RecordHeaders().add(Wire.KIND, Wire.bytes(Wire.END))));
        return out;
    }

    @Test
    void theRunnerPublishesItsOrders() {
        MockProducer<String, String> orders = producer();
        ShadowRunner.Result r = new ShadowRunner("strategy=favourite-hold stake=2 latency_ms=0", "orders-test",
                template(orders), null, null).run(consumer(quotingMarket()), TOPIC);
        assertEquals(1, r.ledger().orders().size()); // a BACK of runner 11, the favourite at 1.9
        List<String> sent = orders.history().stream().map(ProducerRecord::value).toList();
        assertEquals(2, sent.size()); // the order, then its fill
        assertTrue(sent.get(0).contains("\"type\":\"order\"") && sent.get(0).contains("\"side\":\"BACK\"")
                && sent.get(0).contains("\"selection\":11"), sent.get(0));
        assertTrue(sent.get(1).contains("\"type\":\"fill\"") && sent.get(1).contains("\"price\":1.9"), sent.get(1));
        assertEquals(0, r.failedSends());
    }

    /** A send the broker refuses is counted, and the run ends in an error rather than a quiet gap. */
    @Test
    void aFailedSendToTheOrdersTopicFailsTheRun() {
        KafkaTemplate<String, String> refusing = new KafkaTemplate<>(new MockProducerFactory<>(KafkaWiringTest::producer)) {
            @Override
            public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> r) {
                return CompletableFuture.failedFuture(new IllegalStateException("broker said no"));
            }
        };
        ShadowRunner runner = new ShadowRunner("strategy=favourite-hold stake=2 latency_ms=0", "orders-test", refusing,
                null, null);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> runner.run(consumer(quotingMarket()), TOPIC));
        assertTrue(e.getMessage().startsWith("2 message(s) to orders-test failed"), e.getMessage());
    }

    /** A replay with any failed send ends in an error: not only a failure of the last message counts. */
    @Test
    void aReplayWithAnyFailedSendFails() throws IOException {
        segment("1.10", 900, rec("1.10", 1000, true), rec("1.10", 3000, false));
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        KafkaTemplate<String, String> firstFails = new KafkaTemplate<>(new MockProducerFactory<>(KafkaWiringTest::producer)) {
            @Override
            public CompletableFuture<SendResult<String, String>> send(ProducerRecord<String, String> r) {
                return n.getAndIncrement() == 0 ? CompletableFuture.failedFuture(new IllegalStateException("expired"))
                        : CompletableFuture.completedFuture(null);
            }
        };
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> new ReplayPublisher(firstFails)
                .publish(dir, Set.of(), Long.MIN_VALUE, Long.MAX_VALUE, MarketCursor.DEFAULT_BRIDGE_GAP_MS, TOPIC, 0));
        assertTrue(e.getMessage().startsWith("1 message(s) to " + TOPIC + " failed"), e.getMessage());
    }

    /** The whole Kafka path, replayer to runner, at parity with Johnstone's batch loop: on the league tape. */
    @Test
    void theKafkaPathIsAtParityWithTheBatchLoop() {
        Set<String> ids;
        try (CursorMerge m = CursorMerge.of(Tape.open(TAPE), MarketCursor.DEFAULT_BRIDGE_GAP_MS, Set.of(),
                Long.MIN_VALUE, Long.MAX_VALUE)) {
            ids = Set.copyOf(m.marketIds());
        }
        MockProducer<String, String> p = producer();
        new ReplayPublisher(template(p)).publish(TAPE, ids, Long.MIN_VALUE, Long.MAX_VALUE,
                MarketCursor.DEFAULT_BRIDGE_GAP_MS, TOPIC, 0);
        ShadowRunner.Result r = new ShadowRunner("strategy=favourite-hold stake=2 mins_before=30",
                "orders-test", template(producer()), null, TAPE).run(consumer(p.history()), TOPIC);
        assertEquals(14, r.ledger().orders().size()); // one a market it can enter
        assertEquals(14, r.ledger().markets().size());
        assertEquals(List.of(), r.parity());
        assertEquals(0, r.skippedMessages());
    }
}
