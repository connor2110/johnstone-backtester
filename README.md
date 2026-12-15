# johnstone-backtester

An event-driven backtester for Betfair Exchange football markets, and a shadow runner that
runs the same strategies on a live-shaped Kafka feed.

- **johnstone** replays a recorded full-depth price stream (every ladder level, the traded
  tape, market status) and runs strategies against a simulated exchange that fills their
  orders from that recorded book: takers walk the book, resting orders queue, bets are
  delayed in-play and lost at suspensions, and every recording hole is accounted for. It
  writes the orders, fills, per-market results and statistics, byte for byte the same on
  every run.
- **clark** publishes a recorded tape to Kafka exactly as johnstone replays it, and runs a
  johnstone strategy on that topic, one message at a time, publishing the orders it *would*
  place. It never places a bet. Its parity test proves it trades exactly as the batch
  backtest does on the same tape.

Java 21. johnstone has two runtime dependencies (Jackson's streaming parser, and
commons-compress for bzip2) and no framework; clark is a small Spring Boot application.
Nothing here talks to Betfair.

There is no real market data in this repository. The tapes under `testdata/` are synthetic,
written by `tools/tapegen.py` (below), with made-up markets, teams and prices.

## The pieces

```
recorded tape (*.jsonl.gz)  --->  johnstone: event loop + simulated exchange  --->  reports
        |                                   ^
        |  clark replay                     |  the same strategies, the same exchange
        v                                   |
   Kafka topic  ---------->  clark runner (ShadowLoop)  --->  orders-shadow topic
```

**The event loop.** One thread, one priority queue ordered by (time, rank, market,
sequence). Tape records, coverage losses, order arrivals, cancels and timers are events.
Markets open lazily, when the clock reaches them, so a long tape of many markets is read
with a bounded number of files open. Order events reach a strategy after the callback of
the event that caused them, in a fixed order, so every run is reproducible.

**The data rules.** A real recording is messier than the exchange's documentation: segments
cut mid-write with no gzip trailer, the recorder's own synthetic images, publish times that
step backwards, gaps between recording sessions, a traded ladder that counts every pound
twice. `docs/DESIGN.md` section 2.2 lists thirteen such quirks and the rule for each. The
important one for honesty: a gap between segments is a **coverage hole**. Pending orders are
lost in it, resting orders are cancelled (or kept with no credit, by choice), and nothing can
trade against a book that is no longer being recorded.

**The look-ahead guard.** The pipeline is pull-based and a market's result is hidden until it
closes. A property test (`PrefixInvarianceTest`) checks that a run over a tape truncated at
any time *T* sees exactly what the full run saw up to *T*, with a seeded random strategy that
trades, so the order and fill log is covered too.

**Money.** Integer pence, and integer units of £0.0001 for P&L; no floating point in the money
path. Commission is per market, on net winnings, as the exchange charges it.

## How the fill model works

The simulated exchange fills only from the recorded book, and when unsure it takes the
reading that does not flatter the strategy. In order of an order's life:

1. **Submit.** Rejected at once if the market is not open to strategies, not OPEN, in a
   recording hole, or the stake is below the minimum.
2. **Delay.** The order reaches the exchange after the latency (200 ms by default) plus, in
   play, the market's bet delay. If the market is suspended or closed, or the recording
   drops, while it is on its way, it is **lost in the delay**, even if the market reopens
   before it would have arrived.
3. **Taker.** At arrival it walks the opposite side of the book level by level up to its
   limit, each slice at that level's price. FILL_OR_KILL is all or nothing; FILL_AND_KILL
   cancels the rest; GTC rests the rest.
4. **Own consumption.** A strategy cannot take the same pound twice. What it took from a
   level is remembered and cleared only by the tape itself: when a later record shows the
   level smaller, or gone, that is what is left.
5. **Resting.** A resting order joins the back of the queue at its price. Its queue ahead
   falls only when the tape prints at its price (half the printed volume: the tape counts
   both stakes). A print through its price, or the other side of the book crossing it,
   fills it at its own price. One strategy's orders at one price fill first come, first
   served. Three presets bracket the uncertainty: `note` (the default), `harsh` (a quarter of
   the printed volume, no crossing fills) and `kind` (the queue ahead can never exceed what
   the level now shows). Run a result under all three.
6. **The off and suspensions.** Resting orders lapse at the turn in-play unless they
   persist; an in-play suspension cancels all of them, as the exchange does.
7. **Settlement** from the recorded result; a market whose tape ends first is UNSETTLED and
   left out of every statistic, unless the position is flat or a result is supplied.

The full rules, with worked cases, are in `docs/DESIGN.md` section 4. What the model does
not do: recorded orders never react to ours, the virtual (cross-matched) prices a website
shows are not in the book, and a source with no book (Betfair's historical BASIC files) fills
at the last traded price, however old.

## Run it

Java 21 is needed (`JAVA_HOME`, or on the `PATH`); the Gradle wrapper fetches Gradle.

    ./gradlew build                        # both projects: compile, unit and property tests
    ./gradlew :johnstone:installDist       # the command line, in johnstone/build/install/johnstone

Tape statistics, and the book of a market at a moment:

    J=johnstone/build/install/johnstone/bin/johnstone
    $J tape-stats tape=testdata/league
    $J book-at tape=testdata/league market=9.000000101 at=2030-03-08T12:00:00Z depth=3

The example strategy, `favourite-hold`, backs the favourite 30 minutes before kick-off and
holds the bet to the result. It is a toy, there to show the moving parts:

    $J run strategy=favourite-hold tape=testdata/league catalogue=testdata/league/catalogue.csv \
        stake=2 mins_before=30 out=out/example

It prints the replay's counts and the strategy's own:

    markets=16
    tape_events=22435
    ...
    coverage_lost=23
    tape_ends=16
    favourite-hold.bets=14
    favourite-hold.skip_not_covered=1
    favourite-hold.skip_opened_late=1
    ...
    markets_settled=13
    markets_unsettled=1
    total_net=-10.5700

Fourteen bets: one market is skipped because a recording hole covers the entry time, one
because its recording starts after it, and one bet's market is unsettled because its tape
ends before the result. `summary.txt` then reads, in part:

    strategy favourite-hold   split half   cut 2030-03-10T12:30:00.000Z
            markets  bets   total_net      stake  commiss.  avg_stake roi_per_stake roi_per_trade  hit_rate     t_stat ...
    ALL          13    13    -10.5700      26.00      0.15       2.00     -0.406538     -0.406538  0.307692  -1.550053 ...
    FIRST         7     7    -10.9400      14.00      0.02       2.00     -0.781429     -0.781429  0.142857  -3.575163 ...
    SECOND        6     6      0.3700      12.00      0.13       2.00      0.030833      0.030833  0.500000   0.065773 ...

The figures mean nothing: sixteen made-up matches. They show the shape of a report.

`out/example` then holds `orders.csv`, `fills.csv`, `markets.csv`, `trades.csv`,
`daily.csv`, `coverage.csv` (every recording hole), `skipped.csv` (why each market is in no
statistic), `summary.txt` and `summary.json` (statistics for all markets and for two halves
split by kick-off, with a bootstrap interval that resamples days), and `config.json` (every
setting). `run` with no arguments prints every option.

Other things `run` does:

- `variants=FILE` runs several settings of one strategy in one pass of the tape, each
  reported as `<strategy>@<label>`.
- `optimise` runs the variants and walks forward: each fold picks a variant on the days
  before it and is scored only on its own days, so the stitched folds are an honest
  out-of-sample figure for "the best of the grid".
- `fill_preset=note|harsh|kind`, `latency_ms`, `gap_policy=cancel|keep_no_credit`,
  `commission_bps`, `split=half` or `holdout_from=DATE`, market, date, kick-off, competition
  and team filters, `results=FILE` for markets whose tape has no result.

## Writing a strategy

Implement `johnstone.strategy.Strategy`. The callbacks are `onMarketOpen`, `onMarketUpdate`
(every record, with the trade prints it carried), `onTimer`, `onCoverageLost`,
`onMarketClosed`, `onOrderUpdate` and `onEnd`; the `Context` gives the clock, timers, read-only
market views, `submit`, `cancel`, the strategy's open orders and position, and `skip` (a
reason for `skipped.csv`). `johnstone/src/main/java/johnstone/strategies/FavouriteHold.java`
is a complete example in about 150 lines.

To make it runnable by name, implement `johnstone.strategies.StrategyFactory` and list the
class in `META-INF/services/johnstone.strategies.StrategyFactory`. Any factory on the
classpath is found with `ServiceLoader`, so strategies can live in a separate module (a
private one, say) and plug into the same command line and the same shadow runner without a
change here.

## clark: the shadow runner

clark is what a strategy runs on before it is trusted with money. It publishes a tape to a
Kafka topic, message by message, in exactly the order johnstone's loop replays it (the same
per-market cursors, so the same quirks apply), and its runner consumes the topic into a
`ShadowLoop`: johnstone's own market state, simulated exchange and strategies, driven one
item at a time instead of from a file. Every new order and fill goes to `orders-shadow` as
JSON. At the end of a replay it writes a summary and checks itself against johnstone's batch
loop on the same markets.

The difference streaming makes is small and handled: a message the runner cannot read is
skipped and counted (a live feed must survive one), a failed send to the orders topic fails
the run rather than leaving a quiet gap, and the end of a replay is a message, not the end of
a file. The input is the only thing a live feed would change.

`ShadowParityTest` holds clark to the batch loop on the synthetic league tape: three
strategies at once (two seeded random traders that rest, cross, cancel and set timers, and the
example), 200 ms latency, under both gap policies. Orders, fills and per-market results are
equal. `KafkaWiringTest` runs the Kafka path with Kafka's mock producer and consumer, so
neither needs a broker and both run in CI.

To run it against a broker (a single-node Kafka on `127.0.0.1:9092`):

    ./gradlew :clark:bootJar               # clark/build/libs/clark.jar
    # the runner first: it waits on the topic as it would on a live feed
    java -jar clark/build/libs/clark.jar --clark.runner.args="strategy=favourite-hold stake=2" \
        --clark.runner.topic=mc-run1 --clark.runner.orders-topic=orders-run1 \
        --clark.runner.out=out/shadow-run1 --clark.runner.parity-tape=testdata/league
    # then the replay, in another shell
    java -jar clark/build/libs/clark.jar --clark.replay.tape=testdata/league --clark.replay.topic=mc-run1

`--clark.replay.pace=60` replays an hour of tape a minute instead of as fast as the broker
takes it. Use one partition per topic, so a replay stays in time order.

## How it is checked

- **Unit and property tests** (JUnit 5 and jqwik) for the parser, the cursors and their
  quirks, the market state, every exchange rule, the queue model, the presets' ordering, the
  statistics, the reports, and the look-ahead guard.
- **An independent reference.** `parity/parity.py` is standard-library Python written from the
  design document, sharing no code with the engine. It reproduces the fixed-bet golden files
  of the fixture tape, and CI runs the example strategy through both and compares
  `markets.csv` and `skipped.csv` row for row. It does not cover the queue model; the unit
  tests do.
- **Determinism.** Two runs write byte-identical files; the tests check it.

## The synthetic tapes

`tools/tapegen.py` (standard-library Python) writes both tapes deterministically, in the
recorded line format, with market ids from `9.000000001` and selection ids from `900101`:

- `testdata/fixture/`: two markets scripted around the twelve bets in
  `johnstone/src/test/resources/parity/bets.csv`. A walk of the book, a bet lost in the delay
  at a suspension and another at a recording hole, a FILL_OR_KILL that cannot fill, a level
  that empties and refills (own consumption), a market invisible until its first real
  definition, and one that ends on the recorder's synthetic CLOSED with no result. Four holes,
  truncated segments (one cut mid-line), synthetic images, a clamped publish time, a delta
  before a segment's first image.
- `testdata/league/`: sixteen made-up matches over four days, recorded from before kick-off
  to the result, with prices from a small Poisson goals model: kick-off and goal suspensions,
  holes, a bridged segment boundary, a late start, a kick-off that moves, and a market whose
  tape ends before its result. `catalogue.csv` names the teams.

CI checks that the committed tapes are exactly what the script writes
(`python tools/tapegen.py --check`).

## Layout

```
johnstone/                   the engine (Gradle project)
  src/main/java/johnstone/
    core       sides, the price ladder (ticks 0..349), money helpers
    data       segment and record parsing, per-market cursors, the tape index, the catalogue, BASIC files
    market     market state, ladders, trade prints, read-only views
    engine     event queue, clock, loop, timers, coverage, market filter
    exchange   orders, taker matching, the queue model, the LTP model, settlement, commission
    strategy   the Strategy and Context interfaces, order requests
    strategies the registry and StrategyFactory, count and fixed-bets (tools), favourite-hold (the example)
    report     ledger, statistics, the split, the bootstrap, walk-forward selection, the report writers
    cli        the command line (tape-stats, book-at, depth, run, optimise)
  src/testFixtures/          hand-made tapes and test strategies, shared with clark's tests
  src/jmh/                   replay throughput benchmark (./gradlew :johnstone:jmh)
clark/                       the shadow runner (Spring Boot, Kafka)
  src/main/java/clark/
    replay     the cursor merge, the publisher, the record writer
    runner     ShadowLoop, ShadowRunner, the ledger diff
parity/                      the independent Python reference
tools/tapegen.py             the synthetic tape generator
testdata/                    the synthetic tapes
docs/DESIGN.md               the rules: data quirks, the loop, the exchange, reports
```

## Licence

MIT. See `LICENSE`.
