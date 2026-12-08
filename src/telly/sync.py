"""The hourly job: refresh the catalog when it's old, work out the channels (packages
included), and top up every channel's schedule. Runs under a lock, so a sync and a
rebuild never write at once."""

import fcntl
import json
import os
import time
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field

from telly import channels, config, favourites, live, packages, pluto, schedule
from telly.catalog import Catalog
from telly.channels import Channel
from telly.jellyfin import Jellyfin, JellyfinError, fetch_catalog, read_credentials

LINEUP_FILE = config.STATE_DIR / "channels.json"  # the channels as the last sync made them
HEALTH_FILE = config.STATE_DIR / "health.json"  # how the last syncs went
STALE_SECONDS = 2 * 3600  # the timer runs hourly: two missed is a problem


@contextmanager
def locked() -> Iterator[None]:
    config.STATE_DIR.mkdir(parents=True, exist_ok=True)
    with config.LOCK_FILE.open("w") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        yield


def fetch() -> Catalog:
    """A fresh catalog from Jellyfin."""
    user, password = read_credentials(config.CREDENTIALS_FILE)
    with Jellyfin(config.JELLYFIN_URL, user, password, device="homehub-sync") as jf:
        return fetch_catalog(jf)


def catalog(refresh: bool = False, now: float | None = None) -> tuple[Catalog, str | None]:
    """The catalog, fetched again when asked or older than refresh_minutes; the saved copy
    (and a warning) when Jellyfin can't be reached."""
    now = time.time() if now is None else now
    saved = Catalog.load(config.CATALOG_FILE) if config.CATALOG_FILE.exists() else None
    if saved and not refresh and now - saved.fetched < config.CATALOG_MAX_AGE:
        return saved, None
    try:
        fresh = fetch()
    except (JellyfinError, OSError) as error:
        if saved is None:
            raise
        age = (now - saved.fetched) / 3600
        return saved, f"{error}; using the catalog from {age:.0f} h ago"
    fresh.save(config.CATALOG_FILE)
    return fresh, None


def resolve(lineup: channels.Lineup, cat: Catalog, now: float) -> list[Channel]:
    """Every channel: the hand-made ones and the packages', by number."""
    numbers = packages.load_numbers(config.NUMBERS_FILE)
    before = json.dumps(numbers, sort_keys=True)
    made = packages.expand(lineup.packages, lineup.channels, cat, numbers, now)
    if json.dumps(numbers, sort_keys=True) != before:
        packages.save_numbers(config.NUMBERS_FILE, numbers)
    taken = {c.number for c in lineup.channels + made}
    liked = [c for c in favourites.channels(cat) if c.number not in taken]
    return sorted(lineup.channels + made + liked, key=lambda c: c.number)


@dataclass
class Report:
    channels: list[Channel]
    changed: list[int] = field(default_factory=list)
    warning: str | None = None


def run(
    now: float | None = None, refresh: bool = False, rebuild: set[int] | None = None
) -> Report:
    """Sync everything; ``rebuild`` lists channels to plan afresh from the end of what's on."""
    now = time.time() if now is None else now
    with locked():
        lineup = channels.load(config.CHANNELS_FILE)
        cat, warning = catalog(refresh, now)
        every = resolve(lineup, cat, now)
        _follow_numbers(every)
        report = Report(every, warning=warning)
        for channel in every:
            path = config.SCHEDULE_DIR / f"{channel.number}.jsonl"
            if schedule.extend(channel, cat, path, now, config.AHEAD_SECONDS, config.TIMEZONE,
                               rebuild=bool(rebuild) and channel.number in rebuild):
                report.changed.append(channel.number)
        for channel in lineup.live:
            path = config.SCHEDULE_DIR / f"{channel.number}.jsonl"
            if live.top_up(path, channel.number, now, config.AHEAD_SECONDS):
                report.changed.append(channel.number)
        try:
            plutos = _pluto(lineup, every, now)
        except Exception as error:  # Pluto's services change; never let them stop a sync
            plutos = []
            warning = warning or f"Pluto TV: {error}"
            report.warning = warning
        live.fetch_logos([(c.number, c.logo) for c in lineup.live]
                         + [(p["number"], p["logo"]) for p in plutos], config.LOGO_DIR)
        keep = {f"{c.number}.jsonl" for c in [*every, *lineup.live]}
        keep |= {f"{p['number']}.jsonl" for p in plutos}
        for path in config.SCHEDULE_DIR.glob("*.jsonl"):
            if path.name not in keep:
                path.unlink()
        _save_lineup(lineup, every, plutos)
        save_health(synced=now, warning=warning, failed=None)
    return report


def load_health() -> dict:
    try:
        return json.loads(HEALTH_FILE.read_text())
    except (FileNotFoundError, ValueError):
        return {}


def save_health(**changes) -> None:
    health = load_health() | changes
    HEALTH_FILE.parent.mkdir(parents=True, exist_ok=True)
    tmp = HEALTH_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(health))
    os.replace(tmp, HEALTH_FILE)


def problem(now: float | None = None) -> str | None:
    """What's wrong with the syncs, in a line; None when they're fine."""
    now = time.time() if now is None else now
    health = load_health()
    synced = health.get("synced")
    if health.get("failed") and (not synced or health["failed"]["at"] > synced):
        return f"sync failing: {health['failed']['problem']}"
    if synced is None:
        return None
    if now - synced > STALE_SECONDS:
        return f"no sync for {(now - synced) / 3600:.0f} h"
    return health.get("warning")


def views(lineup: channels.Lineup, every: list[Channel], plutos: list[dict] = ()) -> list[dict]:
    """Each view's channel numbers, in order: its channels as listed, then its packages'.
    With no views set, one: every channel."""
    if not lineup.views:
        return [{"name": "All channels", "channels": [c.number for c in every]}]
    out = []
    for view in lineup.views:
        numbers = list(view.channels)
        for package in view.packages:
            numbers += [c.number for c in every if c.package == package]
        if view.live:
            numbers += [c.number for c in lineup.live]
        if view.pluto:
            numbers += [p["number"] for p in plutos]
        out.append({"name": view.name, "channels": numbers})
    keyed = {f"live:{c.number}": c.number for c in lineup.live}
    keyed |= {f"pluto:{p['id']}": p["number"] for p in plutos}
    out.append({"name": favourites.VIEW, "favourites": True,
                "channels": [c.number for c in every if c.package == favourites.PACKAGE]
                + [keyed[k] for k in favourites.liked_channels() if k in keyed]})
    return out


def kind(lineup: channels.Lineup, channel: Channel) -> str:
    """What a channel is, for its colour in the guide: own (hand-made), network, show,
    series (a series-only package), movies (a films-only package) or mixed. Live channels
    are "live"."""
    if channel.package == favourites.PACKAGE:
        return "favourite"
    package = next((p for p in lineup.packages if p.name == channel.package), None)
    if package is None:
        return "own"
    if package.make == "network":
        return "network"
    if package.make == "show":
        return "show"
    return {"series": "series", "movie": "movies"}.get(package.type or "", "mixed")


def _follow_numbers(every: list[Channel]) -> None:
    """A package channel whose number changed takes its schedule with it, so it carries on
    where it was rather than starting again (numbers follow the alphabet, so a new show
    moves the ones after it)."""
    try:
        before = saved_lineup()["channels"]
    except (FileNotFoundError, KeyError, ValueError):
        return
    was = {(c["package"], c["name"]): c["number"] for c in before if c.get("package")}
    moves = {}
    for c in every:
        old = was.get((c.package, c.name)) if c.package else None
        if old is not None and old != c.number:
            moves[old] = c.number
    if not moves:
        return
    staged = {}
    for old, new in moves.items():  # two steps, so a swap or a shuffle along can't clobber
        path = config.SCHEDULE_DIR / f"{old}.jsonl"
        if path.exists():
            temp = path.with_suffix(".moving")
            os.replace(path, temp)
            staged[new] = temp
    for new, temp in staged.items():
        os.replace(temp, config.SCHEDULE_DIR / f"{new}.jsonl")


def _pluto(lineup: channels.Lineup, every: list[Channel], now: float) -> list[dict]:
    """Pluto TV's channels, numbered alphabetically from [pluto] first, with their listings
    written as schedules. When Pluto can't be reached, the last list and listings stand."""
    if lineup.pluto is None:
        return []
    taken = {c.number for c in every} | {c.number for c in lineup.live}
    rows, number = [], lineup.pluto
    for channel in pluto.channels():
        while number in taken:
            number += 1
        rows.append(channel | {"number": number})
        number += 1
    try:
        listed = pluto.listings([r["id"] for r in rows], now)
    except pluto.PlutoError:
        listed = {}
    for row in rows:
        path = config.SCHEDULE_DIR / f"{row['number']}.jsonl"
        got = listed.get(row["id"])
        if got is None:
            header, have = schedule.load(path)
            got = [a for a in have if a.name != "Live"] if header.get("pluto") == row["id"] else []
        schedule.save(path, {"pluto": row["id"]},
                      live.fill(row["number"], got, now, config.AHEAD_SECONDS))
    return rows


def _save_lineup(lineup: channels.Lineup, every: list[Channel], plutos: list[dict] = ()) -> None:
    data = {
        "rooms": lineup.rooms,
        "views": views(lineup, every, plutos),
        "channels": [
            {"number": c.number, "name": c.name, "package": c.package, "dark": c.dark,
             "kind": kind(lineup, c),
             "rooms": sorted(c.rooms) if c.rooms is not None else None}
            for c in every
        ] + [
            {"number": c.number, "name": c.name, "package": None, "dark": False,
             "kind": "live", "url": c.url, "key": f"live:{c.number}",
             "rooms": sorted(c.rooms) if c.rooms is not None else None}
            for c in lineup.live
        ] + [
            {"number": p["number"], "name": p["name"], "package": None, "dark": False,
             "kind": "pluto", "pluto": p["id"], "key": f"pluto:{p['id']}",
             "group": p.get("group", ""), "rooms": None}
            for p in plutos
        ],
    }
    tmp = LINEUP_FILE.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=1))
    os.replace(tmp, LINEUP_FILE)


def saved_lineup() -> dict:
    """The channels as the last sync made them."""
    return json.loads(LINEUP_FILE.read_text())
