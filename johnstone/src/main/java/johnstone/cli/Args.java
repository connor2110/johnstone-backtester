package johnstone.cli;

import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** {@code <command> key=value ...}. Every key must be used by the command, so a typo fails loudly. */
public final class Args {
    private final String command;
    private final Map<String, String> values;
    private final Set<String> used = new TreeSet<>();
    /** Defaults applied for keys that were asked for and not given. */
    private final Map<String, String> defaults = new TreeMap<>();

    private Args(String command, Map<String, String> values) {
        this.command = command;
        this.values = values;
    }

    public static Args parse(String[] argv) {
        if (argv.length == 0) {
            throw new UsageException("no command given");
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 1; i < argv.length; i++) {
            String a = argv[i];
            int eq = a.indexOf('=');
            if (eq <= 0) {
                throw new UsageException("expected key=value, got '" + a + "'");
            }
            if (values.put(a.substring(0, eq), a.substring(eq + 1)) != null) {
                throw new UsageException("'" + a.substring(0, eq) + "' given twice");
            }
        }
        return new Args(argv[0], values);
    }

    public String command() {
        return command;
    }

    /** The value given, or {@code fallback} (recorded as the key's default unless null). */
    public String string(String key, String fallback) {
        used.add(key);
        if (!values.containsKey(key) && fallback != null) {
            defaults.put(key, fallback);
        }
        return values.getOrDefault(key, fallback);
    }

    public String required(String key) {
        String v = string(key, null);
        if (v == null || v.isEmpty()) {
            throw new UsageException("missing " + key + "=...");
        }
        return v;
    }

    public Path path(String key) {
        return Path.of(required(key));
    }

    public long longValue(String key, long fallback) {
        String v = string(key, Long.toString(fallback));
        try {
            return Long.parseLong(v);
        } catch (NumberFormatException e) {
            throw new UsageException(key + " must be a whole number, got '" + v + "'");
        }
    }

    /** An ISO-8601 instant such as 2026-08-07T18:00:00Z, or a date (midnight UTC). */
    public long instantMs(String key) {
        return parseInstantMs(key, required(key));
    }

    public long instantMs(String key, long fallback) {
        String v = string(key, null);
        return v == null ? fallback : parseInstantMs(key, v);
    }

    private static long parseInstantMs(String key, String v) {
        try {
            return v.length() == 10 ? Instant.parse(v + "T00:00:00Z").toEpochMilli() : Instant.parse(v).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new UsageException(key + " must be an ISO-8601 instant, got '" + v + "'");
        }
    }

    /**
     * Every key the command asked for with its value after defaults were applied (a key asked
     * for with no default and not given is absent), in key order.
     */
    public Map<String, String> effective() {
        Map<String, String> m = new TreeMap<>(defaults);
        values.forEach((k, v) -> {
            if (used.contains(k)) {
                m.put(k, v);
            }
        });
        return m;
    }

    /** Whether the key was given on the command line. */
    public boolean has(String key) {
        return values.containsKey(key);
    }

    /**
     * A copy of these arguments with {@code overrides} on top (a variant's own settings over the
     * shared ones). It tracks its own use: see {@link #used()} and {@link #markUsed}.
     */
    public Args overlay(Map<String, String> overrides) {
        Map<String, String> merged = new LinkedHashMap<>(values);
        merged.putAll(overrides);
        return new Args(command, merged);
    }

    /** The keys asked for so far. */
    public Set<String> used() {
        return Set.copyOf(used);
    }

    /** Count these keys as asked for (a shared setting an overlay consumed). */
    public void markUsed(Iterable<String> keys) {
        keys.forEach(used::add);
    }

    /** Fails if any key was given that the command never asked for. */
    public void rejectUnused() {
        Set<String> unknown = new TreeSet<>(values.keySet());
        unknown.removeAll(used);
        if (!unknown.isEmpty()) {
            throw new UsageException("unknown argument(s) for " + command + ": " + String.join(", ", unknown));
        }
    }

    /** A bad command line: the message is printed with the usage text. */
    public static final class UsageException extends RuntimeException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        public UsageException(String message) {
            super(message);
        }
    }
}
