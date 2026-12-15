package johnstone.strategies;

import java.util.LinkedHashMap;
import java.util.Map;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.Timer;

/**
 * Counts callbacks and nothing else. It also sets one timer per market at kick-off minus 60
 * minutes (when that is still ahead) to exercise timers, re-checking kick-off when it fires.
 */
public final class CountStrategy implements CountedStrategy {
    private static final long KO_MINUS_60 = 60 * 60 * 1000L;

    private long marketsOpened;
    private long updates;
    private long images;
    private long definitions;
    private long prints;
    private long timersSet;
    private long timersFired;
    private long timersStillOnTime;
    private long coverageLost;
    private long marketsClosed;

    @Override
    public String name() {
        return "count";
    }

    @Override
    public void onMarketOpen(Context ctx, MarketView m) {
        marketsOpened++;
        long at = m.kickoffMs() - KO_MINUS_60;
        if (m.kickoffMs() >= 0 && at >= ctx.nowMs()) {
            ctx.scheduleAt(at, m.marketId(), "ko-60");
            timersSet++;
        }
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
        updates++;
        images += u.image() ? 1 : 0;
        definitions += u.definitionChanged() ? 1 : 0;
        prints += u.prints().size();
    }

    @Override
    public void onTimer(Context ctx, Timer t) {
        timersFired++;
        // kick-off can move after the timer was set (quirk 13): only count it if it still holds
        if (ctx.market(t.marketId()).kickoffMs() - KO_MINUS_60 == t.timeMs()) {
            timersStillOnTime++;
        }
    }

    @Override
    public void onCoverageLost(Context ctx, MarketView m) {
        coverageLost++;
    }

    @Override
    public void onMarketClosed(Context ctx, MarketView m) {
        marketsClosed++;
    }

    /** The counts as ordered key=value pairs. */
    @Override
    public Map<String, Long> counts() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("markets_opened", marketsOpened);
        m.put("updates", updates);
        m.put("images", images);
        m.put("definitions", definitions);
        m.put("prints", prints);
        m.put("timers_set", timersSet);
        m.put("timers_fired", timersFired);
        m.put("timers_on_time", timersStillOnTime);
        m.put("coverage_lost", coverageLost);
        m.put("markets_closed", marketsClosed);
        return m;
    }
}
