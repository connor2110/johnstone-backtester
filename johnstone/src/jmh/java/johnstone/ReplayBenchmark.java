package johnstone;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import johnstone.core.Side;
import johnstone.data.MarketCursor;
import johnstone.data.MarketStatus;
import johnstone.data.SegmentFile;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.engine.RunSummary;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;
import johnstone.strategies.CountStrategy;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.Strategy;
import johnstone.strategy.TimeInForce;
import org.openjdk.jmh.annotations.AuxCounters;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;

/**
 * Records per second over a whole tape (by default the synthetic league tape), three ways, so the cost of each layer shows:
 * {@code inflate} (gzip only), {@code parse} (inflate, parse, cursor rules) and {@code replay}
 * (all of that plus book rebuilding, prints, the event queue and a counting strategy), and
 * {@code replayWithOrders} (the replay with one resting order alive per open market). Read the
 * {@code :records} rows: each is records per second.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
public class ReplayBenchmark {
    @Param("../testdata/league")
    public String tapeDir;

    private Tape tape;
    private List<SegmentFile> segments;

    /** Records handled by one invocation, reported by JMH as a rate. */
    @State(Scope.Thread)
    @AuxCounters(AuxCounters.Type.OPERATIONS)
    public static class Records {
        public long records;

        @Setup(Level.Iteration)
        public void reset() {
            records = 0;
        }
    }

    @Setup
    public void open() {
        tape = Tape.open(Path.of(tapeDir));
        segments = tape.marketIds().stream().flatMap(id -> tape.segments(id).stream()).toList();
        tape.marketIds().forEach(tape::startTimeMs); // the one-line reads, cached, outside the timing
    }

    @Benchmark
    public RunSummary replay(Records r) {
        RunSummary s = new EventLoop(tape, MarketFilter.all(), List.of(new CountStrategy()), EngineConfig.defaults())
                .run();
        r.records += s.tapeEvents();
        return s;
    }

    /**
     * The same replay with a strategy that keeps one resting order alive per open market, so the
     * exchange's per-record work for resting orders (prints, crossing, status rules) is measured.
     */
    @Benchmark
    public RunSummary replayWithOrders(Records r) {
        RunSummary s = new EventLoop(tape, MarketFilter.all(), List.of(new OneRestingOrder()), EngineConfig.defaults())
                .run();
        r.records += s.tapeEvents();
        return s;
    }

    /**
     * In every update of a market that is OPEN, covered and pre-match, if the first runner (lowest
     * sort priority) has a best lay price and the strategy has no open order in the market: BACK
     * 2 pounds, GTC, LAPSE, at that price (it joins the queue of backers). It never cancels.
     */
    static final class OneRestingOrder implements Strategy {
        @Override
        public String name() {
            return "one-resting-order";
        }

        @Override
        public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
            if (m.status() != MarketStatus.OPEN || !m.covered() || m.inPlay() || m.runners().isEmpty()) {
                return;
            }
            RunnerView first = m.runners().get(0);
            int bestLay = first.availableToLay().bestTick();
            if (bestLay < 0 || !ctx.openOrders(m.marketId()).isEmpty()) {
                return;
            }
            ctx.submit(new OrderRequest(m.marketId(), first.selectionId(), Side.BACK, bestLay, 200, TimeInForce.GTC,
                    Persistence.LAPSE, null));
        }
    }

    @Benchmark
    public long parse(Records r) {
        long n = 0;
        for (String id : tape.marketIds()) {
            try (MarketCursor c = tape.cursor(id, MarketCursor.DEFAULT_BRIDGE_GAP_MS)) {
                while (c.hasNext()) {
                    c.next();
                    n++;
                }
            }
        }
        r.records += n;
        return n;
    }

    @Benchmark
    public long inflate(Records r) {
        byte[] buf = new byte[64 * 1024];
        long lines = 0;
        for (SegmentFile s : segments) {
            try (InputStream in = new GZIPInputStream(Files.newInputStream(s.path()), buf.length)) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    for (int i = 0; i < n; i++) {
                        if (buf[i] == '\n') {
                            lines++;
                        }
                    }
                }
            } catch (EOFException | ZipException e) {
                // a truncated segment: what was inflated counts
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        r.records += lines;
        return lines;
    }
}
