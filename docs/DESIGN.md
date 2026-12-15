# Johnstone: design

The rules the engine follows, numbered so the code can point at them (`DESIGN.md 4.3`).
Where real exchange behaviour is uncertain, the rule is the one that does not flatter the
strategy. Section numbers have gaps: sections 1, 6, 7 and 8 were project notes and are not
part of this document.

## 2. The data

### 2.1 Raw stream segments (the primary source)

**Files.** `<marketId>.<unixNanos, 19 digits zero-padded>-<seq>.jsonl.gz`. One file per
recording session of one market. `unixNanos` is the recorder's clock when the file was
opened; `seq` is a per-process counter. Sorting a market's file names sorts them in time.
Only `*.jsonl.gz` is read (and the same name ending `.jsonl`, uncompressed, which is how
hand-made test tapes are committed).

The recorder that writes these files is called gemmell in this code (`source=gemmell`). It is
not part of this repository; anything that writes the format below works.

**Lines.** gzip NDJSON, one record per line:

    {"r":<recvMs>,"pt":<publishMs>,"img":<bool>,"mc":{...one market's change...}}

- `r`: the recorder's receive time, unix ms, its own clock.
- `pt`: Betfair's publish time, unix ms, from the enclosing stream message.
- `img`: true if the message was a subscription image or the change carried `img: true`.
  Replay resets the market's book here.
- `mc`: one element of the stream message's `mc` array, as Betfair sent it. The envelope is
  gone: no `op`, no `clk`, no heartbeats.

**Runner changes** (`rc`, subscribed with all offers, traded ladder, traded volume, market
definition and last traded price):

| key | meaning |
|---|---|
| `id` | selection id |
| `atb` | available to back: `[[price,size],...]`, full depth, real orders only. These are resting LAY orders; best = highest price. A BACK takes them. |
| `atl` | available to lay: resting BACK orders; best = lowest price. A LAY takes them. |
| `trd` | traded volume per price, cumulative pounds at that price, double-counted (backer's stake plus layer's stake) |
| `ltp` | last traded price |
| `tv` | runner total matched (cumulative, double-counted); spelled `tV` in the recorder's own images (quirk 2) |

`mc` can also carry `tv` (market total matched) and `con: true` (conflated). Ladder deltas
are absolute per level: `[price,size]` replaces the size at that price, and size 0 deletes the
level. An image clears every runner first.

**Definitions.** `marketDefinition` carries `status` (OPEN, SUSPENDED, CLOSED), `inPlay`,
`betDelay`, `marketTime` (scheduled kick-off), `marketType`, `bettingType`,
`numberOfWinners`, `bspMarket`, `version`, `priceLadderDefinition` and `runners: [{id,
sortPriority, status}]` with status ACTIVE, WINNER, LOSER or REMOVED. Runner and event names
are not in the stream; they come from a catalogue (2.4).

### 2.2 Quirks the replay handles

1. **Truncated gzip.** A segment cut when the recorder stopped has no gzip trailer. Read to
   the last complete line, swallow the end of input, drop and count a partial last line.
   Never fail a market because one segment is short.
2. **Synthetic images.** When the recorder attaches to a market already streaming, it writes
   an image from its own book: `r == pt` (its clock), a `marketDefinition` of `status` and
   `inPlay` only (no runners, delay or kick-off), total matched spelled `tV`, no market `tv`.
   It is detected as a definition with no `runners` key. Apply it as an image for the book;
   for the definition, update only status and in-play and keep the rest from the last real
   definition, except that the bet delay becomes unknown (-1) if it turns the market in-play.
   A market that never gets a real definition is skipped (`NO_DEFINITION`). A synthetic image
   can say CLOSED with no result: that market is unsettled (4.7).
3. **Images mid-segment** are a resync: replace the book. Never infer trades from an image;
   rebase the traded ladder to it.
4. **Time does not always move forward.** `pt` can go backwards in file order (a real image
   straight after a synthetic one: two clocks). Apply records in file order; event time =
   max(pt, the market's previous event time). Count the clamps.
5. **`r` is not a latency measure** (the recorder's clock can be behind Betfair's). The engine
   clock is `pt`; `r` is used only for the coverage rule in quirk 7.
6. **A segment can start with a delta.** Drop non-image records until the segment's first
   image, and count them.
7. **Segment boundaries are coverage holes.** When a market's cursor finishes a segment and
   another follows, it emits a coverage loss at the last record's event time, unless the next
   file was opened within `bridge_gap_ms` (10 s) of the last record's `r`. Coverage resumes at
   the next segment's first image. After a market's last segment, coverage is lost for good:
   one more loss at the last record's event time (a tape end), so a market whose recording
   stopped is never tradable against its frozen last book. Stamping a loss at the last record
   is knowledge of the future by design; 3.5 says what that does to the prefix test.
8. **Overlapping segments.** Newest segment wins: before delivering a record from segment
   *i*, if segment *i+1*'s first record is at or before it, abandon the rest of *i*.
9. **Traded volume is doubled, cumulative, and occasionally wrong-way.** One backer's pound
   shows as two on the tape: halve it. A print is a positive growth of a price's cumulative on
   a non-image record. A negative delta rebases (no print); a level set to 0 is deleted (no
   print; Betfair clears the traded ladder at settlement).
10. **The aggressor is inferred, not always knowable.** Against the book before the record: a
    print at or below the best `atb` price is a backer taking it; at or above the best `atl`, a
    layer; strictly inside the spread, or with a side empty, unknown.
11. **Prices are on the classic ladder** (350 ticks). An off-ladder price is dropped and
    counted; a market whose ladder type is not CLASSIC is skipped.
12. **The book is real orders only**, without the cross-matched virtual prices a website
    shows, so it is a little thinner. That errs the safe way; virtual prices are not
    synthesised.
13. **`marketTime` can change** (postponements), and historical files rewrite it to the actual
    start once in-play. Kick-off is the `marketTime` of the latest real pre-match definition;
    with none yet (a market recorded from mid-match), the latest real definition's. It can
    move while pre-match and is frozen once the market has been seen pre-match and then
    in-play. A strategy that sets a timer from the kick-off re-checks it when the timer fires.

### 2.4 Catalogue

`catalogue=FILE` names the markets: a CSV with the header
`market_id,kickoff_utc,competition,event_name,home_id,home_name,away_id,away_name,draw_id`.
It holds only what is known before kick-off (never a result), and feeds the views'
`eventName`, `competition` and runner names, and the `ko_from`, `ko_to`, `competition` and
`team` filters. `testdata/league/catalogue.csv` is an example.

### 2.5 Betfair's historical BASIC files

`source=bf-basic` reads Betfair's historical BASIC files: bzip2 NDJSON of whole stream
messages (`{"op":"mcm","pt":..,"mc":[..]}`), one file per market, names in the definitions,
and of each runner change only the last traded price. There is no book, so a strategy that
needs one is refused, and fills use the LTP model (4.8). Event time is clamped as in quirk 4.
No such file is committed here; the tests make their own.

## 3. Architecture

    johnstone.core       Side, the price ladder, money helpers
    johnstone.data       segment and record parsing, per-market cursors, the tape index, the catalogue, other sources
    johnstone.market     market state, ladders, trade prints, read-only views
    johnstone.engine     event queue, clock, loop, timers, coverage, market filter
    johnstone.exchange   orders, the taker matcher, the queue model, the LTP model, settlement, commission
    johnstone.strategy   the Strategy and Context interfaces, order requests
    johnstone.strategies the registry, the tools (count, fixed-bets) and the example (favourite-hold)
    johnstone.report     ledger, statistics, the split, the report writers
    johnstone.cli        the command line

### 3.1 Units (no floating point in the money path)

- Time: `long` unix milliseconds, UTC.
- Price: `int` tick 0..349 on the classic ladder (1.01-2 by 0.01, 2-3 by 0.02, 3-4 by 0.05,
  4-6 by 0.1, 6-10 by 0.2, 10-20 by 0.5, 20-30 by 1, 30-50 by 2, 50-100 by 5, 100-1000 by 10).
- Size and stake: `long` pence. A stake is always the backer's stake, for lays too.
- P&L: `long` in units of £0.0001 ("E4"): pence x hundredths is exactly E4, so a back's profit
  is `stakePence * (hundredths - 100)` with no rounding. Commission is rounded once, per
  market, to the penny.
- Doubles appear only in parsing and in report statistics.

### 3.2 The loop

One thread, one priority queue ordered by (time, rank, market, sequence), one clock. Tape
records, coverage losses, order arrivals, cancel arrivals and timers are events.

- **Rank** breaks ties within a millisecond: tape 0, coverage 1, order arrival 2, cancel 3,
  timer 4. An order arriving at *t* sees every record stamped *t*. An event enqueued at the
  current millisecond with a lower rank than the one being handled is simply taken next.
- **Order events are delivered after the event's own callback**, by order id and, within one
  order, in the order raised.
- **Markets open lazily**, when the clock reaches their first record, so open files are
  bounded by the markets recorded at once.
- **The replay ends with the tape.** Events stamped after the last record are dropped and
  counted (`events_dropped`).
- Nothing depends on hash order or the wall clock: two runs write byte-identical files.

### 3.3 Market state

Per market: status, in-play, bet delay, kick-off, covered, last update. Per runner: two
ladders (`long[350]` plus a cached best tick), the cumulative traded ladder, last traded
price, total matched, status, sort priority. Strategies see it only through read-only views.

- A market **opens to strategies** when its first real definition is applied. Records before
  that are applied but invisible: no callback, `Context.market(id)` is an empty view, and an
  order is rejected `UNKNOWN_MARKET`.
- **Supported markets** are judged on the first real definition: not CLASSIC, not ODDS, or
  more than one winner, and the market is skipped with that reason.
- **Covered** means an image has been applied and no coverage loss since.
- The result (`winner()`, runner statuses) appears only when a CLOSED real definition has
  been applied.

### 3.4 Strategy interface

`johnstone.strategy.Strategy` has callbacks for the start, a market opening, every record
(`onMarketUpdate`), timers, coverage loss, a market closing with a result, order events and
the end. `Context` gives the clock, timers, market views, `submit`, `cancel`, open orders, the
position, and `skip` / `exclude` (a reason for `skipped.csv`). Each strategy is its own
account: its own orders, positions, own-consumption ledger and commission. Strategies never
see each other. `requires()` names what the source must carry; a strategy the source cannot
serve is refused before the run starts.

### 3.5 Look-ahead guard

A strategy only sees events at or before now. By construction: the pipeline is pull-based,
the result is hidden until CLOSED, views are live windows valid only during a callback,
`scheduleAt` rejects the past, and the catalogue holds nothing known after kick-off. And by
test: **prefix invariance** (`PrefixInvarianceTest`). For a cut time *T*, a run over the tape
truncated at *T* must see what the full run saw. Two rules stamp knowledge of the future on
purpose (a hole's loss at the last record before it; a truncated tape's artificial end), and
the comparison steps round them exactly: let *E* be the first entry in the truncated log for
an artificial end; the truncated log before *E* equals the full log's first *E* entries, and
every full-log entry stamped before the earliest artificial end lies before *E*. A seeded
random strategy that sets timers and submits and cancels orders makes the log depend on
everything it was shown. Stamping a loss one record early, or showing `winner()` before
CLOSED, makes the property fail.

## 4. Simulated exchange

### 4.1 Sides and the book

- BACK stake S at price P: +S x (P - 1) if the runner wins, -S otherwise. LAY: +S if it loses,
  -S x (P - 1) if it wins.
- A BACK taker consumes `atb` from the highest price down to its limit; a LAY consumes `atl`
  from the lowest up. Each slice fills at its level's own price.
- An unmatched BACK at P rests in `atl` at P; a LAY in `atb`.
- Our orders never change the recorded book and nobody reacts to them.
- **Own consumption.** So a strategy cannot take the same pound twice, it keeps, per market,
  `consumed[runner][side][tick]`: what its own taker and crossing fills took from that recorded
  level. Available = recorded - consumed. The ledger is kept **eagerly**, from each record: a
  delta naming a level sets `consumed = min(consumed, size)` (so a level that empties resets
  it); an image caps every level against the book it leaves. A lazy clamp at match time would
  charge old consumption against new orders on a level that emptied and refilled
  (case G below).

### 4.2 Order life cycle

`submit` at *t* never touches the book. The order is PENDING until it arrives at
`t + latency + 1000 x delay`, the delay fixed at submit: 0 pre-match, the market's bet delay
in-play, `in_play_delay_default` (5) if that is unknown. Latency defaults to 200 ms.

**Rejected at submit** (first failing test): `UNKNOWN_MARKET`, `UNKNOWN_RUNNER`,
`MARKET_NOT_OPEN`, `NOT_COVERED`, `BELOW_MIN_STAKE`, `BAD_PRICE`, `UNSUPPORTED` (a resting
order on a source with no book).

**While PENDING** it is LOST_IN_DELAY the moment its market gets a SUSPENDED or CLOSED
definition, or a coverage loss, even if the market reopens before the arrival.

**At arrival**: match as a taker up to the limit. FILL_OR_KILL is all or nothing
(`FOK_UNFILLED`); FILL_AND_KILL takes what is there and cancels the rest (`FAK_REMAINDER`);
GTC takes what is there and rests the remainder (4.3). `cancel` arrives after the latency
(no bet delay) and cancels what is still PENDING or RESTING then.

**Status rules**, when a record carries a definition: SUSPENDED or CLOSED loses PENDING
orders; the turn in-play (or an OPEN to SUSPENDED pre-match, taken as the kick-off) lapses
resting LAPSE orders (`TURN_IN_PLAY`), PERSIST orders keep their place; an in-play suspension
cancels all resting orders (`IN_PLAY_SUSPEND`); CLOSED cancels everything still open.

**Coverage loss**: PENDING orders are lost. Resting orders go by `gap_policy`: `cancel`
(default) cancels them then (`COVERAGE_LOST`); `keep_no_credit` keeps them, credits nothing
in the hole, and re-queues them behind whatever is at their price when coverage resumes.

**Nothing matches unless the market is OPEN and covered.**

### 4.3 Resting orders: the queue model

A resting order has a price P, a remaining size and `queueAhead`. Its own ladder is `atl` for
a BACK and `atb` for a LAY.

**On resting**, `queueAhead` = the recorded size at P on its own ladder (0 if none), but never
less than the longest `queueAhead` of the same strategy's orders already resting at P on that
runner and side, so one strategy's orders at one price fill first come, first served.

**On each non-image record for the runner**, in order:

1. *Prints, judged against the book before the record.* A print at tick p with tape volume v
   is eligible if it is at or through our price (`p >= P` for a resting BACK, `p <= P` for a
   LAY). Real volume is `v / tapeDivisor` (2: the tape is double-counted). One print is one
   pool for all of a strategy's resting orders on that runner and side: first the orders it
   trades through (queue set to 0, fill from the pool), price the aggressor reaches first
   first; then the orders at its own price, in resting order, each eating its queue ahead
   from what is left before filling. Fills are at our price, liquidity `MAKER_QUEUE`.
2. *Apply the record.*
3. *Crossing.* If the opposite ladder now has size at or through P, fill up to that size at
   our price P, liquidity `MAKER_CROSSED`, and add it to `consumed`.
4. *Cancellation credit.* `NONE` (default): a level shrinking without a print does not move us
   up. `CAP_AT_LEVEL`: `queueAhead = min(queueAhead, recorded size at P)`.

On an image no prints are inferred and only crossing runs. Steps 1 and 3 run only while the
market is OPEN and covered.

**Presets**, for sensitivity runs (`fill_preset=`):

- `NOTE` (the default; the name comes from the design note the model was first written in):
  tape halved, no cancellation credit, fills on trade-through and on crossing. The queue
  ahead falls only by prints, so every pound that leaves the level without trading is
  assumed to have been behind us: pessimistic, and the queue can exceed the level.
- `HARSH`: as NOTE with a quarter of the tape volume and no crossing fills.
- `KIND`: as NOTE with `CAP_AT_LEVEL`: cancellations are assumed ahead of us only as far as
  the level proves. It is the usual pessimistic-leaning bound of queue models, not an
  optimistic one.

A property test holds the presets in order (HARSH <= NOTE <= KIND, order by order).

### 4.4 Worked cases

A to F and I are hand-made tapes (`johnstone/src/test/resources/cases/`, and
`RestingRulesTest`); A2, E2, G and H are fixed bets on the synthetic fixture tape
(`testdata/fixture`, `parity/bets.csv`, `FixtureBetsTest`).

- **A. Taker walks the book.** `atb` 2.00 £30, 1.99 £50, 1.98 £100. BACK £100 limit 1.98,
  FILL_AND_KILL: £30 @ 2.00, £50 @ 1.99, £20 @ 1.98. Wins: gross £99.10, commission £1.98,
  net £97.12. FILL_OR_KILL for £200: nothing (only £180 within the limit).
- **A2. In-play, with the delay.** On fixture market 9.000000001 (in-play, delay 5 s): BACK the
  draw £10, limit 50, at 16:12:00: arrives 16:12:05 and takes £4.20 @ 60, £3.10 @ 55, £2.70 @
  50. BACK the home side £1,500, limit 1.01: £1,200 @ 1.02, £300 @ 1.01.
- **B. Queue.** LAY £10 rests at 2.00 behind £40. A print of £60 tape (£30 real) leaves £10
  ahead, no fill; £30 tape (£15 real) clears it and fills £5; £50 tape fills the last £5.
- **C. Trade-through.** BACK £10 rests at 3.00 behind £200. A print of £8 tape at 3.05: queue 0,
  fill £4 @ 3.00.
- **D. Crossing.** BACK £10 rests at 3.00; a record sets `atb` 3.00 = £25: fill £10 @ 3.00.
  `atb` 3.05 = £8 instead: fill £8 @ 3.00.
- **E. Lost in the delay.** In-play, delay 5 s, latency 200 ms: submitted at 100.000 s, due
  105.200 s, SUSPENDED at 103.000 s: LOST_IN_DELAY, even if OPEN again at 104 s.
- **E2.** On the fixture: suspended 2 s after a submit (`SUSPENDED`); a hole 4.079 s after one
  (`COVERAGE_LOST`, stamped at the last record); a submit while suspended
  (`MARKET_NOT_OPEN`) and one inside the hole (`NOT_COVERED`).
- **F. Commission is per market.** Back A £10 @ 3.0 and B £15 @ 4.0; A wins: gross +£5.00,
  commission £0.10 (not £0.40 on the winning bet), net +£4.90.
- **G. Own consumption is eager.** After A2's draw bet took the whole £4.20 at 60, the tape
  moves that level to 3.00, 4.40, then empties it, and later shows £9.60. Two bets then take
  £7.00 @ 60 and £2.60 @ 60 plus £1.85 @ 50. A lazy ledger would leave the first only £5.40.
- **H. Not open, then unsettled.** Fixture market 9.000000002 is on the recorder's synthetic
  images until its first real definition: a bet before it is `UNKNOWN_MARKET`. A later back
  takes £1.60 @ 18, £0.40 @ 15, £3.00 @ 7.6. The tape ends on a synthetic CLOSED with no
  result: UNSETTLED, worst -£5.0000, best +£52.6000.
- **I. First come, first served at one price.** `atb` 2.00 shows £10; LAY £10 at 2.00 rests
  behind it; the level drops to 0 with no print; a second LAY £10 at 2.00 rests with £10 ahead
  under `NONE` (the first order's count), 0 under `CAP_AT_LEVEL`. A print of £20 tape at 2.00:
  first / second filled HARSH 0 / 0, NOTE 0 / 0, KIND £10 / 0.

### 4.5 Commission

Per strategy, per market: `round half up(max(0, net) x bps / 10000)`, `commission_bps`
default 200 (2%). Never per bet.

### 4.6 Positions

`PositionView` gives, per runner, the P&L if that runner wins, from matched bets only, and
the worst and best of those. `Hedge.greenStake` is the opposite-side stake that makes the
outcomes as equal as a whole-penny stake can.

### 4.7 Settlement

On the first CLOSED definition with runners: WINNER settles bets as in 4.1, REMOVED voids
them, any other status loses. One result per strategy with a matched bet in the market.

**Terminal pass**, after the last event: any order still resting (possible only under
`keep_no_credit`) is cancelled `RUN_END`. A strategy's bets in a market with no visible result
are settled on a supplied result (`results=FILE`, `market_id,winner_selection_id`, used
nowhere else so no strategy can see it), or else by `unsettled_policy`: `settle_if_flat`
(default) settles a position within a penny of flat as `FLAT`; otherwise the market is
`UNSETTLED`, listed but left out of every statistic.

### 4.8 Sources without a book: the LTP fill model

A source states what it carries (`DataCapabilities`: full depth, trade tape, market status,
settlement). With no book, a resting order is refused, and a taker fills in whole or not at
all at the last traded price moved `back_slip_ticks` / `lay_slip_ticks` (1 each) against it,
if that is within its limit. The LTP can be old; the model does not age it.

## 5. Reporting

`run ... out=DIR` writes:

- `orders.csv`, `fills.csv`: every order and fill.
- `markets.csv`: per strategy and market, the outcome, bets, stake, worst and best case, gross,
  commission, net.
- `trades.csv`: per trade id (an entry and its exit), the stake-weighted prices and gross.
- `daily.csv`: net, cumulative and drawdown by settlement day.
- `coverage.csv`: every recording hole and tape end.
- `skipped.csv`: why each market is in no statistic: a market-level reason (no definition,
  unsupported), or the strategy's own (`Context.skip`), or `NO_BET`, `UNSETTLED`, `VOID`.
- `summary.txt`, `summary.json`: per strategy, statistics over all markets and over two parts
  split by kick-off (`split=half`, or `holdout_from=DATE` for in and out of sample): markets,
  bets, net, stake, return on stake and per trade, hit rate, t-statistic, maximum drawdown,
  daily Sharpe, and a percentile bootstrap interval that resamples settlement days, not
  markets (`bootstrap=N`, 2000 by default from a fixed seed).
- `config.json`: every setting, and the input's file count, size and a hash of its file names.

`variants=FILE` runs several settings of one strategy in one pass, each reported as
`<strategy>@<label>`. `optimise` runs the variants, then walks forward: each fold picks a
variant on the days before it (by `select=roi_low|roi|net`) and is scored on its own days
only, so the stitched folds are what the rule and grid would have earned in use.

## 9. Parity

`parity/parity.py` is an independent reference: standard-library Python, written from this
document, sharing no code with the engine. It reads segments (quirks 1, 2, 4, 6, 7, 8), fills
takers by walking the book with the eager ledger, applies the delay and the lost-in-delay
rule, the submit-time rejections, settlement, the unsettled rule and commission, and runs
`fixed-bets` and the example strategy. It does not implement the queue model or the
statistics; unit tests cover those. CI checks that it reproduces the golden files of the
fixed bets, and that it and the engine agree row for row on `favourite-hold` over the league
tape.
