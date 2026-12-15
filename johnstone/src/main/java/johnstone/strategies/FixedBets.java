package johnstone.strategies;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import johnstone.core.Money;
import johnstone.core.PriceLadder;
import johnstone.core.Side;
import johnstone.core.Times;
import johnstone.market.MarketUpdate;
import johnstone.market.MarketView;
import johnstone.strategy.Context;
import johnstone.strategy.OrderRequest;
import johnstone.strategy.Persistence;
import johnstone.strategy.TimeInForce;
import johnstone.strategy.Timer;

/**
 * {@code strategy=fixed-bets bets=FILE}: submits the orders of a CSV at their times. Columns
 * {@code market_id,selection_id,side,time_utc,stake,limit_price,tif[,persistence]} after a header
 * row; persistence defaults to LAPSE. In {@code onStart} it sets one timer per row, in file order,
 * and submits a row's order when its timer fires, so rows with equal times are submitted in file
 * order. A row the tape never reaches is not submitted, and counted.
 */
public final class FixedBets implements CountedStrategy {
    /** One bet of the file. */
    public record Row(String marketId, long selectionId, Side side, long timeMs, long stakePence, int limitTick,
                      TimeInForce tif, Persistence persistence) {}

    /** A bad bets file or a row timed before the replay starts: a usage error. */
    public static final class BadBets extends IllegalArgumentException {
        @java.io.Serial
        private static final long serialVersionUID = 1L;

        public BadBets(String message) {
            super(message);
        }
    }

    private final List<Row> rows;
    private int submitted;

    public FixedBets(List<Row> rows) {
        this.rows = List.copyOf(rows);
    }

    public static FixedBets fromFile(Path csv) {
        return new FixedBets(read(csv));
    }

    public static List<Row> read(Path csv) {
        try {
            return parse(Files.readAllLines(csv, StandardCharsets.UTF_8), csv.toString());
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read " + csv, e);
        }
    }

    public static List<Row> parse(List<String> lines, String source) {
        List<Row> out = new ArrayList<>();
        boolean header = true;
        int n = 0;
        for (String raw : lines) {
            n++;
            String line = raw.strip();
            if (line.isEmpty()) {
                continue;
            }
            if (header) {
                header = false;
                if (!line.startsWith("market_id,")) {
                    throw new BadBets(source + ":" + n + ": expected a header row starting market_id,");
                }
                continue;
            }
            String[] f = line.split(",", -1);
            if (f.length != 7 && f.length != 8) {
                throw new BadBets(source + ":" + n + ": expected 7 or 8 columns, got " + f.length);
            }
            try {
                int tick = PriceLadder.tickOfText(f[5]);
                if (tick < 0) {
                    throw new IllegalArgumentException("limit price " + f[5] + " is not on the ladder");
                }
                out.add(new Row(f[0].trim(), Long.parseLong(f[1].trim()), Side.valueOf(upper(f[2])), Times.parse(f[3]),
                        Money.parsePence(f[4]), tick, TimeInForce.valueOf(upper(f[6])),
                        f.length == 8 && !f[7].isBlank() ? Persistence.valueOf(upper(f[7])) : Persistence.LAPSE));
            } catch (IllegalArgumentException e) {
                throw new BadBets(source + ":" + n + ": " + e.getMessage());
            }
        }
        return out;
    }

    private static String upper(String s) {
        return s.trim().toUpperCase(Locale.ROOT);
    }

    public List<Row> rows() {
        return rows;
    }

    @Override
    public String name() {
        return "fixed-bets";
    }

    @Override
    public void onStart(Context ctx) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.timeMs() < ctx.nowMs()) {
                throw new BadBets("bet " + (i + 1) + " at " + Times.iso(r.timeMs()) + " is before the replay starts ("
                        + Times.iso(ctx.nowMs()) + ")");
            }
            // no market on the timer: the queue orders a millisecond's events by market before sequence,
            // and rows with equal times must be submitted in file order whatever their markets
            ctx.scheduleAt(r.timeMs(), null, Integer.toString(i));
        }
    }

    @Override
    public void onMarketUpdate(Context ctx, MarketView m, MarketUpdate u) {}

    @Override
    public void onTimer(Context ctx, Timer t) {
        Row r = rows.get(Integer.parseInt(t.key()));
        ctx.submit(new OrderRequest(r.marketId(), r.selectionId(), r.side(), r.limitTick(), r.stakePence(), r.tif(),
                r.persistence(), null));
        submitted++;
    }

    /** {@code submitted}, {@code not_submitted}. */
    @Override
    public Map<String, Long> counts() {
        Map<String, Long> m = new LinkedHashMap<>();
        m.put("submitted", (long) submitted);
        m.put("not_submitted", (long) (rows.size() - submitted));
        return m;
    }
}
