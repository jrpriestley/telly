"""The schedule: what's on every channel, settled ahead on homehub.

Each channel's airings are kept in ``<number>.jsonl``: a header line (the channel's
fingerprint, and ``carry``: where each series and rotation had got to when older
airings were dropped), then one airing a line, in time order, with no gaps.

The rules (spec, "The schedule"):
- Settled ahead: ``extend`` tops each channel up to ``ahead`` seconds past now.
- Fixed once settled: a changed channel keeps the airing on now and is rebuilt from
  its end; an item gone from Jellyfin ends its airing now (or drops it, if still to
  come) and the schedule carries on from there. Nothing on air is ever reshuffled.
- New content joins within hours: when what a channel takes changes (something added
  to Jellyfin, or aged out of "added"), the next ``FIRM`` seconds stay as promised and
  everything after is planned again, with the new titles in it. Off air is no
  promise: it ends now, and the channel fills from there.
- Deterministic: every random choice is seeded by the channel and the time it fills,
  so rebuilding from the same point gives the same schedule.
- Where a series has got to, and each rotation's place, are read from the airings
  themselves (plus carry), so dropping planned airings also undoes their progress.
"""

import datetime as dt
import hashlib
import json
import math
import os
import random
import threading
from dataclasses import asdict, dataclass, replace
from pathlib import Path
from zoneinfo import ZoneInfo

from telly.catalog import Catalog, Episode, Title
from telly.channels import Channel, Rule
from telly.sources import select

HALF_HOUR = 1800
OFF_CHUNK = 6 * 3600  # an off-air stretch is split so the guide shows it in pieces
MIN_CUT = 300  # under 5 minutes left before a cut: off air rather than a sliver
BREAK = 4  # seconds between one programme and the next: the TVs' break, so nothing is cut
WEEK = 7 * 86400
FIRM = 6 * 3600  # the guide's first screen: kept as shown when new content arrives


@dataclass(frozen=True)
class Airing:
    start: int  # epoch seconds
    end: int
    kind: str  # "movie", "episode" or "off"
    rule: str = ""  # which rule picked it: "main", "block 1", …, "filler"
    title: str = ""  # Jellyfin id of the film or series
    item: str = ""  # Jellyfin id to play: the film or the episode
    name: str = ""  # the film's or the episode's name
    series: str = ""
    season: int = 0
    episode: int = 0
    year: int | None = None
    rating: str | None = None

    def to_json(self) -> dict:
        return {k: v for k, v in asdict(self).items() if v not in ("", 0, None) or k == "start"}

    @property
    def label(self) -> str:
        if self.kind == "off":
            return "Off air"
        if self.kind == "episode":
            return f"{self.series} · S{self.season}E{self.episode} {self.name}".rstrip()
        return f"{self.name} ({self.year})" if self.year else self.name


class History:
    """Where things had got to: each series' last episode, each rule's last pick, when each
    film last aired."""

    def __init__(self, carry: dict | None = None):
        carry = carry or {}
        self.series = {k: tuple(v) for k, v in carry.get("series", {}).items()}
        self.rule = {k: tuple(v) for k, v in carry.get("rule", {}).items()}
        self.movies = dict(carry.get("movies", {}))

    def record(self, airing: Airing) -> None:
        if airing.kind == "off" or airing.rule == "filler":
            return
        if airing.kind == "episode":
            self.series[airing.title] = (airing.season, airing.episode)
        else:
            self.movies[airing.title] = airing.start
        self.rule[airing.rule] = (airing.title, airing.item)

    def carry(self) -> dict:
        return {"series": self.series, "rule": self.rule, "movies": self.movies}


@dataclass(frozen=True)
class Slot:
    key: str  # "main" or "block N"
    rule: Rule | None  # None: off air
    until: int  # when the rule in force may next change


def _block_times(channel: Channel, t: int, tz: ZoneInfo) -> list[tuple[int, int, int]]:
    """(start, end, index) of each block's occurrences from the day before t to a week on."""
    day = dt.datetime.fromtimestamp(t, tz).date()
    times = []
    for offset in range(-1, 9):
        date = day + dt.timedelta(days=offset)
        midnight = dt.datetime.combine(date, dt.time(), tz)
        for index, block in enumerate(channel.blocks):
            if date.weekday() in block.days:
                start = midnight + dt.timedelta(minutes=block.start)  # wall-clock time
                end = start + dt.timedelta(minutes=block.minutes)
                times.append((int(start.timestamp()), int(end.timestamp()), index))
    return times


def slot_at(channel: Channel, t: int, tz: ZoneInfo) -> Slot:
    """The rule in force at t (the first block that covers it, else the channel's own)."""
    times = _block_times(channel, t, tz)
    active = min((i for s, e, i in times if s <= t < e), default=None)
    until = min((x for s, e, _ in times for x in (s, e) if x > t), default=t + WEEK)
    if channel.dark:
        return Slot("main", None, until)
    if active is None:
        return Slot("main", channel.rule, until)
    return Slot(f"block {active + 1}", channel.blocks[active].rule, until)


class Picker:
    """Picks each next airing for one channel."""

    def __init__(self, channel: Channel, catalog: Catalog, tz: ZoneInfo):
        self.channel, self.catalog, self.tz = channel, catalog, tz
        self._units: dict[int, list[Title]] = {}  # by id(rule): sources hold dicts, not hashable

    def units(self, rule: Rule) -> list[Title]:
        if id(rule) not in self._units:
            ch = self.channel
            self._units[id(rule)] = select(self.catalog, rule.sources, rule.exclude,
                                           ch.rating_max, ch.allow_unrated)
        return self._units[id(rule)]

    def content(self) -> str:
        """Changes whenever what the channel's rules take changes (titles or episodes)."""
        ch = self.channel
        rules = ([ch.rule] if ch.rule else []) + [b.rule for b in ch.blocks]
        taken = [[(t.id, len(t.episodes)) for t in self.units(r)] for r in rules]
        filler = select(self.catalog, ch.filler, (), ch.rating_max, ch.allow_unrated)
        taken.append([(t.id, len(t.episodes)) for t in filler])
        return hashlib.sha256(json.dumps(taken).encode()).hexdigest()[:16]

    def next(self, t: int, history: History) -> Airing:
        slot = slot_at(self.channel, t, self.tz)
        units = self.units(slot.rule) if slot.rule else []
        if not units:
            return Airing(t, min(slot.until, t + OFF_CHUNK), "off", slot.key)
        airing = self._choose(slot, units, t, history)
        if airing.end > slot.until and slot_at(self.channel, slot.until, self.tz).key != slot.key:
            if self.channel.pad == "cut":
                if slot.until - t >= MIN_CUT:
                    return replace(airing, end=slot.until)
                return Airing(t, slot.until, "off", slot.key)
            if self.channel.pad == "filler":
                return self._filler(t, slot.until)
        return airing

    def _choose(self, slot: Slot, units: list[Title], t: int, history: History) -> Airing:
        order, last = slot.rule.order, history.rule.get(slot.key)
        if order == "chronological":
            items = sorted(
                ((e.premiere if e else "") or u.premiere or f"{u.year or 9999:04d}",
                 u.name.casefold(), e.place if e else (0, 0), u.id, e)
                for u in units for e in (u.episodes or [None])
            )
            ids = [(i[3], i[4].id if i[4] else i[3]) for i in items]
            at = (ids.index(last) + 1) % len(ids) if last in ids else 0
            _, _, _, title_id, episode = items[at]
            return _airing(self.catalog.titles[title_id], episode, t, slot.key)
        if order == "sequential":
            ids = [u.id for u in units]
            at = (ids.index(last[0]) + 1) % len(ids) if last and last[0] in ids else 0
            title = units[at]
        else:
            title = self._shuffle(units, t, history, last[0] if last else None)
        episode = title.episode_after(history.series.get(title.id)) if title.episodes else None
        return _airing(title, episode, t, slot.key)

    def _shuffle(self, units: list[Title], t: int, history: History, last: str | None) -> Title:
        """Any of them, at random, but not what just aired and no film inside no_repeat_days;
        when every film is that recent, the one that aired longest ago."""
        others = [u for u in units if u.id != last] or units
        gap = self.channel.no_repeat_days * 86400
        fresh = [u for u in others
                 if u.kind != "movie" or t - history.movies.get(u.id, -math.inf) >= gap]
        if fresh:
            return random.Random(f"{self.channel.number}:{t}").choice(fresh)
        return min(others, key=lambda u: (history.movies.get(u.id, 0), u.id))

    def _filler(self, t: int, until: int) -> Airing:
        """The longest filler that fits before ``until``, else off air until then."""
        ch = self.channel
        fits = [
            (e.runtime if e else u.runtime, u, e)
            for u in select(self.catalog, ch.filler, (), ch.rating_max, ch.allow_unrated)
            for e in (u.episodes or [None])
            if (e.runtime if e else u.runtime) <= until - t
        ]
        if not fits:
            return Airing(t, until, "off", "filler")
        _, title, episode = max(fits, key=lambda f: (f[0], f[1].id, f[2].id if f[2] else ""))
        return _airing(title, episode, t, "filler")


def _airing(title: Title, episode: Episode | None, t: int, rule: str) -> Airing:
    if episode is None:
        return Airing(t, t + max(title.runtime, 60), "movie", rule, title.id, title.id, title.name,
                      year=title.year, rating=title.rating)
    return Airing(t, t + max(episode.runtime, 60), "episode", rule, title.id, episode.id,
                  episode.name, title.name, episode.season, episode.number, title.year,
                  title.rating)


# The files


_loaded: dict[Path, tuple[tuple[int, int], dict, list[Airing]]] = {}
_loaded_lock = threading.Lock()


def load(path: Path) -> tuple[dict, list[Airing]]:
    """A schedule, parsed once per change to its file; callers get their own lists."""
    try:
        stat = path.stat()
    except FileNotFoundError:
        return {}, []
    stamp = (stat.st_mtime_ns, stat.st_size)
    with _loaded_lock:
        hit = _loaded.get(path)
    if hit is None or hit[0] != stamp:
        try:
            lines = path.read_text().splitlines()
        except FileNotFoundError:
            return {}, []
        header = json.loads(lines[0]) if lines else {}
        airings = [Airing(**json.loads(line)) for line in lines[1:] if line]
        hit = (stamp, header, airings)
        with _loaded_lock:
            _loaded[path] = hit
    return json.loads(json.dumps(hit[1])), list(hit[2])


def save(path: Path, header: dict, airings: list[Airing]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    with tmp.open("w") as out:
        out.write(json.dumps(header) + "\n")
        for airing in airings:
            out.write(json.dumps(airing.to_json()) + "\n")
    os.replace(tmp, path)


def extend(
    channel: Channel,
    catalog: Catalog,
    path: Path,
    now: float,
    ahead: int,
    tz: ZoneInfo,
    rebuild: bool = False,
) -> bool:
    """Top the channel's schedule up to ``now + ahead``; True if the file changed.

    ``rebuild`` (or a changed channel) keeps what's on now and plans afresh from its end.
    """
    now = int(now)
    header, airings = load(path)
    picker = Picker(channel, catalog, tz)
    content = picker.content()
    changed = False
    if rebuild or header.get("fingerprint") != channel.fingerprint:
        airings = _off_air_ends(now, [a for a in airings if a.start <= now])
        header["fingerprint"] = channel.fingerprint
        header["content"] = content
        changed = True
    elif header.get("content") != content:
        airings = _off_air_ends(now, [a for a in airings if a.start < now + FIRM])
        header["content"] = content
        changed = True
    for i, airing in enumerate(airings):  # gone from Jellyfin
        if airing.item and airing.end > now and not catalog.has_item(airing.item):
            airings = airings[:i] + ([replace(airing, end=now)] if airing.start < now else [])
            changed = True
            break
    history = History(header.get("carry"))
    keep_from = now - (max(channel.no_repeat_days, 1) + 1) * 86400
    old = 0
    while old < len(airings) and airings[old].end <= keep_from:
        history.record(airings[old])
        old += 1
    if old:
        airings = airings[old:]
        changed = True
    header["carry"] = history.carry()
    history = History(header["carry"])
    for airing in airings:
        history.record(airing)
    t = now - now % HALF_HOUR
    if airings:
        last = airings[-1]
        # Down a while: on from the half hour.
        t = max(last.end + (BREAK if last.kind != "off" else 0), t)
    while t < now + ahead:
        airing = picker.next(t, history)
        airings.append(airing)
        history.record(airing)
        t = airing.end + (BREAK if airing.kind != "off" else 0)
        changed = True
    if changed:
        save(path, header, airings)
    return changed


def _off_air_ends(now: int, airings: list[Airing]) -> list[Airing]:
    """Off air is no promise: when a channel is planned again it ends now (or goes, if
    still to come), so the channel fills from now."""
    for i, airing in enumerate(airings):
        if airing.kind == "off" and airing.end > now:
            return airings[:i] + ([replace(airing, end=now)] if airing.start < now else [])
    return airings


def window(path: Path, start: float, end: float) -> list[Airing]:
    """The airings on between ``start`` and ``end``."""
    return [a for a in load(path)[1] if a.end > start and a.start < end]


def on_at(path: Path, t: float) -> tuple[Airing | None, Airing | None]:
    """What's on at t, and what's next."""
    airings = load(path)[1]
    for i, airing in enumerate(airings):
        if airing.start <= t < airing.end:
            return airing, airings[i + 1] if i + 1 < len(airings) else None
    upcoming = [a for a in airings if a.start > t]
    return None, upcoming[0] if upcoming else None
