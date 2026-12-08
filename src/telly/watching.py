"""What the TVs watch. While playing, a TV reports every minute (and as it leaves) the
item, the channel, where it is in the item and how long it has played since the last
report. That gives two things:

- **Continue** (``resume``): per room, what was left part-way on a channel. Something
  counts once it has played 10 minutes, is 5 minutes in and has 5 minutes or more to go
  (before its end credits, where those are known); it's kept for 14 days, and goes once
  it's finished. On demand, Jellyfin keeps the place (``progress``).
- **Stats** (``stats``): the minutes played, by channel, room and title, from
  ``watched.jsonl``, one line per report.
"""

import json
import os
import threading
import time
from dataclasses import dataclass
from pathlib import Path

from telly import config
from telly.catalog import Catalog

MIN_PLAYED = 10 * 60
MIN_IN = 5 * 60
MIN_LEFT = 5 * 60
KEEP_SECONDS = 14 * 86400
MAX_REPORT = 120  # a report counts at most this much play: a lost one isn't hours
SHOWN = 8  # in Continue watching
LOG_KEEP_SECONDS = 400 * 86400  # the stats look back a year at most
LOG_TRIM_BYTES = 4_000_000


@dataclass(frozen=True)
class Item:
    """A playable item as the catalog has it: a film, or an episode of a series."""

    id: str
    title: str  # the film's or series' id: its art
    kind: str
    name: str
    series: str = ""
    season: int = 0
    episode: int = 0
    year: int | None = None
    rating: str | None = None
    runtime: int = 0
    credits: int = 0

    def to_json(self) -> dict:
        return {"item": self.id, "title": self.title, "kind": self.kind, "name": self.name,
                "series": self.series, "season": self.season, "episode": self.episode,
                "year": self.year or 0, "rating": self.rating or "",
                "runtime_ms": self.runtime * 1000, "credits_ms": self.credits * 1000}

    @property
    def label(self) -> str:
        if self.kind == "episode":
            return f"{self.series} · S{self.season}E{self.episode} {self.name}"
        return f"{self.name} ({self.year})" if self.year else self.name


class Library:
    """Items by id, from the saved catalog, read again when a sync has rewritten it."""

    def __init__(self, path: Path | None = None):
        self.path = path or config.CATALOG_FILE
        self._stamp = None
        self._items: dict[str, Item] = {}
        self._lock = threading.Lock()

    def get(self, item: str) -> Item | None:
        with self._lock:
            try:
                stamp = self.path.stat().st_mtime_ns
            except FileNotFoundError:
                return None
            if stamp != self._stamp:
                self._items = items_of(Catalog.load(self.path))
                self._stamp = stamp
            return self._items.get(item)

    def all(self) -> list[Item]:
        self.get("")
        return list(self._items.values())


def items_of(cat: Catalog) -> dict[str, Item]:
    items = {}
    for t in cat.titles.values():
        if t.kind == "movie":
            items[t.id] = Item(t.id, t.id, "movie", t.name, year=t.year, rating=t.rating,
                               runtime=t.runtime, credits=t.credits)
        for e in t.episodes:
            items[e.id] = Item(e.id, t.id, "episode", e.name, t.name, e.season, e.number,
                               t.year, t.rating, e.runtime, e.credits)
    return items


class Watching:
    def __init__(self, library: Library, resume_file: Path | None = None,
                 log: Path | None = None):
        self.library = library
        self.resume_file = resume_file or config.RESUME_FILE
        self.log = log or config.WATCH_LOG
        self._lock = threading.Lock()

    def report(self, room: str, item: str, channel: int | None, position: float,
               played: float, now: float | None = None) -> None:
        """A TV's report: it is ``position`` seconds into ``item``, having played
        ``played`` seconds since its last report."""
        now = time.time() if now is None else now
        found = self.library.get(item)
        if found is None:
            raise ValueError(f"no item {item}")
        played = max(0.0, min(played, MAX_REPORT))
        with self._lock:
            if played:
                with self.log.open("a") as log:
                    log.write(json.dumps({"t": int(now), "room": room, "ch": channel,
                                          "item": item, "s": round(played)}) + "\n")
                    size = log.tell()
                if size > LOG_TRIM_BYTES:
                    self._trim_log(now)
            rooms = self._load()
            kept = rooms.setdefault(room, {})
            entry = kept.get(item, {"played": 0})
            entry.update(position=int(position), played=entry["played"] + played,
                         at=int(now), ch=channel)
            if self._finished(found, position):
                kept.pop(item, None)
            else:
                kept[item] = entry
            for gone in [i for i, e in kept.items() if now - e["at"] > KEEP_SECONDS]:
                del kept[gone]
            self._save(rooms)

    def forget(self, room: str, item: str) -> None:
        with self._lock:
            rooms = self._load()
            if rooms.get(room, {}).pop(item, None) is not None:
                self._save(rooms)

    def resume(self, room: str, now: float | None = None) -> list[dict]:
        """This room's live part-way items, newest first."""
        now = time.time() if now is None else now
        out = []
        for item_id, entry in self._load().get(room, {}).items():
            if entry.get("ch") is None:  # on demand: Jellyfin keeps its place
                continue
            item = self.library.get(item_id)
            if item is None or now - entry["at"] > KEEP_SECONDS:
                continue
            end = item.credits or item.runtime
            if entry["played"] < MIN_PLAYED or entry["position"] < MIN_IN:
                continue
            if end - entry["position"] < MIN_LEFT:
                continue
            out.append(item.to_json() | {"position_ms": entry["position"] * 1000,
                                         "at": entry["at"] * 1000})
        return sorted(out, key=lambda e: -e["at"])[:SHOWN]

    def _trim_log(self, now: float) -> None:
        """Drop reports older than the stats can ask for."""
        kept = []
        for line in self.log.read_text().splitlines():
            try:
                if json.loads(line)["t"] >= now - LOG_KEEP_SECONDS:
                    kept.append(line)
            except (ValueError, KeyError):
                continue
        tmp = self.log.with_suffix(".tmp")
        tmp.write_text("".join(f"{line}\n" for line in kept))
        os.replace(tmp, self.log)

    def stats(self, days: int, channel_names: dict[int, str],
              now: float | None = None) -> dict:
        """Minutes played in the last ``days`` days: by channel, room and title."""
        now = time.time() if now is None else now
        since = now - days * 86400
        by_channel: dict[str, float] = {}
        by_room: dict[str, float] = {}
        by_title: dict[str, float] = {}
        by_day: dict[str, float] = {}
        total = 0.0
        try:
            lines = self.log.read_text().splitlines()
        except FileNotFoundError:
            lines = []
        for line in lines:
            try:
                row = json.loads(line)
            except ValueError:
                continue
            if row["t"] < since:
                continue
            minutes = row["s"] / 60
            total += minutes
            ch = row.get("ch")
            channel = (f"{ch}  {channel_names.get(ch, '(gone)')}" if ch is not None
                       else "Continue watching")
            by_channel[channel] = by_channel.get(channel, 0) + minutes
            by_room[row["room"]] = by_room.get(row["room"], 0) + minutes
            item = self.library.get(row["item"])
            title = (item.series or item.label) if item else "(gone from Jellyfin)"
            by_title[title] = by_title.get(title, 0) + minutes
            day = time.strftime("%Y-%m-%d", time.localtime(row["t"]))
            by_day[day] = by_day.get(day, 0) + minutes

        def top(counts: dict[str, float]) -> list[tuple[str, float]]:
            return sorted(counts.items(), key=lambda kv: -kv[1])

        return {"days": days, "minutes": total, "channels": top(by_channel),
                "rooms": top(by_room), "titles": top(by_title),
                "by_day": sorted(by_day.items())}

    def _finished(self, item: Item, position: float) -> bool:
        end = item.credits or item.runtime
        return bool(end) and end - position < MIN_LEFT

    def _load(self) -> dict:
        try:
            return json.loads(self.resume_file.read_text())
        except (FileNotFoundError, ValueError):
            return {}

    def _save(self, rooms: dict) -> None:
        tmp = self.resume_file.with_suffix(".tmp")
        tmp.write_text(json.dumps(rooms))
        os.replace(tmp, self.resume_file)
