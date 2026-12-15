package johnstone.market;

import static johnstone.testing.TestTapes.definition;
import static johnstone.testing.TestTapes.rec;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.OptionalLong;
import johnstone.core.PriceLadder;
import johnstone.data.MarketChange;
import johnstone.data.MarketStatus;
import johnstone.data.RecordParser;
import johnstone.data.RunnerStatus;
import org.junit.jupiter.api.Test;

class MarketStateTest {
    private static final String M = "1.9";
    private final RecordParser parser = new RecordParser();
    private final MarketState state = new MarketState(M);
    private long t = 1_000;

    private static int tk(double price) {
        return PriceLadder.tickOf(price);
    }

    private MarketChange change(boolean img, String body) {
        byte[] b = rec(M, t, t, img, body).getBytes(StandardCharsets.UTF_8);
        return parser.parse(b, 0, b.length);
    }

    private MarketUpdate apply(boolean img, String body) {
        t += 100;
        return state.apply(change(img, body), t);
    }

    private MarketUpdate image(String rc) {
        return apply(true, definition("OPEN", false, 0, "2026-08-07T19:00:00.000Z") + ",\"rc\":[" + rc + "]");
    }

    private MarketUpdate delta(String rc) {
        return apply(false, "\"rc\":[" + rc + "]");
    }

    @Test
    void imageReplacesTheWholeBook() {
        image("{\"id\":11,\"atb\":[[2.0,10],[1.9,20]],\"atl\":[[2.1,5]],\"trd\":[[2.0,40]],\"ltp\":2.0,\"tv\":40}");
        image("{\"id\":22,\"atb\":[[3.0,7]]}");
        RunnerView r11 = state.runner(11);
        assertEquals(-1, r11.availableToBack().bestTick());
        assertEquals(-1, r11.availableToLay().bestTick());
        assertEquals(0, r11.tradedPenceAt(tk(2.0)));
        assertEquals(-1, r11.ltpTick());
        assertEquals(tk(3.0), state.runner(22).availableToBack().bestTick());
        assertTrue(state.covered());
    }

    @Test
    void deltaMergesAndSizeZeroDeletes() {
        image("{\"id\":11,\"atb\":[[2.0,10],[1.9,20]],\"atl\":[[2.1,5],[2.2,6]]}");
        delta("{\"id\":11,\"atb\":[[2.0,0],[1.95,3]],\"atl\":[[2.12,1]]}");
        Ladder back = state.runner(11).availableToBack();
        assertEquals(tk(1.95), back.bestTick());
        assertEquals(300, back.sizePenceAt(tk(1.95)));
        assertEquals(2000, back.sizePenceAt(tk(1.9)));
        assertEquals(0, back.sizePenceAt(tk(2.0)));
        assertEquals(2, back.levels());
        Ladder lay = state.runner(11).availableToLay();
        assertEquals(tk(2.1), lay.bestTick());
        assertEquals(3, lay.levels());
    }

    @Test
    void printIsTheGrowthOfTheCumulativeAsRecordedDoubled() {
        image("{\"id\":11,\"atb\":[[2.0,10]],\"atl\":[[2.02,10]],\"trd\":[[2.0,40]]}");
        MarketUpdate u = delta("{\"id\":11,\"atb\":[[2.0,6]],\"trd\":[[2.0,48]],\"ltp\":2.0}");
        // the level shrank by £4 and the tape grew by £8: one backer's £4, double-counted
        assertEquals(List.of(new TradePrint(11, tk(2.0), 800, Aggressor.BACKER)), u.prints());
        assertEquals(4800, state.runner(11).tradedPenceAt(tk(2.0)));
        assertEquals(tk(2.0), state.runner(11).ltpTick());
    }

    @Test
    void aFallInTheCumulativeRebasesWithoutAPrint() {
        image("{\"id\":11,\"trd\":[[2.0,40]]}");
        assertTrue(delta("{\"id\":11,\"trd\":[[2.0,30]]}").prints().isEmpty());
        assertEquals(List.of(new TradePrint(11, tk(2.0), 500, Aggressor.UNKNOWN)),
                delta("{\"id\":11,\"trd\":[[2.0,35]]}").prints());
        assertEquals(1, state.counters().negativeTrd());
    }

    @Test
    void zeroingDeletesTheLevelWithoutAPrintAndANewTradeCountsFromZero() {
        image("{\"id\":11,\"trd\":[[2.0,40]]}");
        assertTrue(delta("{\"id\":11,\"trd\":[[2.0,0]]}").prints().isEmpty());
        assertEquals(0, state.runner(11).tradedPenceAt(tk(2.0)));
        assertEquals(800, delta("{\"id\":11,\"trd\":[[2.0,8]]}").prints().getFirst().tapePence());
        assertEquals(1, state.counters().zeroedTrd());
    }

    @Test
    void anImageYieldsNoPrintsAndRebasesTheTape() {
        image("{\"id\":11,\"trd\":[[2.0,40]]}");
        assertTrue(image("{\"id\":11,\"trd\":[[2.0,100]]}").prints().isEmpty());
        assertEquals(500, delta("{\"id\":11,\"trd\":[[2.0,105]]}").prints().getFirst().tapePence());
        assertEquals(1, state.counters().prints());
        assertEquals(500, state.counters().printVolumePence());
    }

    @Test
    void aggressorIsJudgedOnTheBookBeforeTheRecord() {
        image("{\"id\":11,\"atb\":[[2.0,10]],\"atl\":[[2.1,10]]}");
        // the same record empties both sides; the prints are still judged on the old book
        MarketUpdate u = delta("{\"id\":11,\"atb\":[[2.0,0]],\"atl\":[[2.1,0]],"
                + "\"trd\":[[1.98,2],[2.0,2],[2.04,2],[2.1,2],[2.2,2]]}");
        assertEquals(List.of(Aggressor.BACKER, Aggressor.BACKER, Aggressor.UNKNOWN, Aggressor.LAYER, Aggressor.LAYER),
                u.prints().stream().map(TradePrint::aggressor).toList());
        // one side empty: still a layer when at or above the offer
        image("{\"id\":11,\"atl\":[[2.1,10]]}");
        assertEquals(Aggressor.LAYER, delta("{\"id\":11,\"trd\":[[2.1,2]]}").prints().getFirst().aggressor());
        assertEquals(Aggressor.UNKNOWN, delta("{\"id\":11,\"trd\":[[2.0,2]]}").prints().getFirst().aggressor());
    }

    @Test
    void syntheticImageKeepsBetDelayKickoffAndRunners() {
        apply(true, definition("OPEN", true, 5, "2026-08-07T19:00:00.000Z") + ",\"rc\":[{\"id\":11,\"atb\":[[2,1]]}]");
        apply(true, "\"img\":true,\"marketDefinition\":{\"status\":\"SUSPENDED\",\"inPlay\":true},"
                + "\"rc\":[{\"id\":22,\"tV\":12.5}]");
        assertEquals(MarketStatus.SUSPENDED, state.status());
        assertTrue(state.inPlay());
        assertEquals(5, state.betDelaySec());
        assertEquals(Instant.parse("2026-08-07T19:00:00Z").toEpochMilli(), state.kickoffMs());
        assertEquals(List.of(11L, 22L, 58805L), state.runners().stream().map(RunnerView::selectionId).toList());
        assertEquals(1250, state.runner(22).totalMatchedPence());
        assertEquals(-1, state.runner(11).availableToBack().bestTick()); // still an image for the book
    }

    @Test
    void preMatchBetDelayIsNotCarriedIntoPlayBySyntheticImage() {
        apply(true, definition("OPEN", false, 0, "2026-08-07T19:00:00.000Z"));
        apply(true, "\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":true}");
        assertEquals(-1, state.betDelaySec());
    }

    @Test
    void syntheticImageWithoutAnyRealDefinitionLeavesEverythingUnknown() {
        apply(true, "\"marketDefinition\":{\"status\":\"OPEN\",\"inPlay\":false},\"rc\":[{\"id\":7,\"atb\":[[3,1]]}]");
        assertFalse(state.hasDefinition());
        assertEquals(-1, state.kickoffMs());
        assertEquals(Integer.MAX_VALUE, state.runner(7).sortPriority());
    }

    @Test
    void kickoffIsTheLatestDefinitionsMarketTime() {
        apply(true, definition("OPEN", false, 0, "2026-08-07T19:00:00.000Z"));
        apply(false, definition("OPEN", false, 0, "2026-08-08T15:00:00.000Z"));
        assertEquals(Instant.parse("2026-08-08T15:00:00Z").toEpochMilli(), state.kickoffMs());
    }

    // ---- kick-off (quirk 13): the latest pre-match marketTime, frozen once seen pre-match and then in-play

    private long ko(String... definitions) {
        apply(true, definitions[0]);
        for (int i = 1; i < definitions.length; i++) {
            apply(false, definitions[i]);
        }
        return state.kickoffMs();
    }

    private static long ms(String iso) {
        return Instant.parse(iso).toEpochMilli();
    }

    @Test
    void anInPlayRewriteToTheActualStartDoesNotMoveKickoff() {
        assertEquals(ms("2026-01-01T15:00:00Z"), ko(definition("OPEN", false, 0, "2026-01-01T15:00:00.000Z"),
                definition("OPEN", true, 5, "2026-01-01T15:03:20.000Z")));
    }

    @Test
    void aPreMatchPostponementMovesKickoff() {
        assertEquals(ms("2026-01-01T17:30:00Z"), ko(definition("OPEN", false, 0, "2026-01-01T15:00:00.000Z"),
                definition("OPEN", false, 0, "2026-01-01T17:30:00.000Z")));
    }

    @Test
    void aMarketSeenOnlyInPlayTakesItsInPlayMarketTime() {
        assertEquals(ms("2026-01-01T18:00:00Z"), ko(definition("OPEN", true, 5, "2026-01-01T18:00:00.000Z")));
    }

    @Test
    void untilAPreMatchDefinitionIsSeenTheLatestInPlayOneCounts() {
        assertEquals(ms("2026-01-01T18:02:00Z"), ko(definition("OPEN", true, 5, "2026-01-01T18:00:00.000Z"),
                definition("OPEN", true, 5, "2026-01-01T18:02:00.000Z")));
    }

    @Test
    void resultIsHiddenUntilTheClosedDefinition() {
        apply(true, definition("OPEN", true, 5, "2026-08-07T19:00:00.000Z"));
        // statuses can be set before the market closes: they stay hidden
        apply(false, definition("SUSPENDED", true, 5, "2026-08-07T19:00:00.000Z").replace(
                "{\"status\":\"ACTIVE\",\"sortPriority\":2", "{\"status\":\"WINNER\",\"sortPriority\":2"));
        assertEquals(OptionalLong.empty(), state.winner());
        assertEquals(RunnerStatus.ACTIVE, state.runner(22).status());
        apply(false, definition("CLOSED", true, 5, "2026-08-07T19:00:00.000Z")
                .replace("{\"status\":\"ACTIVE\",\"sortPriority\":1", "{\"status\":\"LOSER\",\"sortPriority\":1")
                .replace("{\"status\":\"ACTIVE\",\"sortPriority\":2", "{\"status\":\"WINNER\",\"sortPriority\":2"));
        assertEquals(OptionalLong.of(22), state.winner());
        assertEquals(RunnerStatus.WINNER, state.runner(22).status());
        assertEquals(RunnerStatus.LOSER, state.readOnly().runner(11).status());
    }

    @Test
    void syntheticClosedHasNoResult() {
        apply(true, definition("OPEN", true, 5, "2026-08-07T19:00:00.000Z"));
        apply(true, "\"marketDefinition\":{\"status\":\"CLOSED\",\"inPlay\":true}");
        assertEquals(MarketStatus.CLOSED, state.status());
        assertEquals(OptionalLong.empty(), state.winner());
    }

    @Test
    void coverageLostUntilTheNextImage() {
        image("");
        state.coverageLost(t);
        assertFalse(state.covered());
        delta("{\"id\":11,\"atb\":[[2,1]]}");
        assertFalse(state.covered());
        image("");
        assertTrue(state.covered());
    }

    @Test
    void touchedSelectionsAreTheRunnersInTheRecord() {
        image("");
        assertArrayEquals(new long[] {22, 11}, delta("{\"id\":22,\"ltp\":2},{\"id\":11,\"ltp\":3}").touchedSelections());
    }

    @Test
    void readOnlyViewIsLiveAndCannotBeCastBack() {
        image("{\"id\":11,\"atb\":[[2.0,10]]}");
        MarketView view = state.readOnly();
        assertFalse(view instanceof MarketState);
        delta("{\"id\":11,\"atb\":[[2.02,1]]}");
        assertEquals(tk(2.02), view.runner(11).availableToBack().bestTick());
        assertNull(view.runner(99));
        assertThrows(UnsupportedOperationException.class, () -> view.runners().clear());
    }

    @Test
    void timeMayNotGoBackwards() {
        image("");
        assertThrows(IllegalStateException.class, () -> state.apply(change(false, ""), t - 1));
    }
}
