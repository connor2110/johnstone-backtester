package johnstone.data;

import static johnstone.testing.BasicFiles.def;
import static johnstone.testing.BasicFiles.ltp;
import static johnstone.testing.BasicFiles.mcm;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import johnstone.core.PriceLadder;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.Strategy;
import johnstone.testing.BasicFiles;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The BASIC reader (DESIGN.md 2.5) on hand-made files compressed by the test. */
class HistoricalBasicTapeTest {
    private static final String M = "1.500";
    private static final String KO = "1970-01-01T05:00:00.000Z";
    private static final String ACTUAL = "1970-01-01T05:03:20.000Z"; // the in-play rewrite

    @TempDir
    Path dir;

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private void oneMarket() {
        BasicFiles.write(dir, M, List.of(
                mcm(1000, def(M, "OPEN", false, KO, "Kelvin v Firth", "Kelvin", "Firth", null)),
                mcm(2000, ltp(M, 11, "2.5"), ltp("1.999", 1, "3")), // a foreign element is ignored
                mcm(1500, ltp(M, 11, "2.4")), // pt goes back: clamped to 2000
                mcm(3000, def(M, "OPEN", true, ACTUAL, "Kelvin v Firth", "Kelvin", "Firth", null)),
                mcm(4000, def(M, "CLOSED", true, ACTUAL, "Kelvin v Firth", "Kelvin", "Firth", 11L))));
    }

    private static List<TapeItem> items(HistoricalBasicTape t, String id) {
        List<TapeItem> out = new ArrayList<>();
        try (MarketFeed f = t.open(id, MarketCursor.DEFAULT_BRIDGE_GAP_MS)) {
            while (f.hasNext()) {
                out.add(f.next());
            }
        }
        return out;
    }

    @Test
    void oneFileIsOneMarketWhoseFirstChangeIsTheImage() {
        oneMarket();
        HistoricalBasicTape t = HistoricalBasicTape.open(dir);
        assertEquals(List.of(M), t.marketIds());
        assertEquals(1000, t.startTimeMs(M));
        assertEquals(HistoricalBasicTape.CAPABILITIES, t.capabilities());
        List<TapeItem> items = items(t, M);
        assertEquals(6, items.size());
        List<Long> times = items.stream().map(TapeItem::timeMs).toList();
        assertEquals(List.of(1000L, 2000L, 2000L, 3000L, 4000L, 4000L), times); // event time = max(pt, previous)
        TapeItem.Change first = (TapeItem.Change) items.get(0);
        assertTrue(first.change().image());
        for (TapeItem i : items.subList(1, 5)) {
            MarketChange c = ((TapeItem.Change) i).change();
            assertFalse(c.image());
            assertEquals(M, c.marketId());
            assertEquals(c.ptMs(), c.recvMs());
        }
        MarketChange second = ((TapeItem.Change) items.get(1)).change();
        assertEquals(1, second.runners().size()); // the foreign element is not here
        assertEquals(PriceLadder.tickOfText("2.5"), second.runners().getFirst().ltpTick());
        assertTrue(second.runners().getFirst().atb().isEmpty());
        assertEquals(new TapeItem.CoverageLost(M, 4000, true), items.get(5));
    }

    @Test
    void theCatalogueComesFromEachFilesFirstDefinition() {
        oneMarket();
        CatalogueEntry e = HistoricalBasicTape.open(dir).catalogue().get(M);
        assertEquals(new CatalogueEntry(M, ms(KO), null, "Kelvin v Firth", 11, "Kelvin", 22, "Firth", 58805), e);
    }

    @Test
    void namesReachTheViewsAndTheInPlayRewriteLeavesKickoffAlone() {
        oneMarket();
        List<String> seen = new ArrayList<>();
        Strategy probe = new Strategy() {
            @Override
            public String name() {
                return "probe";
            }

            @Override
            public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {}

            @Override
            public void onMarketClosed(Context ctx, MarketView m) {
                seen.add(m.eventName() + "|" + m.marketType() + "|" + m.competition() + "|" + m.runner(11).name() + "|"
                        + m.runner(58805).name() + "|" + m.kickoffMs() + "|" + m.winner().getAsLong());
            }
        };
        new EventLoop(HistoricalBasicTape.open(dir), MarketFilter.all(), List.of(probe), EngineConfig.defaults()).run();
        assertEquals(List.of("Kelvin v Firth|MATCH_ODDS|null|Kelvin|The Draw|" + ms(KO) + "|11"), seen);
    }

    @Test
    void otherFilesAreIgnoredAndASecondFileForAMarketIsADuplicate() throws Exception {
        oneMarket();
        Files.writeString(dir.resolve("notes.txt"), "not a market");
        BasicFiles.write(dir, "no_market_id.bz2", BasicFiles.bz2(List.of("{}")));
        BasicFiles.write(dir, "zzz_later_copy_" + M + ".bz2", BasicFiles.bz2(List.of(mcm(9, ltp(M, 11, "3")))));
        Files.createDirectory(dir.resolve("sub"));
        BasicFiles.write(dir.resolve("sub"), "1.777", List.of(mcm(5, ltp("1.777", 11, "3")))); // not recursive
        HistoricalBasicTape t = HistoricalBasicTape.open(dir);
        assertEquals(List.of(M), t.marketIds());
        assertEquals(1000, t.startTimeMs(M)); // the first file in name order wins
        assertEquals(new HistoricalBasicTape.BasicStats(1, 2, 1, 0, 0), t.stats());
    }

    @Test
    void aTruncatedStreamEndsAtItsLastCompleteLineAndIsCounted() {
        BasicFiles.writeTruncated(dir, M, List.of(
                mcm(1000, def(M, "OPEN", false, KO, "Kelvin v Firth", "Kelvin", "Firth", null)),
                mcm(2000, ltp(M, 11, "2.5"))),
                List.of(mcm(3000, ltp(M, 11, "2.6")), mcm(4000, ltp(M, 11, "2.7"))));
        HistoricalBasicTape t = HistoricalBasicTape.open(dir);
        List<TapeItem> items = items(t, M);
        assertEquals(List.of(1000L, 2000L, 2000L), items.stream().map(TapeItem::timeMs).toList());
        assertEquals(new TapeItem.CoverageLost(M, 2000, true), items.getLast());
        assertEquals(1, t.stats().truncatedFiles());
    }

    @Test
    void aLineThatWillNotParseIsCountedAndSkipped() {
        BasicFiles.write(dir, M, List.of(
                mcm(1000, def(M, "OPEN", false, KO, "Kelvin v Firth", "Kelvin", "Firth", null)),
                "{\"op\":\"mcm\",\"pt\":", mcm(2000, ltp(M, 11, "2.5"))));
        HistoricalBasicTape t = HistoricalBasicTape.open(dir);
        assertEquals(3, items(t, M).size());
        assertEquals(1, t.stats().badLines());
    }

    @Test
    void theFingerprintNamesTheSourceAndItsFiles() {
        oneMarket();
        var f = HistoricalBasicTape.open(dir).fingerprint();
        assertEquals("bf-basic", f.get("source"));
        assertEquals("1", f.get("files"));
        assertEquals(64, f.get("name_hash").length());
    }
}
