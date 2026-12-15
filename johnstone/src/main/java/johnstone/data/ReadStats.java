package johnstone.data;

/**
 * What a reader met in one segment.
 *
 * @param records         complete lines parsed into records
 * @param badLines        complete lines that were not valid records (skipped)
 * @param truncated       the gzip stream ended without its trailer (gemmell stopped mid-write)
 * @param partialLines    an unterminated last line of a truncated segment, dropped
 * @param offLadderLevels prices not on the classic ladder, dropped
 */
public record ReadStats(long records, long badLines, boolean truncated, long partialLines, long offLadderLevels) {
    public static final ReadStats ZERO = new ReadStats(0, 0, false, 0, 0);

    public ReadStats plus(ReadStats o) {
        return new ReadStats(records + o.records, badLines + o.badLines, truncated || o.truncated,
                partialLines + o.partialLines, offLadderLevels + o.offLadderLevels);
    }
}
