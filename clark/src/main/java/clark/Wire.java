package clark;

import java.nio.charset.StandardCharsets;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;

/**
 * What goes on the {@code market-changes} topic, written by the replayer (and, later, a live
 * publisher) and read by the runner. One message per item, in the order Johnstone's event loop
 * would handle them:
 *
 * <ul>
 *   <li>{@code kind=change}: a record of one market. Key: the market id; value: the record as
 *       gemmell writes it ({@code ChangeWriter}); header {@code t}: its event time in ms.
 *   <li>{@code kind=coverage}: the market's recording has a hole from {@code t}, or ended for good
 *       ({@code tapeEnd=true}). Value: empty.
 *   <li>{@code kind=end}: a replay is over (key {@link #END_KEY}); a live feed never sends one.
 * </ul>
 *
 * The message timestamp is the event time too, for tools; the runner reads {@code t}.
 */
public final class Wire {
    public static final String KIND = "kind";
    public static final String TIME = "t";
    public static final String TAPE_END = "tapeEnd";
    public static final String CHANGE = "change";
    public static final String COVERAGE = "coverage";
    public static final String END = "end";
    public static final String END_KEY = "~end";

    private Wire() {}

    public static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    /** A header's text, or null when it is missing. */
    public static String header(Headers headers, String key) {
        Header h = headers.lastHeader(key);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
