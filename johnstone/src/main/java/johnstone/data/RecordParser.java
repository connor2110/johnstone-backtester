package johnstone.data;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import johnstone.core.Money;
import johnstone.core.PriceLadder;

/**
 * Parses one line of gemmell's raw stream, {@code {"r":..,"pt":..,"img":..,"mc":{..}}}, with
 * Jackson's streaming parser: no tree, no reflection. Unknown keys are skipped. Runner total
 * matched is accepted as {@code tv} or {@code tV} (gemmell's synthetic images, quirk 2).
 * Off-ladder prices are dropped and counted.
 *
 * <p>Not thread-safe: one parser per reader.
 */
public final class RecordParser {
    private static final JsonFactory FACTORY = JsonFactory.builder()
            .enable(StreamReadFeature.USE_FAST_DOUBLE_PARSER)
            .build();

    private int[] tickBuf = new int[64];
    private long[] sizeBuf = new long[64];
    private long offLadderLevels;

    /** Prices dropped so far because they are not on the classic ladder. */
    public long offLadderLevels() {
        return offLadderLevels;
    }

    public MarketChange parse(byte[] line, int offset, int length) {
        try (JsonParser p = FACTORY.createParser(line, offset, length)) {
            return record(p);
        } catch (IOException | RuntimeException e) {
            if (e instanceof MalformedRecordException m) {
                throw m;
            }
            throw new MalformedRecordException("unreadable record: " + e.getMessage(), e);
        }
    }

    /**
     * One line of Betfair's historical files: a whole {@code mcm} message,
     * {@code {"op":"mcm","clk":..,"pt":..,"mc":[{..},..]}} (DESIGN.md 2.5). One change per element of
     * {@code mc} whose id is {@code marketId} (every element when it is null), with
     * {@code ptMs = recvMs = pt}, not an image (the reader marks a file's first), and of each runner
     * change only {@code id} and {@code ltp}.
     */
    public List<MarketChange> parseMcm(byte[] line, int offset, int length, String marketId) {
        try (JsonParser p = FACTORY.createParser(line, offset, length)) {
            expect(p.nextToken(), JsonToken.START_OBJECT);
            long pt = -1;
            List<Mc> elements = List.of();
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                p.nextToken();
                switch (key) {
                    case "pt" -> pt = p.getLongValue();
                    case "mc" -> elements = mcArray(p);
                    default -> p.skipChildren();
                }
            }
            if (pt < 0) {
                throw new MalformedRecordException("mcm has no pt");
            }
            List<MarketChange> out = new ArrayList<>(1);
            for (Mc mc : elements) {
                if (mc.id == null) {
                    throw new MalformedRecordException("mc element has no market id");
                }
                if (marketId != null && !marketId.equals(mc.id)) {
                    continue;
                }
                List<RunnerChange> ltpOnly = new ArrayList<>(mc.runners.size());
                for (RunnerChange rc : mc.runners) {
                    ltpOnly.add(new RunnerChange(rc.selectionId(), LevelChanges.EMPTY, LevelChanges.EMPTY,
                            LevelChanges.EMPTY, rc.ltpTick(), -1));
                }
                out.add(new MarketChange(mc.id, pt, pt, false, mc.con, mc.def, ltpOnly));
            }
            return out;
        } catch (IOException | RuntimeException e) {
            if (e instanceof MalformedRecordException m) {
                throw m;
            }
            throw new MalformedRecordException("unreadable mcm: " + e.getMessage(), e);
        }
    }

    private List<Mc> mcArray(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_ARRAY);
        List<Mc> out = new ArrayList<>(1);
        while (p.nextToken() == JsonToken.START_OBJECT) {
            out.add(mc(p));
        }
        expect(p.currentToken(), JsonToken.END_ARRAY);
        return out;
    }

    private MarketChange record(JsonParser p) throws IOException {
        expect(p.nextToken(), JsonToken.START_OBJECT);
        long r = -1;
        long pt = -1;
        boolean img = false;
        Mc mc = null;
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            JsonToken t = p.nextToken();
            switch (key) {
                case "r" -> r = p.getLongValue();
                case "pt" -> pt = p.getLongValue();
                case "img" -> img = t == JsonToken.VALUE_TRUE;
                case "mc" -> mc = mc(p);
                default -> p.skipChildren();
            }
        }
        if (mc == null || mc.id == null) {
            throw new MalformedRecordException("record has no mc or no market id");
        }
        if (pt < 0) {
            throw new MalformedRecordException("record has no pt");
        }
        return new MarketChange(mc.id, pt, r, img || mc.img, mc.con, mc.def, mc.runners);
    }

    private static final class Mc {
        String id;
        boolean img;
        boolean con;
        MarketDef def;
        List<RunnerChange> runners = List.of();
    }

    private Mc mc(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_OBJECT);
        Mc mc = new Mc();
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            JsonToken t = p.nextToken();
            switch (key) {
                case "id" -> mc.id = p.getText();
                case "img" -> mc.img = t == JsonToken.VALUE_TRUE;
                case "con" -> mc.con = t == JsonToken.VALUE_TRUE;
                case "marketDefinition" -> mc.def = definition(p);
                case "rc" -> mc.runners = runnerChanges(p);
                default -> p.skipChildren();
            }
        }
        return mc;
    }

    private MarketDef definition(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_OBJECT);
        MarketStatus status = null;
        boolean inPlay = false;
        int betDelay = -1;
        long marketTime = -1;
        String marketType = null;
        String bettingType = null;
        int numberOfWinners = -1;
        boolean bspMarket = false;
        String eventId = null;
        String eventName = null;
        long version = -1;
        boolean classic = true;
        List<RunnerDef> runners = null;
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            JsonToken t = p.nextToken();
            switch (key) {
                case "status" -> status = enumValue(MarketStatus.class, p.getText());
                case "inPlay" -> inPlay = t == JsonToken.VALUE_TRUE;
                case "betDelay" -> betDelay = p.getIntValue();
                case "marketTime" -> marketTime = instantMs(p.getText());
                case "marketType" -> marketType = p.getText();
                case "bettingType" -> bettingType = p.getText();
                case "numberOfWinners" -> numberOfWinners = p.getIntValue();
                case "bspMarket" -> bspMarket = t == JsonToken.VALUE_TRUE;
                case "eventId" -> eventId = p.getText();
                case "eventName" -> eventName = p.getText();
                case "version" -> version = p.getLongValue();
                case "priceLadderDefinition" -> classic = classicLadder(p);
                case "runners" -> runners = runnerDefs(p);
                default -> p.skipChildren();
            }
        }
        if (status == null) {
            throw new MalformedRecordException("market definition has no status");
        }
        boolean synthetic = runners == null;
        return new MarketDef(synthetic, status, inPlay, betDelay, marketTime, marketType, bettingType,
                numberOfWinners, bspMarket, eventId, eventName, version, classic, synthetic ? List.of() : runners);
    }

    private static boolean classicLadder(JsonParser p) throws IOException {
        if (p.currentToken() != JsonToken.START_OBJECT) {
            p.skipChildren();
            return true;
        }
        boolean classic = true;
        while (p.nextToken() == JsonToken.FIELD_NAME) {
            String key = p.currentName();
            p.nextToken();
            if (key.equals("type")) {
                classic = "CLASSIC".equals(p.getText());
            } else {
                p.skipChildren();
            }
        }
        return classic;
    }

    private static List<RunnerDef> runnerDefs(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_ARRAY);
        List<RunnerDef> out = new ArrayList<>(4);
        while (p.nextToken() == JsonToken.START_OBJECT) {
            long id = -1;
            int sortPriority = -1;
            RunnerStatus status = RunnerStatus.ACTIVE;
            String name = null;
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                p.nextToken();
                switch (key) {
                    case "id" -> id = p.getLongValue();
                    case "sortPriority" -> sortPriority = p.getIntValue();
                    case "status" -> status = enumValue(RunnerStatus.class, p.getText());
                    case "name" -> name = p.getText();
                    default -> p.skipChildren();
                }
            }
            if (id < 0) {
                throw new MalformedRecordException("runner definition has no id");
            }
            out.add(new RunnerDef(id, sortPriority, status, name));
        }
        expect(p.currentToken(), JsonToken.END_ARRAY);
        return out;
    }

    private List<RunnerChange> runnerChanges(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_ARRAY);
        List<RunnerChange> out = new ArrayList<>(4);
        while (p.nextToken() == JsonToken.START_OBJECT) {
            long id = -1;
            LevelChanges atb = LevelChanges.EMPTY;
            LevelChanges atl = LevelChanges.EMPTY;
            LevelChanges trd = LevelChanges.EMPTY;
            int ltp = -1;
            long tv = -1;
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = p.currentName();
                p.nextToken();
                switch (key) {
                    case "id" -> id = p.getLongValue();
                    case "atb" -> atb = levels(p);
                    case "atl" -> atl = levels(p);
                    case "trd" -> trd = levels(p);
                    case "ltp" -> ltp = tick(p.getDoubleValue());
                    case "tv", "tV" -> tv = Money.pence(p.getDoubleValue());
                    default -> p.skipChildren();
                }
            }
            if (id < 0) {
                throw new MalformedRecordException("runner change has no id");
            }
            out.add(new RunnerChange(id, atb, atl, trd, ltp, tv));
        }
        expect(p.currentToken(), JsonToken.END_ARRAY);
        return out;
    }

    /** {@code [[price,size],...]}. */
    private LevelChanges levels(JsonParser p) throws IOException {
        expect(p.currentToken(), JsonToken.START_ARRAY);
        int n = 0;
        while (p.nextToken() == JsonToken.START_ARRAY) {
            p.nextToken();
            double price = p.getDoubleValue();
            p.nextToken();
            double size = p.getDoubleValue();
            expect(p.nextToken(), JsonToken.END_ARRAY);
            int tick = tick(price);
            if (tick < 0) {
                continue;
            }
            if (n == tickBuf.length) {
                tickBuf = Arrays.copyOf(tickBuf, n * 2);
                sizeBuf = Arrays.copyOf(sizeBuf, n * 2);
            }
            tickBuf[n] = tick;
            sizeBuf[n] = Money.pence(size);
            n++;
        }
        expect(p.currentToken(), JsonToken.END_ARRAY);
        if (n == 0) {
            return LevelChanges.EMPTY;
        }
        return new LevelChanges(Arrays.copyOf(tickBuf, n), Arrays.copyOf(sizeBuf, n));
    }

    private int tick(double price) {
        int t = PriceLadder.tickOf(price);
        if (t < 0) {
            offLadderLevels++;
        }
        return t;
    }

    private static long instantMs(String text) {
        try {
            return Instant.parse(text).toEpochMilli();
        } catch (DateTimeParseException e) {
            throw new MalformedRecordException("bad time: " + text, e);
        }
    }

    private static <E extends Enum<E>> E enumValue(Class<E> type, String text) {
        try {
            return Enum.valueOf(type, text);
        } catch (IllegalArgumentException e) {
            throw new MalformedRecordException("unknown " + type.getSimpleName() + ": " + text, e);
        }
    }

    private static void expect(JsonToken actual, JsonToken wanted) {
        if (actual != wanted) {
            throw new MalformedRecordException("expected " + wanted + " but found " + actual);
        }
    }
}
