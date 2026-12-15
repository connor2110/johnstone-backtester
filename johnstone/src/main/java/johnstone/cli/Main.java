package johnstone.cli;

import java.io.IOException;
import java.io.PrintStream;
import java.io.UncheckedIOException;

/** {@code johnstone <command> key=value ...}. */
public final class Main {
    private static final String USAGE = """
            usage: <command> key=value ...
              tape-stats tape=DIR [bridge_gap_ms=10000]
                  read every segment and print the reading counts
              book-at tape=DIR market=ID at=INSTANT [depth=1] [bridge_gap_ms=10000]
                  replay one market up to a time and print its book, best `depth` levels a side
              depth tape=DIR out=FILE [before_s=4500,4470,600] [stakes=2,10,20,50,100,200] [bridge_gap_ms=10000]
                  every runner's book at fixed times before kick-off, and the cost of a taker walking it
              run strategy=NAME tape=DIR [source=gemmell|bf-basic] [catalogue=FILE] [strategy parameters]
                  [out=DIR] [market=ID,ID] [from=DATE] [to=DATE] [ko_from=DATE] [ko_to=DATE]
                  [competition=TEXT,TEXT] [team=TEXT,TEXT] [bridge_gap_ms=10000] [latency_ms=200]
                  [in_play_delay_default=5] [commission_bps=200] [min_stake=1.00] [gap_policy=cancel|keep_no_credit]
                  [unsettled_policy=settle_if_flat|leave_unsettled] [fill_preset=note|harsh|kind]
                  [back_slip_ticks=1] [lay_slip_ticks=1] [results=FILE] [split=half | holdout_from=YYYY-MM-DD]
                  [bootstrap=2000] [variants=FILE]
                  replay a source through the event loop and the simulated exchange; out= writes the
                  reports (orders, fills, markets, trades, daily, skipped, coverage, summary, config);
                  variants= runs several settings in one pass: a line `label key=value ...` each, over
                  the shared settings, reported as <strategy>@<label> (engine settings stay shared)
              optimise strategy=NAME tape=DIR variants=FILE [folds=4] [select=roi_low|roi|net] [min_markets=10]
                  [the settings of run]
                  run the variants in one pass, then walk forward: each fold picks a variant by `select` on
                  every day before it and is scored on its own days only; the folds' test days stitched
                  together are the honest figure (optimise.txt, optimise.csv beside run's reports)
                  strategies: count; fixed-bets bets=FILE; favourite-hold [stake=2] [mins_before=30];
                  and any a StrategyFactory on the classpath adds
            """;

    private Main() {}

    public static void main(String[] argv) {
        System.exit(run(argv, System.out, System.err));
    }

    static int run(String[] argv, PrintStream out, PrintStream err) {
        try {
            Args args = Args.parse(argv);
            switch (args.command()) {
                case "tape-stats" -> TapeStatsCommand.run(args, out);
                case "book-at" -> BookAtCommand.run(args, out);
                case "depth" -> DepthCommand.run(args, out);
                case "run" -> RunCommand.run(args, out);
                case "optimise" -> RunCommand.optimise(args, out);
                default -> throw new Args.UsageException("unknown command '" + args.command() + "'");
            }
            out.flush();
            return 0;
        } catch (Args.UsageException e) {
            err.println(e.getMessage());
            err.print(USAGE);
            return 2;
        } catch (UncheckedIOException e) {
            // the commands wrap every IOException (an unreadable file, a full disk): one line, no stack trace
            IOException cause = e.getCause();
            String what = e.getMessage();
            String why = cause.toString();
            err.println("error: " + (what == null || what.equals(why) ? why : what + ": " + why));
            return 1;
        }
    }
}
