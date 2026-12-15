#!/usr/bin/env python3
"""Writes the synthetic tapes this repository tests and demonstrates on.

No real exchange data is committed here. Every segment under testdata/ is made by this script,
deterministically (fixed seeds, no clock), in the raw-stream line format a recorder writes:

    <marketId>.<openedNanos, 19 digits>-<seq>.jsonl.gz
    {"r":<receive ms>,"pt":<publish ms>,"img":<bool>,"mc":{"id":"<marketId>", ...one market change...}}

Market ids start at 9.000000001 and selection ids at 900101, so nothing here can be mistaken for
a real market. Teams and competitions are made up. Times are in 2030.

Two tapes:

  testdata/fixture/   two markets, hand-scripted around the bets in
                      johnstone/src/test/resources/parity/bets.csv: a walk of the book, a bet lost
                      in the bet delay at a suspension and another at a recording hole, a FILL_OR_KILL
                      that cannot fill, own consumption of a level that empties and refills, a market
                      that is invisible until its first real definition, and one that ends on a
                      synthetic CLOSED with no result (unsettled). Four holes, two truncated segments
                      (one cut mid-line), synthetic images, a clamped publish time, a delta before
                      a segment's first image, conflated records.
  testdata/league/    sixteen markets over four days, recorded from before kick-off to the result,
                      with price paths from a small Poisson goals model: kick-off and goal
                      suspensions, holes, a bridged segment boundary, a late start, a kick-off that
                      moves, a hole over the strategy's entry time, and a market whose tape ends
                      before its result. A catalogue.csv names the made-up teams.

    python tools/tapegen.py            # (re)write both tapes
    python tools/tapegen.py --check    # are the committed tapes what this script writes? (CI)

--check compares the decompressed lines and the file names, not the gzip bytes, which depend on
the zlib build. Standard library only.
"""

from __future__ import annotations

import argparse
import math
import random
import sys
import tempfile
import zlib
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
TESTDATA = ROOT / "testdata"

# ---------------------------------------------------------------------------------------------
# The classic ladder (hundredths: 1.94 is 194) and number formatting
# ---------------------------------------------------------------------------------------------

BANDS = [(100, 200, 1), (200, 300, 2), (300, 400, 5), (400, 600, 10), (600, 1000, 20),
         (1000, 2000, 50), (2000, 3000, 100), (3000, 5000, 200), (5000, 10000, 500), (10000, 100000, 1000)]
LADDER = [h for lo, hi, step in BANDS for h in range(lo + step, hi + 1, step)]
TICK = {h: i for i, h in enumerate(LADDER)}
assert len(LADDER) == 350


def h_of(price: float) -> int:
    h = round(price * 100)
    assert h in TICK, price
    return h


def floor_tick(price: float) -> int:
    """The highest tick at or below a price (clamped to the ladder)."""
    h = price * 100
    lo, hi = 0, len(LADDER) - 1
    if h <= LADDER[0]:
        return 0
    if h >= LADDER[-1]:
        return hi
    while lo < hi:
        mid = (lo + hi + 1) // 2
        if LADDER[mid] <= h + 1e-9:
            lo = mid
        else:
            hi = mid - 1
    return lo


def price_text(h: int) -> str:
    whole, frac = divmod(h, 100)
    return str(whole) if frac == 0 else f"{whole}.{frac:02d}".rstrip("0")


def money_text(pence: int) -> str:
    whole, frac = divmod(pence, 100)
    return str(whole) if frac == 0 else f"{whole}.{frac:02d}".rstrip("0")


def iso(ms: int) -> str:
    return datetime.fromtimestamp(ms / 1000, timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.") + f"{ms % 1000:03d}Z"


def at(text: str) -> int:
    return int(datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp() * 1000)


# ---------------------------------------------------------------------------------------------
# A market's book and its lines
# ---------------------------------------------------------------------------------------------


@dataclass
class Runner:
    sel: int
    priority: int
    atb: dict[int, int] = field(default_factory=dict)   # tick -> pence: resting lays, what a BACK takes
    atl: dict[int, int] = field(default_factory=dict)   # tick -> pence: resting backs, what a LAY takes
    trd: dict[int, int] = field(default_factory=dict)   # tick -> cumulative tape pence (double-counted)
    ltp: int | None = None
    tv: int = 0


def levels_json(levels: list[tuple[int, int]]) -> str:
    return "[" + ",".join(f"[{price_text(LADDER[t])},{money_text(p)}]" for t, p in levels) + "]"


class Change:
    """One runner's part of a record: the levels it names, in order."""

    def __init__(self, sel: int) -> None:
        self.sel = sel
        self.atb: list[tuple[int, int]] = []
        self.atl: list[tuple[int, int]] = []
        self.trd: list[tuple[int, int]] = []
        self.ltp: int | None = None
        self.tv: int | None = None

    def empty(self) -> bool:
        return not (self.atb or self.atl or self.trd) and self.ltp is None and self.tv is None

    def json(self, tv_key: str = "tv") -> str:
        parts = [f'"id":{self.sel}']
        if self.atb:
            parts.append(f'"atb":{levels_json(self.atb)}')
        if self.atl:
            parts.append(f'"atl":{levels_json(self.atl)}')
        if self.trd:
            parts.append(f'"trd":{levels_json(self.trd)}')
        if self.ltp is not None:
            parts.append(f'"ltp":{price_text(LADDER[self.ltp])}')
        if self.tv is not None:
            parts.append(f'"{tv_key}":{money_text(self.tv)}')
        return "{" + ",".join(parts) + "}"


class Market:
    """A market's state as the recorder sees it, and the lines it writes, segment by segment."""

    def __init__(self, market_id: str, event_id: str, kickoff: int, runners: list[int], rng: random.Random) -> None:
        self.id = market_id
        self.event_id = event_id
        self.kickoff = kickoff
        self.runners = {sel: Runner(sel, i + 1) for i, sel in enumerate(runners)}
        self.status = "OPEN"
        self.in_play = False
        self.bet_delay = 0
        self.version = 7_000_000_000 + int(market_id.split(".")[1]) * 1000
        self.winner: int | None = None
        self.settled_ms: int | None = None
        self.rng = rng
        self.segments: list[dict] = []   # {"opened": ms, "lines": [...], "truncate": None | "clean" | "partial"}
        self.last_pt = 0
        self.market_tv = 0

    # -- segments --------------------------------------------------------------------------

    def open_segment(self, opened_ms: int, truncate: str | None = None) -> None:
        self.segments.append({"opened": opened_ms, "lines": [], "truncate": truncate})

    def _r(self, pt: int) -> int:
        """The recorder's receive time: usually just after Betfair's publish time, sometimes before
        (its clock runs a little behind)."""
        skew = self.rng.choice([-180, -90, -40]) if self.rng.random() < 0.2 else 0
        return pt + self.rng.randint(8, 90) + skew

    def write(self, pt: int, image: bool, body: list[str], recv: int | None = None) -> None:
        r = self._r(pt) if recv is None else recv
        self.segments[-1]["lines"].append(
            f'{{"r":{r},"pt":{pt},"img":{"true" if image else "false"},"mc":{{"id":"{self.id}"'
            + "".join("," + b for b in body) + "}}")
        self.last_pt = max(self.last_pt, pt)

    def last_r(self) -> int:
        line = self.segments[-1]["lines"][-1]
        return int(line[5:line.index(",")])

    # -- definitions -----------------------------------------------------------------------

    def definition_json(self) -> str:
        self.version += self.rng.randint(1, 40)
        statuses = []
        for sel, r in self.runners.items():
            s = "ACTIVE"
            if self.winner is not None:
                s = "WINNER" if sel == self.winner else "LOSER"
            statuses.append(f'{{"status":"{s}","sortPriority":{r.priority},"id":{sel}}}')
        ko = iso(self.kickoff)
        parts = ['"bspMarket":false', '"turnInPlayEnabled":true', '"persistenceEnabled":true',
                 '"marketBaseRate":5', f'"eventId":"{self.event_id}"', '"eventTypeId":"1"',
                 '"numberOfWinners":1', '"bettingType":"ODDS"', '"marketType":"MATCH_ODDS"',
                 f'"marketTime":"{ko}"', f'"suspendTime":"{ko}"', '"bspReconciled":false', '"complete":true',
                 f'"inPlay":{"true" if self.in_play else "false"}', '"crossMatching":true',
                 '"runnersVoidable":false',
                 f'"numberOfActiveRunners":{0 if self.winner is not None else len(self.runners)}',
                 f'"betDelay":{self.bet_delay}', f'"status":"{self.status}"']
        if self.settled_ms is not None:
            parts.append(f'"settledTime":"{iso(self.settled_ms - self.settled_ms % 1000)}"')
        parts += ['"runners":[' + ",".join(statuses) + "]", '"regulators":["MR_INT"]', '"countryCode":"GB"',
                  '"discountAllowed":true', '"timezone":"GMT"', f'"openDate":"{ko}"', f'"version":{self.version}',
                  '"priceLadderDefinition":{"type":"CLASSIC"}']
        return '"marketDefinition":{' + ",".join(parts) + "}"

    def image_runners(self, tv_key: str) -> str:
        out = []
        for r in self.runners.values():
            c = Change(r.sel)
            c.atb = sorted(r.atb.items(), reverse=True)
            c.atl = sorted(r.atl.items())
            c.trd = sorted(r.trd.items())
            c.ltp = r.ltp
            if r.tv > 0 or tv_key == "tv":
                c.tv = r.tv
            out.append(c.json(tv_key))
        return '"rc":[' + ",".join(out) + "]"

    def real_image(self, pt: int) -> None:
        """A Betfair image: the full definition and every runner's book."""
        body = [self.definition_json(), self.image_runners("tv"), f'"tv":{money_text(self.market_tv)}']
        self.write(pt, True, body)

    def synthetic_image(self, local_ms: int) -> None:
        """The recorder's own image when it attaches to a market already streaming: r == pt (its
        clock), a definition of status and inPlay only, total matched spelled tV, no market tv."""
        body = ['"img":true', f'"marketDefinition":{{"status":"{self.status}","inPlay":{"true" if self.in_play else "false"}}}',
                self.image_runners("tV")]
        self.write(local_ms, True, body, recv=local_ms)

    def definition(self, pt: int, status: str | None = None, in_play: bool | None = None,
                   bet_delay: int | None = None, image: bool = False) -> None:
        if status is not None:
            self.status = status
        if in_play is not None:
            self.in_play = in_play
        if bet_delay is not None:
            self.bet_delay = bet_delay
        if image:
            self.real_image(pt)
        else:
            self.write(pt, False, [self.definition_json()])

    # -- book changes ----------------------------------------------------------------------

    def delta(self, pt: int, changes: list[Change], conflated: bool = False) -> None:
        changes = [c for c in changes if not c.empty()]
        if not changes:
            return
        body = []
        if conflated:
            body.append('"con":true')
        body.append('"rc":[' + ",".join(c.json() for c in changes) + "]")
        if any(c.tv is not None for c in changes):
            body.append(f'"tv":{money_text(self.market_tv)}')
        self.write(pt, False, body)

    def set_side(self, change: Change, sel: int, side: str, target: dict[int, int]) -> None:
        """Names every level that differs between the runner's side and target."""
        r = self.runners[sel]
        book = r.atb if side == "atb" else r.atl
        out = change.atb if side == "atb" else change.atl
        for t in sorted(set(book) | set(target), reverse=(side == "atb")):
            new = target.get(t, 0)
            if book.get(t, 0) != new:
                out.append((t, new))
                if new:
                    book[t] = new
                else:
                    book.pop(t, None)

    def set_book(self, pt: int, sel: int, atb: dict[float, float] | None = None,
                 atl: dict[float, float] | None = None) -> None:
        """Sets a runner's side(s) exactly: prices to pounds."""
        c = Change(sel)
        if atb is not None:
            self.set_side(c, sel, "atb", {TICK[h_of(p)]: round(s * 100) for p, s in atb.items()})
        if atl is not None:
            self.set_side(c, sel, "atl", {TICK[h_of(p)]: round(s * 100) for p, s in atl.items()})
        self.delta(pt, [c])

    def trade(self, pt: int, sel: int, side: str, pence: int, tick: int | None = None) -> None:
        """An aggressor takes `pence` (backer's stake) from the best level of a side: atb for a
        backer, atl for a layer. The tape shows it twice over (both stakes), cumulatively."""
        r = self.runners[sel]
        book = r.atb if side == "atb" else r.atl
        c = Change(sel)
        if tick is None:
            tick = (max(book) if side == "atb" else min(book)) if book else None
        if tick is None:
            return
        if tick in book:
            pence = min(pence, book[tick])
            left = book[tick] - pence
            (c.atb if side == "atb" else c.atl).append((tick, left))
            if left:
                book[tick] = left
            else:
                del book[tick]
        if pence <= 0:
            return
        r.trd[tick] = r.trd.get(tick, 0) + 2 * pence
        c.trd.append((tick, r.trd[tick]))
        r.ltp = tick
        c.ltp = tick
        r.tv += 2 * pence
        c.tv = r.tv
        self.market_tv += 2 * pence
        self.delta(pt, [c])

    def pull_book(self, pt: int) -> None:
        """At a suspension Betfair pulls the book, level by level."""
        changes = []
        for sel in self.runners:
            c = Change(sel)
            self.set_side(c, sel, "atb", {})
            self.set_side(c, sel, "atl", {})
            changes.append(c)
        self.delta(pt, changes)


def write_tape(directory: Path, markets: list[Market], seq_start: int) -> list[Path]:
    """Writes every segment: gzip, or a gzip with no trailer where the recorder 'stopped'."""
    directory.mkdir(parents=True, exist_ok=True)
    written = []
    seq = seq_start
    for m in markets:
        for s in m.segments:
            seq += 1
            name = f"{m.id}.{s['opened'] * 1_000_000:019d}-{seq}.jsonl.gz"
            text = "".join(line + "\n" for line in s["lines"]).encode()
            z = zlib.compressobj(9, zlib.DEFLATED, 31)
            if s["truncate"] is None:
                data = z.compress(text) + z.flush()
            else:
                if s["truncate"] == "partial":   # cut part-way into one more line
                    text += s["lines"][-1][: len(s["lines"][-1]) // 2].encode()
                data = z.compress(text) + z.flush(zlib.Z_SYNC_FLUSH)   # no trailer
            (directory / name).write_bytes(data)
            written.append(directory / name)
    return written


# ---------------------------------------------------------------------------------------------
# Prices from a goals model
# ---------------------------------------------------------------------------------------------


def poisson(lam: float, k: int) -> float:
    return math.exp(-lam) * lam ** k / math.factorial(k)


def outcome_probs(lam_h: float, lam_a: float, score: tuple[int, int]) -> tuple[float, float, float]:
    """P(home win), P(away win), P(draw) at full time from the score now and the goals still expected."""
    ph = pa = pd = 0.0
    for i in range(11):
        for j in range(11):
            p = poisson(lam_h, i) * poisson(lam_a, j)
            h, a = score[0] + i, score[1] + j
            if h > a:
                ph += p
            elif a > h:
                pa += p
            else:
                pd += p
    total = ph + pa + pd
    return ph / total, pa / total, pd / total


def ladder_for(prob: float, depth: int, liquidity: float, rng: random.Random) -> tuple[dict[int, int], dict[int, int]]:
    """A book around a fair probability: backs below the fair price, lays above it."""
    fair = 1 / max(prob, 0.0012)
    best_back = floor_tick(fair * (1 - 0.006 - rng.random() * 0.006))
    spread = 1 if fair < 4 else rng.choice([1, 1, 2]) if fair < 15 else rng.choice([2, 3, 4])
    best_lay = min(349, best_back + spread)
    atb, atl = {}, {}
    scale = liquidity / max(1.0, math.sqrt(fair - 1))
    for i in range(depth):
        if best_back - i >= 0:
            atb[best_back - i] = max(2, round(scale * (0.3 + rng.random() * 1.4) * (1 + i * 0.6) * 100))
        if best_lay + i <= 349:
            atl[best_lay + i] = max(2, round(scale * (0.3 + rng.random() * 1.4) * (1 + i * 0.6) * 100))
    return atb, atl


def requote(m: Market, pt: int, probs: dict[int, float], liquidity: float, full: bool, conflated: bool = False) -> None:
    """Moves every runner's book toward its fair price. `full` resets all levels; otherwise only
    the levels that differ near the touch are named (plus the odd size change)."""
    changes = []
    for sel, p in probs.items():
        target_atb, target_atl = ladder_for(p, 4, liquidity, m.rng)
        r = m.runners[sel]
        c = Change(sel)
        if not full and r.atb and r.atl and max(r.atb) == max(target_atb) and min(r.atl) == min(target_atl):
            # the same touch: nudge one level's size
            side, book = (("atb", r.atb) if m.rng.random() < 0.5 else ("atl", r.atl))
            t = m.rng.choice(sorted(book))
            new = max(2, book[t] + m.rng.randint(-book[t] // 3, book[t] // 3 + 200))
            target = dict(book)
            target[t] = new
            m.set_side(c, sel, side, target)
        else:
            m.set_side(c, sel, "atb", target_atb)
            m.set_side(c, sel, "atl", target_atl)
        changes.append(c)
    m.rng.shuffle(changes)
    m.delta(pt, changes, conflated)


# ---------------------------------------------------------------------------------------------
# The league: sixteen made-up matches
# ---------------------------------------------------------------------------------------------

TEAMS = ["Kelvin Rovers", "Firth Athletic", "Glenmore United", "Ardgowan Thistle", "Corrie Wanderers",
         "Strathbeg City", "Lochend Albion", "Ballinrae Town", "Muirfield Harps", "Kinross Vale",
         "Dunmore Star", "Carrick Bay", "Eastwell Academicals", "Inverkell", "Portlethen Rovers", "Benmore Park"]
COMPETITION = "Northern Example League"


@dataclass
class Fixture:
    market_id: str
    home: str
    away: str
    kickoff: int
    lam_h: float
    lam_a: float
    record_from_mins: int = 150          # minutes before kick-off the recording starts
    holes: list[tuple[int, int]] = field(default_factory=list)   # (minutes from kick-off, gap seconds)
    ends_before_result: bool = False
    kickoff_moves_by_mins: int = 0       # a postponement announced pre-match


def league_fixtures() -> list[Fixture]:
    rng = random.Random(20300308)
    days = ["2030-03-08", "2030-03-09", "2030-03-10", "2030-03-11"]
    times = ["12:30", "15:00", "15:00", "17:45"]
    out = []
    teams = list(TEAMS)
    n = 0
    for d in days:
        rng.shuffle(teams)
        for k, t in enumerate(times):
            n += 1
            home, away = teams[2 * k], teams[2 * k + 1]
            strength = rng.uniform(-0.6, 0.6)
            out.append(Fixture(f"9.{100 + n:09d}", home, away, at(f"{d}T{t}:00Z"),
                               lam_h=1.45 * math.exp(strength / 2) + 0.15, lam_a=1.15 * math.exp(-strength / 2)))
    # the edge cases, one market each
    out[1].holes = [(-31, 180)]                    # a hole over kick-off minus 30
    out[2].record_from_mins = 20                    # recording starts late
    out[3].holes = [(-70, 7), (40, 240)]            # a bridged boundary (7 s) and an in-play hole
    out[5].kickoff_moves_by_mins = 15               # kick-off moves pre-match
    out[6].holes = [(-100, 600), (20, 90), (70, 45)]
    out[9].ends_before_result = True                # the recording stops before the result
    out[12].holes = [(-45, 60)]
    out[14].holes = [(55, 30)]
    return out


def play_match(f: Fixture, rng: random.Random) -> tuple[list[tuple[int, str]], tuple[int, int]]:
    """Goal times (ms after kick-off) and the final score."""
    goals = []
    for side, lam in (("h", f.lam_h), ("a", f.lam_a)):
        for _ in range(8):
            if rng.random() < lam / 8 * 1.0:
                goals.append((rng.randint(60_000, 93 * 60_000), side))
    goals.sort()
    score = (sum(1 for _, s in goals if s == "h"), sum(1 for _, s in goals if s == "a"))
    return goals, score


def league_market(f: Fixture, index: int) -> Market:
    rng = random.Random(7919 * index + 14)
    home, away, draw = 900100 + 10 * index + 1, 900100 + 10 * index + 2, 900100 + 10 * index + 3
    m = Market(f.market_id, f"91{index:06d}", f.kickoff, [home, away, draw], rng)
    goals, _ = play_match(f, rng)
    ko = f.kickoff
    start = ko - f.record_from_mins * 60_000 + rng.randint(0, 20_000)
    first_half_end = ko + 46 * 60_000 + rng.randint(0, 120_000)     # 45 minutes and stoppage time
    second_half = first_half_end + 15 * 60_000                        # after the break
    end_of_play = second_half + 46 * 60_000 + rng.randint(0, 240_000)
    holes = sorted((ko + mins * 60_000 + rng.randint(0, 30_000), gap * 1000) for mins, gap in f.holes)
    move_at = ko - 60 * 60_000 if f.kickoff_moves_by_mins else None
    lam_h, lam_a = f.lam_h, f.lam_a
    score = [0, 0]
    pending_goals = list(goals)

    def match_minute(t: int) -> float:
        if t < m.kickoff:
            return 0.0
        if t < second_half:
            return min(45.0, (t - m.kickoff) / 60_000)
        return min(90.0, 45 + (t - second_half) / 60_000)

    def wall(played_ms: int) -> int:
        return m.kickoff + played_ms if played_ms < 45 * 60_000 else second_half + played_ms - 45 * 60_000

    def probs(t: int) -> dict[int, float]:
        left = 1 - match_minute(t) / 90
        ph, pa, pd = outcome_probs(lam_h * left, lam_a * left, tuple(score))
        return {home: ph, away: pa, draw: pd}

    def liquidity(t: int) -> float:
        if m.in_play:
            return 120.0
        to_ko = max(0, m.kickoff - t) / 60_000
        return 40.0 + 260.0 * math.exp(-to_ko / 60)

    m.open_segment(start - rng.randint(2, 30))
    # the market's first record: a Betfair image (the recorder subscribed before kick-off)
    for sel, p in probs(start).items():
        m.runners[sel].atb, m.runners[sel].atl = ladder_for(p, 4, liquidity(start), rng)
        m.runners[sel].ltp = max(m.runners[sel].atb) if m.runners[sel].atb else None
        traded = rng.randint(500, 4000) * 100
        m.runners[sel].trd = {m.runners[sel].ltp: traded} if m.runners[sel].ltp is not None else {}
        m.runners[sel].tv = traded
    m.market_tv = sum(r.tv for r in m.runners.values())
    m.definition(start, status="OPEN", in_play=False, bet_delay=0, image=True)

    t = start
    phase = "pre"
    ko_suspended = False
    resumes_at = None
    step = 0
    while True:
        step += 1
        t += rng.randint(4_000, 25_000) if not m.in_play else rng.randint(3_000, 12_000)
        if f.ends_before_result and t > second_half + 20 * 60_000:
            break                                            # the recorder stopped: no result on tape
        if t >= end_of_play:
            break
        # a hole: the recorder stops writing this market, then a new segment starts with images
        if holes and t >= holes[0][0]:
            hole_at, gap = holes.pop(0)
            reopened = m.last_r() + gap + rng.randint(200, 900)
            truncate = None if rng.random() < 0.5 else "clean"
            m.segments[-1]["truncate"] = truncate
            m.open_segment(reopened)
            local = reopened + rng.randint(1, 4)
            m.synthetic_image(local)
            t = max(t, local)
            # Betfair's own image follows; its publish time can be a little before the recorder's clock
            m.real_image(local - rng.randint(20, 150))
            continue
        # a kick-off announced to move
        if move_at is not None and t >= move_at:
            move_at = None
            m.kickoff += f.kickoff_moves_by_mins * 60_000
            second_half += f.kickoff_moves_by_mins * 60_000
            end_of_play += f.kickoff_moves_by_mins * 60_000
            m.definition(t)
            continue
        if phase == "pre" and t >= m.kickoff - 30_000 and not ko_suspended:
            ko_suspended = True
            off = max(m.last_pt + 1, m.kickoff - rng.randint(0, 20_000))
            m.definition(off, status="SUSPENDED", in_play=False)
            m.pull_book(off + rng.randint(200, 2_000))
            t = max(m.last_pt, m.kickoff) + 5_000
            m.definition(t, status="OPEN", in_play=True, bet_delay=5)
            requote(m, t + 400, probs(t), liquidity(t), full=True)
            phase = "in"
            continue
        if phase == "in" and resumes_at is not None:
            if t < resumes_at:
                continue
            t = resumes_at
            resumes_at = None
            m.definition(t, status="OPEN")
            requote(m, t + 300, probs(t), liquidity(t), full=True)
            continue
        if phase == "in" and pending_goals and t >= wall(pending_goals[0][0]):
            g, side = pending_goals.pop(0)
            gt = max(m.last_pt + 1, wall(g))
            m.definition(gt, status="SUSPENDED")
            m.pull_book(gt + rng.randint(100, 900))
            score[0 if side == "h" else 1] += 1
            resumes_at = gt + rng.randint(40_000, 120_000)
            continue
        roll = rng.random()
        if roll < 0.40:
            sel = rng.choice(list(m.runners))
            side = "atb" if rng.random() < 0.5 else "atl"
            book = m.runners[sel].atb if side == "atb" else m.runners[sel].atl
            if book:
                best = max(book) if side == "atb" else min(book)
                m.trade(t, sel, side, rng.randint(2, max(3, book[best] // 100 + 1)) * 100 // 2)
        elif roll < 0.43:
            # a print inside a wide spread (cross-matched): the aggressor cannot be told
            sel = rng.choice(list(m.runners))
            r = m.runners[sel]
            if r.atb and r.atl and min(r.atl) - max(r.atb) >= 2:
                m.trade(t, sel, "atb", rng.randint(2, 40) * 100, tick=max(r.atb) + 1)
        elif roll < 0.45 and step % 7 == 0:
            m.real_image(t)                              # a mid-segment re-image (a resync)
        else:
            requote(m, t, probs(t), liquidity(t), full=rng.random() < 0.25, conflated=rng.random() < 0.03)
    if not f.ends_before_result:
        t = max(t, end_of_play)
        m.definition(t, status="SUSPENDED")
        m.pull_book(t + 300)
        final = probs(end_of_play + 10 * 60_000)        # the score is the result now
        m.winner = max(final, key=final.get)
        m.settled_ms = t + rng.randint(60_000, 200_000)
        m.status = "CLOSED"
        m.real_image(m.settled_ms + rng.randint(20_000, 40_000))
    return m


def league() -> tuple[list[Market], list[str]]:
    fixtures = league_fixtures()
    markets = [league_market(f, i + 1) for i, f in enumerate(fixtures)]
    catalogue = ["market_id,kickoff_utc,competition,event_name,home_id,home_name,away_id,away_name,draw_id"]
    for f, m in zip(fixtures, markets):
        home, away, draw = list(m.runners)
        catalogue.append(f"{f.market_id},{iso(f.kickoff + f.kickoff_moves_by_mins * 60_000)},{COMPETITION},"
                         f"{f.home} v {f.away},{home},{f.home},{away},{f.away},{draw}")
    return markets, catalogue


# ---------------------------------------------------------------------------------------------
# The fixture: two hand-scripted markets
# ---------------------------------------------------------------------------------------------

F1_ID, F2_ID = "9.000000001", "9.000000002"
F1_HOME, F1_AWAY, F1_DRAW = 900101, 900102, 900103
F2_HOME, F2_AWAY, F2_DRAW = 900201, 900202, 900203


def noise(m: Market, t0: int, t1: int, sels: list[int], quiet: list[tuple[int, int]], every=(3_000, 9_000)) -> None:
    """Background activity on some runners: trades at the touch and size changes, none inside a
    quiet window (where a scripted bet meets an exact book)."""
    rng = m.rng
    t = t0
    while True:
        t += rng.randint(*every)
        if t >= t1:
            return
        if any(a <= t <= b for a, b in quiet):
            continue
        sel = rng.choice(sels)
        r = m.runners[sel]
        roll = rng.random()
        if roll < 0.45 and r.atb and r.atl:
            side = "atb" if rng.random() < 0.5 else "atl"
            book = r.atb if side == "atb" else r.atl
            best = max(book) if side == "atb" else min(book)
            m.trade(t, sel, side, max(50, book[best] * rng.randint(5, 60) // 100))
        elif roll < 0.5 and r.trd:
            # the traded ladder can step back (Betfair corrects it): a rebase, not a print
            tk = rng.choice(sorted(r.trd))
            c = Change(sel)
            r.trd[tk] = max(0, r.trd[tk] - rng.randint(1, 50) * 100)
            c.trd.append((tk, r.trd[tk]))
            m.delta(t, [c])
        else:
            side = "atb" if rng.random() < 0.5 else "atl"
            book = dict(r.atb if side == "atb" else r.atl)
            if not book:
                continue
            tk = rng.choice(sorted(book))
            book[tk] = max(2, book[tk] + rng.randint(-book[tk] // 2, book[tk] // 2 + 500))
            c = Change(sel)
            m.set_side(c, sel, side, book)
            m.delta(t, [c], conflated=rng.random() < 0.05)


def fixture_f1() -> Market:
    """In-play from its first record: the home side well ahead late on. Every scene below is
    where a bet in parity/bets.csv meets the book; the comments give what it should find."""
    rng = random.Random(1)
    K = at("2030-03-02T15:00:00Z")
    m = Market(F1_ID, "90000001", K, [F1_HOME, F1_AWAY, F1_DRAW], rng)
    S = at("2030-03-02T16:02:00Z")
    tA = S + 3 * 60_000 + 40_000            # bet 1: lost in the delay at a suspension
    tB = S + 10 * 60_000                    # bets 2, 3: walk the book
    tC = S + 12 * 60_000                    # bets 4, 5: a lay that fills, a FILL_OR_KILL that cannot
    tG = S + 15 * 60_000                    # bets 6, 7: own consumption, eagerly cleared
    tD = S + 19 * 60_000                    # bet 8: rejected, suspended (goal check)
    end1 = S + 22 * 60_000 + 2_079          # segment 1's last record; bet 9 is lost in the hole after it
    quiet = [(tA - 1000, tA + 30_000), (tB - 1000, tB + 6000), (tC - 1000, tC + 6000), (tG - 1000, tG + 6000),
             (tD - 1000, tD + 45_000), (end1 - 5000, end1 + 1)]

    m.open_segment(S - 7)
    home, away, draw = m.runners[F1_HOME], m.runners[F1_AWAY], m.runners[F1_DRAW]
    home.atb, home.atl = {TICK[102]: 98_000, TICK[101]: 460_000}, {TICK[103]: 52_000, TICK[104]: 210_000}
    away.atb, away.atl = {TICK[19000]: 300, TICK[17000]: 850}, {TICK[30000]: 120, TICK[40000]: 400}
    draw.atb, draw.atl = {TICK[5000]: 400, TICK[4600]: 900}, {TICK[6500]: 250, TICK[7000]: 300}
    home.trd, home.ltp, home.tv = {TICK[102]: 4_100_000, TICK[103]: 1_800_000}, TICK[102], 5_900_000
    away.trd, away.ltp, away.tv = {TICK[21000]: 4_500}, TICK[21000], 4_500
    draw.trd, draw.ltp, draw.tv = {TICK[5500]: 360_000, TICK[5000]: 210_000}, TICK[5500], 570_000
    m.market_tv = home.tv + away.tv + draw.tv
    m.definition(S, status="OPEN", in_play=True, bet_delay=5, image=True)

    noise(m, S, tA, [F1_HOME], quiet)
    # tA: bet 1 submitted; the market is suspended 2 s later, so it is lost in the delay
    m.definition(tA + 2_000, status="SUSPENDED")
    m.pull_book(tA + 2_300)
    m.definition(tA + 28_000, status="OPEN")
    m.set_book(tA + 28_400, F1_HOME, atb={1.02: 950.00, 1.01: 4600.00}, atl={1.03: 520.00, 1.04: 2100.00})
    m.set_book(tA + 28_500, F1_AWAY, atb={190: 3.00, 170: 8.50}, atl={300: 1.20, 400: 4.00})
    m.set_book(tA + 28_600, F1_DRAW, atb={50: 4.00, 46: 9.00}, atl={65: 2.50, 70: 3.00})
    noise(m, tA + 30_000, tB, [F1_HOME], quiet)
    # tB + 4 s: the book bets 2 and 3 meet when they arrive at tB + 5 s
    m.set_book(tB + 4_000, F1_DRAW, atb={60: 4.20, 55: 3.10, 50: 2.75}, atl={70: 3.00, 75: 2.00, 80: 2.00})
    m.set_book(tB + 4_100, F1_HOME, atb={1.02: 1200.00, 1.01: 6000.00}, atl={1.03: 640.00, 1.04: 2300.00})
    # bet 2 takes the draw's three levels: 4.20 @ 60, 3.10 @ 55, 2.70 @ 50 (of 2.75)
    # bet 3 takes 1200.00 @ 1.02 and 300.00 @ 1.01
    # after them the tape moves the 60 level: 3.00, 4.40, then empty (own consumption clears to 0)
    m.set_book(tB + 8_000, F1_DRAW, atb={60: 3.00, 55: 3.10, 50: 2.75})
    m.set_book(tB + 11_000, F1_DRAW, atb={60: 4.40, 55: 3.10, 50: 2.75})
    m.set_book(tB + 15_000, F1_DRAW, atb={55: 3.10})
    noise(m, tB + 16_000, tC, [F1_HOME], quiet)
    # tC: bet 4 lays the home side for 50.00 at 1.03; bet 5 backs the away side for 20.00 at 200 or
    # better, FILL_OR_KILL, and only 8.00 is there (3.00 @ 250, 5.00 @ 210): nothing fills
    m.set_book(tC + 4_000, F1_HOME, atb={1.02: 900.00, 1.01: 5000.00}, atl={1.03: 700.00, 1.04: 2300.00})
    m.set_book(tC + 4_100, F1_AWAY, atb={250: 3.00, 210: 5.00, 170: 9.00}, atl={300: 1.20, 400: 4.00})
    noise(m, tC + 6_000, tG - 61_000, [F1_HOME], quiet)
    # a minute before tG: the draw's 60 level is back at 9.60, 55 has gone, 50 is back at 1.85
    m.set_book(tG - 60_000, F1_DRAW, atb={60: 9.60, 50: 1.85}, atl={70: 3.00, 75: 2.00})
    noise(m, tG - 59_000, tG, [F1_HOME], quiet)
    # bet 6 (7.00, limit 60) takes 7.00 @ 60; bet 7 (7.00, limit 50) takes the 2.60 left @ 60 and
    # 1.85 @ 50, and 2.55 is cancelled. A ledger that clamped lazily would give bet 6 only 5.40.
    noise(m, tG + 6_000, tD, [F1_HOME], quiet)
    # tD: suspended (a goal check) from tD + 0.210; bet 8 at tD + 5 s is rejected, not open
    m.definition(tD + 210, status="SUSPENDED")
    m.pull_book(tD + 500)
    m.definition(tD + 40_000, status="OPEN")
    m.set_book(tD + 40_200, F1_HOME, atb={1.02: 800.00, 1.01: 5200.00}, atl={1.03: 430.00, 1.04: 1900.00})
    m.set_book(tD + 40_300, F1_DRAW, atb={55: 3.00, 50: 4.00}, atl={70: 2.00, 75: 2.00})
    m.set_book(tD + 40_400, F1_AWAY, atb={210: 4.00, 190: 6.00}, atl={300: 1.00, 400: 3.50})
    noise(m, tD + 45_000, end1 - 5_000, [F1_HOME, F1_DRAW], quiet)
    m.trade(end1, F1_HOME, "atb", 2_500)
    # hole 1: nothing for five minutes. Bet 9 (submitted end1 - 4.079 s, due end1 + 0.921 s) is lost
    # in the delay at end1; bet 10, submitted inside the hole, is rejected not covered.
    reopen = [S + 27 * 60_000, S + 35 * 60_000 + 30_000, S + 48 * 60_000, S + 53 * 60_000 + 30_000]
    closes = [S + 33 * 60_000, S + 46 * 60_000, S + 52 * 60_000]
    truncate = [None, "clean", None, "partial", None]
    m.segments[-1]["truncate"] = truncate[0]
    for k, opened in enumerate(reopen):
        m.open_segment(opened, truncate[k + 1])
        local = opened + 2
        m.synthetic_image(local)
        m.real_image(local - (60 if k % 2 == 0 else 0) + (0 if k % 2 == 0 else 35))
        stop = closes[k] if k < len(closes) else S + 59 * 60_000
        noise(m, local + 100, stop, [F1_HOME, F1_DRAW, F1_AWAY], [])
    # full time: suspended, the book pulled, then the result
    t = S + 59 * 60_000 + 30_000
    m.definition(t, status="SUSPENDED")
    m.pull_book(t + 400)
    m.winner = F1_HOME
    m.settled_ms = t + 90_000
    m.status = "CLOSED"
    m.real_image(t + 105_000)
    return m


def fixture_f2() -> Market:
    """Recorded from mid-match, on the recorder's own images: no real definition (so no kick-off,
    no runners, invisible to strategies) until a minute and a half in. It ends on a synthetic
    CLOSED with no result: unsettled."""
    rng = random.Random(2)
    K = at("2030-03-03T15:00:00Z")
    m = Market(F2_ID, "90000002", K, [F2_HOME, F2_AWAY, F2_DRAW], rng)
    S = at("2030-03-03T16:50:00Z")
    tH = S + 3 * 60_000 + 30_000            # bet 11: rejected, the market is not open to strategies yet
    tDef = S + 4 * 60_000 + 41_250          # the first real definition
    tJ = S + 6 * 60_000                     # bet 12: walks the away side's book
    home, away, draw = m.runners[F2_HOME], m.runners[F2_AWAY], m.runners[F2_DRAW]
    home.atb, home.atl = {TICK[4200]: 2_000, TICK[3800]: 6_000}, {TICK[4400]: 1_500, TICK[4800]: 3_000}
    away.atb, away.atl = {TICK[1750]: 148, TICK[1500]: 15, TICK[740]: 900}, {TICK[1900]: 300, TICK[2000]: 700}
    draw.atb, draw.atl = {TICK[132]: 52_000, TICK[131]: 80_000}, {TICK[133]: 31_000, TICK[134]: 90_000}
    for r in (home, away, draw):
        r.ltp = max(r.atb)
        r.trd = {r.ltp: 90_000}
        r.tv = 90_000
    m.status, m.in_play = "OPEN", True
    # segment 1 starts with a delta written before any image (dropped by the reader)
    m.open_segment(S - 3)
    c = Change(F2_DRAW)
    c.atl.append((TICK[133], 30_000))
    m.write(S - 1, False, ['"rc":[' + c.json() + "]"])
    m.synthetic_image(S)
    quiet = [(tJ - 1000, tJ + 6000)]
    noise(m, S + 500, S + 2 * 60_000 + 9_000, [F2_HOME, F2_DRAW], quiet, every=(2_000, 6_000))
    m.synthetic_image(S + 2 * 60_000 + 10_000)          # a second attach, mid-segment
    noise(m, S + 2 * 60_000 + 11_000, tDef - 1, [F2_HOME, F2_DRAW], quiet, every=(2_000, 6_000))
    m.definition(tDef, status="OPEN", in_play=True, bet_delay=5)
    noise(m, tDef + 1000, tJ, [F2_HOME, F2_DRAW], quiet, every=(2_000, 6_000))
    # tJ + 4 s: bet 12 (back the away side 5.00, limit 1.01) takes 1.60 @ 18, 0.40 @ 15, 3.00 @ 7.6
    m.set_book(tJ + 4_000, F2_AWAY, atb={18: 1.60, 15: 0.40, 7.6: 9.00}, atl={19: 3.00, 20: 7.00})
    noise(m, tJ + 6_000, S + 8 * 60_000, [F2_HOME, F2_DRAW, F2_AWAY], [], every=(2_000, 6_000))
    m.segments[-1]["truncate"] = None
    # one hole, then a segment that ends on the recorder's synthetic CLOSED: no result
    opened = S + 9 * 60_000 + 40_000
    m.open_segment(opened)
    m.synthetic_image(opened + 3)
    m.real_image(opened - 40)
    noise(m, opened + 200, S + 13 * 60_000, [F2_HOME, F2_DRAW, F2_AWAY], [], every=(2_000, 6_000))
    m.status = "CLOSED"
    m.synthetic_image(S + 13 * 60_000 + 30_000)
    return m


# ---------------------------------------------------------------------------------------------
# The CLI
# ---------------------------------------------------------------------------------------------


def build(out: Path) -> dict[str, list[Path]]:
    fixture = [fixture_f1(), fixture_f2()]
    markets, catalogue = league()
    written = {"fixture": write_tape(out / "fixture", fixture, 40), "league": write_tape(out / "league", markets, 100)}
    (out / "league" / "catalogue.csv").write_text("\n".join(catalogue) + "\n", encoding="utf-8", newline="\n")
    return written


def lines_of(path: Path) -> list[str]:
    """A segment's newline-terminated lines, read as a recorder's reader would (no trailer is fine)."""
    data = zlib.decompressobj(31).decompress(path.read_bytes())
    text = data.decode()
    return text[: text.rfind("\n") + 1].splitlines()


def check() -> int:
    with tempfile.TemporaryDirectory() as tmp:
        fresh = Path(tmp)
        build(fresh)
        ok = True
        for tape in ("fixture", "league"):
            want = sorted(p.name for p in (fresh / tape).iterdir())
            have = sorted(p.name for p in (TESTDATA / tape).iterdir()) if (TESTDATA / tape).is_dir() else []
            if want != have:
                print(f"DIFFER {tape}: file names ({len(want)} written, {len(have)} committed)")
                ok = False
                continue
            for name in want:
                a, b = fresh / tape / name, TESTDATA / tape / name
                same = a.read_bytes() == b.read_bytes() if name.endswith(".csv") else lines_of(a) == lines_of(b)
                if not same:
                    print(f"DIFFER {tape}/{name}")
                    ok = False
        print("OK" if ok else "FAILED: run tools/tapegen.py and commit testdata/")
        return 0 if ok else 1


def main(argv: list[str] | None = None) -> int:
    p = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    p.add_argument("--check", action="store_true", help="compare the committed tapes with a fresh build")
    p.add_argument("--out", type=Path, default=TESTDATA)
    a = p.parse_args(argv)
    if a.check:
        return check()
    for tape in ("fixture", "league"):
        d = a.out / tape
        if d.is_dir():
            for f in d.iterdir():
                f.unlink()
    written = build(a.out)
    for tape, files in written.items():
        records = sum(len(lines_of(f)) for f in files)
        size = sum(f.stat().st_size for f in files)
        print(f"{tape}: {len(files)} segments, {records} complete lines, {size / 1000:.0f} kB")
    return 0


if __name__ == "__main__":
    sys.exit(main())
