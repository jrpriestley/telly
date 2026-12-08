"""The ``telly`` command.

    telly channels [--room R]          the channels, with what's on each now
    telly guide [CH] [--hours N]       the schedule, from now (default: every channel, 3 h)
    telly sync [--refresh]             top up every schedule (the hourly timer runs this)
    telly rebuild CH... | all          plan afresh from the end of what's on now
    telly check [--networks] [--genres]  channels.toml valid? what each channel would take
    telly rooms                        the rooms, their TVs and how many channels each gets
    telly serve                        answer the TVs (telly.service runs this)
    telly tv-link [--new]              the TVs' key (--new replaces it; the old one stops working)
"""

import argparse
import datetime as dt
import sys
import time

from telly import __version__, channels, config, packages, ratings, schedule, sync
from telly.jellyfin import JellyfinError
from telly.sources import select


def _clock(t: float, today: dt.date) -> str:
    when = dt.datetime.fromtimestamp(t, config.TIMEZONE)
    return when.strftime("%H:%M") if when.date() == today else when.strftime("%a %H:%M")


def _today(now: float) -> dt.date:
    return dt.datetime.fromtimestamp(now, config.TIMEZONE).date()


def _lineup() -> dict:
    try:
        return sync.saved_lineup()
    except FileNotFoundError:
        sys.exit("telly: no schedule yet; run `sudo telly sync`")


def cmd_channels(args: argparse.Namespace) -> None:
    now, lineup = time.time(), _lineup()
    today = _today(now)
    width = max((len(c["name"]) for c in lineup["channels"]), default=4)
    for ch in lineup["channels"]:
        if args.room and ch["rooms"] is not None and args.room not in ch["rooms"]:
            continue
        current, _ = schedule.on_at(config.SCHEDULE_DIR / f"{ch['number']}.jsonl", now)
        on = f"{current.label}  (until {_clock(current.end, today)})" if current else "-"
        if ch["dark"]:
            on = "dark: its package's network or genre has gone"
        print(f"{ch['number']:>5}  {ch['name']:<{width}}  {on}")


def cmd_guide(args: argparse.Namespace) -> None:
    now, lineup = time.time(), _lineup()
    today = _today(now)
    wanted = set(args.channel)
    known = {c["number"] for c in lineup["channels"]}
    if wanted - known:
        sys.exit(f"telly: no channel {', '.join(map(str, sorted(wanted - known)))}")
    for ch in lineup["channels"]:
        if wanted and ch["number"] not in wanted:
            continue
        print(f"{ch['number']:>5}  {ch['name']}")
        path = config.SCHEDULE_DIR / f"{ch['number']}.jsonl"
        for airing in schedule.window(path, now, now + args.hours * 3600):
            print(f"       {_clock(airing.start, today):>9}  {airing.label}")


def cmd_sync(args: argparse.Namespace, rebuild: set[int] | None = None) -> None:
    try:
        report = sync.run(refresh=args.refresh, rebuild=rebuild)
    except channels.ChannelsError as error:
        sync.save_health(failed={"at": time.time(),
                                 "problem": f"{config.CHANNELS_FILE} has problems"})
        sys.exit(f"telly: {config.CHANNELS_FILE} has problems:\n{error}")
    except (JellyfinError, OSError) as error:
        sync.save_health(failed={"at": time.time(), "problem": str(error)})
        sys.exit(f"telly: {error}")
    if report.warning:
        print(f"telly: {report.warning}", file=sys.stderr)
    print(f"{len(report.channels)} channels; {len(report.changed)} schedules changed")


def cmd_rebuild(args: argparse.Namespace) -> None:
    lineup = _lineup()
    known = {c["number"] for c in lineup["channels"]}
    if args.channel == ["all"]:
        wanted = known
    else:
        try:
            wanted = {int(c) for c in args.channel}
        except ValueError:
            sys.exit("telly: rebuild takes channel numbers, or all")
        if wanted - known:
            sys.exit(f"telly: no channel {', '.join(map(str, sorted(wanted - known)))}")
    args.refresh = False
    cmd_sync(args, rebuild=wanted)


def cmd_check(args: argparse.Namespace) -> None:
    try:
        lineup = channels.load(config.CHANNELS_FILE)
    except channels.ChannelsError as error:
        sys.exit(f"{config.CHANNELS_FILE} has problems:\n{error}")
    try:
        cat, warning = sync.catalog(refresh=True)
    except (JellyfinError, OSError) as error:
        sys.exit(f"telly: {error}")
    if warning:
        print(f"telly: {warning}", file=sys.stderr)
    films = sum(t.kind == "movie" for t in cat.titles.values())
    print(f"{config.CHANNELS_FILE}: fine. Jellyfin: {films} films, "
          f"{len(cat.titles) - films} series.\n")
    synced = sync.load_health().get("synced")
    trouble = sync.problem()
    print(f"Last sync: {time.strftime('%a %H:%M', time.localtime(synced)) if synced else 'never'}"
          f"{'; ' + trouble if trouble else ''}.\n")
    for ch in lineup.channels:
        rules = ([("", ch.rule)] if ch.rule else []) + [
            (f" block {i + 1}", b.rule) for i, b in enumerate(ch.blocks)]
        for label, rule in rules:
            found = select(cat, rule.sources, rule.exclude, ch.rating_max, ch.allow_unrated)
            note = "" if found else "  <- nothing matches: off air"
            print(f"{ch.number:>5}  {ch.name}{label}: {_count(found)}{note}")
    for package in lineup.packages:
        made = packages.groups(package, cat)
        print(f"\npackage {package.name!r}: {len(made)} channels from {package.numbers}")
        for group, members in made.items():
            extra = f" ({', '.join(members)})" if members != (group,) else ""
            print(f"       {group}{extra}")
    every = sync.resolve(lineup, cat, time.time()) if lineup.views else []
    in_views = {n for v in sync.views(lineup, every) for n in v["channels"]} if every else set()
    stray = [f"{c.number} {c.name}" for c in every if c.number not in in_views]
    if stray:
        print(f"\nin no view, so no TV can reach them: {', '.join(stray)}")
    odd = sorted({t.rating for t in cat.titles.values() if not ratings.known(t.rating)})
    if odd:
        print(f"\nratings the ladder doesn't know (treated as unrated): {', '.join(odd)}")
    unrated = sorted(t.name for t in cat.titles.values() if ratings.level(t.rating) is None)
    if unrated:
        print(f"unrated ({len(unrated)}; off channels with a rating_max): {', '.join(unrated)}")
    gaps = metadata_gaps(cat)
    if gaps:
        print("\nmissing in Jellyfin (fix it there, e.g. Identify or Refresh metadata):")
        for what, names in gaps.items():
            print(f"  no {what} ({len(names)}): {', '.join(names)}")
    if args.networks:
        _counts("networks (series)", [n for t in cat.titles.values() if t.kind == "series"
                                      for n in t.networks])
    if args.genres:
        _counts("genres (films and series)", [g for t in cat.titles.values() for g in t.genres])


def metadata_gaps(cat) -> dict[str, list[str]]:
    """Titles that genre channels, network channels or More like this can't place well."""
    titles = sorted(cat.titles.values(), key=lambda t: t.name.casefold())
    found = {
        "genres": [t.name for t in titles if not t.genres],
        # Jellyfin never has keywords for series, so only films are checked
        "keywords": [t.name for t in titles if t.kind == "movie" and not t.tags],
        "network": [t.name for t in titles if t.kind == "series" and not t.networks],
        "cast": [t.name for t in titles if not t.people],
        "year": [t.name for t in titles if not t.year],
    }
    return {what: names for what, names in found.items() if names}


def _count(titles: list) -> str:
    films = sum(t.kind == "movie" for t in titles)
    return f"{films} films, {len(titles) - films} series"


def _counts(what: str, names: list[str]) -> None:
    counts: dict[str, int] = {}
    for name in names:
        counts[name] = counts.get(name, 0) + 1
    print(f"\n{what}:")
    for name, count in sorted(counts.items(), key=lambda kv: (-kv[1], kv[0].casefold())):
        print(f"  {count:>4}  {name}")


def cmd_rooms(_args: argparse.Namespace) -> None:
    lineup = _lineup()
    for room, address in lineup["rooms"].items():
        count = sum(c["rooms"] is None or room in c["rooms"] for c in lineup["channels"])
        print(f"{room:<10} {address:<15} {count} channels")


def cmd_serve(_args: argparse.Namespace) -> None:
    from telly import server  # the web stack, only when serving

    server.serve()


def cmd_tv_link(args: argparse.Namespace) -> None:
    from telly import server

    try:
        key = None if args.new else server.read_tv_key()
        key = key or server.new_tv_key()
    except PermissionError:
        sys.exit("telly: the key is root's: run with sudo")
    print(f"https://homehub:{config.BIND_ADDRESS[1]}  key: {key}")


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(prog="telly", description="The house's own TV channels.")
    parser.add_argument("--version", action="version", version=f"telly {__version__}")
    commands = parser.add_subparsers(dest="command", required=True)
    p = commands.add_parser("channels", help="the channels, with what's on now")
    p.add_argument("--room", help="only the channels this room gets")
    p.set_defaults(run=cmd_channels)
    p = commands.add_parser("guide", help="the schedule, from now")
    p.add_argument("channel", nargs="*", type=int)
    p.add_argument("--hours", type=float, default=3)
    p.set_defaults(run=cmd_guide)
    p = commands.add_parser("sync", help="top up every schedule (hourly)")
    p.add_argument("--refresh", action="store_true", help="read Jellyfin again first")
    p.set_defaults(run=cmd_sync)
    p = commands.add_parser("rebuild", help="plan afresh from the end of what's on now")
    p.add_argument("channel", nargs="+", help="channel numbers, or all")
    p.set_defaults(run=cmd_rebuild)
    p = commands.add_parser("check", help="check channels.toml against Jellyfin")
    p.add_argument("--networks", action="store_true", help="list the series' networks")
    p.add_argument("--genres", action="store_true", help="list the genres")
    p.set_defaults(run=cmd_check)
    p = commands.add_parser("rooms", help="the rooms and their TVs")
    p.set_defaults(run=cmd_rooms)
    p = commands.add_parser("serve", help="answer the TVs")
    p.set_defaults(run=cmd_serve)
    p = commands.add_parser("tv-link", help="the TVs' address and key")
    p.add_argument("--new", action="store_true", help="a new key; the old one stops working")
    p.set_defaults(run=cmd_tv_link)
    args = parser.parse_args(argv)
    args.run(args)


if __name__ == "__main__":
    main()
