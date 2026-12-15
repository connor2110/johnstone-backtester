#!/usr/bin/env python3
"""An independent reference for johnstone's settled results (docs/DESIGN.md section 9).

Standard library only, written from the design's rules and sharing no code with the Java engine.
It is deliberately simple: one market at a time, dict ladders, a small heap per market for its own
timeline, integer pence and integer P&L in units of 0.0001 pounds ("E4"), no latency. It
implements only what the design lists: reading recorded segments (quirks 1, 2, 4, 6, 7, 8), taker
fills that walk the book, the eager own-consumption ledger, the in-play bet delay and the
lost-in-delay rule, the submit-time rejections, settlement from the recorded result, the unsettled
rule, per-market commission, and the example strategy favourite-hold with its skip reasons.

Modes:
  --check                          the committed fixed bets over the fixture tape against the golden files (CI)
  --fixed-bets FILE --tape DIR     write markets.csv, orders.csv, fills.csv
  --favourite-hold --tape DIR [--stake 2] [--mins-before 30]
  --compare FILE / --compare-skipped FILE    compare with the engine's files, cell by cell
"""

from __future__ import annotations

import argparse
import csv
import heapq
import io
import json
import math
import re
import sys
import zlib
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
FIXTURE_TAPE = ROOT / "testdata" / "fixture"
PARITY = ROOT / "johnstone" / "src" / "test" / "resources" / "parity"

BRIDGE_GAP_MS = 10_000
COMMISSION_BPS = 200
MIN_STAKE_PENCE = 100
DEFAULT_IN_PLAY_DELAY = 5
MINUTE_MS = 60_000

# ---------------------------------------------------------------------------------------------
# The classic price ladder, as hundredths (1.94 is 194), and money formatting
# ---------------------------------------------------------------------------------------------

BANDS = [(100, 200, 1), (200, 300, 2), (300, 400, 5), (400, 600, 10), (600, 1000, 20),
         (1000, 2000, 50), (2000, 3000, 100), (3000, 5000, 200), (5000, 10000, 500), (10000, 100000, 1000)]
LADDER = [h for lo, hi, step in BANDS for h in range(lo + step, hi + 1, step)]
TICK_OF = {h: i for i, h in enumerate(LADDER)}
assert len(LADDER) == 350


def half_up(x: float) -> int:
    return math.floor(x + 0.5)


def hundredths_of(price: float) -> int | None:
    """A JSON price to hundredths, or None if it is not on the ladder."""
    h = half_up(price * 100)
    if abs(price * 100 - h) > 1e-6 or h not in TICK_OF:
        return None
    return h


def pence_of(pounds: float) -> int:
    return half_up(pounds * 100)


def text_pence(text: str) -> int:
    whole, _, frac = text.strip().partition(".")
    frac = (frac + "00")[:2] if len(frac) <= 2 else None
    if frac is None:
        raise ValueError(f"more than two decimals: {text}")
    sign = -1 if whole.startswith("-") else 1
    return sign * (abs(int(whole)) * 100 + int(frac))


def text_hundredths(text: str) -> int:
    h = text_pence(text)
    if h not in TICK_OF:
        raise ValueError(f"not on the ladder: {text}")
    return h


def fmt_price(h: int) -> str:
    if h % 100 == 0:
        return str(h // 100)
    if h % 10 == 0:
        return f"{h // 100}.{(h % 100) // 10}"
    return f"{h // 100}.{h % 100:02d}"


def fmt_pence(p: int) -> str:
    sign = "-" if p < 0 else ""
    return f"{sign}{abs(p) // 100}.{abs(p) % 100:02d}"


def fmt_e4(v: int) -> str:
    sign = "-" if v < 0 else ""
    return f"{sign}{abs(v) // 10000}.{abs(v) % 10000:04d}"


def fmt_time(ms: int) -> str:
    dt = datetime.fromtimestamp(ms / 1000, tz=timezone.utc)
    return dt.strftime("%Y-%m-%dT%H:%M:%S.") + f"{ms % 1000:03d}Z"


def parse_time(text: str) -> int:
    t = text.strip().replace("Z", "+00:00")
    dt = datetime.fromisoformat(t)
    if dt.tzinfo is None:
        dt = dt.replace(tzinfo=timezone.utc)
    return round(dt.timestamp() * 1000)


def commission_pence(net_e4: int) -> int:
    """2% of a market's net winnings, rounded half up to the penny; nothing on a loss."""
    if net_e4 <= 0:
        return 0
    return (net_e4 * COMMISSION_BPS + 500_000) // 1_000_000


# ---------------------------------------------------------------------------------------------
# Records
# ---------------------------------------------------------------------------------------------


@dataclass
class Definition:
    real: bool
    status: str
    in_play: bool
    bet_delay: int
    market_time: int  # -1 unknown
    runners: list[tuple[int, int, str, str | None]]  # (id, sortPriority, status, name)
    market_type: str | None = None
    event_name: str | None = None
    unsupported: str | None = None


@dataclass
class Record:
    market_id: str
    pt: int
    recv: int
    image: bool
    definition: Definition | None
    # (selection id, atb [(h, pence)], atl [(h, pence)], ltp hundredths or None)
    runners: list[tuple[int, list[tuple[int, int]], list[tuple[int, int]], int | None]]


def parse_levels(raw) -> list[tuple[int, int]]:
    out = []
    for price, size in raw or []:
        h = hundredths_of(price)
        if h is not None:
            out.append((h, pence_of(size)))
    return out


def parse_definition(d: dict) -> Definition:
    real = "runners" in d
    market_time = -1
    if d.get("marketTime"):
        market_time = parse_time(d["marketTime"])
    runners = []
    for r in d.get("runners") or []:
        runners.append((int(r["id"]), int(r.get("sortPriority", -1)), r.get("status", "ACTIVE"), r.get("name")))
    unsupported = None
    ladder = d.get("priceLadderDefinition")
    if isinstance(ladder, dict) and ladder.get("type", "CLASSIC") != "CLASSIC":
        unsupported = "NOT_CLASSIC"
    elif d.get("bettingType") is not None and d["bettingType"] != "ODDS":
        unsupported = "NOT_ODDS"
    elif d.get("numberOfWinners") is not None and d["numberOfWinners"] != 1:
        unsupported = "MULTI_WINNER"
    return Definition(real=real, status=d["status"], in_play=bool(d.get("inPlay", False)),
                      bet_delay=int(d["betDelay"]) if "betDelay" in d else -1, market_time=market_time,
                      runners=runners, market_type=d.get("marketType"), event_name=d.get("eventName"),
                      unsupported=unsupported)


def parse_mc(mc: dict, pt: int, recv: int, image: bool) -> Record:
    definition = parse_definition(mc["marketDefinition"]) if "marketDefinition" in mc else None
    runners = []
    for rc in mc.get("rc") or []:
        ltp = hundredths_of(rc["ltp"]) if rc.get("ltp") is not None else None
        runners.append((int(rc["id"]), parse_levels(rc.get("atb")), parse_levels(rc.get("atl")), ltp))
    return Record(mc["id"], pt, recv, image or bool(mc.get("img", False)), definition, runners)


# ---------------------------------------------------------------------------------------------
# gemmell segments (quirks 1, 2, 4, 6, 7, 8)
# ---------------------------------------------------------------------------------------------

SEGMENT = re.compile(r"^(\d+\.\d+)\.(\d{19})-(\d+)\.jsonl(\.gz)?$")


def complete_lines(path: Path) -> list[bytes]:
    """Every newline-terminated line; a truncated gzip stream ends quietly at what was inflated."""
    data = path.read_bytes()
    if path.name.endswith(".gz"):
        out = bytearray()
        while data:
            d = zlib.decompressobj(16 + zlib.MAX_WBITS)
            try:
                out += d.decompress(data)
            except zlib.error:
                break
            if not d.eof:
                break
            data = d.unused_data
        data = bytes(out)
    parts = data.split(b"\n")
    return [p for p in parts[:-1] if p.strip()]


def read_segment(path: Path) -> list[Record]:
    out = []
    for line in complete_lines(path):
        o = json.loads(line)
        out.append(parse_mc(o["mc"], int(o["pt"]), int(o.get("r", o["pt"])), bool(o.get("img", False))))
    return out


@dataclass
class Item:
    """One thing a market's tape yields: a record, or a coverage loss (tape_end for the last)."""
    time: int
    record: Record | None = None
    tape_end: bool = False


def gemmell_tape(directory: Path) -> dict[str, list[Item]]:
    """Market id to its items, in file order, with the reading rules applied."""
    by_market: dict[str, list[tuple[int, int, Path]]] = {}
    for p in directory.iterdir():
        m = SEGMENT.match(p.name)
        if m:
            by_market.setdefault(m.group(1), []).append((int(m.group(2)), int(m.group(3)), p))
    return {mid: market_items(sorted(segs)) for mid, segs in sorted(by_market.items())}


def market_items(segments: list[tuple[int, int, Path]]) -> list[Item]:
    items: list[Item] = []
    last_time = -(1 << 62)
    last_recv = None
    covered = False
    records = [read_segment(p) for _, _, p in segments]
    for i, recs in enumerate(records):
        next_first = records[i + 1][0].pt if i + 1 < len(records) and records[i + 1] else None
        seen_image = False
        abandoned = False
        for rec in recs:
            if next_first is not None and next_first <= rec.pt:
                abandoned = True  # quirk 8: the newer segment wins from here
                break
            if not seen_image and not rec.image:
                continue  # quirk 6: a delta before the segment's first image
            if rec.image:
                seen_image = True
                covered = True
            last_recv = rec.recv
            last_time = max(rec.pt, last_time)  # quirk 4
            items.append(Item(last_time, rec))
        if abandoned or not covered:
            continue
        if i + 1 == len(records):
            items.append(Item(last_time, tape_end=True))
            covered = False
        elif segments[i + 1][0] // 1_000_000 - last_recv > BRIDGE_GAP_MS:
            items.append(Item(last_time))  # quirk 7: a hole
            covered = False
    return items


# ---------------------------------------------------------------------------------------------
# One market's state
# ---------------------------------------------------------------------------------------------


@dataclass
class Runner:
    sort_priority: int = 1 << 30
    status: str = "ACTIVE"
    name: str | None = None
    atb: dict[int, int] = field(default_factory=dict)  # resting lays: a backer takes these
    atl: dict[int, int] = field(default_factory=dict)  # resting backs: a layer takes these
    ltp: int | None = None


class State:
    def __init__(self) -> None:
        self.status = "INACTIVE"
        self.in_play = False
        self.bet_delay = -1
        self.defined_in_play = False
        self.kickoff = -1
        self.kickoff_pre_match = False
        self.opened = False
        self.unsupported: str | None = None
        self.covered = False
        self.result = False
        self.winner = -1
        self.runners: dict[int, Runner] = {}
        self.market_type: str | None = None
        self.event_name: str | None = None
        self.last_record = -1

    def runner(self, sel: int) -> Runner:
        return self.runners.setdefault(sel, Runner())

    def apply(self, rec: Record, time: int) -> None:
        if rec.image:
            for r in self.runners.values():
                r.atb.clear()
                r.atl.clear()
                r.ltp = None
            self.covered = True
        d = rec.definition
        if d is not None:
            self.status = d.status
            self.in_play = d.in_play
            if not d.real:
                if d.in_play and not self.defined_in_play:
                    self.bet_delay = -1
            else:
                if not self.opened:
                    self.opened = True
                    self.unsupported = d.unsupported
                self.defined_in_play = d.in_play
                self.bet_delay = d.bet_delay
                if d.market_time >= 0 and (not d.in_play or not self.kickoff_pre_match):
                    self.kickoff = d.market_time
                    self.kickoff_pre_match = self.kickoff_pre_match or not d.in_play
                if d.market_type is not None:
                    self.market_type = d.market_type
                if d.event_name is not None:
                    self.event_name = d.event_name
                for sel, sp, status, name in d.runners:
                    r = self.runner(sel)
                    if sp >= 0:
                        r.sort_priority = sp
                    r.status = status
                    if name is not None:
                        r.name = name
                if d.status == "CLOSED" and d.runners and not self.result:
                    self.result = True
                    for sel, _, status, _ in d.runners:
                        if status == "WINNER" and self.winner < 0:
                            self.winner = sel
        for sel, atb, atl, ltp in rec.runners:
            r = self.runner(sel)
            for h, size in atb:
                if size == 0:
                    r.atb.pop(h, None)
                else:
                    r.atb[h] = size
            for h, size in atl:
                if size == 0:
                    r.atl.pop(h, None)
                else:
                    r.atl[h] = size
            if ltp is not None:
                r.ltp = ltp
        self.last_record = time

    def best_back(self, sel: int) -> int | None:
        r = self.runners.get(sel)
        return max(r.atb) if r and r.atb else None

    def best_lay(self, sel: int) -> int | None:
        r = self.runners.get(sel)
        return min(r.atl) if r and r.atl else None


# ---------------------------------------------------------------------------------------------
# Orders, fills and settlement (one strategy)
# ---------------------------------------------------------------------------------------------


@dataclass
class Order:
    oid: int
    market_id: str
    sel: int
    side: str
    limit: int  # hundredths
    stake: int  # pence
    tif: str
    submitted: int
    persistence: str = "LAPSE"
    arrival: int = -1
    status: str = "PENDING"
    reason: str = ""
    finished: int = -1
    filled: int = 0


@dataclass
class Fill:
    time: int
    order: Order
    price: int  # hundredths
    size: int  # pence


def win_e4(side: str, stake: int, h: int) -> int:
    v = stake * (h - 100)
    return v if side == "BACK" else -v


def lose_e4(side: str, stake: int) -> int:
    return -stake * 100 if side == "BACK" else stake * 100


class Book:
    """One strategy in one market: its orders, fills and own-consumption ledger."""

    def __init__(self, market_id: str) -> None:
        self.market_id = market_id
        self.orders: list[Order] = []
        self.fills: list[Fill] = []
        self.consumed: dict[tuple[int, str, int], int] = {}
        self.settled: tuple[int, int, int] | None = None  # (time, winner, kickoff)

    def clamp(self, rec: Record, state: State) -> None:
        """The eager ledger, after the record is applied: every level a delta names caps what we took
        there; an image caps every level against the book it leaves (0 where it shows none)."""
        if not self.consumed:
            return
        if rec.image:
            for (sel, side, h), took in self.consumed.items():
                r = state.runners.get(sel)
                ladder = (r.atb if side == "BACK" else r.atl) if r else {}
                self.consumed[(sel, side, h)] = min(took, ladder.get(h, 0))
            return
        for sel, atb, atl, _ in rec.runners:
            for side, levels in (("BACK", atb), ("LAY", atl)):
                for h, size in levels:
                    k = (sel, side, h)
                    if k in self.consumed:
                        self.consumed[k] = min(self.consumed[k], size)

    def lose_pending(self, time: int, reason: str) -> None:
        for o in self.orders:
            if o.status == "PENDING":
                o.status, o.reason, o.finished = "LOST_IN_DELAY", reason, time

    def take(self, o: Order, state: State, time: int) -> None:
        """A taker at arrival: walk the opposite ladder best first up to the limit, each slice at its level."""
        r = state.runners.get(o.sel)
        ladder = (r.atb if o.side == "BACK" else r.atl) if r else {}
        if o.side == "BACK":
            levels = sorted((h for h in ladder if h >= o.limit), reverse=True)
        else:
            levels = sorted(h for h in ladder if h <= o.limit)
        avail = [(h, max(0, ladder[h] - self.consumed.get((o.sel, o.side, h), 0))) for h in levels]
        if o.tif == "FILL_OR_KILL" and sum(a for _, a in avail) < o.stake:
            avail = []
        left = o.stake
        for h, a in avail:
            if left == 0:
                break
            q = min(a, left)
            if q <= 0:
                continue
            self.fills.append(Fill(time, o, h, q))
            k = (o.sel, o.side, h)
            self.consumed[k] = self.consumed.get(k, 0) + q
            o.filled += q
            left -= q
        o.finished = time
        if left == 0:
            o.status = "FILLED"
        else:
            o.status = "CANCELLED"
            o.reason = "FOK_UNFILLED" if o.tif == "FILL_OR_KILL" else "FAK_REMAINDER"

    def outcomes(self, state: State) -> dict[int, int]:
        """P&L if each runner wins, over the market's runners and any runner bet on."""
        sels = set(state.runners) | {f.order.sel for f in self.fills}
        return {x: sum(win_e4(f.order.side, f.size, f.price) if f.order.sel == x else lose_e4(f.order.side, f.size)
                       for f in self.fills) for x in sels}

    def staked(self) -> int:
        entry: dict[str, str] = {}
        total = 0
        for f in self.fills:
            trade = f"{f.order.market_id}:{f.order.sel}"
            side = entry.setdefault(trade, f.order.side)
            if side == f.order.side:
                total += f.size
        return total

    def row(self, strategy: str, state: State) -> list[str] | None:
        """markets.csv's row, or None with no matched bet."""
        if not self.fills:
            return None
        outs = self.outcomes(state)
        worst, best = min(outs.values()), max(outs.values())
        bets = len({id(f.order) for f in self.fills})
        if self.settled is not None:
            time, winner, kickoff = self.settled
            gross = outs.get(winner, sum(lose_e4(f.order.side, f.size) for f in self.fills))
            outcome, winner_cell = "SETTLED", str(winner) if winner >= 0 else ""
        else:
            time, kickoff = state.last_record, state.kickoff
            if best - worst <= 100:
                gross, outcome, winner_cell = worst, "FLAT", ""
            else:
                return [strategy, self.market_id, fmt_time(kickoff) if kickoff >= 0 else "", fmt_time(time),
                        "UNSETTLED", "", str(bets), fmt_pence(self.staked()), fmt_e4(worst), fmt_e4(best), "", "", ""]
        commission = commission_pence(gross)
        return [strategy, self.market_id, fmt_time(kickoff) if kickoff >= 0 else "", fmt_time(time), outcome,
                winner_cell, str(bets), fmt_pence(self.staked()), fmt_e4(worst), fmt_e4(best), fmt_e4(gross),
                fmt_pence(commission), fmt_e4(gross - commission * 100)]


# ---------------------------------------------------------------------------------------------
# One market's timeline: tape items first at a millisecond, then arrivals, then timers
# ---------------------------------------------------------------------------------------------

TAPE, ARRIVAL, TIMER = 0, 2, 4


class Market:
    """Replays one market's items with the strategy's submits, arrivals and timers in between."""

    def __init__(self, market_id: str, items: list[Item], last_source_ms: int) -> None:
        self.market_id = market_id
        self.state = State()
        self.book = Book(market_id)
        self.last_source_ms = last_source_ms
        self.heap: list[tuple[int, int, int, object]] = []
        self.seq = 0
        for it in items:
            self.push(it.time, TAPE, it)
        self.now = items[0].time if items else 0

    def push(self, time: int, rank: int, payload: object) -> None:
        heapq.heappush(self.heap, (time, rank, self.seq, payload))
        self.seq += 1

    def run(self, on_open, on_update, on_timer) -> None:
        while self.heap:
            time, rank, _, payload = heapq.heappop(self.heap)
            if rank != TAPE and time > self.last_source_ms:
                continue  # after the last record of the whole source: never fires
            self.now = time
            if rank == TAPE:
                self.tape(payload, on_open, on_update)
            elif rank == ARRIVAL:
                o = payload
                if o.status == "PENDING":
                    self.book.take(o, self.state, time)
            else:
                on_timer(self, payload)

    def tape(self, it: Item, on_open, on_update) -> None:
        s = self.state
        if it.record is None:
            s.covered = False
            if s.opened and not s.result:
                self.book.lose_pending(it.time, "COVERAGE_LOST")
            return
        rec = it.record
        was_open = s.opened
        s.apply(rec, it.time)
        self.book.clamp(rec, s)
        if rec.definition is not None and s.status in ("SUSPENDED", "CLOSED"):
            self.book.lose_pending(it.time, s.status)
        if s.result and self.book.settled is None:
            self.book.settled = (it.time, s.winner, s.kickoff)
        if s.opened and s.unsupported:
            raise SystemExit(f"{self.market_id}: unsupported market ({s.unsupported}); the reference stops here")
        if s.opened and not was_open:
            on_open(self)
        if s.opened:
            on_update(self, rec)

    def submit(self, o: Order) -> None:
        """Submit at now: the three rejections the reference knows, else the arrival after the bet delay."""
        s = self.state
        reason = ""
        if not s.opened:
            reason = "UNKNOWN_MARKET"
        elif o.sel not in s.runners:
            reason = "UNKNOWN_RUNNER"
        elif s.status != "OPEN":
            reason = "MARKET_NOT_OPEN"
        elif not s.covered:
            reason = "NOT_COVERED"
        elif o.stake < MIN_STAKE_PENCE:
            reason = "BELOW_MIN_STAKE"
        self.book.orders.append(o)
        if reason:
            o.status, o.reason, o.finished = "REJECTED", reason, self.now
            return
        delay = 0 if not s.in_play else (s.bet_delay if s.bet_delay >= 0 else DEFAULT_IN_PLAY_DELAY)
        o.arrival = self.now + 1000 * delay
        self.push(o.arrival, ARRIVAL, o)


def last_source_ms(tape: dict[str, list[Item]]) -> int:
    return max((items[-1].time for items in tape.values() if items), default=0)


def engine_skip(items: list[Item], m: Market | None) -> str | None:
    """The market-level skip row, or None if strategies were shown the market."""
    if not items:
        return "EMPTY"
    if m is None or not m.state.opened:
        return "NO_DEFINITION"
    return None


# ---------------------------------------------------------------------------------------------
# Fixed bets
# ---------------------------------------------------------------------------------------------


def read_bets(path: Path) -> list[dict]:
    with path.open(newline="", encoding="utf-8") as f:
        return list(csv.DictReader(f))


def run_fixed_bets(tape_dir: Path, bets_path: Path) -> tuple[list[Order], list[Fill], list[list[str]]]:
    tape = gemmell_tape(tape_dir)
    last = last_source_ms(tape)
    rows = []
    for i, b in enumerate(read_bets(bets_path)):
        t = parse_time(b["time_utc"])
        if t <= last:
            rows.append((t, i, b))
    rows.sort(key=lambda x: (x[0], x[1]))
    orders = []
    for oid, (t, _, b) in enumerate(rows, start=1):
        orders.append(Order(oid=oid, market_id=b["market_id"], sel=int(b["selection_id"]), side=b["side"].upper(),
                            limit=text_hundredths(b["limit_price"]), stake=text_pence(b["stake"]),
                            tif=b["tif"].upper(), submitted=t,
                            persistence=(b.get("persistence") or "LAPSE").upper()))
    fills: list[Fill] = []
    markets: list[list[str]] = []
    for mid in sorted({o.market_id for o in orders}):
        mine = [o for o in orders if o.market_id == mid]
        m = Market(mid, tape.get(mid, []), last)
        for o in mine:
            m.push(o.submitted, TIMER, o)
        m.run(lambda m: None, lambda m, rec: None, lambda m, o: m.submit(o))
        fills.extend(m.book.fills)
        row = m.book.row("fixed-bets", m.state)
        if row:
            markets.append(row)
    fills.sort(key=lambda f: (f.time, f.order.market_id, f.order.oid))
    return orders, fills, markets


ORDERS_HEADER = ("order_id,strategy,market_id,selection_id,side,limit_price,size,tif,persistence,trade_id,"
                 "submitted_utc,arrival_utc,status,reason,finished_utc,filled")
FILLS_HEADER = "time_utc,order_id,strategy,market_id,selection_id,side,price,size,liquidity"
MARKETS_HEADER = "strategy,market_id,kickoff_utc,settled_utc,outcome,winner,bets,staked,worst,best,gross,commission,net"
SKIPPED_HEADER = "strategy,market_id,reason"


def orders_csv(orders: list[Order], strategy: str) -> str:
    lines = [ORDERS_HEADER]
    for o in orders:
        lines.append(",".join([str(o.oid), strategy, o.market_id, str(o.sel), o.side, fmt_price(o.limit),
                               fmt_pence(o.stake), o.tif, o.persistence, f"{o.market_id}:{o.sel}",
                               fmt_time(o.submitted), fmt_time(o.arrival) if o.arrival >= 0 else "", o.status,
                               o.reason, fmt_time(o.finished) if o.finished >= 0 else "", fmt_pence(o.filled)]))
    return "\n".join(lines) + "\n"


def fills_csv(fills: list[Fill], strategy: str) -> str:
    lines = [FILLS_HEADER]
    for f in fills:
        o = f.order
        lines.append(",".join([fmt_time(f.time), str(o.oid), strategy, o.market_id, str(o.sel), o.side,
                               fmt_price(f.price), fmt_pence(f.size), "TAKER"]))
    return "\n".join(lines) + "\n"


def table_csv(header: str, rows: list[list[str]]) -> str:
    return "\n".join([header] + [",".join(r) for r in rows]) + "\n"


# ---------------------------------------------------------------------------------------------
# favourite-hold, the example strategy (johnstone.strategies.FavouriteHold)
# ---------------------------------------------------------------------------------------------


class FavouriteHold:
    """mins_before minutes before kick-off: back the runner with the shortest price to back (ties to
    the first by sort priority) for the stake, FILL_AND_KILL at that price, and hold to the result."""

    name = "favourite-hold"

    def __init__(self, stake: int, mins_before: int) -> None:
        self.stake = stake
        self.before = mins_before * MINUTE_MS
        self.skips: dict[str, str] = {}
        self.pending: dict[str, int] = {}   # market id -> the kick-off its timer was set from
        self.next_oid = 1

    def follow(self, m: Market) -> None:
        mid, k = m.market_id, m.state.kickoff
        self.pending.pop(mid, None)
        if k < 0:
            self.skips[mid] = "NO_KICKOFF"
        elif k - self.before < m.now:
            self.skips[mid] = "OPENED_LATE"
        else:
            m.push(k - self.before, TIMER, k - self.before)
            self.pending[mid] = k

    def on_open(self, m: Market) -> None:
        self.follow(m)

    def on_update(self, m: Market, rec: Record) -> None:
        k = self.pending.get(m.market_id)
        if k is not None and rec.definition is not None and m.state.kickoff != k:
            self.follow(m)

    def on_timer(self, m: Market, at: int) -> None:
        mid, s = m.market_id, m.state
        k = self.pending.get(mid)
        if k is None or at != k - self.before:
            return
        del self.pending[mid]
        if not s.covered:
            self.skips[mid] = "NOT_COVERED"
            return
        if s.status != "OPEN" or s.in_play:
            self.skips[mid] = "NOT_OPEN_PREMATCH"
            return
        best = None
        for sel in sorted(s.runners, key=lambda x: (s.runners[x].sort_priority, x)):
            back = s.best_back(sel)
            if back is None:
                self.skips[mid] = "NO_PRICE"
                return
            if best is None or back < best[0]:
                best = (back, sel)
        if best is None:
            self.skips[mid] = "NO_PRICE"
            return
        o = Order(oid=self.next_oid, market_id=mid, sel=best[1], side="BACK", limit=best[0], stake=self.stake,
                  tif="FILL_AND_KILL", submitted=m.now)
        self.next_oid += 1
        m.submit(o)

    def at_end(self, mid: str) -> None:
        if mid in self.pending:
            self.skips[mid] = "TAPE_ENDED"


def run_strategy(tape: dict[str, list[Item]], strategy) -> tuple[list[list[str]], list[list[str]]]:
    """markets.csv and skipped.csv rows for one strategy over a whole source, by section 5's rule."""
    last = last_source_ms(tape)
    markets, market_level, own = [], [], []
    for mid, items in sorted(tape.items()):
        m = Market(mid, items, last) if items else None
        if m is not None:
            m.run(strategy.on_open, strategy.on_update, strategy.on_timer)
            strategy.at_end(mid)
        why = engine_skip(items, m)
        if why:
            market_level.append(["", mid, why])
            continue
        row = m.book.row(strategy.name, m.state)
        if row:
            markets.append(row)
            if row[4] in ("UNSETTLED", "VOID"):
                own.append([strategy.name, mid, row[4]])
        else:
            own.append([strategy.name, mid, strategy.skips.get(mid, "NO_BET")])
    return markets, market_level + own


# ---------------------------------------------------------------------------------------------
# Comparison and the CLI
# ---------------------------------------------------------------------------------------------


def read_rows(text: str) -> tuple[list[str], list[list[str]]]:
    rows = list(csv.reader(io.StringIO(text)))
    return rows[0], sorted(rows[1:])


def compare(label: str, ours: str, theirs_path: Path) -> bool:
    h1, a = read_rows(ours)
    h2, b = read_rows(theirs_path.read_text(encoding="utf-8"))
    if h1 != h2:
        print(f"DIFFER {label}: header\n  reference: {','.join(h1)}\n  engine:    {','.join(h2)}")
        return False
    for x, y in zip(a, b):
        if x != y:
            print(f"DIFFER {label}\n  reference: {','.join(x)}\n  engine:    {','.join(y)}")
            return False
    if len(a) != len(b):
        extra = a[len(b)] if len(a) > len(b) else b[len(a)]
        print(f"DIFFER {label}: {len(a)} reference rows, {len(b)} engine rows; first extra: {','.join(extra)}")
        return False
    print(f"MATCH {label} {len(a)}")
    return True


def write(out: Path | None, name: str, text: str) -> None:
    if out is not None:
        out.mkdir(parents=True, exist_ok=True)
        (out / name).write_text(text, encoding="utf-8", newline="\n")


def check() -> int:
    """The CI step: the committed fixed bets over the fixture tape against the golden files."""
    parity = PARITY
    orders, fills, markets = run_fixed_bets(FIXTURE_TAPE, parity / "bets.csv")
    produced = {"expected_orders.csv": orders_csv(orders, "fixed-bets"),
                "expected_fills.csv": fills_csv(fills, "fixed-bets"),
                "expected_markets.csv": table_csv(MARKETS_HEADER, markets)}
    ok = True
    for name, text in produced.items():
        golden = (parity / name).read_text(encoding="utf-8").replace("\r\n", "\n")
        if golden != text:
            ok = False
            print(f"DIFFER {name}")
            for want, got in zip(golden.splitlines(), text.splitlines()):
                if want != got:
                    print(f"  golden:    {want}\n  reference: {got}")
                    break
            else:
                print(f"  {len(golden.splitlines())} golden lines, {len(text.splitlines())} reference lines")
    print("OK" if ok else "FAILED")
    return 0 if ok else 1


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    mode = p.add_mutually_exclusive_group(required=True)
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--fixed-bets", type=Path, metavar="BETS_CSV")
    mode.add_argument("--favourite-hold", action="store_true")
    p.add_argument("--tape", type=Path)
    p.add_argument("--stake", default="2", help="pounds (favourite-hold: 2)")
    p.add_argument("--mins-before", type=int, default=30)
    p.add_argument("--out", type=Path)
    p.add_argument("--compare", type=Path, help="the engine's markets.csv")
    p.add_argument("--compare-skipped", type=Path, help="the engine's skipped.csv")
    a = p.parse_args(argv)
    if a.check:
        return check()
    if a.tape is None:
        p.error("--tape DIR is needed")
    ok = True
    if a.fixed_bets:
        orders, fills, markets = run_fixed_bets(a.tape, a.fixed_bets)
        markets_text = table_csv(MARKETS_HEADER, markets)
        write(a.out, "orders.csv", orders_csv(orders, "fixed-bets"))
        write(a.out, "fills.csv", fills_csv(fills, "fixed-bets"))
        skipped_text = None
    else:
        markets, skipped = run_strategy(gemmell_tape(a.tape), FavouriteHold(text_pence(a.stake), a.mins_before))
        markets_text = table_csv(MARKETS_HEADER, markets)
        skipped_text = table_csv(SKIPPED_HEADER, skipped)
        write(a.out, "skipped.csv", skipped_text)
    write(a.out, "markets.csv", markets_text)
    if a.compare:
        ok &= compare("markets", markets_text, a.compare)
    if a.compare_skipped:
        if skipped_text is None:
            p.error("--compare-skipped needs a strategy mode")
        ok &= compare("skipped", skipped_text, a.compare_skipped)
    if not a.compare and not a.compare_skipped:
        sys.stdout.write(markets_text)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
