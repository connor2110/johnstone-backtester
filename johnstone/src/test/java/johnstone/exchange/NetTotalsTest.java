package johnstone.exchange;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import johnstone.data.Tape;
import johnstone.engine.EngineConfig;
import johnstone.engine.EventLoop;
import johnstone.engine.MarketFilter;
import johnstone.report.ReportWriter;
import johnstone.report.Ledger;
import johnstone.strategy.Strategy;
import johnstone.testing.RecordingStrategy;
import johnstone.testing.TestTapes;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.constraints.IntRange;

/** Several random strategies on the fixture tape: the money adds up three ways. */
class NetTotalsTest {
    @Property(tries = 15)
    void totalNetOverStrategiesEqualsTheSumOfTheMarketsFileRows(@ForAll long seed,
                                                                 @ForAll @IntRange(min = 1, max = 3) int strategies) {
        List<Strategy> list = new ArrayList<>();
        for (int i = 0; i < strategies; i++) {
            list.add(new RecordingStrategy(seed + i, false));
        }
        EventLoop loop = new EventLoop(Tape.open(TestTapes.FIXTURE_TAPE), MarketFilter.all(), list,
                EngineConfig.defaults().withExchange(ExchangeConfig.defaults().withLatencyMs(0)));
        loop.run();
        Ledger ledger = loop.ledger();

        long fromCsv = 0;
        String[] lines = ReportWriter.markets(ledger).split("\n");
        for (int i = 1; i < lines.length; i++) {
            String[] f = lines[i].split(",", -1);
            if (!f[12].isEmpty()) {
                fromCsv += new BigDecimal(f[12]).movePointRight(4).longValueExact();
            }
        }
        assertEquals(ledger.totalNetE4(), fromCsv);

        // and again from the fills alone, on the recorded winner, with commission per strategy per market
        long fromFills = 0;
        long perStrategy = 0;
        for (int s = 0; s < strategies; s++) {
            for (String market : ledger.markets().stream().map(MarketResult::marketId).distinct().toList()) {
                List<Bet> bets = new ArrayList<>();
                for (Fill f : ledger.fills()) {
                    Order o = ledger.order(f);
                    if (o.strategy() == s && o.request().marketId().equals(market)) {
                        bets.add(new Bet(o.request().selectionId(), o.request().side(), f.tick(), f.sizePence()));
                    }
                }
                MarketResult r = ledger.markets().stream().filter(x -> x.marketId().equals(market)).findFirst()
                        .orElseThrow();
                if (bets.isEmpty() || !r.settled()) {
                    continue;
                }
                assertTrue(r.winner() >= 0);
                long gross = Settlement.grossIfWinsE4(bets, r.winner());
                perStrategy += gross - 100 * Pnl.commissionPence(gross, 200);
            }
        }
        fromFills += perStrategy;
        assertEquals(ledger.totalNetE4(), fromFills);
    }
}
