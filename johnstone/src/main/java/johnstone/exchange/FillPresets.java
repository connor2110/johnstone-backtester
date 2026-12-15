package johnstone.exchange;

import java.util.Locale;
import java.util.Map;

/** The three named fill models for sensitivity runs: NOTE (the defaults), HARSH and KIND (DESIGN.md 4.3). */
public final class FillPresets {
    private static final Map<String, QueueConfig> BY_NAME =
            Map.of("note", QueueConfig.note(), "harsh", QueueConfig.harsh(), "kind", QueueConfig.kind());

    private FillPresets() {}

    /** {@code note}, {@code harsh} or {@code kind}, any case. */
    public static QueueConfig byName(String name) {
        QueueConfig q = BY_NAME.get(name.trim().toLowerCase(Locale.ROOT));
        if (q == null) {
            throw new IllegalArgumentException("unknown fill preset '" + name + "' (note, harsh, kind)");
        }
        return q;
    }
}
