package johnstone.exchange;

import static johnstone.testing.BasicFiles.def;
import static johnstone.testing.BasicFiles.ltp;
import static johnstone.testing.BasicFiles.mcm;
import static johnstone.testing.Scripted.req;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.data.HistoricalBasicTape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.report.Ledger;
import johnstone.strategy.TimeInForce;
import johnstone.testing.BasicFiles;
import johnstone.testing.Scripted;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The LTP fill model of DESIGN.md 4.8, alone and on a hand-made BASIC source. */
class LtpFillModelTest {
    private static final OrderId ID = new OrderId(1);

    private static int t(String price) {
        return PriceLadder.tickOfText(price);
    }

    /** "size@price" of the one fill, or "" for none. */
    private static String fill(Side side, String limit, String ltp, int back, int lay) {
        List<Fill> f = LtpFillModel.match(ID, 5, side, t(limit), 1000, ltp == null ? -1 : t(ltp),
                new LtpFillConfig(back, lay));
        if (f.isEmpty()) {
            return "";
        }
        assertEquals(1, f.size());
        assertEquals(Liquidity.TAKER, f.getFirst().liquidity());
        return Money.pounds(f.getFirst().sizePence()) + "@" + PriceLadder.format(f.getFirst().tick());
    }

    @Test
    void aBackFillsWholeAtTheLtpLessTheSlipIfTheLimitAdmitsIt() {
        assertEquals("10.00@2.5", fill(Side.BACK, "2.5", "2.5", 0, 0));
        assertEquals("", fill(Side.BACK, "2.52", "2.5", 0, 0)); // the limit one tick inside the price
        assertEquals("10.00@2.48", fill(Side.BACK, "2.48", "2.5", 1, 0)); // limit exactly at the slipped price
        assertEquals("", fill(Side.BACK, "2.5", "2.5", 1, 0));
        assertEquals("10.00@2.44", fill(Side.BACK, "1.01", "2.5", 3, 0)); // at the slipped LTP, not the limit
        assertEquals("", fill(Side.BACK, "2.46", "2.5", 3, 0));
    }

    @Test
    void aLayFillsWholeAtTheLtpPlusTheSlipIfTheLimitAdmitsIt() {
        assertEquals("10.00@2.5", fill(Side.LAY, "2.5", "2.5", 0, 0));
        assertEquals("", fill(Side.LAY, "2.48", "2.5", 0, 0));
        assertEquals("10.00@2.52", fill(Side.LAY, "2.52", "2.5", 0, 1));
        assertEquals("", fill(Side.LAY, "2.5", "2.5", 0, 1));
        assertEquals("10.00@2.56", fill(Side.LAY, "1000", "2.5", 0, 3));
        assertEquals("", fill(Side.LAY, "2.54", "2.5", 0, 3));
    }

    @Test
    void noLtpNoFillAndTheLadderEndsHold() {
        assertEquals("", fill(Side.BACK, "1.01", null, 1, 1));
        assertEquals("", fill(Side.LAY, "1000", null, 1, 1));
        assertEquals("10.00@1.01", fill(Side.BACK, "1.01", "1.01", 1, 1));
        assertEquals("10.00@1000", fill(Side.LAY, "1000", "1000", 1, 1));
    }

    // ---- on a source with no book ------------------------------------------------------------

    private static final String M = "1.510";

    @TempDir
    Path dir;

    private Ledger run(Scripted s) {
        EventLoop loop = new EventLoop(HistoricalBasicTape.open(dir), MarketFilter.all(), List.of(s),
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0)
                        .withLtpFill(new LtpFillConfig(1, 1))));
        loop.run();
        return loop.ledger();
    }

    private static List<String> orders(Ledger l) {
        List<String> out = new ArrayList<>();
        for (Order o : l.orders()) {
            out.add(o.id() + " " + o.status() + " " + o.reason() + " " + Money.pounds(o.filledPence()) + " "
                    + o.finishedMs());
        }
        return out;
    }

    @Test
    void preMatchOrdersFillByTheModelAndAGtcOrderIsUnsupported() {
        String ko = "1970-01-01T05:00:00.000Z";
        BasicFiles.write(dir, M, List.of(mcm(1000, def(M, "OPEN", false, ko, "A v B", "A", "B", null)),
                mcm(2000, ltp(M, 11, "2.5")), mcm(9000, ltp(M, 11, "2.6"))));
        Scripted s = new Scripted();
        s.submitAt(3000, req(M, 11, Side.BACK, "2.48", "10", TimeInForce.FILL_AND_KILL)); // fills at 2.48
        s.submitAt(3000, req(M, 11, Side.BACK, "2.5", "10", TimeInForce.FILL_OR_KILL)); // 2.48 is beyond the limit
        s.submitAt(3000, req(M, 11, Side.LAY, "2.5", "10", TimeInForce.FILL_AND_KILL)); // 2.52 is beyond the limit
        s.submitAt(3000, req(M, 11, Side.LAY, "3", "10", TimeInForce.GTC)); // nothing can rest without a book
        s.submitAt(3000, req(M, 22, Side.BACK, "1.01", "10", TimeInForce.FILL_AND_KILL)); // no LTP for runner 22
        Ledger l = run(s);
        assertEquals(List.of("#1 FILLED  10.00 3000", "#2 CANCELLED FOK_UNFILLED 0.00 3000",
                "#3 CANCELLED FAK_REMAINDER 0.00 3000", "#4 REJECTED UNSUPPORTED 0.00 3000",
                "#5 CANCELLED FAK_REMAINDER 0.00 3000"), orders(l));
        assertEquals(t("2.48"), l.fills().getFirst().tick());
    }

    @Test
    void anInPlayOrderGetsItsDelayAndIsLostAtASuspension() {
        String ko = "1970-01-01T00:00:01.000Z";
        BasicFiles.write(dir, M, List.of(mcm(1000, def(M, "OPEN", true, ko, "A v B", "A", "B", null)),
                mcm(2000, ltp(M, 11, "2.5")),
                mcm(14_000, ltp(M, 11, "2.2")), // after the first order's arrival at 13,000
                mcm(22_000, def(M, "SUSPENDED", true, ko, "A v B", "A", "B", null)),
                mcm(30_000, def(M, "OPEN", true, ko, "A v B", "A", "B", null))));
        Scripted s = new Scripted();
        s.submitAt(8000, req(M, 11, Side.BACK, "1.01", "10", TimeInForce.FILL_AND_KILL)); // arrives 13,000
        s.submitAt(20_000, req(M, 11, Side.BACK, "1.01", "10", TimeInForce.FILL_AND_KILL)); // due 25,000: lost
        Ledger l = run(s);
        assertEquals(List.of("#1 FILLED  10.00 13000", "#2 LOST_IN_DELAY SUSPENDED 0.00 22000"), orders(l));
        assertEquals(t("2.48"), l.fills().getFirst().tick()); // the LTP at arrival, less one tick
        assertEquals(13_000, l.orders().getFirst().arrivalMs());
    }
}
