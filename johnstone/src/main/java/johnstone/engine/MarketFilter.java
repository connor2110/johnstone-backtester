package johnstone.engine;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import johnstone.data.CatalogueEntry;

/**
 * Which markets the engine replays; a filtered market is never opened.
 *
 * @param marketIds    empty for every market
 * @param fromMs       inclusive, on the market's first recorded time
 * @param toMs         exclusive, on the market's first recorded time
 * @param koFromMs     inclusive, on the catalogue kick-off (Long.MIN_VALUE for none)
 * @param koToMs       inclusive, on the catalogue kick-off (Long.MAX_VALUE for none)
 * @param competitions case-insensitive substrings of the catalogue competition, alternatives; empty for any
 * @param teams        case-insensitive substrings of the catalogue event name, alternatives; empty for any
 */
public record MarketFilter(Set<String> marketIds, long fromMs, long toMs, long koFromMs, long koToMs,
                           List<String> competitions, List<String> teams) {
    public MarketFilter {
        marketIds = Set.copyOf(marketIds);
        competitions = competitions.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        teams = teams.stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
    }

    /** The id and first-recorded-time filters only. */
    public MarketFilter(Set<String> marketIds, long fromMs, long toMs) {
        this(marketIds, fromMs, toMs, Long.MIN_VALUE, Long.MAX_VALUE, List.of(), List.of());
    }

    public static MarketFilter all() {
        return new MarketFilter(Set.of(), Long.MIN_VALUE, Long.MAX_VALUE);
    }

    public static MarketFilter ids(Set<String> ids) {
        return new MarketFilter(ids, Long.MIN_VALUE, Long.MAX_VALUE);
    }

    /** The id test, which needs no reading. */
    public boolean acceptsId(String marketId) {
        return marketIds.isEmpty() || marketIds.contains(marketId);
    }

    public boolean acceptsStart(long startMs) {
        return startMs >= fromMs && startMs < toMs;
    }

    /** A kick-off, competition or team filter is in use: they need the catalogue. */
    public boolean usesCatalogue() {
        return koFromMs != Long.MIN_VALUE || koToMs != Long.MAX_VALUE || !competitions.isEmpty() || !teams.isEmpty();
    }

    /** The kick-off, competition and team tests on a market's catalogue entry. */
    public boolean acceptsEntry(CatalogueEntry e) {
        if (e.kickoffMs() < koFromMs || e.kickoffMs() > koToMs) {
            return false;
        }
        if (!competitions.isEmpty() && !matches(e.competition(), competitions)) {
            return false;
        }
        return teams.isEmpty() || matches(e.eventName(), teams);
    }

    private static boolean matches(String text, List<String> alternatives) {
        if (text == null) {
            return false;
        }
        String t = text.toLowerCase(Locale.ROOT);
        return alternatives.stream().anyMatch(t::contains);
    }
}
