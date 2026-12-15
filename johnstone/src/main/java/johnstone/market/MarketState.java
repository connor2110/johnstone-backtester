package johnstone.market;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.OptionalLong;
import johnstone.data.CatalogueEntry;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.MarketDef;
import johnstone.data.MarketStatus;
import johnstone.data.RunnerChange;
import johnstone.data.RunnerDef;
import johnstone.data.RunnerStatus;

/**
 * The engine's mutable state of one market, rebuilt record by record.
 *
 * <p>Public because the engine lives in another package, but strategies never get this object:
 * they get {@link #readOnly()}, a view that cannot be cast back. Runners and ladders are
 * package-private types behind their read-only interfaces.
 */
public final class MarketState implements MarketView {
    private static final Comparator<RunnerState> RUNNER_ORDER = Comparator.comparingInt(RunnerState::sortPriority)
            .thenComparingLong(RunnerState::selectionId);

    private final String marketId;
    private final List<RunnerState> runners = new ArrayList<>(4);
    private final List<RunnerState> runnersView = Collections.unmodifiableList(runners);
    private final MarketView readOnly = new ReadOnly();
    private final Counters counters = new Counters();

    private MarketStatus status = MarketStatus.INACTIVE;
    private boolean inPlay;
    private int betDelaySec = -1;
    private long kickoffMs = -1;
    /** A pre-match real definition with a marketTime has been applied: in-play ones no longer move kick-off. */
    private boolean kickoffFromPreMatch;
    private long version = -1;
    private String marketType;
    private String eventName;
    private String competition;
    /** Runner names from the catalogue, set on the runner when it is created (or now, if it exists). */
    private final java.util.Map<Long, String> catalogueNames = new java.util.HashMap<>(4);
    private boolean classicLadder = true;
    private boolean hasDefinition;
    /** Whether the last real definition was in-play (its bet delay is then an in-play one). */
    private boolean definedInPlay;
    private boolean covered;
    private boolean resultVisible;
    private long winner = -1;
    private long lastUpdateMs = -1;

    public MarketState(String marketId) {
        this.marketId = marketId;
    }

    /** Tape counts for this market (quirk 9). */
    public static final class Counters {
        long prints;
        long printVolumePence;
        long negativeTrd;
        long zeroedTrd;
        final long[] printsByAggressor = new long[Aggressor.values().length];

        public long prints() {
            return prints;
        }

        public long printVolumePence() {
            return printVolumePence;
        }

        public long negativeTrd() {
            return negativeTrd;
        }

        public long zeroedTrd() {
            return zeroedTrd;
        }

        public long prints(Aggressor a) {
            return printsByAggressor[a.ordinal()];
        }
    }

    /**
     * The trades in a record, judged on the book before it is applied (quirks 9 and 10): the
     * positive growth of each price's cumulative. An image yields none.
     */
    public List<TradePrint> diffTrades(MarketChange c) {
        if (c.image()) {
            return List.of();
        }
        List<TradePrint> out = null;
        for (RunnerChange rc : c.runners()) {
            LevelChanges trd = rc.trd();
            if (trd.isEmpty()) {
                continue;
            }
            RunnerState r = find(rc.selectionId());
            for (int i = 0; i < trd.size(); i++) {
                int tick = trd.tick(i);
                long growth = trd.sizePence(i) - (r == null ? 0 : r.tradedPenceAt(tick));
                if (trd.sizePence(i) > 0 && growth > 0) {
                    if (out == null) {
                        out = new ArrayList<>(4);
                    }
                    out.add(new TradePrint(rc.selectionId(), tick, growth, aggressor(r, tick)));
                }
            }
        }
        return out == null ? List.of() : out;
    }

    private static Aggressor aggressor(RunnerState r, int tick) {
        if (r == null) {
            return Aggressor.UNKNOWN;
        }
        int bid = r.availableToBack().bestTick();
        if (bid >= 0 && tick <= bid) {
            return Aggressor.BACKER;
        }
        int offer = r.availableToLay().bestTick();
        if (offer >= 0 && tick >= offer) {
            return Aggressor.LAYER;
        }
        return Aggressor.UNKNOWN;
    }

    /** Applies a record, inferring its prints first. */
    public MarketUpdate apply(MarketChange c, long timeMs) {
        return apply(c, timeMs, diffTrades(c));
    }

    /** Applies a record whose prints were already taken with {@link #diffTrades} on this state. */
    public MarketUpdate apply(MarketChange c, long timeMs, List<TradePrint> prints) {
        if (!c.marketId().equals(marketId)) {
            throw new IllegalArgumentException(c.marketId() + " applied to " + marketId);
        }
        if (timeMs < lastUpdateMs) {
            throw new IllegalStateException("time went backwards in " + marketId + ": " + timeMs + " < " + lastUpdateMs);
        }
        if (c.image()) {
            for (RunnerState r : runners) {
                r.clear();
            }
            covered = true;
        }
        MarketDef d = c.definition();
        if (d != null) {
            define(d);
        }
        List<RunnerChange> rcs = c.runners();
        long[] touched = new long[rcs.size()];
        for (int i = 0; i < rcs.size(); i++) {
            RunnerChange rc = rcs.get(i);
            runnerOrCreate(rc.selectionId()).apply(rc, c.image(), counters);
            touched[i] = rc.selectionId();
        }
        for (TradePrint p : prints) {
            counters.prints++;
            counters.printVolumePence += p.tapePence();
            counters.printsByAggressor[p.aggressor().ordinal()]++;
        }
        lastUpdateMs = timeMs;
        return new MarketUpdate(timeMs, c.image(), d != null, prints, touched);
    }

    /**
     * A real definition replaces the market's fields and runner list. A synthetic one (quirk 2)
     * changes only status and inPlay and keeps the rest from the last real definition, except
     * that a pre-match bet delay is not carried into play: it becomes unknown.
     */
    private void define(MarketDef d) {
        status = d.status();
        inPlay = d.inPlay();
        if (d.synthetic()) {
            if (inPlay && !definedInPlay) {
                betDelaySec = -1;
            }
            return;
        }
        hasDefinition = true;
        definedInPlay = d.inPlay();
        betDelaySec = d.betDelaySec();
        // quirk 13: the latest pre-match marketTime; an in-play one only until a pre-match one is seen
        if (d.marketTimeMs() >= 0 && (!d.inPlay() || !kickoffFromPreMatch)) {
            kickoffMs = d.marketTimeMs();
            kickoffFromPreMatch |= !d.inPlay();
        }
        version = d.version();
        if (d.marketType() != null) {
            marketType = d.marketType();
        }
        if (d.eventName() != null) {
            eventName = d.eventName();
        }
        classicLadder = d.classicLadder();
        for (RunnerDef rd : d.runners()) {
            runnerOrCreate(rd.selectionId()).define(rd.sortPriority(), rd.status(), rd.name());
        }
        runners.sort(RUNNER_ORDER);
        if (status == MarketStatus.CLOSED && !d.runners().isEmpty()) {
            resultVisible = true;
            long w = d.winnerOrMinusOne();
            if (w >= 0 && winner < 0) {
                winner = w;
            }
        }
    }

    /** The recorder stopped writing this market: the book is stale until the next image. */
    public void coverageLost(long timeMs) {
        if (timeMs < lastUpdateMs) {
            throw new IllegalStateException("time went backwards in " + marketId);
        }
        covered = false;
    }

    private RunnerState find(long selectionId) {
        for (RunnerState r : runners) {
            if (r.selectionId() == selectionId) {
                return r;
            }
        }
        return null;
    }

    private RunnerState runnerOrCreate(long selectionId) {
        RunnerState r = find(selectionId);
        if (r == null) {
            r = new RunnerState(this, selectionId);
            String name = catalogueNames.get(selectionId);
            if (name != null) {
                r.define(-1, RunnerStatus.ACTIVE, name);
            }
            runners.add(r);
            runners.sort(RUNNER_ORDER);
        }
        return r;
    }

    /**
     * Names known before kick-off (guard 5 of 3.5): the event name, the competition and the three
     * runner names. Called by the loop when it creates the state; a later definition that carries
     * names replaces them, one that does not leaves them. Its kick-off is never the state's.
     */
    public void setCatalogue(CatalogueEntry e) {
        if (e.eventName() != null) {
            eventName = e.eventName();
        }
        if (e.competition() != null) {
            competition = e.competition();
        }
        name(e.homeId(), e.homeName());
        name(e.awayId(), e.awayName());
        name(e.drawId(), e.drawId() >= 0 ? "The Draw" : null);
    }

    private void name(long selectionId, String name) {
        if (selectionId < 0 || name == null) {
            return;
        }
        catalogueNames.put(selectionId, name);
        RunnerState r = find(selectionId);
        if (r != null && r.name() == null) {
            r.define(-1, r.recordedStatus(), name);
        }
    }

    /** A CLOSED real definition has been applied: runner results and the winner are visible. */
    public boolean resultVisible() {
        return resultVisible;
    }

    /** A view for strategies: it reads this state live and cannot be cast back to it. */
    public MarketView readOnly() {
        return readOnly;
    }

    public Counters counters() {
        return counters;
    }

    /** At least one real (not synthetic) definition has been applied. */
    public boolean hasDefinition() {
        return hasDefinition;
    }

    public boolean classicLadder() {
        return classicLadder;
    }

    public long version() {
        return version;
    }

    @Override
    public String marketType() {
        return marketType;
    }

    @Override
    public String eventName() {
        return eventName;
    }

    @Override
    public String competition() {
        return competition;
    }

    @Override
    public String marketId() {
        return marketId;
    }

    @Override
    public MarketStatus status() {
        return status;
    }

    @Override
    public boolean inPlay() {
        return inPlay;
    }

    @Override
    public int betDelaySec() {
        return betDelaySec;
    }

    @Override
    public long kickoffMs() {
        return kickoffMs;
    }

    @Override
    public boolean covered() {
        return covered;
    }

    @Override
    public long lastUpdateMs() {
        return lastUpdateMs;
    }

    @Override
    public List<? extends RunnerView> runners() {
        return runnersView;
    }

    @Override
    public RunnerView runner(long selectionId) {
        return find(selectionId);
    }

    @Override
    public OptionalLong winner() {
        return winner < 0 ? OptionalLong.empty() : OptionalLong.of(winner);
    }

    private final class ReadOnly implements MarketView {
        @Override
        public String marketId() {
            return marketId;
        }

        @Override
        public MarketStatus status() {
            return status;
        }

        @Override
        public boolean inPlay() {
            return inPlay;
        }

        @Override
        public int betDelaySec() {
            return betDelaySec;
        }

        @Override
        public long kickoffMs() {
            return kickoffMs;
        }

        @Override
        public boolean covered() {
            return covered;
        }

        @Override
        public long lastUpdateMs() {
            return lastUpdateMs;
        }

        @Override
        public List<? extends RunnerView> runners() {
            return runnersView;
        }

        @Override
        public RunnerView runner(long selectionId) {
            return find(selectionId);
        }

        @Override
        public OptionalLong winner() {
            return MarketState.this.winner();
        }

        @Override
        public String eventName() {
            return eventName;
        }

        @Override
        public String competition() {
            return competition;
        }

        @Override
        public String marketType() {
            return marketType;
        }

        @Override
        public String toString() {
            return "MarketView[" + marketId + " " + status + (inPlay ? " in-play" : "") + "]";
        }
    }
}
