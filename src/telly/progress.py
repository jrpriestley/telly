"""Jellyfin's watch status, for on demand: what's played, where each item was left,
Continue Watching and Next Up. Jellyfin holds it for its user, so its other apps and
telly agree. Live channel viewing never writes here."""

import threading
import time
from collections.abc import Callable
from datetime import UTC, datetime

TICKS_PER_MS = 10_000
KEPT_SECONDS = 20
SHOWN = 16
PLAYED_SHARE = 0.9  # Jellyfin's own: past this, an item counts as played

Get = Callable[..., dict]
Post = Callable[..., dict]
Delete = Callable[..., dict]


def _ms(ticks: int | None) -> int:
    return int((ticks or 0) / TICKS_PER_MS)


def _epoch_ms(stamp: str | None) -> int:
    """Jellyfin's UTC time ("2026-12-05T19:12:46.2858502Z", seven decimals) in ms."""
    if not stamp:
        return 0
    whole, _, fraction = stamp.rstrip("Z").partition(".")
    seconds = datetime.fromisoformat(whole).replace(tzinfo=UTC).timestamp()
    return int(seconds * 1000) + int((fraction + "000")[:3])


class Progress:
    def __init__(self, get: Get, post: Post, delete: Delete, user_id: Callable[[], str]):
        self._get = get
        self._post = post
        self._delete = delete
        self._user_id = user_id
        self._kept: dict[str, tuple[float, object]] = {}
        self._lock = threading.Lock()

    def _cached(self, key: str, make: Callable[[], object]) -> object:
        now = time.monotonic()
        with self._lock:
            hit = self._kept.get(key)
            if hit and now - hit[0] < KEPT_SECONDS:
                return hit[1]
        value = make()
        with self._lock:
            self._kept[key] = (now, value)
        return value

    def _forget(self) -> None:
        with self._lock:
            self._kept.clear()

    def resume(self) -> list[dict]:
        """Jellyfin's Continue Watching: items left part-way, most recently played first."""
        def fetch() -> list[dict]:
            raw = self._get(f"/Users/{self._user_id()}/Items/Resume", Limit=str(SHOWN),
                            MediaTypes="Video", EnableUserData="true")
            return [{"item": i["Id"], "position_ms": _ms(u.get("PlaybackPositionTicks")),
                     "at": _epoch_ms(u.get("LastPlayedDate"))}
                    for i in raw.get("Items") or () if (u := i.get("UserData"))]
        return self._cached("resume", fetch)

    def next_up(self) -> list[dict]:
        """Jellyfin's Next Up: each show's next episode after the last one finished, with
        ``at``, when an episode of that show was last played (0: never)."""
        def fetch() -> list[dict]:
            raw = self._get("/Shows/NextUp", userId=self._user_id(), Limit=str(SHOWN))
            return [{"item": i["Id"], "at": self._last_played(i.get("SeriesId"))}
                    for i in raw.get("Items") or ()]
        return self._cached("next_up", fetch)

    def _last_played(self, series: str | None) -> int:
        if not series:
            return 0
        raw = self._get(f"/Users/{self._user_id()}/Items", ParentId=series, Recursive="true",
                        IncludeItemTypes="Episode", Filters="IsPlayed", SortBy="DatePlayed",
                        SortOrder="Descending", Limit="1", EnableUserData="true")
        items = raw.get("Items") or ()
        return _epoch_ms(items[0].get("UserData", {}).get("LastPlayedDate")) if items else 0

    def episodes(self, series: str) -> dict[str, dict]:
        """Per episode of ``series``: whether it's played and where it was left."""
        def fetch() -> dict[str, dict]:
            raw = self._get(f"/Shows/{series}/Episodes", userId=self._user_id(),
                            EnableUserData="true")
            return {e["Id"]: {"played": bool(u.get("Played")),
                              "position_ms": _ms(u.get("PlaybackPositionTicks"))}
                    for e in raw.get("Items") or () if (u := e.get("UserData", {})) is not None}
        return self._cached(f"episodes:{series}", fetch)

    def report(self, item: str, position_s: float, runtime_s: int, credits_s: int) -> None:
        """An on-demand TV is ``position_s`` into ``item``: past its end credits (or 90%),
        it's played, as Jellyfin's own apps would mark it."""
        end = min(credits_s or runtime_s, PLAYED_SHARE * runtime_s) if runtime_s else 0
        played = bool(end) and position_s >= end
        body = {"PlaybackPositionTicks": 0 if played else int(position_s * 1000 * TICKS_PER_MS),
                "LastPlayedDate": datetime.now(UTC).isoformat().replace("+00:00", "Z")}
        if played:
            body["Played"] = True
        self._post(f"/UserItems/{item}/UserData", body, userId=self._user_id())
        self._forget()

    def played(self, item: str) -> bool:
        """Whether Jellyfin has the item as played (a series: every episode), asked now."""
        raw = self._get(f"/Users/{self._user_id()}/Items/{item}")
        return bool((raw.get("UserData") or {}).get("Played"))

    def mark(self, item: str, played: bool) -> None:
        """Jellyfin's played mark, as its own apps set it; for a series, every episode."""
        path = f"/UserPlayedItems/{item}"
        if played:
            self._post(path, {}, userId=self._user_id())
        else:
            self._delete(path, userId=self._user_id())
        self._forget()
