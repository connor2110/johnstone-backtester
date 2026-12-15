package johnstone.data;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import johnstone.core.PriceLadder;
import org.junit.jupiter.api.Test;

/** Sample lines in the recorded format (DESIGN.md 2.1): made up, in the shape of the real thing. */
class RecordParserTest {
    private final RecordParser parser = new RecordParser();

    private MarketChange parse(String line) {
        byte[] b = ("xx" + line + "yy").getBytes(StandardCharsets.UTF_8);
        return parser.parse(b, 2, b.length - 4); // honours offset and length
    }

    @Test
    void tradeDelta() {
        MarketChange c = parse("{\"r\":1898698406331,\"pt\":1898698406285,\"img\":false,\"mc\":{\"id\":\"9.000000001\","
                + "\"rc\":[{\"atb\":[[1.02,5120.45]],\"trd\":[[1.02,2210.3]],\"ltp\":1.02,\"tv\":48210.5,\"id\":900102}],"
                + "\"tv\":70310.25}}");
        assertEquals("9.000000001", c.marketId());
        assertEquals(1898698406285L, c.ptMs());
        assertEquals(1898698406331L, c.recvMs());
        assertFalse(c.image());
        assertFalse(c.conflated());
        assertNull(c.definition());
        RunnerChange r = c.runners().getFirst();
        assertEquals(900102, r.selectionId());
        assertArrayEquals(new int[] {PriceLadder.tickOf(1.02)}, r.atb().ticks());
        assertArrayEquals(new long[] {512045}, r.atb().sizesPence());
        assertTrue(r.atl().isEmpty());
        assertArrayEquals(new long[] {221030}, r.trd().sizesPence());
        assertEquals(PriceLadder.tickOf(1.02), r.ltpTick());
        assertEquals(4821050, r.totalMatchedPence());
    }

    @Test
    void realDefinitionInAnImage() {
        MarketChange c = parse("{\"r\":1898698395683,\"pt\":1898698395625,\"img\":true,\"mc\":{\"id\":\"9.000000001\","
                + "\"marketDefinition\":{\"bspMarket\":false,\"turnInPlayEnabled\":true,\"persistenceEnabled\":true,"
                + "\"marketBaseRate\":5,\"eventId\":\"90000001\",\"eventTypeId\":\"1\",\"numberOfWinners\":1,"
                + "\"bettingType\":\"ODDS\",\"marketType\":\"MATCH_ODDS\",\"marketTime\":\"2030-03-02T15:00:00.000Z\","
                + "\"suspendTime\":\"2030-03-02T15:00:00.000Z\",\"bspReconciled\":false,\"complete\":true,\"inPlay\":true,"
                + "\"crossMatching\":true,\"runnersVoidable\":false,\"numberOfActiveRunners\":3,\"betDelay\":5,"
                + "\"status\":\"OPEN\",\"runners\":[{\"status\":\"ACTIVE\",\"sortPriority\":1,\"id\":900101},"
                + "{\"status\":\"ACTIVE\",\"sortPriority\":2,\"id\":900102},{\"status\":\"ACTIVE\",\"sortPriority\":3,"
                + "\"id\":900103}],\"regulators\":[\"MR_INT\"],\"countryCode\":\"NL\",\"discountAllowed\":true,"
                + "\"timezone\":\"GMT\",\"openDate\":\"2030-03-02T15:00:00.000Z\",\"version\":7000001183,"
                + "\"priceLadderDefinition\":{\"type\":\"CLASSIC\"}},"
                + "\"rc\":[{\"atb\":[[200,3],[1.01,41]],\"atl\":[[280,1.45],[1000,0.02]],\"trd\":[[240,6.3]],"
                + "\"ltp\":250,\"tv\":15020.6,\"id\":900101}]}}");
        assertTrue(c.image());
        assertFalse(c.syntheticImage());
        MarketDef d = c.definition();
        assertFalse(d.synthetic());
        assertEquals(MarketStatus.OPEN, d.status());
        assertTrue(d.inPlay());
        assertEquals(5, d.betDelaySec());
        assertEquals(Instant.parse("2030-03-02T15:00:00Z").toEpochMilli(), d.marketTimeMs());
        assertEquals("MATCH_ODDS", d.marketType());
        assertEquals("ODDS", d.bettingType());
        assertEquals(1, d.numberOfWinners());
        assertFalse(d.bspMarket());
        assertNull(d.unsupportedReason());
        assertEquals("90000001", d.eventId());
        assertEquals(7000001183L, d.version());
        assertTrue(d.classicLadder());
        assertEquals(List.of(new RunnerDef(900101, 1, RunnerStatus.ACTIVE, null),
                new RunnerDef(900102, 2, RunnerStatus.ACTIVE, null),
                new RunnerDef(900103, 3, RunnerStatus.ACTIVE, null)), d.runners());
        assertEquals(-1, d.winnerOrMinusOne());
        RunnerChange r = c.runners().getFirst();
        assertArrayEquals(new long[] {145, 2}, r.atl().sizesPence()); // £0.02 at 1000 is kept
        assertEquals(349, r.atl().tick(1));
    }

    @Test
    void syntheticImageWithCapitalTv() {
        MarketChange c = parse("{\"r\":1898699945986,\"pt\":1898699945986,\"img\":true,\"mc\":{\"id\":\"9.000000001\","
                + "\"img\":true,\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":true},"
                + "\"rc\":[{\"id\":900101,\"ltp\":1000,\"tV\":17250.08,\"atb\":[[12,14.5],[1.02,0.5]],"
                + "\"trd\":[[6,4.02],[8,205.4]]},{\"id\":900103,\"atl\":[[3.8,1]]}]}}");
        assertTrue(c.image());
        assertTrue(c.syntheticImage());
        MarketDef d = c.definition();
        assertTrue(d.synthetic());
        assertEquals(MarketStatus.OPEN, d.status());
        assertTrue(d.inPlay());
        assertEquals(-1, d.betDelaySec());
        assertEquals(-1, d.marketTimeMs());
        assertTrue(d.runners().isEmpty());
        assertEquals(1725008, c.runners().get(0).totalMatchedPence());
        assertEquals(349, c.runners().get(0).ltpTick());
        assertEquals(-1, c.runners().get(1).totalMatchedPence()); // nothing matched: no tV
    }

    @Test
    void closedWithResult() {
        MarketChange c = parse("{\"r\":1898701568557,\"pt\":1898701568530,\"img\":true,\"mc\":{\"id\":\"9.000000001\","
                + "\"marketDefinition\":{\"bspMarket\":false,\"marketBaseRate\":5,\"eventId\":\"90000001\","
                + "\"numberOfWinners\":1,\"bettingType\":\"ODDS\",\"marketType\":\"MATCH_ODDS\","
                + "\"marketTime\":\"2030-03-02T15:00:00.000Z\",\"inPlay\":true,\"numberOfActiveRunners\":0,"
                + "\"betDelay\":5,\"status\":\"CLOSED\",\"settledTime\":\"2030-03-02T17:01:38.000Z\","
                + "\"runners\":[{\"status\":\"LOSER\",\"sortPriority\":1,\"id\":900101},"
                + "{\"status\":\"WINNER\",\"sortPriority\":2,\"id\":900102},"
                + "{\"status\":\"LOSER\",\"sortPriority\":3,\"id\":900103}],\"version\":7000001862,"
                + "\"priceLadderDefinition\":{\"type\":\"CLASSIC\"}},"
                + "\"rc\":[{\"ltp\":550,\"tv\":0,\"id\":900101},{\"ltp\":4.6,\"tv\":0,\"id\":900103},"
                + "{\"ltp\":2.4,\"tv\":0,\"id\":900102}],\"img\":true,\"tv\":0}}");
        MarketDef d = c.definition();
        assertEquals(MarketStatus.CLOSED, d.status());
        assertEquals(900102, d.winnerOrMinusOne());
        assertEquals(RunnerStatus.LOSER, d.runners().getFirst().status());
        assertEquals(0, c.runners().getFirst().totalMatchedPence());
    }

    @Test
    void conflated() {
        MarketChange c = parse("{\"r\":1898788013054,\"pt\":1898788012727,\"img\":false,\"mc\":{\"id\":\"9.000000099\","
                + "\"rc\":[{\"atb\":[[4.2,880.5]],\"id\":900103},{\"atb\":[[1.7,7.25],[1.68,210.4]],"
                + "\"trd\":[[1.7,18.6]],\"ltp\":1.7,\"tv\":12030.4,\"id\":900104}],\"con\":true,\"tv\":15112.9}}");
        assertTrue(c.conflated());
        assertEquals(2, c.runners().size());
        assertEquals(2, c.runners().get(1).atb().size());
    }

    @Test
    void sizeZeroIsKeptAsADelete() {
        MarketChange c = parse("{\"r\":1,\"pt\":2,\"img\":false,\"mc\":{\"id\":\"1.1\",\"rc\":[{\"atb\":[[100,0],[38,0]],"
                + "\"id\":58805}]}}");
        assertArrayEquals(new long[] {0, 0}, c.runners().getFirst().atb().sizesPence());
    }

    @Test
    void offLadderPricesAreDroppedAndCounted() {
        MarketChange c = parse("{\"r\":1,\"pt\":2,\"img\":false,\"mc\":{\"id\":\"1.1\",\"rc\":[{\"atb\":[[2.01,5],[2.02,6]],"
                + "\"ltp\":3.33,\"id\":7}]}}");
        RunnerChange r = c.runners().getFirst();
        assertArrayEquals(new int[] {PriceLadder.tickOf(2.02)}, r.atb().ticks());
        assertEquals(-1, r.ltpTick());
        assertEquals(2, parser.offLadderLevels());
    }

    @Test
    void unknownKeysAtEveryLevelAreSkipped() {
        MarketChange c = parse("{\"new\":[1,{\"a\":2}],\"r\":1,\"pt\":2,\"mc\":{\"id\":\"1.1\",\"x\":{\"y\":[]},"
                + "\"rc\":[{\"batb\":[[0,1.5,2]],\"hc\":0,\"id\":7}]}}");
        assertNotNull(c);
        assertEquals(7, c.runners().getFirst().selectionId());
    }

    @Test
    void nonClassicLadderIsFlagged() {
        MarketChange c = parse("{\"r\":1,\"pt\":2,\"mc\":{\"id\":\"1.1\",\"marketDefinition\":{\"status\":\"OPEN\","
                + "\"priceLadderDefinition\":{\"type\":\"FINEST\"},\"runners\":[]}}}");
        assertFalse(c.definition().classicLadder());
        assertFalse(c.definition().synthetic()); // has a runners key, even if empty
        assertEquals("NOT_CLASSIC", c.definition().unsupportedReason());
    }

    private MarketDef def(String keys) {
        return parse("{\"r\":1,\"pt\":2,\"mc\":{\"id\":\"1.1\",\"marketDefinition\":{\"status\":\"OPEN\"" + keys
                + ",\"runners\":[]}}}").definition();
    }

    @Test
    void bettingTypeWinnersAndBspAreRead() {
        MarketDef d = def(",\"bettingType\":\"ODDS\",\"numberOfWinners\":1,\"bspMarket\":false");
        assertEquals("ODDS", d.bettingType());
        assertEquals(1, d.numberOfWinners());
        assertFalse(d.bspMarket());
        assertNull(d.unsupportedReason());
        MarketDef absent = def("");
        assertNull(absent.bettingType());
        assertEquals(-1, absent.numberOfWinners());
        assertFalse(absent.bspMarket());
        assertNull(absent.unsupportedReason()); // an absent key passes
    }

    @Test
    void unsupportedMarketsAreNamedByTheFirstFailingTest() {
        assertEquals("NOT_ODDS", def(",\"bettingType\":\"ASIAN_HANDICAP_DOUBLE_LINE\"").unsupportedReason());
        assertEquals("MULTI_WINNER", def(",\"numberOfWinners\":3").unsupportedReason());
        assertNull(def(",\"bspMarket\":true").unsupportedReason()); // a BSP market is supported
        assertEquals("NOT_CLASSIC", def(",\"bettingType\":\"LINE\",\"bspMarket\":true,"
                + "\"priceLadderDefinition\":{\"type\":\"LINE_RANGE\"}").unsupportedReason());
        assertEquals("NOT_ODDS", def(",\"bettingType\":\"LINE\",\"numberOfWinners\":2").unsupportedReason());
        assertEquals("MULTI_WINNER", def(",\"numberOfWinners\":0,\"bspMarket\":true").unsupportedReason());
    }

    @Test
    void malformedLinesThrow() {
        assertThrows(MalformedRecordException.class, () -> parse("{\"r\":1,\"pt\":2,\"mc\":{\"id\":\"1.1\""));
        assertThrows(MalformedRecordException.class, () -> parse("{\"r\":1,\"mc\":{\"id\":\"1.1\"}}"));
        assertThrows(MalformedRecordException.class, () -> parse("[]"));
        assertThrows(MalformedRecordException.class, () -> parse(
                "{\"pt\":2,\"mc\":{\"id\":\"1.1\",\"marketDefinition\":{\"status\":\"PAUSED\"}}}"));
    }
}
