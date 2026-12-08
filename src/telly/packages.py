"""Packages: a channel per network (series), per genre or decade (films and series
together), or per show (a series with enough seasons to fill a channel). Like sources,
they're rules: a new network, genre, decade or long-running show in Jellyfin gets its
channel at the next refresh.

A package's channels are numbered in alphabetical order (as Jellyfin sorts, past a
leading The, A or An) from its first number, every time, so a new network or show
moves the ones after it along. A channel whose network or genre has gone stays, dark,
for a day before it's removed, so a library rescan doesn't make channels flicker in
and out (numbers.json keeps when each went). One the package skips on purpose goes at
once.
"""

import json
import os
import re
from pathlib import Path

from telly.catalog import Catalog, sort_name
from telly.channels import Channel, Package, Rule
from telly.sources import select

DARK_SECONDS = 86400


def groups(package: Package, catalog: Catalog) -> dict[str, tuple[str, ...]]:
    """Each channel the package would make: its name and the network or genre names it takes,
    for those with at least ``min_items`` films or series."""
    kind = "series" if package.make in ("network", "show") else package.type
    base = {"type": kind} if kind else {}
    titles = select(catalog, (base,), rating_max=package.rating_max,
                    allow_unrated=package.allow_unrated)  # {} takes everything
    into = {m.casefold(): group for group, members in package.merge.items() for m in members}
    skip = {s.casefold() for s in package.skip}
    found: dict[str, set[str]] = {}
    members: dict[str, set[str]] = {}
    include = {name.casefold() for name in package.include}
    for title in titles:
        if package.make == "show":
            seasons = {e.season for e in title.episodes if e.season > 0}
            if len(seasons) < package.min_seasons and title.name.casefold() not in include:
                continue
            names = (title.name,)
        elif package.make == "network":
            names = title.networks
        elif package.make == "genre":
            names = title.genres
        else:
            names = (f"{title.year // 10 * 10}s",) if title.year else ()
        for name in names:
            if name.casefold() in skip:
                continue
            group = into.get(name.casefold(), show_name(name) if package.make == "show" else name)
            found.setdefault(group, set()).add(title.id)
            members.setdefault(group, set()).add(name)
    return {
        group: tuple(sorted(members[group]))
        for group in sorted(found, key=str.casefold)
        if len(found[group]) >= package.min_items
    }


def show_name(series: str) -> str:
    """A show's channel name: the series without Jellyfin's year, "Bluey (2018)" → "Bluey"."""
    return re.sub(r"\s*\((19|20)\d\d\)$", "", series) or series


def load_numbers(path: Path) -> dict:
    try:
        return json.loads(path.read_text())
    except FileNotFoundError:
        return {}


def save_numbers(path: Path, numbers: dict) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(numbers, indent=1, sort_keys=True))
    os.replace(tmp, path)


def expand(
    packages: list[Package], custom: list[Channel], catalog: Catalog, numbers: dict, now: float
) -> list[Channel]:
    """The packages' channels. ``numbers`` ({package: {group: {"number", "gone"}}}) is
    updated in place: groups are numbered alphabetically, gone ones are marked, then
    dropped."""
    taken = {c.number for c in custom}
    for gone in set(numbers) - {p.name for p in packages}:  # a package taken out of the file
        del numbers[gone]
    made: list[Channel] = []
    for package in packages:
        given = numbers.setdefault(package.name, {})
        current = groups(package, catalog)
        for group in current:
            given.setdefault(group, {}).pop("gone", None)
        skipped = {s.casefold() for s in package.skip}
        for group, entry in list(given.items()):
            if group.casefold() in skipped:  # skipped on purpose: no dark day
                del given[group]
            elif group not in current:
                entry.setdefault("gone", now)
                if now - entry["gone"] >= DARK_SECONDS:
                    del given[group]
        number = package.numbers
        for group in sorted(given, key=lambda g: (sort_name(g), g)):
            while number in taken:
                number += 1
            given[group]["number"] = number
            taken.add(number)
        for group, entry in given.items():
            members = current.get(group, (group,))
            if package.make == "show":
                source: dict = {"series": list(members)}
            else:
                source = {package.make: list(members)}
            if package.type and package.make not in ("network", "show"):
                source["type"] = package.type
            if package.make == "network":
                source["type"] = "series"
            made.append(Channel(
                number=entry["number"],
                name=group,
                rooms=package.rooms,
                rule=Rule((source,), (), package.order),
                rating_max=package.rating_max,
                allow_unrated=package.allow_unrated,
                no_repeat_days=package.no_repeat_days,
                package=package.name,
                dark="gone" in entry,
            ))
    numbers_in_use = {c.number for c in custom}
    return sorted((c for c in made if c.number not in numbers_in_use), key=lambda c: c.number)
