package johnstone.data;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Market names and scheduled kick-offs, known before kick-off (DESIGN.md 2.4, 3.5 guard 5). Read
 * from a {@code catalogue.csv} (one row per market; {@code testdata/league/catalogue.csv} is an example),
 * or built by a source that carries names itself.
 */
public final class Catalogue {
    public static final String HEADER =
            "market_id,kickoff_utc,competition,event_name,home_id,home_name,away_id,away_name,draw_id";
    public static final Catalogue EMPTY = new Catalogue(Map.of());

    private final Map<String, CatalogueEntry> entries;

    private Catalogue(Map<String, CatalogueEntry> entries) {
        this.entries = Map.copyOf(entries);
    }

    public static Catalogue of(Collection<CatalogueEntry> entries) {
        Map<String, CatalogueEntry> m = new TreeMap<>();
        for (CatalogueEntry e : entries) {
            m.put(e.marketId(), e);
        }
        return new Catalogue(m);
    }

    /**
     * Reads a catalogue CSV: the header above, then one row per market. Fields may be quoted
     * ({@code "a, b"}, with {@code ""} for a quote). Empty cells are unknown values.
     *
     * @throws IllegalArgumentException on a bad header, a malformed row or a repeated market id
     */
    public static Catalogue read(Path csv) {
        List<String> lines;
        try {
            lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + csv, e);
        }
        Map<String, CatalogueEntry> m = new TreeMap<>();
        boolean header = true;
        int n = 0;
        for (String raw : lines) {
            n++;
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isBlank()) {
                continue;
            }
            if (header) {
                header = false;
                if (!line.equals(HEADER)) {
                    throw new IllegalArgumentException(csv + ":" + n + ": expected the header " + HEADER);
                }
                continue;
            }
            List<String> f = split(line);
            if (f.size() != 9 || f.get(0).isBlank()) {
                throw new IllegalArgumentException(csv + ":" + n + ": expected 9 columns, got " + f.size());
            }
            try {
                CatalogueEntry e = new CatalogueEntry(f.get(0), f.get(1).isEmpty() ? -1 : Instant.parse(f.get(1))
                        .toEpochMilli(), blankNull(f.get(2)), blankNull(f.get(3)), id(f.get(4)), blankNull(f.get(5)),
                        id(f.get(6)), blankNull(f.get(7)), id(f.get(8)));
                if (m.put(e.marketId(), e) != null) {
                    throw new IllegalArgumentException("market " + e.marketId() + " given twice");
                }
            } catch (NumberFormatException | DateTimeParseException e) {
                throw new IllegalArgumentException(csv + ":" + n + ": " + e.getMessage(), e);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(csv + ":" + n + ": " + e.getMessage(), e);
            }
        }
        return new Catalogue(m);
    }

    private static String blankNull(String s) {
        return s.isEmpty() ? null : s;
    }

    private static long id(String s) {
        return s.isEmpty() ? -1 : Long.parseLong(s.trim());
    }

    /** One CSV line into fields; double quotes group, {@code ""} inside quotes is a quote. */
    static List<String> split(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"');
                        i++;
                    } else {
                        quoted = false;
                    }
                } else {
                    cur.append(c);
                }
            } else if (c == '"') {
                quoted = true;
            } else if (c == ',') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    /** The entry for a market, or null. */
    public CatalogueEntry get(String marketId) {
        return entries.get(marketId);
    }

    public boolean isEmpty() {
        return entries.isEmpty();
    }

    public int size() {
        return entries.size();
    }
}
