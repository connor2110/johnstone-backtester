package johnstone.report;

import java.util.Locale;

/** The little JSON the reports need, written by hand: strings and fixed-decimal numbers. */
final class Json {
    private Json() {}

    static String string(String s) {
        if (s == null) {
            return "null";
        }
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                default -> {
                    if (c < 0x20) {
                        b.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        b.append(c);
                    }
                }
            }
        }
        return b.append('"').toString();
    }

    /** A number with {@code decimals} places, or null when it is NaN. */
    static String number(double x, int decimals) {
        if (Double.isNaN(x) || Double.isInfinite(x)) {
            return "null";
        }
        String s = String.format(Locale.ROOT, "%." + decimals + "f", x);
        return s.startsWith("-") && s.matches("-0\\.?0*") ? s.substring(1) : s;
    }
}
