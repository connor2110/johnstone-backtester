# parity: an independent reference for johnstone

`parity.py` recomputes johnstone's settled results with nothing in common with the Java engine
but the rules of `docs/DESIGN.md`. It is Python 3.10+, standard library only, and deliberately
simple: one market at a time, dict ladders, integer pence and integer P&L in units of £0.0001,
no latency (compare with `latency_ms=0`).

It implements: reading recorded segments (truncated gzip, synthetic images, the clamped event
time, leading deltas, holes and tape ends, overlapping segments), taker fills that walk the book,
the eager own-consumption ledger, the in-play bet delay and orders lost in it, the submit-time
rejections, settlement from the recorded result, the unsettled rule, per-market commission at 2%
rounded half up, and the example strategy `favourite-hold` with its skip reasons. It does not
implement the queue model, the statistics or the split; those are checked by the unit tests.

    # CI: the committed fixed bets over the fixture tape, against the golden files
    python parity/parity.py --check

    # favourite-hold on a tape, compared with the engine's output (latency_ms=0)
    python parity/parity.py --favourite-hold --tape testdata/league \
        --compare out/markets.csv --compare-skipped out/skipped.csv

    # fixed bets on a tape, writing markets.csv, orders.csv and fills.csv
    python parity/parity.py --fixed-bets bets.csv --tape DIR --out DIR

`--compare` sorts the rows of both files and compares them cell by cell as text; it prints
`MATCH markets N` or the first differing row of each side and exits 1.

The golden files (`johnstone/src/test/resources/parity/expected_*.csv`) were written by this
script; `FixtureBetsTest` holds the engine to them.
