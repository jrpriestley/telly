"""The Library: every film and series, browsed on demand. The list comes from the
catalog; a title's details, cast and episode descriptions come from Jellyfin, kept for
a while; titles like it are scored from the catalog (likeness)."""

import threading
import time
from collections.abc import Callable

from telly.catalog import Catalog, Title, sort_name
from telly.likeness import Likeness

KEPT_SECONDS = 600
CAST_SHOWN = 20
SIMILAR_SHOWN = 12

Get = Callable[..., dict]



class Shelf:
    def __init__(self, get: Get, user_id: Callable[[], str]):
        self._get = get
        self._user_id = user_id
        self._kept: dict[str, tuple[float, object]] = {}
        self._lock = threading.Lock()
        self._liked_for: Catalog | None = None
        self._like: Likeness | None = None

    def _cached(self, key: str, make: Callable[[], object]) -> object:
        now = time.time()
        with self._lock:
            hit = self._kept.get(key)
            if hit and now - hit[0] < KEPT_SECONDS:
                return hit[1]
        value = make()
        with self._lock:
            self._kept[key] = (now, value)
        return value

    def overviews(self) -> dict[str, str]:
        def fetch() -> dict[str, str]:
            raw = self._get(f"/Users/{self._user_id()}/Items", Recursive="true",
                            IncludeItemTypes="Movie,Series", Fields="Overview")
            return {i["Id"]: i.get("Overview") or "" for i in raw.get("Items") or ()}
        return self._cached("overviews", fetch)

    def listing(self, cat: Catalog) -> list[dict]:
        about = self.overviews()
        return [_summary(t) | {"overview": about.get(t.id, "")}
                for t in sorted(cat.titles.values(), key=lambda t: sort_name(t.name))
                if t.playable]

    def title(self, cat: Catalog, title_id: str) -> dict:
        found = cat.titles.get(title_id)
        if found is None:
            raise KeyError(title_id)
        return self._cached(f"title:{title_id}", lambda: self._title(cat, found))

    def _title(self, cat: Catalog, title: Title) -> dict:
        raw = self._get(f"/Users/{self._user_id()}/Items/{title.id}")
        people = raw.get("People") or []
        out = _summary(title) | {
            "overview": raw.get("Overview") or "",
            "tagline": (raw.get("Taglines") or [""])[0],
            "studios": [s["Name"] for s in raw.get("Studios") or ()],
            "community_rating": raw.get("CommunityRating") or 0,
            "critic_rating": raw.get("CriticRating") or 0,
            "cast": [{"id": p["Id"], "name": p["Name"], "role": p.get("Role") or "",
                      "photo": bool(p.get("PrimaryImageTag"))}
                     for p in people if p.get("Type") == "Actor"][:CAST_SHOWN],
            "directors": [p["Name"] for p in people if p.get("Type") == "Director"],
            "writers": [p["Name"] for p in people if p.get("Type") == "Writer"],
            "similar": [_summary(t) for t in self._likeness(cat).like(title, SIMILAR_SHOWN)],
        }
        if title.kind == "series":
            numbers = sorted({e.season for e in title.episodes})
            out["seasons"] = numbers
            found = {i.get("IndexNumber"): i for i in self._get(
                f"/Shows/{title.id}/Seasons", userId=self._user_id()).get("Items") or ()}
            out["season_covers"] = [
                {"season": n, "id": found[n]["Id"] if n in found else "",
                 "poster": bool(found.get(n, {}).get("ImageTags", {}).get("Primary")),
                 "years": _years(e.premiere for e in title.episodes if e.season == n)}
                for n in numbers]
        return out

    def _likeness(self, cat: Catalog) -> Likeness:
        with self._lock:
            if self._liked_for is not cat:
                self._liked_for, self._like = cat, Likeness(cat)
            return self._like

    def episodes(self, cat: Catalog, series_id: str, season: int,
                 state: dict[str, dict]) -> list[dict]:
        """A season's episodes; [state] is Jellyfin's per episode: played, position_ms."""
        title = cat.titles.get(series_id)
        if title is None or title.kind != "series":
            raise KeyError(series_id)
        about = self._cached(f"episodes:{series_id}", lambda: {
            e["Id"]: e.get("Overview") or ""
            for e in self._get(f"/Shows/{series_id}/Episodes", userId=self._user_id(),
                               Fields="Overview").get("Items") or ()
        })
        chosen = sorted((e for e in title.episodes if e.season == season),
                        key=lambda e: e.number)
        return [{"item": e.id, "name": e.name, "season": e.season, "episode": e.number,
                 "runtime_ms": e.runtime * 1000, "overview": about.get(e.id, ""),
                 "aired": e.premiere,
                 "seen": state.get(e.id, {}).get("played", False),
                 "position_ms": state.get(e.id, {}).get("position_ms", 0)} for e in chosen]


def _years(dates) -> str:
    """The years a season aired in: "2008", or "2008–2009"; "" when unknown."""
    years = sorted({d[:4] for d in dates if d[:4].isdigit()})
    if not years:
        return ""
    return years[0] if years[0] == years[-1] else f"{years[0]}–{years[-1]}"


def _summary(t: Title) -> dict:
    out = {"id": t.id, "kind": t.kind, "name": t.name, "year": t.year or 0,
           "rating": t.rating or "", "genres": list(t.genres), "added": t.added,
           "runtime_ms": t.runtime * 1000}
    if t.kind == "series":
        out["seasons"] = len({e.season for e in t.episodes})
        out["first"] = min(t.episodes, key=lambda e: e.place).id if t.episodes else ""
    else:
        out["first"] = t.id
    return out
