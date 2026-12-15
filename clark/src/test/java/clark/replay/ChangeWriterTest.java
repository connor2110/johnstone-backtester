package clark.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import johnstone.core.PriceLadder;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.MarketDef;
import johnstone.data.MarketStatus;
import johnstone.data.RecordParser;
import johnstone.data.RunnerChange;
import johnstone.data.RunnerDef;
import johnstone.data.RunnerStatus;
import johnstone.data.SegmentFile;
import johnstone.data.SegmentReader;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;

/** {@link ChangeWriter} then Johnstone's {@link RecordParser} gives back an equal record. */
class ChangeWriterTest {
    private static MarketChange roundTrip(MarketChange c) {
        byte[] line = ChangeWriter.write(c).getBytes(StandardCharsets.UTF_8);
        return new RecordParser().parse(line, 0, line.length);
    }

    private static LevelChanges levels(double... priceSize) {
        int n = priceSize.length / 2;
        int[] ticks = new int[n];
        long[] sizes = new long[n];
        for (int i = 0; i < n; i++) {
            ticks[i] = PriceLadder.tickOf(priceSize[2 * i]);
            sizes[i] = Math.round(priceSize[2 * i + 1] * 100);
        }
        return new LevelChanges(ticks, sizes);
    }

    @Test
    void aFullRecordRoundTrips() {
        MarketDef def = new MarketDef(false, MarketStatus.OPEN, false, 0, 1_898_697_600_000L, "MATCH_ODDS", "ODDS", 1,
                false, "35000001", "Firth v \"Ardgowan\"\t(derby)\\", 6_907_195_562L, true,
                List.of(new RunnerDef(11, 1, RunnerStatus.ACTIVE, "Firth"),
                        new RunnerDef(58805, 3, RunnerStatus.ACTIVE, "The Draw"),
                        new RunnerDef(22, -1, RunnerStatus.REMOVED, null)));
        MarketChange c = new MarketChange("9.000000077", 1_898_697_822_987L, 1_898_697_823_001L, true, false, def,
                List.of(new RunnerChange(58805, levels(3.5, 12.34, 3.45, 0), levels(3.55, 10), levels(3.5, 400.5),
                        PriceLadder.tickOf(3.5), 181_628),
                        new RunnerChange(11, LevelChanges.EMPTY, LevelChanges.EMPTY, LevelChanges.EMPTY, -1, -1)));
        assertEquals(c, roundTrip(c));
    }

    @Test
    void defaultsSyntheticDefinitionsAndOddLaddersRoundTrip() {
        MarketDef synthetic = new MarketDef(true, MarketStatus.SUSPENDED, true, -1, -1, null, null, -1, true, null, null,
                -1, false, List.of());
        assertEquals(new MarketChange("1.2", 5, -1, false, true, synthetic, List.of()),
                roundTrip(new MarketChange("1.2", 5, -1, false, true, synthetic, List.of())));
        MarketDef emptyRunners = new MarketDef(false, MarketStatus.CLOSED, false, 5, -1, null, null, -1, false, null,
                null, -1, true, List.of());
        MarketChange c = new MarketChange("1.3", 6, 7, false, false, emptyRunners, List.of());
        assertEquals(c, roundTrip(c));
        MarketChange noDef = new MarketChange("1.4", 8, 9, false, false, null,
                List.of(new RunnerChange(1, levels(1.01, 1000.5, 1000, 0.01), LevelChanges.EMPTY, LevelChanges.EMPTY,
                        PriceLadder.tickOf(1000), 0)));
        assertEquals(noDef, roundTrip(noDef));
    }

    /** Every record of the synthetic league tape. */
    @Test
    void recordedRecordsRoundTrip() throws Exception {
        Path tape = TestTapes.LEAGUE_TAPE;
        List<SegmentFile> sample;
        try (Stream<Path> files = Files.list(tape)) {
            sample = files.map(SegmentFile::parse).flatMap(java.util.Optional::stream).sorted().limit(40).toList();
        }
        long n = 0;
        for (SegmentFile f : sample) {
            try (SegmentReader r = new SegmentReader(f)) {
                for (MarketChange c = r.next(); c != null; c = r.next()) {
                    assertEquals(c, roundTrip(c), f.path().getFileName() + " record " + n);
                    n++;
                }
            }
        }
        assertEquals(true, n > 10_000, "only " + n + " records sampled");
    }
}
