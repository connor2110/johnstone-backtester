package clark;

import java.nio.file.Path;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import johnstone.data.MarketCursor;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import clark.runner.ShadowRunner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.KafkaTemplate;
import clark.replay.ReplayPublisher;

/**
 * The shadow runner's process. {@code --clark.replay.tape=DIR} publishes a recorded tape to Kafka
 * exactly as Johnstone's event loop would replay it, then exits ({@link ReplayPublisher});
 * {@code clark.replay.markets}, {@code .from} and {@code .to} choose markets as Johnstone's
 * {@code market=}, {@code from=} and {@code to=} do. Nothing here talks to Betfair, and nothing
 * places an order anywhere.
 */
@SpringBootApplication
public class ClarkApplication {
    private static final Logger log = LoggerFactory.getLogger(ClarkApplication.class);

    public static void main(String[] args) {
        SpringApplication.run(ClarkApplication.class, args);
    }

    @Bean
    @ConditionalOnProperty("clark.replay.tape")
    ApplicationRunner replay(KafkaTemplate<String, String> kafka,
                             @Value("${clark.replay.tape}") Path tape,
                             @Value("${clark.replay.topic:market-changes}") String topic,
                             @Value("${clark.replay.markets:}") String markets,
                             @Value("${clark.replay.from:}") String from,
                             @Value("${clark.replay.to:}") String to,
                             @Value("${clark.replay.pace:0}") double pace,
                             @Value("${clark.replay.bridge-gap-ms:" + MarketCursor.DEFAULT_BRIDGE_GAP_MS + "}")
                             long bridgeGapMs) {
        return args -> {
            long fromMs = from.isBlank() ? Long.MIN_VALUE : instant(from);
            long toMs = to.isBlank() ? Long.MAX_VALUE : instant(to);
            long t0 = System.nanoTime();
            ReplayPublisher.Result r = new ReplayPublisher(kafka)
                    .publish(tape, ReplayPublisher.markets(markets), fromMs, toMs, bridgeGapMs, topic, pace);
            log.info("replay done: {} markets, {} records and {} coverage losses to {}, {} to {}, in {} s",
                    r.markets(), r.changes(), r.coverage(), topic, r.firstMs() < 0 ? "-" : Instant.ofEpochMilli(r.firstMs()),
                    r.lastMs() < 0 ? "-" : Instant.ofEpochMilli(r.lastMs()), (System.nanoTime() - t0) / 1_000_000_000L);
        };
    }

    /**
     * {@code --clark.runner.args="strategy=favourite-hold stake=2 ..."} runs that Johnstone strategy on
     * the {@code market-changes} feed in shadow ({@link ShadowRunner}), from the topic's start, in a
     * consumer group of its own each run (so a replay is always read whole). Optional:
     * {@code clark.runner.out} for a replay's report, {@code clark.runner.parity-tape} to check it
     * against a backtest of the tape it came from.
     */
    @Bean
    @ConditionalOnProperty("clark.runner.args")
    ApplicationRunner runner(ConsumerFactory<String, String> consumers, KafkaTemplate<String, String> kafka,
                             @Value("${clark.runner.args}") String runArgs,
                             @Value("${clark.runner.topic:market-changes}") String topic,
                             @Value("${clark.runner.orders-topic:orders-shadow}") String ordersTopic,
                             @Value("${clark.runner.out:}") String out,
                             @Value("${clark.runner.parity-tape:}") String parityTape) {
        return args -> {
            ShadowRunner runner = new ShadowRunner(runArgs, ordersTopic, kafka, out.isBlank() ? null : Path.of(out),
                    parityTape.isBlank() ? null : Path.of(parityTape));
            Map<String, Object> props = Map.of(ConsumerConfig.GROUP_ID_CONFIG, "clark-runner-" + UUID.randomUUID(),
                    ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest",
                    ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false,
                    ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 5000);
            try (Consumer<String, String> consumer = new DefaultKafkaConsumerFactory<String, String>(
                    merged(consumers.getConfigurationProperties(), props)).createConsumer()) {
                ShadowRunner.Result r = runner.run(consumer, topic);
                log.info("shadow run done: {} items", r.items());
            }
        };
    }

    private static Map<String, Object> merged(Map<String, Object> base, Map<String, Object> over) {
        Map<String, Object> m = new HashMap<>(base);
        m.putAll(over);
        return m;
    }

    /** An ISO-8601 instant, or a date (midnight UTC), as Johnstone's from=/to= take them. */
    static long instant(String v) {
        return v.length() == 10 ? Instant.parse(v + "T00:00:00Z").toEpochMilli() : Instant.parse(v).toEpochMilli();
    }
}
