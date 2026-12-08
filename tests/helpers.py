"""A small catalog to schedule from."""

import datetime as dt
from zoneinfo import ZoneInfo

from telly.catalog import Catalog, Episode, Title

TZ = ZoneInfo("America/Toronto")


def at(text: str) -> int:
    """Epoch seconds for a Toronto wall-clock time, "2026-12-05 19:30"."""
    return int(dt.datetime.fromisoformat(text).replace(tzinfo=TZ).timestamp())


def series(sid: str, name: str, episodes: int = 3, minutes: int = 22, seasons: int = 1,
           **fields) -> Title:
    eps = tuple(
        Episode(f"{sid}-s{s}e{n}", f"Ep {s}.{n}", s, n, minutes * 60)
        for s in range(1, seasons + 1) for n in range(1, episodes + 1)
    )
    fields.setdefault("libraries", ("Shows",))
    return Title(sid, "series", name, episodes=eps, **fields)


def movie(mid: str, name: str, minutes: int = 90, **fields) -> Title:
    fields.setdefault("libraries", ("Movies",))
    return Title(mid, "movie", name, runtime=minutes * 60, **fields)


def catalog(*titles: Title) -> Catalog:
    return Catalog({t.id: t for t in titles}, fetched=at("2026-12-05 12:00"))


def house() -> Catalog:
    return catalog(
        series("b99", "Brooklyn Nine-Nine", 4, genres=("Comedy", "Crime"), networks=("FOX",),
               rating="TV-14", year=2013),
        series("bluey", "Bluey", 5, minutes=7, genres=("Animation", "Family"),
               networks=("ABC Kids",), rating="TV-Y", year=2018),
        series("taskmaster", "Taskmaster", 3, minutes=46, genres=("Comedy",),
               networks=("Channel 4",), rating="14+", year=2015),
        series("sherlock", "Sherlock", 3, minutes=88, genres=("Drama", "Crime"),
               networks=("BBC One",), rating="TV-14", year=2010),
        movie("shrek", "Shrek", 90, genres=("Animation", "Comedy", "Family"), rating="CA-G",
              year=2001),
        movie("alien", "Alien", 117, genres=("Horror", "Science Fiction"), rating="R",
              year=1979),
        movie("up", "Up", 96, genres=("Animation", "Family"), rating="CA-PG", year=2009),
        movie("odd", "Unrated Thing", 80, genres=("Comedy",), rating=None, year=1995),
    )


EXAMPLE = __import__("pathlib").Path(__file__).parent.parent / "channels.example.toml"
# The example, plus a channel only one room gets: rooms are checked even if the house's
# own channels don't use them.
ROOMED = """
[[channel]]
number = 4
name = "Loft Only"
rooms = ["loft"]
sources = [{ genre = "Animation" }]
"""


def write_channels(path) -> None:
    path.write_text(EXAMPLE.read_text().replace("[[package]]", ROOMED + "\n[[package]]", 1))
