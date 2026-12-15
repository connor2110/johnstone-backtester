package clark.replay;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Set;
import java.util.function.LongConsumer;
import java.util.stream.Collectors;
import johnstone.data.Tape;
import johnstone.data.TapeItem;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import clark.Wire;

/**
 * Publishes a recorded tape to a topic exactly as Johnstone's event loop would replay it
 * ({@link CursorMerge}), one message per item ({@link Wire}), then one {@code end} message. Markets
 * are chosen as Johnstone's run chooses them: by id, and by first recorded time in [from, to).
 * {@code pace} 0 sends as fast as the broker takes it; N > 0 keeps the gaps between items at 1/N of
 * the recorded ones (60 = an hour of tape a minute).
 */
public final class ReplayPublisher {
    private static final Logger log = LoggerFactory.getLogger(ReplayPublisher.class);

    public record Result(long changes, long coverage, int markets, long firstMs, long lastMs) {}

    private final KafkaTemplate<String, String> kafka;
    private final LongConsumer sleeper;

    public ReplayPublisher(KafkaTemplate<String, String> kafka) {
        this(kafka, ms -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    ReplayPublisher(KafkaTemplate<String, String> kafka, LongConsumer sleeper) {
        this.kafka = kafka;
        this.sleeper = sleeper;
    }

    /** Sends one message; a failure is logged and counted, whichever message it is, never only the last. */
    private void send(ProducerRecord<String, String> r, java.util.concurrent.atomic.AtomicLong failed) {
        kafka.send(r).whenComplete((sent, error) -> {
            if (error != null && failed.incrementAndGet() <= 10) {
                log.warn("could not send to {}: {}", r.topic(), error.toString());
            }
        });
    }

    /** Comma-separated market ids, or none (every market). */
    public static Set<String> markets(String csv) {
        return csv == null || csv.isBlank() ? Set.of()
                : Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).collect(Collectors.toSet());
    }

    public Result publish(Path tape, Set<String> marketIds, long fromMs, long toMs, long bridgeGapMs, String topic,
                          double pace) {
        long changes = 0;
        long coverage = 0;
        long first = -1;
        long last = -1;
        long wallStart = System.nanoTime();
        java.util.concurrent.atomic.AtomicLong failed = new java.util.concurrent.atomic.AtomicLong();
        try (CursorMerge merge = CursorMerge.of(Tape.open(tape), bridgeGapMs, marketIds, fromMs, toMs)) {
            int markets = merge.marketIds().size();
            while (merge.hasNext()) {
                CursorMerge.Item i = merge.next();
                if (first < 0) {
                    first = i.timeMs();
                }
                if (pace > 0) {
                    long dueNanos = wallStart + (long) ((i.timeMs() - first) * 1_000_000L / pace);
                    long waitMs = (dueNanos - System.nanoTime()) / 1_000_000L;
                    if (waitMs > 0) {
                        sleeper.accept(waitMs);
                    }
                }
                ProducerRecord<String, String> r;
                if (i.item() instanceof TapeItem.Change c) {
                    r = new ProducerRecord<>(topic, null, i.timeMs(), i.marketId(), ChangeWriter.write(c.change()));
                    r.headers().add(Wire.KIND, Wire.bytes(Wire.CHANGE));
                    changes++;
                } else {
                    TapeItem.CoverageLost l = (TapeItem.CoverageLost) i.item();
                    r = new ProducerRecord<>(topic, null, i.timeMs(), i.marketId(), "");
                    r.headers().add(Wire.KIND, Wire.bytes(Wire.COVERAGE));
                    r.headers().add(Wire.TAPE_END, Wire.bytes(Boolean.toString(l.tapeEnd())));
                    coverage++;
                }
                r.headers().add(Wire.TIME, Wire.bytes(Long.toString(i.timeMs())));
                send(r, failed);
                last = i.timeMs();
                if ((changes + coverage) % 500_000 == 0) {
                    log.info("replayed {} items, up to {}", changes + coverage, java.time.Instant.ofEpochMilli(last));
                }
            }
            ProducerRecord<String, String> end = new ProducerRecord<>(topic, null, Math.max(last, 0), Wire.END_KEY,
                    changes + " changes, " + coverage + " coverage, " + markets + " markets");
            end.headers().add(Wire.KIND, Wire.bytes(Wire.END));
            send(end, failed);
            kafka.flush(); // every send has completed after this, so the count is final
            if (failed.get() > 0) {
                throw new IllegalStateException(failed.get() + " message(s) to " + topic
                        + " failed: the topic is missing part of the replay (see the warnings above)");
            }
            return new Result(changes, coverage, markets, first, last);
        }
    }
}
