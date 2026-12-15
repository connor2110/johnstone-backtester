package johnstone.engine;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import johnstone.cli.MainAccess;
import johnstone.data.Catalogue;
import johnstone.data.CatalogueEntry;
import johnstone.data.Tape;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.Strategy;
import johnstone.testing.TestTapes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The catalogue CSV, names in the views, and the kick-off, competition and team filters. */
class CatalogueFilterTest {
    @TempDir
    Path dir;

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    private Path csv(String... rows) throws IOException {
        Path p = dir.resolve("catalogue.csv");
        Files.writeString(p, Catalogue.HEADER + "\n" + String.join("\n", rows) + "\n");
        return p;
    }

    @Test
    void theCsvRoundTripsWithQuotesAndEmptyCells() throws IOException {
        Catalogue c = Catalogue.read(csv(
                "1.1,2026-08-07T19:00:00.000Z,Northern League,Kelvin v Firth,11,Kelvin,22,Firth,58805",
                "1.2,2026-08-08T14:00:00.000Z,,\"Strathbeg, Eastwell v Lochend\",4,\"Strathbeg, Eastwell\",3,Lochend,58805"));
        assertEquals(new CatalogueEntry("1.1", ms("2026-08-07T19:00:00Z"), "Northern League", "Kelvin v Firth",
                11, "Kelvin", 22, "Firth", 58805), c.get("1.1"));
        assertEquals(new CatalogueEntry("1.2", ms("2026-08-08T14:00:00Z"), null, "Strathbeg, Eastwell v Lochend", 4,
                "Strathbeg, Eastwell", 3, "Lochend", 58805), c.get("1.2"));
        assertNull(c.get("1.3"));
        assertEquals(2, c.size());
        Files.writeString(dir.resolve("bad.csv"), "market_id,kickoff\n");
        assertThrows(IllegalArgumentException.class, () -> Catalogue.read(dir.resolve("bad.csv")));
        assertThrows(IllegalArgumentException.class, () -> Catalogue.read(csv(
                "1.1,2026-08-07T19:00:00.000Z,X,A v B,1,A,2,B,3", "1.1,2026-08-07T19:00:00.000Z,X,A v B,1,A,2,B,3")));
    }

    /** Four markets on the tape, three in the catalogue: 1.81 Kelvin, 1.82 Firth in the Championship, 1.83 Glenmore. */
    private Catalogue fourMarkets() throws IOException {
        for (String m : List.of("1.81", "1.82", "1.83", "1.84")) {
            TestTapes.writeSegment(dir, m, 0, 1, List.of(
                    rec(m, 1000, 1000, true, definition("OPEN", false, 0, "1970-01-01T05:00:00.000Z")),
                    rec(m, 2000, 2000, false, "")));
        }
        return Catalogue.read(csv(
                "1.81,2026-08-07T19:00:00.000Z,Northern League,Kelvin v Firth,11,Kelvin,22,Firth,58805",
                "1.82,2026-08-08T14:00:00.000Z,Northern Championship,Firth B v Corrie,11,Firth B,22,Corrie,58805",
                "1.83,2026-08-09T14:00:00.000Z,Northern League,Glenmore v Ardgowan,11,Glenmore,22,Ardgowan,58805"));
    }

    /** Logs "market event competition home away draw ko" at the open of every market. */
    private static final class Names implements Strategy {
        final List<String> log = new ArrayList<>();

        @Override
        public String name() {
            return "names";
        }

        @Override
        public void onMarketOpen(Context ctx, MarketView m) {
            log.add(m.marketId() + "|" + m.eventName() + "|" + m.competition() + "|" + m.runner(11).name() + "|"
                    + m.runner(22).name() + "|" + m.runner(58805).name() + "|" + m.kickoffMs());
        }

        @Override
        public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {}
    }

    private List<String> replay(Catalogue c, MarketFilter f, Names names) {
        EventLoop loop = new EventLoop(Tape.open(dir), c, f, List.of(names), EngineConfig.defaults());
        loop.run();
        return loop.result().skipped().stream().filter(s -> s.strategy().isEmpty())
                .map(s -> s.marketId() + " " + s.reason()).toList();
    }

    @Test
    void namesReachTheViewsButNeverTheKickoff() throws IOException {
        Names n = new Names();
        replay(fourMarkets(), MarketFilter.all(), n);
        assertEquals(List.of("1.81|Kelvin v Firth|Northern League|Kelvin|Firth|The Draw|18000000",
                "1.82|Firth B v Corrie|Northern Championship|Firth B|Corrie|The Draw|18000000",
                "1.83|Glenmore v Ardgowan|Northern League|Glenmore|Ardgowan|The Draw|18000000",
                "1.84|null|null|null|null|null|18000000"), n.log); // the state's kick-off, from the stream
    }

    @Test
    void theTeamFilterIsACaseInsensitiveSubstringAndAnUnlistedMarketIsNotInCatalogue() throws IOException {
        Names n = new Names();
        MarketFilter firth = new MarketFilter(Set.of(), Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE,
                Long.MAX_VALUE, List.of(), List.of("FIRTH"));
        assertEquals(List.of("1.84 NOT_IN_CATALOGUE"), replay(fourMarkets(), firth, n));
        assertEquals(List.of("1.81", "1.82"), n.log.stream().map(l -> l.substring(0, 4)).toList());
    }

    @Test
    void competitionAndKickoffFiltersAndAlternatives() throws IOException {
        Catalogue c = fourMarkets();
        Names league = new Names();
        replay(c, new MarketFilter(Set.of(), Long.MIN_VALUE, Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE,
                List.of("league"), List.of()), league);
        assertEquals(List.of("1.81", "1.83"), league.log.stream().map(l -> l.substring(0, 4)).toList());
        Names window = new Names();
        replay(c, new MarketFilter(Set.of(), Long.MIN_VALUE, Long.MAX_VALUE, ms("2026-08-08T14:00:00Z"),
                ms("2026-08-09T14:00:00Z"), List.of(), List.of("glenmore", "corrie")), window);
        assertEquals(List.of("1.82", "1.83"), window.log.stream().map(l -> l.substring(0, 4)).toList()); // inclusive
    }

    @Test
    void theFiltersWithoutACatalogueAreAUsageError() throws IOException {
        fourMarkets();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        int code = MainAccess.run(new String[] {"run", "strategy=count", "tape=" + dir, "team=kelvin"},
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(2, code);
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("need a catalogue"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        code = MainAccess.run(new String[] {"run", "strategy=count", "tape=" + dir, "team=kelvin",
            "catalogue=" + dir.resolve("catalogue.csv")}, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        assertEquals(0, code, err.toString(StandardCharsets.UTF_8));
        assertTrue(TestTapes.lines(out).contains("count.markets_opened=1\n"));
    }
}
