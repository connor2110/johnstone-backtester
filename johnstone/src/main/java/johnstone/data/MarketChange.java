package johnstone.data;

import java.util.List;

/**
 * One recorded line: one element of an {@code mcm}'s {@code mc} array, with gemmell's receive
 * time and Betfair's publish time.
 *
 * @param ptMs       Betfair publish time (gemmell's clock on a synthetic image)
 * @param recvMs     gemmell's receive time, used only for coverage holes
 * @param image      a full image: the market's book is replaced
 * @param conflated  {@code con: true}, several changes batched into one
 * @param definition null when the record carries no definition
 */
public record MarketChange(String marketId, long ptMs, long recvMs, boolean image, boolean conflated,
                           MarketDef definition, List<RunnerChange> runners) {
    public MarketChange {
        runners = List.copyOf(runners);
    }

    public boolean syntheticImage() {
        return image && definition != null && definition.synthetic();
    }
}
