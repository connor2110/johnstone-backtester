package clark.replay;

import java.math.BigDecimal;
import java.time.Instant;
import johnstone.core.PriceLadder;
import johnstone.data.LevelChanges;
import johnstone.data.MarketChange;
import johnstone.data.MarketDef;
import johnstone.data.RunnerChange;
import johnstone.data.RunnerDef;

/**
 * Writes a parsed {@link MarketChange} back as one line of gemmell's raw stream,
 * {@code {"r":..,"pt":..,"img":..,"mc":{..}}}, such that Johnstone's {@code RecordParser} reads back
 * an equal record. A field is written only where the parser would not otherwise give it the same
 * value by default (a missing {@code betDelay} is -1, a missing {@code runners} list makes a
 * synthetic definition, and so on); prices are written from their tick and sizes from their pence,
 * as exact decimals. {@code ChangeWriterTest} holds the round trip on hand-made and recorded records.
 */
public final class ChangeWriter {
    private ChangeWriter() {}

    public static String write(MarketChange c) {
        StringBuilder b = new StringBuilder(256);
        b.append('{');
        if (c.recvMs() >= 0) {
            b.append("\"r\":").append(c.recvMs()).append(',');
        }
        b.append("\"pt\":").append(c.ptMs());
        b.append(",\"img\":").append(c.image());
        b.append(",\"mc\":{\"id\":");
        string(b, c.marketId());
        if (c.conflated()) {
            b.append(",\"con\":true");
        }
        if (c.definition() != null) {
            b.append(",\"marketDefinition\":");
            definition(b, c.definition());
        }
        if (!c.runners().isEmpty()) {
            b.append(",\"rc\":[");
            for (int i = 0; i < c.runners().size(); i++) {
                if (i > 0) {
                    b.append(',');
                }
                runner(b, c.runners().get(i));
            }
            b.append(']');
        }
        return b.append("}}").toString();
    }

    private static void definition(StringBuilder b, MarketDef d) {
        b.append("{\"status\":");
        string(b, d.status().name());
        b.append(",\"inPlay\":").append(d.inPlay());
        if (d.betDelaySec() != -1) {
            b.append(",\"betDelay\":").append(d.betDelaySec());
        }
        if (d.marketTimeMs() != -1) {
            b.append(",\"marketTime\":");
            string(b, Instant.ofEpochMilli(d.marketTimeMs()).toString());
        }
        optional(b, "marketType", d.marketType());
        optional(b, "bettingType", d.bettingType());
        if (d.numberOfWinners() != -1) {
            b.append(",\"numberOfWinners\":").append(d.numberOfWinners());
        }
        b.append(",\"bspMarket\":").append(d.bspMarket());
        optional(b, "eventId", d.eventId());
        optional(b, "eventName", d.eventName());
        if (d.version() != -1) {
            b.append(",\"version\":").append(d.version());
        }
        if (!d.classicLadder()) {
            b.append(",\"priceLadderDefinition\":{\"type\":\"NOT_CLASSIC\"}");
        }
        if (!d.synthetic()) { // no runners list at all is what makes a definition synthetic
            b.append(",\"runners\":[");
            for (int i = 0; i < d.runners().size(); i++) {
                RunnerDef r = d.runners().get(i);
                if (i > 0) {
                    b.append(',');
                }
                b.append("{\"id\":").append(r.selectionId());
                if (r.sortPriority() != -1) {
                    b.append(",\"sortPriority\":").append(r.sortPriority());
                }
                b.append(",\"status\":");
                string(b, r.status().name());
                optional(b, "name", r.name());
                b.append('}');
            }
            b.append(']');
        }
        b.append('}');
    }

    private static void runner(StringBuilder b, RunnerChange r) {
        b.append("{\"id\":").append(r.selectionId());
        levels(b, "atb", r.atb());
        levels(b, "atl", r.atl());
        levels(b, "trd", r.trd());
        if (r.ltpTick() >= 0) {
            b.append(",\"ltp\":").append(price(r.ltpTick()));
        }
        if (r.totalMatchedPence() >= 0) {
            b.append(",\"tv\":").append(pounds(r.totalMatchedPence()));
        }
        b.append('}');
    }

    private static void levels(StringBuilder b, String key, LevelChanges l) {
        if (l.isEmpty()) {
            return;
        }
        b.append(",\"").append(key).append("\":[");
        for (int i = 0; i < l.size(); i++) {
            if (i > 0) {
                b.append(',');
            }
            b.append('[').append(price(l.tick(i))).append(',').append(pounds(l.sizePence(i))).append(']');
        }
        b.append(']');
    }

    private static String price(int tick) {
        return BigDecimal.valueOf(PriceLadder.hundredths(tick), 2).stripTrailingZeros().toPlainString();
    }

    private static String pounds(long pence) {
        return BigDecimal.valueOf(pence, 2).toPlainString();
    }

    private static void optional(StringBuilder b, String key, String value) {
        if (value != null) {
            b.append(",\"").append(key).append("\":");
            string(b, value);
        }
    }

    /** A JSON string: quotes, backslashes and control characters escaped. */
    private static void string(StringBuilder b, String s) {
        b.append('"');
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            switch (ch) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (ch < 0x20) {
                        b.append(String.format("\\u%04x", (int) ch));
                    } else {
                        b.append(ch);
                    }
                }
            }
        }
        b.append('"');
    }
}
