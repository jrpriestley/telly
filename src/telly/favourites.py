"""The house's favourites: liked films and series, and liked live and Pluto TV channels,
one list for every TV. Each liked series gets its own channel, in order; liked films share
one channel; a liked channel joins the Favourites view as it is."""

import json
import os
import threading
from pathlib import Path

from telly import config
from telly.catalog import Catalog, sort_name
from telly.channels import Channel, Rule
from telly.packages import show_name

PACKAGE = "Favourites"
VIEW = "Favourites"
MOVIES_NUMBER = 500
FIRST_SHOW = 501

_lock = threading.Lock()


def load(path: Path | None = None) -> dict:
    """{"titles": {title id: channel number or 0 (a film)}}."""
    try:
        data = json.loads((path or config.FAVOURITES_FILE).read_text())
    except (FileNotFoundError, ValueError):
        data = {}
    data.setdefault("titles", {})
    return data


def _save(data: dict, path: Path | None = None) -> None:
    path = path or config.FAVOURITES_FILE
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(data, indent=1, sort_keys=True))
    os.replace(tmp, path)


def liked(title: str, path: Path | None = None) -> bool:
    return title in load(path)["titles"]


def liked_channels(path: Path | None = None) -> list[str]:
    """Liked live and Pluto channels by key ("live:<number>", "pluto:<id>"), as liked."""
    return list(load(path).get("channels", []))


def set_channel_liked(key: str, on: bool, path: Path | None = None) -> bool:
    """Like or unlike a live or Pluto channel; True when that changed anything."""
    with _lock:
        data = load(path)
        keys = data.setdefault("channels", [])
        if on == (key in keys):
            return False
        if on:
            keys.append(key)
        else:
            keys.remove(key)
        _save(data, path)
        return True


def set_liked(title: str, kind: str, on: bool, path: Path | None = None) -> bool:
    """Like or unlike a film or series; True when that changed anything."""
    with _lock:
        data = load(path)
        titles = data["titles"]
        if on == (title in titles):
            return False
        if on:
            if kind == "series":
                taken = set(titles.values())
                number = FIRST_SHOW
                while number in taken:
                    number += 1
                titles[title] = number
            else:
                titles[title] = 0
        else:
            del titles[title]
        _save(data, path)
        return True


def channels(cat: Catalog, path: Path | None = None) -> list[Channel]:
    titles = load(path)["titles"]
    made = []
    films = [t for t in titles if t in cat.titles and cat.titles[t].kind == "movie"]
    if films:
        made.append(_channel(MOVIES_NUMBER, "Favourite movies", {"id": films}, "shuffle"))
    shows = sorted((cat.titles[t] for t, number in titles.items()
                    if number and t in cat.titles and cat.titles[t].kind == "series"),
                   key=lambda found: (sort_name(show_name(found.name)), found.name))
    for number, found in enumerate(shows, FIRST_SHOW):  # alphabetical, like the packages
        made.append(_channel(number, show_name(found.name), {"id": [found.id]}, "sequential"))
    return made


def _channel(number: int, name: str, source: dict, order: str) -> Channel:
    return Channel(number=number, name=name, rooms=None, rule=Rule((source,), (), order),
                   package=PACKAGE)
