package johnstone.data;

import java.util.ArrayList;
import java.util.List;

/**
 * What a source carries (DESIGN.md 4.8). A strategy says what it needs with
 * {@code Strategy.requires()}; the loop refuses to start a strategy the source does not cover.
 *
 * @param fullDepth    full-depth ladders (atb / atl): takers walk the book, orders can rest
 * @param tradeTape    the traded ladder, so prints can be inferred
 * @param marketStatus status, in-play and bet delay from market definitions
 * @param settlement   a recorded result
 */
public record DataCapabilities(boolean fullDepth, boolean tradeTape, boolean marketStatus, boolean settlement) {
    public static final DataCapabilities NONE = new DataCapabilities(false, false, false, false);
    public static final DataCapabilities FULL = new DataCapabilities(true, true, true, true);

    /** Every flag {@code required} asks for is offered here. */
    public boolean covers(DataCapabilities required) {
        return missing(required).isEmpty();
    }

    /** The names of the flags {@code required} asks for that are not offered, in field order. */
    public List<String> missing(DataCapabilities required) {
        List<String> out = new ArrayList<>();
        if (required.fullDepth && !fullDepth) {
            out.add("fullDepth");
        }
        if (required.tradeTape && !tradeTape) {
            out.add("tradeTape");
        }
        if (required.marketStatus && !marketStatus) {
            out.add("marketStatus");
        }
        if (required.settlement && !settlement) {
            out.add("settlement");
        }
        return out;
    }
}
