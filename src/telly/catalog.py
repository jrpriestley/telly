"""What Jellyfin holds, as telly schedules from it: films and series, with episodes.

A refresh (jellyfin.fetch_catalog) saves it to catalog.json, so scheduling works on
the last copy when Jellyfin is down.
"""

import json
import os
from dataclasses import asdict, dataclass, field
from pathlib import Path

ARTICLES = ("the ", "a ", "an ")


def sort_name(name: str) -> str:
    """As Jellyfin sorts: "The Angry Birds Movie" under A."""
    folded = name.casefold()
    for article in ARTICLES:
        if folded.startswith(article):
            return folded[len(article):]
    return folded


@dataclass(frozen=True)
class Episode:
    id: str
    name: str
    season: int
    number: int
    runtime: int  # seconds
    premiere: str = ""  # ISO date, when Jellyfin knows it
    credits: int = 0  # seconds in, where the end credits start; 0: not known

    @property
    def place(self) -> tuple[int, int]:
        return (self.season, self.number)


@dataclass(frozen=True)
class Title:
    """A film or a series: what a channel's sources pick."""

    id: str
    kind: str  # "movie" or "series"
    name: str
    year: int | None = None
    rating: str | None = None
    premiere: str = ""
    added: str = ""  # ISO date it reached Jellyfin; a series': its newest episode's
    runtime: int = 0  # a film's, in seconds
    credits: int = 0  # a film's: seconds in, where the end credits start; 0: not known
    genres: tuple[str, ...] = ()
    networks: tuple[str, ...] = ()  # Jellyfin's Studios: a series' network, a film's studios
    tags: tuple[str, ...] = ()
    people: tuple[str, ...] = ()
    libraries: tuple[str, ...] = ()
    collections: tuple[str, ...] = ()
    episodes: tuple[Episode, ...] = field(default=())  # in order: season, then number

    @property
    def playable(self) -> bool:
        return bool(self.episodes) if self.kind == "series" else self.runtime > 0

    def episode_after(self, place: tuple[int, int] | None) -> Episode:
        """The episode after ``place`` (season, number), from the start again after the last."""
        if place is not None:
            for episode in self.episodes:
                if episode.place > tuple(place):
                    return episode
        return self.episodes[0]


@dataclass
class Catalog:
    titles: dict[str, Title]
    fetched: float = 0.0

    def __post_init__(self) -> None:
        self.items = {t.id for t in self.titles.values() if t.kind == "movie"} | {
            e.id for t in self.titles.values() for e in t.episodes
        }

    def has_item(self, item_id: str) -> bool:
        return item_id in self.items

    def save(self, path: Path) -> None:
        path.parent.mkdir(parents=True, exist_ok=True)
        data = {"fetched": self.fetched, "titles": [asdict(t) for t in self.titles.values()]}
        tmp = path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data))
        os.replace(tmp, path)

    @classmethod
    def load(cls, path: Path) -> "Catalog":
        data = json.loads(path.read_text())
        titles = {}
        for raw in data["titles"]:
            episodes = tuple(Episode(**e) for e in raw.pop("episodes"))
            fields = {k: tuple(v) if isinstance(v, list) else v for k, v in raw.items()}
            titles[raw["id"]] = Title(**fields, episodes=episodes)
        return cls(titles, data.get("fetched", 0.0))
