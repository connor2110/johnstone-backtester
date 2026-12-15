package johnstone.data;

/**
 * One market's names, known before kick-off (DESIGN.md 2.4). Never a result.
 *
 * @param kickoffMs   the scheduled kick-off; used by the kick-off filter, never as the state's kick-off
 * @param competition null when unknown
 * @param homeId      the runner with sortPriority 1 (-1 if unknown); away 2, the draw 3
 */
public record CatalogueEntry(String marketId, long kickoffMs, String competition, String eventName, long homeId,
                             String homeName, long awayId, String awayName, long drawId) {}
