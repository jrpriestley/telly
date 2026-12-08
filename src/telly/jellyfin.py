"""Jellyfin's API: sign in, read the libraries into a Catalog, sign out."""

import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import replace
from pathlib import Path

from telly import __version__
from telly.catalog import Catalog, Episode, Title

_TITLE_FIELDS = ("Genres,Studios,OfficialRating,Tags,People,ProductionYear,PremiereDate,"
                 "DateCreated,Chapters")
_PEOPLE = 12  # the first billed: enough for "person" sources


class JellyfinError(Exception):
    def __init__(self, message: str, status: int | None = None):
        super().__init__(message)
        self.status = status  # the HTTP status, when Jellyfin answered


def read_credentials(path: Path) -> tuple[str, str]:
    """The ``user=`` and ``pass=`` lines of a credentials file."""
    values = {}
    for line in path.read_text().splitlines():
        key, sep, value = line.partition("=")
        if sep:
            values[key.strip().lower()] = value.strip().strip("\"'")
    try:
        return values["user"], values["pass"]
    except KeyError as missing:
        raise JellyfinError(f"{path} has no {missing.args[0]}= line") from None


class Jellyfin:
    """A signed-in session; use as a context manager so the session is signed out."""

    def __init__(self, url: str, user: str, password: str, timeout: float = 30,
                 device: str = "homehub"):
        """``device`` names the session in Jellyfin: one per room, so each TV's streams are
        its own (Jellyfin stops a device's old transcode when it starts a new one)."""
        self.url, self.user, self.password, self.timeout = url, user, password, timeout
        self.device = device
        self.token = self.user_id = None

    def sign_in(self) -> None:
        answer = self._call(
            "/Users/AuthenticateByName", body={"Username": self.user, "Pw": self.password}
        )
        self.token, self.user_id = answer["AccessToken"], answer["User"]["Id"]

    def __enter__(self) -> "Jellyfin":
        self.sign_in()
        return self

    def __exit__(self, *_exc) -> None:
        try:
            self._call("/Sessions/Logout", body={}, expect_json=False)
        except JellyfinError:
            pass

    def get(self, path: str, **params: str) -> dict:
        query = f"?{urllib.parse.urlencode(params)}" if params else ""
        return self._call(path + query)

    def items(self, **params: str) -> list[dict]:
        return self.get(f"/Users/{self.user_id}/Items", **params)["Items"]

    def post(self, path: str, body: dict, **params: str) -> dict:
        query = f"?{urllib.parse.urlencode(params)}" if params else ""
        return self._call(path + query, body=body)

    def delete(self, path: str, **params: str) -> dict:
        query = f"?{urllib.parse.urlencode(params)}" if params else ""
        return self._call(path + query, method="DELETE")

    def _call(self, path: str, body: dict | None = None, expect_json: bool = True,
              method: str | None = None, retried: bool = False):
        auth = (f'MediaBrowser Client="telly", Device="{self.device}", '
                f'DeviceId="telly-{self.device}", Version="{__version__}"')
        if self.token:
            auth += f', Token="{self.token}"'
        request = urllib.request.Request(
            self.url + path,
            data=None if body is None else json.dumps(body).encode(),
            headers={"Authorization": auth, "Content-Type": "application/json"},
            method=method,
        )
        try:
            with urllib.request.urlopen(request, timeout=self.timeout) as response:
                return json.load(response) if expect_json else None
        except urllib.error.HTTPError as error:
            # Jellyfin ends a session when the same device signs in again: sign in afresh.
            if error.code == 401 and self.token and not retried and path != "/Sessions/Logout":
                self.sign_in()
                return self._call(path, body, expect_json, method, retried=True)
            raise JellyfinError(f"Jellyfin {path.split('?')[0]}: {error}", error.code) from error
        except (OSError, ValueError) as error:  # URLError is an OSError
            raise JellyfinError(f"Jellyfin {path.split('?')[0]}: {error}") from error


def _title(raw: dict, library: str) -> Title:
    kind = "movie" if raw["Type"] == "Movie" else "series"
    return Title(
        id=raw["Id"],
        kind=kind,
        name=raw["Name"],
        year=raw.get("ProductionYear"),
        rating=raw.get("OfficialRating"),
        premiere=(raw.get("PremiereDate") or "")[:10],
        added=(raw.get("DateCreated") or "")[:10],
        runtime=int((raw.get("RunTimeTicks") or 0) / 10_000_000) if kind == "movie" else 0,
        credits=credits_start(raw) if kind == "movie" else 0,
        genres=tuple(raw.get("Genres") or ()),
        networks=tuple(s["Name"] for s in raw.get("Studios") or ()),
        tags=tuple(raw.get("Tags") or ()),
        people=tuple(p["Name"] for p in (raw.get("People") or ())[:_PEOPLE]),
        libraries=(library,),
    )


def _episode(raw: dict) -> Episode | None:
    """An episode that can air: a file, a running time, not a special (season 0)."""
    runtime = int((raw.get("RunTimeTicks") or 0) / 10_000_000)
    season, number = raw.get("ParentIndexNumber"), raw.get("IndexNumber")
    if raw.get("LocationType") == "Virtual" or not runtime or not season or number is None:
        return None
    return Episode(
        id=raw["Id"],
        name=raw.get("Name", ""),
        season=season,
        number=number,
        runtime=runtime,
        premiere=(raw.get("PremiereDate") or "")[:10],
        credits=credits_start(raw),
    )


_CREDITS = re.compile(r"credit|outro|end ?roll|ending", re.IGNORECASE)


def credits_start(raw: dict) -> int:
    """Where the end credits start, in seconds, from a chapter named for them ("End
    Credits", "Outro"), if it's in the last 40% of the programme; 0 if none."""
    runtime = (raw.get("RunTimeTicks") or 0) / 10_000_000
    for chapter in raw.get("Chapters") or ():
        at = (chapter.get("StartPositionTicks") or 0) / 10_000_000
        if _CREDITS.search(chapter.get("Name") or "") and runtime and at >= runtime * 0.6:
            return int(at)
    return 0


def fetch_catalog(jf: Jellyfin) -> Catalog:
    """Every film and series in the film and TV libraries, with their episodes."""
    titles: dict[str, Title] = {}
    episodes: dict[str, list[Episode]] = {}
    newest: dict[str, str] = {}  # each series' newest episode's date added
    for view in jf.get(f"/Users/{jf.user_id}/Views")["Items"]:
        if view.get("CollectionType") not in ("movies", "tvshows", "mixed", None):
            continue
        for raw in jf.items(
            ParentId=view["Id"], Recursive="true", IncludeItemTypes="Movie,Series",
            Fields=_TITLE_FIELDS,
        ):
            if raw["Id"] in titles:  # in two libraries
                title = titles[raw["Id"]]
                titles[raw["Id"]] = replace(title, libraries=title.libraries + (view["Name"],))
            else:
                titles[raw["Id"]] = _title(raw, view["Name"])
        for raw in jf.items(
            ParentId=view["Id"], Recursive="true", IncludeItemTypes="Episode", IsMissing="false",
            Fields="PremiereDate,DateCreated,Chapters",
        ):
            episode = _episode(raw)
            if episode and raw.get("SeriesId"):
                episodes.setdefault(raw["SeriesId"], []).append(episode)
                newest[raw["SeriesId"]] = max(newest.get(raw["SeriesId"], ""),
                                              (raw.get("DateCreated") or "")[:10])
    collections: dict[str, list[str]] = {}
    for box in jf.items(Recursive="true", IncludeItemTypes="BoxSet"):
        for member in jf.items(ParentId=box["Id"]):
            collections.setdefault(member["Id"], []).append(box["Name"])
    for title_id, title in list(titles.items()):
        found = {e.id: e for e in episodes.get(title_id, ())}  # a series in two libraries
        titles[title_id] = replace(
            title,
            episodes=tuple(sorted(found.values(), key=lambda e: e.place)),
            collections=tuple(collections.get(title_id, ())),
            added=max(title.added, newest.get(title_id, "")),
        )
    return Catalog(titles, time.time())

