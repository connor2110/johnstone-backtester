package johnstone.strategies;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import johnstone.core.Side;
import johnstone.data.DataCapabilities;
import johnstone.data.MarketStatus;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.market.RunnerView;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.TimeInForce;
import johnstone.strategy.Timer;

/**
 * {@code strategy=favourite-hold}: an example, not a trading idea. {@code mins_before} minutes
 * before the scheduled kick-off it backs the favourite (the runner with the shortest price to
 * back) for {@code stake}, FILL_AND_KILL at that best price, and holds the bet to the result.
 * There is no exit and no filter: it exists so the README and the tests have something simple
 * to run, and every engine feature it touches (timers, a kick-off that moves, coverage, a taker
 * order, settlement) is the kind a real strategy needs.
 *
 * <p>Ties go to the runner listed first (lowest sort priority). A market it does not bet is
 * given a reason in {@code skipped.csv}: {@code NO_KICKOFF}, {@code OPENED_LATE} (the market
 * opened to strategies after the entry time), {@code NOT_COVERED} (a recording hole at the entry
 * time), {@code NOT_OPEN_PREMATCH}, {@code NO_PRICE} (a runner with nothing to back) or
 * {@code TAPE_ENDED} (the recording stopped before the entry time). The independent Python
 * reference in {@code parity/} implements the same rule.
 */
public final class FavouriteHold implements CountedStrategy {
    private final long stakePence;
    private final long beforeMs;
    /** Market id to the kick-off its pending timer was set from; absent once decided. */
    private final Map<String, Long> pending = new HashMap<>();
    private long bets;
    private final Map<String, Long> skips = new LinkedHashMap<>();

    public FavouriteHold(long stakePence, long minsBefore) {
        if (stakePence <= 0 || minsBefore < 0) {
            throw new IllegalArgumentException("stake must be positive and mins_before not negative");
        }
        this.stakePence = stakePence;
        this.beforeMs = minsBefore * 60_000;
    }

    @Override
    public String name() {
        return "favourite-hold";
    }

    @Override
    public DataCapabilities requires() {
        return new DataCapabilities(true, false, true, true);
    }

    @Override
    public void onMarketOpen(Context ctx, MarketView m) {
        follow(ctx, m);
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {
        // a kick-off can move while the market is pre-match: move the entry with it
        Long k = pending.get(m.marketId());
        if (k != null && u.definitionChanged() && m.kickoffMs() != k) {
            follow(ctx, m);
        }
    }

    private void follow(Context ctx, MarketView m) {
        String id = m.marketId();
        long k = m.kickoffMs();
        pending.remove(id);
        if (k < 0) {
            skip(ctx, id, "NO_KICKOFF");
        } else if (k - beforeMs < ctx.nowMs()) {
            skip(ctx, id, "OPENED_LATE");
        } else {
            ctx.scheduleAt(k - beforeMs, id, "entry");
            pending.put(id, k);
        }
    }

    @Override
    public void onTimer(Context ctx, Timer t) {
        Long k = pending.get(t.marketId());
        if (k == null || t.timeMs() != k - beforeMs) {
            return; // a timer from before the kick-off moved
        }
        pending.remove(t.marketId());
        MarketView m = ctx.market(t.marketId());
        if (!m.covered()) {
            skip(ctx, m.marketId(), "NOT_COVERED");
            return;
        }
        if (m.status() != MarketStatus.OPEN || m.inPlay()) {
            skip(ctx, m.marketId(), "NOT_OPEN_PREMATCH");
            return;
        }
        RunnerView favourite = null;
        int best = -1;
        for (RunnerView r : m.runners()) {
            int tick = r.availableToBack().bestTick();
            if (tick < 0) {
                skip(ctx, m.marketId(), "NO_PRICE");
                return;
            }
            if (favourite == null || tick < best) {
                favourite = r;
                best = tick;
            }
        }
        if (favourite == null) {
            skip(ctx, m.marketId(), "NO_PRICE");
            return;
        }
        ctx.submit(new OrderRequest(m.marketId(), favourite.selectionId(), Side.BACK, best, stakePence,
                TimeInForce.FILL_AND_KILL, Persistence.LAPSE, null));
        bets++;
    }

    @Override
    public void onEnd(Context ctx) {
        for (String id : pending.keySet().stream().sorted().toList()) {
            skip(ctx, id, "TAPE_ENDED");
        }
    }

    private void skip(Context ctx, String marketId, String reason) {
        ctx.skip(marketId, reason);
        skips.merge(reason, 1L, Long::sum);
    }

    @Override
    public Map<String, ?> counts() {
        Map<String, Long> c = new LinkedHashMap<>();
        c.put("bets", bets);
        skips.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(e -> c.put("skip_" + e.getKey().toLowerCase(java.util.Locale.ROOT), e.getValue()));
        return c;
    }
}
