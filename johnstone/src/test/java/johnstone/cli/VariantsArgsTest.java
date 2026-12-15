package johnstone.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import johnstone.strategies.Variant;
import johnstone.strategy.Strategy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The {@code variants=FILE} rules of {@code run}: one labelled strategy a line, over the shared settings. */
class VariantsArgsTest {
    @TempDir
    Path dir;

    private static Args shared(String... kv) {
        String[] argv = new String[kv.length + 2];
        argv[0] = "run";
        argv[1] = "strategy=favourite-hold";
        System.arraycopy(kv, 0, argv, 2, kv.length);
        Args a = Args.parse(argv);
        a.required("strategy");
        return a;
    }

    @Test
    void eachLineIsALabelledStrategyOverTheSharedSettings() throws IOException {
        Path f = dir.resolve("v.txt");
        Files.writeString(f, "# the grid\n\nm60   mins_before=60 stake=3\nm10 mins_before=10\nplain\n");
        Args a = shared("stake=5");
        RunCommand.Variants v = RunCommand.variants("favourite-hold", a, RunCommand.readVariantLines(f));
        List<Strategy> s = v.strategies();
        assertEquals(List.of("favourite-hold@m60", "favourite-hold@m10", "favourite-hold@plain"),
                s.stream().map(Strategy::name).toList());
        assertTrue(s.stream().allMatch(x -> x instanceof Variant));
        a.rejectUnused(); // stake was read by the variants, so it counts as used
        // what each ran with is recorded in full: the shared settings, its own, and the defaults
        String m60 = v.settings().get("m60");
        assertTrue(m60.contains("stake=3") && m60.contains("mins_before=60"), m60);          // its own over the shared
        assertTrue(v.settings().get("m10").contains("stake=5"), v.settings().toString());    // the shared one
        assertTrue(v.settings().get("plain").contains("mins_before=30"), v.settings().toString()); // the default
        assertTrue(!m60.contains("strategy=") && !m60.contains("variants="), m60);           // not engine keys
    }

    /** Windows PowerShell 5 writes UTF-8 with a byte-order mark; the first line's comment must still read as one. */
    @Test
    void aByteOrderMarkDoesNotHideAFirstLineComment() throws IOException {
        Path f = dir.resolve("bom.txt");
        Files.write(f, (BOM + "# grid\r\nm0 mins_before=0\r\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("m0 mins_before=0"), RunCommand.readVariantLines(f));
    }

    /** Only a leading mark is a byte-order mark; elsewhere the character is left for the checks to judge. */
    @Test
    void onlyALeadingByteOrderMarkIsDropped() throws IOException {
        Path f = dir.resolve("mid.txt");
        Files.write(f, ("a mins_before=0\nb" + BOM + " stake=1\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(List.of("a mins_before=0", "b" + BOM + " stake=1"), RunCommand.readVariantLines(f));
    }

    /** U+FEFF, the byte-order mark, built from its code point so no invisible character sits in the source. */
    private static final String BOM = Character.toString(0xFEFF);

    @Test
    void aSharedSettingNoVariantReadsIsStillAnError() {
        Args a = shared("stake=5", "no_such_knob=1");
        RunCommand.variants("favourite-hold", a, List.of("a mins_before=10"));
        Args.UsageException e = assertThrows(Args.UsageException.class, a::rejectUnused);
        assertTrue(e.getMessage().contains("no_such_knob"), e.getMessage());
    }

    @Test
    void aVariantMayNotChangeTheEngine() {
        Args.UsageException e = assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(), List.of("a fill_preset=harsh")));
        assertTrue(e.getMessage().contains("fill_preset") && e.getMessage().contains("same for every variant"),
                e.getMessage());
    }

    @Test
    void labelsAreUniqueAndKeysAreChecked() {
        assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(),
                        List.of("a mins_before=10", "a mins_before=20")));
        Args.UsageException typo = assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(), List.of("a mins_befor=1")));
        assertTrue(typo.getMessage().contains("mins_befor"), typo.getMessage());
        assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(), List.of("a mins_before")));
        assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(), List.of("bad@label mins_before=1")));
        assertThrows(Args.UsageException.class, () -> RunCommand.variants("favourite-hold", shared(), List.of()));
    }

    @Test
    void aVariantsBadValueIsAUsageError() {
        Args.UsageException e = assertThrows(Args.UsageException.class,
                () -> RunCommand.variants("favourite-hold", shared(), List.of("a mins_before=-1")));
        assertTrue(e.getMessage().contains("favourite-hold"), e.getMessage());
    }
}
