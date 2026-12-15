package johnstone.core;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;

/** Unix-millisecond times as ISO-8601 UTC text with milliseconds, the form every report prints. */
public final class Times {
    private static final DateTimeFormatter ISO_MS =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private Times() {}

    /** 1786131068530 is "2026-08-07T19:51:08.530Z". */
    public static String iso(long ms) {
        return ISO_MS.format(Instant.ofEpochMilli(ms));
    }

    /** An ISO-8601 instant ("2026-08-07T19:10:00.000Z" or "...:00Z") to unix ms. */
    public static long parse(String text) {
        try {
            return Instant.parse(text.trim()).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("not an ISO-8601 instant: '" + text + "'", e);
        }
    }
}
