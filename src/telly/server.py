"""``telly serve``: what the TVs ask, over HTTPS (spec, "Interfaces").

    GET /api/lineup                this TV's room and channels
    GET /api/now?ch=N[&at=MS]      the airing on at MS (default now), the offset into it,
                                   the airings either side, and how to play it
    GET /api/guide[?from=MS&hours=H]   the airings on this room's channels
    GET /api/events?version=V      returns when the schedules change, or after 55 s
    GET /api/about?item=ID         an item's description, for the guide
    GET /api/resume                Continue: Jellyfin's Continue Watching, this room's
                                   live part-way items, then Jellyfin's Next Up
    GET /api/next?item=ID          the episode after ID, in the series' order
    GET /api/play?item=ID&at=MS    an item on demand, from MS into it
    POST /api/progress             item, ch, position_ms, played_ms: a playing TV, each minute
    GET /api/library               every film and series, with its overview (the Library)
    GET /api/title?id=T            a title's details: cast, crew, similar, seasons, liked,
                                   and the channels it's on now (``on_now``)
    GET /api/episodes?series=S&season=N   a season's episodes, with whether each is seen
    GET /api/liked?item=I          whether its film or series is a favourite
    GET /api/state?item=I          whether it's played (Jellyfin) and its title liked
    POST /api/favourite            item, on=1/0: like or unlike its film or series (whole house)
    POST /api/forget               item: take it out of Continue watching
    POST /api/watched              item (or series and season), played=1/0: Jellyfin's mark
    GET /fonts/ember-400.ttf       the house font, Ember, for the app (never in a repo)

A TV is known by its address (channels.toml's [rooms]) and the key (``telly
tv-link``), sent as ``Authorization: Bearer <key>``. A request from homehub itself
may name a room with ``?room=``, for testing. Times are epoch milliseconds.

Everything else is the admin page (web.py), signed in with homehub's accounts.
"""

import gzip
import hmac
import http.cookies
import http.server
import json
import re
import secrets
import socket
import ssl
import sys
import threading
import time
import urllib.parse

from telly import (
    __version__,
    config,
    favourites,
    library,
    live,
    pluto,
    progress,
    schedule,
    sync,
    watching,
    web,
)
from telly.catalog import Catalog
from telly.jellyfin import JellyfinError, read_credentials
from telly.playback import Markers, Streams

POLL_SECONDS = 55
# Ember: TrueType for the app, woff2 for the admin page. Open to the LAN, as curfew's are.
BACKDROP_NAME = re.compile(r"[a-z0-9][a-z0-9-]*\.(jpg|json|mp4)")
APP_FILES = {"telly.apk": "application/vnd.android.package-archive",
             "version.json": "application/json"}
FONTS = frozenset({"ember-400.ttf", "ember-700.ttf", "ember-display-700.ttf",
                   "ember-400.woff2", "ember-700.woff2", "ember-display-700.woff2"})
MAX_FORM = 256 * 1024
GUIDE_HOURS_MAX = 49


def read_tv_key() -> str | None:
    try:
        return config.TV_KEY_FILE.read_text().strip() or None
    except FileNotFoundError:
        return None


def new_tv_key() -> str:
    key = secrets.token_urlsafe(24)
    config.STATE_DIR.mkdir(parents=True, exist_ok=True)
    tmp = config.TV_KEY_FILE.with_suffix(".tmp")
    tmp.touch(mode=0o600)
    tmp.write_text(key + "\n")
    tmp.replace(config.TV_KEY_FILE)
    return key


CHANNEL = "channel:"  # a liked live or Pluto channel, in the like endpoints


def lineup_version() -> str:
    """Changes whenever a sync has run (hourly, or after a rebuild)."""
    try:
        return str(sync.LINEUP_FILE.stat().st_mtime_ns)
    except FileNotFoundError:
        return "0"


def airing_json(airing: schedule.Airing | None) -> dict | None:
    if airing is None:
        return None
    data = airing.to_json()
    data["start"], data["end"] = airing.start * 1000, airing.end * 1000
    data["label"] = airing.label
    data.pop("rule", None)
    return data



def _markers_json(marks: Markers) -> dict:
    """0 where not known."""
    return {"credits_ms": marks.credits * 1000, "intro_start_ms": marks.intro_start * 1000,
            "intro_end_ms": marks.intro_end * 1000}

class Api:
    """The answers, apart from HTTP."""

    def __init__(self, streams: Streams | None, watched: watching.Watching | None = None):
        self.streams = streams
        self.library = watched.library if watched else watching.Library()
        self.watching = watched or watching.Watching(self.library)
        self.shelf: library.Shelf | None = None
        self.jellyfin_progress: progress.Progress | None = None
        self._catalog_stamp: int | None = None
        self._catalog_cache: Catalog | None = None

    def lineup(self, room: str) -> dict:
        saved = sync.saved_lineup()
        return {
            "room": room,
            "server_time": int(time.time() * 1000),
            "version": lineup_version(),
            "jellyfin": config.JELLYFIN_PUBLIC_URL,
            "telly": __version__,
            "synced": int(sync.load_health().get("synced", 0) * 1000),
            "problem": sync.problem(),
            "channels": [
                {"number": c["number"], "name": c["name"], "package": c["package"],
                 "dark": c["dark"], "kind": c.get("kind", "own"), "group": c.get("group", ""),
                 "key": c.get("key", "")}
                for c in self._channels(room, saved)
            ],
            "views": self._views(room, saved),
        }

    def _views(self, room: str, saved: dict) -> list[dict]:
        """The views, with only this room's channels; a view left empty is left out."""
        here = {c["number"] for c in self._channels(room, saved)}
        views = saved.get("views") or [{"name": "All channels",
                                        "channels": sorted(here)}]
        kept = [{"name": v["name"], "channels": [n for n in v["channels"] if n in here]}
                | ({"favourites": True} if v.get("favourites") else {})
                for v in views]
        return [v for v in kept if v["channels"] or v.get("favourites")]

    def now(self, room: str, number: int, at_ms: int | None) -> dict:
        channel = self._channel(room, number)
        server_time = int(time.time() * 1000)
        if channel.get("kind") == "live":
            return self._live_now(channel, server_time, None, channel["url"])
        if channel.get("kind") == "pluto":
            on, _ = schedule.on_at(config.SCHEDULE_DIR / f"{number}.jsonl", server_time / 1000)
            try:
                url = pluto.stream(channel["pluto"])
            except pluto.PlutoError as error:
                raise ApiError(502, str(error)) from None
            return self._live_now(channel, server_time, on, url)
        at_ms = server_time if at_ms is None else at_ms
        airings = schedule.load(config.SCHEDULE_DIR / f"{number}.jsonl")[1]
        t = at_ms / 1000
        index = next((i for i, a in enumerate(airings) if a.start <= t < a.end), None)
        if index is None:  # in the break before a programme: it, from its start
            index = next((i for i, a in enumerate(airings)
                          if 0 < a.start - t <= schedule.BREAK), None)
            if index is None:
                raise ApiError(404, "nothing scheduled then")
            at_ms = airings[index].start * 1000
        current = airings[index]
        offset_ms = at_ms - current.start * 1000
        play = None
        if current.item and self.streams:
            play = self.streams.play(room, current.item, offset_ms)
        item = self.library.get(current.item) if current.item else None
        marks = self._markers(item)
        return {
            "server_time": server_time,
            "channel": {"number": channel["number"], "name": channel["name"]},
            "at": at_ms,
            "offset_ms": offset_ms,
            "airing": airing_json(current),
            "previous": airing_json(airings[index - 1]) if index else None,
            "next": airing_json(airings[index + 1]) if index + 1 < len(airings) else None,
            "after": airing_json(airings[index + 2]) if index + 2 < len(airings) else None,
            **_markers_json(marks),
            "play": play,
        }

    @staticmethod
    def _live_now(channel: dict, server_time: int, on: schedule.Airing | None, url: str) -> dict:
        """A live channel is always at its live point, showing what's on if it's known."""
        t = server_time / 1000
        current = on or live.airings(channel["number"], t, t + 1)[0]
        return {
            "server_time": server_time,
            "channel": {"number": channel["number"], "name": channel["name"]},
            "at": server_time,
            "offset_ms": server_time - current.start * 1000,
            "airing": airing_json(current),
            "previous": None, "next": None, "after": None,
            **_markers_json(Markers()),
            "play": {"method": "live", "url": url, "seekable": False},
        }

    def play(self, room: str, item_id: str, at_ms: int) -> dict:
        """An item on demand (Continue watching), from ``at_ms`` into it."""
        item = self.library.get(item_id)
        if item is None:
            raise ApiError(404, "no such item")
        play = self.streams.play(room, item_id, max(0, at_ms)) if self.streams else None
        return {"server_time": int(time.time() * 1000),
                "item": item.to_json() | _markers_json(self._markers(item)),
                "offset_ms": max(0, at_ms), "play": play}

    def _markers(self, item: watching.Item | None) -> Markers:
        """Jellyfin's media segments; a chapter's end credits come first."""
        if item is None:
            return Markers()
        found = self._jellyfin(lambda: self.streams.markers(item.id), Markers())
        return Markers(found.intro_start, found.intro_end, item.credits or found.credits)

    def _catalog(self) -> Catalog:
        stamp = config.CATALOG_FILE.stat().st_mtime_ns
        if stamp != self._catalog_stamp:
            self._catalog_cache = Catalog.load(config.CATALOG_FILE)
            self._catalog_stamp = stamp
        return self._catalog_cache

    def _shelf(self) -> library.Shelf:
        if self.shelf is None:
            self.shelf = library.Shelf(self.streams.fetch, self.streams.user_id)
        return self.shelf

    def _progress(self) -> progress.Progress:
        if self.jellyfin_progress is None:
            self.jellyfin_progress = progress.Progress(
                self.streams.fetch, self.streams.send, self.streams.remove,
                self.streams.user_id)
        return self.jellyfin_progress

    def library_list(self) -> dict:
        return {"titles": self._shelf().listing(self._catalog())}

    def title(self, room: str, title_id: str) -> dict:
        try:
            out = self._shelf().title(self._catalog(), title_id)
        except KeyError:
            raise ApiError(404, "no such title") from None
        return out | {"liked": favourites.liked(title_id), "on_now": self.on_now(room, title_id)}

    def on_now(self, room: str, title_id: str) -> list[dict]:
        """The channels where the film, or an episode of the series, is on right now."""
        now = time.time()
        found = []
        for c in self._channels(room, sync.saved_lineup()):
            for a in schedule.window(config.SCHEDULE_DIR / f"{c['number']}.jsonl", now, now + 1):
                item = self.library.get(a.item) if a.item else None
                if item and item.title == title_id and a.start <= now < a.end:
                    found.append({"channel": c["number"], "name": c["name"], "item": item.id,
                                  "season": item.season, "episode": item.episode,
                                  "end": int(a.end * 1000)})
        return found

    def mark_watched(self, form: dict) -> dict:
        """Jellyfin's played mark for a film, episode or series, or a season's episodes."""
        played = form.get("played") == "1"
        if form.get("series"):
            title = self._catalog().titles.get(form["series"])
            if title is None:
                raise ApiError(400, "no such series")
            season = int(form.get("season", -1))
            ids = [e.id for e in title.episodes if e.season == season]
        else:
            item = form.get("item", "")
            if self.library.get(item) is None and item not in self._catalog().titles:
                raise ApiError(400, "no such item")
            ids = [item]
        if not self.streams:
            raise ApiError(503, "no Jellyfin")
        for one in ids:
            self._progress().mark(one, played)
        return {"played": played, "items": len(ids)}

    def episodes(self, series_id: str, season: int) -> dict:
        try:
            state = self._jellyfin(lambda: self._progress().episodes(series_id), {})
            found = self._shelf().episodes(self._catalog(), series_id, season, state)
        except KeyError:
            raise ApiError(404, "no such series") from None
        return {"episodes": found}

    def liked(self, item_id: str) -> dict:
        """Whether the film or series an item belongs to is a favourite; for "channel:<key>",
        whether that live or Pluto channel is."""
        if item_id.startswith(CHANNEL):
            return {"title": item_id, "liked": item_id.removeprefix(CHANNEL)
                    in favourites.liked_channels()}
        item = self.library.get(item_id)
        if item is None:
            raise ApiError(400, "no such item")
        return {"title": item.title, "liked": favourites.liked(item.title)}

    def state(self, item_id: str) -> dict:
        """For the Library's long-press menu: played as Jellyfin has it now, and liked."""
        item = self.library.get(item_id)
        title = item.title if item else item_id
        if item is None and title not in self._catalog().titles:
            raise ApiError(400, "no such item")
        played = self._jellyfin(lambda: self._progress().played(item_id), False)
        return {"item": item_id, "title": title, "played": played,
                "liked": favourites.liked(title)}

    def like(self, item_id: str, on: bool) -> dict:
        """Like or unlike the film or series an item belongs to, or a live or Pluto channel
        ("channel:<key>"); its channels follow at once."""
        if item_id.startswith(CHANNEL):
            key = item_id.removeprefix(CHANNEL)
            if not key.startswith(("live:", "pluto:")):
                raise ApiError(400, "no such channel")
            if favourites.set_channel_liked(key, on):
                threading.Thread(target=self.resync, daemon=True).start()
            return {"title": item_id, "liked": on}
        item = self.library.get(item_id)
        if item is None:
            raise ApiError(400, "no such item")
        kind = "movie" if item.kind == "movie" else "series"
        if favourites.set_liked(item.title, kind, on):
            threading.Thread(target=self.resync, daemon=True).start()
        return {"title": item.title, "liked": on}

    @staticmethod
    def resync() -> None:
        sync.run()

    def _jellyfin(self, ask, otherwise):
        """Jellyfin's answer, or [otherwise] when there's no Jellyfin or it isn't answering."""
        if not self.streams:
            return otherwise
        try:
            return ask()
        except (JellyfinError, OSError):
            return otherwise

    def resume(self, room: str) -> dict:
        """Continue: Jellyfin's part-way items and this room's live ones, newest first,
        then each show's next episode; each with ``at``, when it (or its show) was last
        played, for the TV to sort by."""
        items: list[dict] = []
        shown: set[str] = set()
        for e in self._jellyfin(lambda: self._progress().resume(), []):
            item = self.library.get(e["item"])
            if item and item.id not in shown:
                items.append(item.to_json() | {"position_ms": e["position_ms"], "at": e["at"],
                                               "from": "jellyfin"})
                shown.add(item.id)
        for e in self.watching.resume(room):
            if e["item"] not in shown:
                items.append(e | {"from": "channel"})
                shown.add(e["item"])
        items.sort(key=lambda e: -e["at"])
        started = {e["title"] for e in items}  # a series part-way needs no Next Up as well
        for e in self._jellyfin(lambda: self._progress().next_up(), []):
            item = self.library.get(e["item"])
            if item and item.id not in shown and item.title not in started:
                items.append(item.to_json() | {"position_ms": 0, "at": e["at"], "from": "next"})
                shown.add(item.id)
        return {"server_time": int(time.time() * 1000), "items": items}

    def next_episode(self, item_id: str) -> dict:
        """The episode after ``item_id`` in its series (specials only after specials)."""
        item = self.library.get(item_id)
        title = self._catalog().titles.get(item.title) if item else None
        if item is None or item.kind != "episode" or title is None:
            return {"next": None}
        order = sorted((e for e in title.episodes if (e.season == 0) == (item.season == 0)),
                       key=lambda e: e.place)
        ids = [e.id for e in order]
        at = ids.index(item_id) if item_id in ids else -1
        following = self.library.get(ids[at + 1]) if 0 <= at < len(ids) - 1 else None
        return {"next": following.to_json() if following else None}

    def progress(self, room: str, form: dict) -> dict:
        """A playing TV's report. Live goes to telly's own record only; on demand also
        to Jellyfin's, so its other apps agree."""
        channel = int(form["ch"]) if form.get("ch") else None
        position = int(form.get("position_ms", 0)) / 1000
        self.watching.report(room, form.get("item", ""), channel, position,
                             int(form.get("played_ms", 0)) / 1000)
        item = self.library.get(form.get("item", ""))
        if channel is None and item is not None:
            self._jellyfin(lambda: self._progress().report(
                item.id, position, item.runtime, self._markers(item).credits), None)
        return {"ok": True}

    def guide(self, room: str, from_ms: int | None, hours: float) -> dict:
        server_time = int(time.time() * 1000)
        start = (server_time if from_ms is None else from_ms) / 1000
        end = start + min(max(hours, 0.5), GUIDE_HOURS_MAX) * 3600
        return {
            "server_time": server_time,
            "version": lineup_version(),
            "from": int(start * 1000),
            "to": int(end * 1000),
            "channels": [
                {"number": c["number"],
                 "airings": [airing_json(a) for a in schedule.window(
                     config.SCHEDULE_DIR / f"{c['number']}.jsonl", start, end)]}
                for c in self._channels(room, sync.saved_lineup())
            ],
        }

    def events(self, version: str, wait: float = POLL_SECONDS) -> dict:
        deadline = time.monotonic() + wait
        while time.monotonic() < deadline:
            current = lineup_version()
            if current != version:
                return {"version": current, "changed": True}
            time.sleep(1)
        return {"version": lineup_version(), "changed": False}

    def about(self, item: str) -> dict:
        if not item.isalnum():
            raise ApiError(400, "item is a Jellyfin id")
        return self.streams.about(item) if self.streams else {"overview": "", "tagline": ""}

    @staticmethod
    def _channels(room: str, saved: dict) -> list[dict]:
        return [c for c in saved["channels"] if c["rooms"] is None or room in c["rooms"]]

    def _channel(self, room: str, number: int) -> dict:
        for channel in self._channels(room, sync.saved_lineup()):
            if channel["number"] == number:
                return channel
        raise ApiError(404, f"no channel {number} in {room}")


class ApiError(Exception):
    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status



def _forget(api: Api, room: str, form: dict) -> dict:
    api.watching.forget(room, form.get("item", ""))
    return {"ok": True}


GET_ROUTES = {
    "/api/lineup": lambda api, room, q: api.lineup(room),
    "/api/now": lambda api, room, q: api.now(room, _int(q, "ch"), _int(q, "at", None)),
    "/api/guide": lambda api, room, q: api.guide(room, _int(q, "from", None),
                                                 float(q.get("hours", 6))),
    "/api/events": lambda api, room, q: api.events(q.get("version", "")),
    "/api/about": lambda api, room, q: api.about(q.get("item", "")),
    "/api/play": lambda api, room, q: api.play(room, q.get("item", ""), _int(q, "at", 0)),
    "/api/library": lambda api, room, q: api.library_list(),
    "/api/title": lambda api, room, q: api.title(room, q.get("id", "")),
    "/api/episodes": lambda api, room, q: api.episodes(q.get("series", ""), _int(q, "season")),
    "/api/liked": lambda api, room, q: api.liked(q.get("item", "")),
    "/api/state": lambda api, room, q: api.state(q.get("item", "")),
    "/api/next": lambda api, room, q: api.next_episode(q.get("item", "")),
    "/api/resume": lambda api, room, q: api.resume(room),
}

POST_ROUTES = {
    "/api/progress": lambda api, room, f: api.progress(room, f),
    "/api/favourite": lambda api, room, f: api.like(f.get("item", ""), f.get("on") == "1"),
    "/api/forget": _forget,
    "/api/watched": lambda api, room, f: api.mark_watched(f),
}

class Handler(http.server.BaseHTTPRequestHandler):
    api: Api
    web: "web.Web"
    server_version = f"telly/{__version__}"
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:  # the journal has enough without each GET
        pass

    def do_GET(self) -> None:  # noqa: N802 (http.server's name)
        url = urllib.parse.urlsplit(self.path)
        query = dict(urllib.parse.parse_qsl(url.query))
        if url.path.startswith("/fonts/"):
            try:
                self._font(url.path.removeprefix("/fonts/"))
            except ApiError as error:
                self._send(error.status, {"error": str(error)})
            return
        if url.path.startswith("/app/"):
            name = url.path.removeprefix("/app/")
            if name not in APP_FILES:
                self._send(404, {"error": "no such file"})
            else:
                try:
                    self._file(config.APP_DIR / name, APP_FILES[name])
                except ApiError as error:
                    self._send(error.status, {"error": str(error)})
            return
        if url.path.startswith("/art/"):
            data = pluto.art(url.path.removeprefix("/art/"))
            if data is None:
                self._send(404, {"error": "no such picture"})
            else:
                self._bytes(data, "image/jpeg")
            return
        if url.path.startswith("/logos/"):
            name = url.path.removeprefix("/logos/")
            try:
                if not name.isdigit():
                    raise ApiError(404, "no such logo")
                self._file(config.LOGO_DIR / name, "application/octet-stream")
            except ApiError as error:
                self._send(error.status, {"error": str(error)})
            return
        if url.path.startswith("/backdrops/"):
            try:
                self._backdrop(url.path.removeprefix("/backdrops/"))
            except ApiError as error:
                self._send(error.status, {"error": str(error)})
            return
        if not url.path.startswith("/api/"):
            self._page("GET", url.path, query, {})
            return
        try:
            room = self._room(query)
            route = GET_ROUTES.get(url.path)
            if route is None:
                raise ApiError(404, "no such page")
            body = route(self.api, room, query)
            self._send(200, body)
        except ApiError as error:
            self._send(error.status, {"error": str(error)})
        except FileNotFoundError:
            self._send(503, {"error": "no schedule yet: telly sync hasn't run"})
        except JellyfinError as error:
            self._send(502, {"error": str(error)})
        except ValueError as error:
            self._send(400, {"error": str(error)})

    def do_POST(self) -> None:  # noqa: N802
        url = urllib.parse.urlsplit(self.path)
        length = int(self.headers.get("Content-Length") or 0)
        if length > MAX_FORM:
            self._send(413, {"error": "too much"})
            return
        fields = urllib.parse.parse_qs(self.rfile.read(length).decode("utf-8", "replace"),
                                       keep_blank_values=True)
        form = {k: (v if k == "room" else v[-1]) for k, v in fields.items()}
        query = dict(urllib.parse.parse_qsl(url.query))
        if url.path.startswith("/api/"):
            self._api_post(url.path, query, form)
            return
        self._page("POST", url.path, query, form)

    def _api_post(self, path: str, query: dict, form: dict) -> None:
        try:
            room = self._room(query)
            route = POST_ROUTES.get(path)
            if route is None:
                raise ApiError(404, "no such page")
            body = route(self.api, room, form)
            self._send(200, body)
        except ApiError as error:
            self._send(error.status, {"error": str(error)})
        except JellyfinError as error:
            self._send(502, {"error": str(error)})
        except (ValueError, KeyError) as error:
            self._send(400, {"error": str(error)})

    def _page(self, method: str, path: str, query: dict, form: dict) -> None:
        cookies = http.cookies.SimpleCookie(self.headers.get("Cookie", ""))
        token = cookies[web.SESSION_COOKIE].value if web.SESSION_COOKIE in cookies else None
        origin = self.headers.get("Origin") or self.headers.get("Referer") or ""
        host = self.headers.get("Host", "")
        origin_ok = urllib.parse.urlsplit(origin).netloc == host if origin else False
        try:
            reply = self.web.handle(method, path, query, form, token, self.client_address[0],
                                    origin_ok)
        except Exception as error:  # a page's fault shouldn't take the server down
            print(f"telly: {method} {path}: {error!r}", file=sys.stderr)
            shown = f"<p>{web.esc(repr(error))}</p>"
            reply = web.Reply(500, web.page("Something went wrong", shown, None))
        data = reply.body.encode()
        self.send_response(reply.status)
        self.send_header("Content-Type", reply.content_type)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", reply.headers.pop("Cache-Control", "no-store"))
        self.send_header("X-Frame-Options", "DENY")
        # Inline styles: the guide places each programme with one.
        self.send_header("Content-Security-Policy",
                         "default-src 'self'; script-src 'self' 'unsafe-inline'; "
                         "style-src 'self' 'unsafe-inline'; frame-ancestors 'none'")
        for name, value in reply.headers.items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(data)

    def _room(self, query: dict) -> str:
        key = read_tv_key()
        given = self.headers.get("Authorization", "").removeprefix("Bearer ").strip()
        if not key or not hmac.compare_digest(given.encode(), key.encode()):
            raise ApiError(401, "a TV key is needed (telly tv-link)")
        address = self.client_address[0]
        if address in ("127.0.0.1", "::1", "10.7.0.1") and query.get("room"):
            return query["room"]
        room = _room_of(address)
        if room is None:
            raise ApiError(403, f"{address} isn't a room's TV (channels.toml [rooms])")
        self.web.seen[room] = time.time()
        return room

    def _font(self, name: str) -> None:
        if name not in FONTS:
            raise ApiError(404, "no such font")
        data = (config.EMBER_DIR / name).read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", "font/ttf")
        self.send_header("Cache-Control", "max-age=31536000")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _backdrop(self, name: str) -> None:
        if not BACKDROP_NAME.fullmatch(name):
            raise ApiError(404, "no such backdrop")
        kinds = {"json": "application/json", "mp4": "video/mp4", "jpg": "image/jpeg"}
        self._file(config.BACKDROP_DIR / name, kinds[name.rsplit(".", 1)[1]])

    def _file(self, path, kind: str) -> None:
        try:
            data = path.read_bytes()
        except FileNotFoundError:
            raise ApiError(404, "no such file") from None
        self._bytes(data, kind)

    def _bytes(self, data: bytes, kind: str) -> None:
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _send(self, status: int, body: dict) -> None:
        data = json.dumps(body, separators=(",", ":")).encode()
        gzipped = "gzip" in self.headers.get("Accept-Encoding", "") and len(data) > 1024
        if gzipped:
            data = gzip.compress(data, compresslevel=5)
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Cache-Control", "no-store")
        if gzipped:
            self.send_header("Content-Encoding", "gzip")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)


def _room_of(address: str) -> str | None:
    rooms = sync.saved_lineup().get("rooms", {})
    return next((room for room, ip in rooms.items() if ip == address), None)


def _int(query: dict, key: str, default: object = ...) -> int | None:
    if key not in query:
        if default is ...:
            raise ValueError(f"{key} is needed")
        return default
    try:
        return int(query[key])
    except ValueError:
        raise ValueError(f"{key} is a whole number") from None


def plain_http_redirect(connection: socket.socket) -> None:
    """Answer plain HTTP on the HTTPS port (http://telly, or a bare name typed in a browser)
    with a redirect to https://."""
    request = connection.recv(4096).decode("latin-1")
    host = re.search(r"^Host:\s*([A-Za-z0-9.:-]+)\s*$", request, re.M | re.I)
    location = f"https://{host.group(1) if host else 'telly'}/"
    connection.sendall(
        f"HTTP/1.1 301 Moved Permanently\r\nLocation: {location}\r\n"
        "Content-Length: 0\r\nConnection: close\r\n\r\n".encode()
    )


class TlsServer(http.server.ThreadingHTTPServer):
    """HTTPS, with each handshake in the request's own thread, so a stuck client holds up
    no one else. Plain HTTP on the same port is sent on to https://."""

    daemon_threads = True

    def __init__(self, address: tuple[str, int], context: ssl.SSLContext | None):
        super().__init__(address, Handler)
        self.context = context

    def handle_error(self, request, client_address) -> None:
        """A TV that goes away mid-answer (switched off, the app restarted) is normal: no
        traceback for it. Anything else is still reported."""
        if isinstance(sys.exc_info()[1], (ConnectionError, TimeoutError, ssl.SSLError)):
            return
        super().handle_error(request, client_address)

    def finish_request(self, request: socket.socket, client_address: tuple) -> None:
        request.settimeout(POLL_SECONDS + 30)
        if self.context is None:
            self.RequestHandlerClass(request, client_address, self)
            return
        try:
            first = request.recv(1, socket.MSG_PEEK)
            if first != b"\x16":  # anything but a TLS handshake is plain HTTP
                if first:
                    plain_http_redirect(request)
                return
            secure = self.context.wrap_socket(request, server_side=True)
        except (OSError, ssl.SSLError):
            return
        try:
            self.RequestHandlerClass(secure, client_address, self)
        finally:
            secure.close()


def serve() -> None:
    user, password = read_credentials(config.CREDENTIALS_FILE)
    Handler.api = Api(Streams(config.JELLYFIN_URL, config.JELLYFIN_PUBLIC_URL, user, password))
    Handler.web = web.Web()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(config.TLS_DIR / "server.crt", config.TLS_DIR / "server.key")
    server = TlsServer(config.BIND_ADDRESS, context)
    print(f"serving on https://{config.BIND_ADDRESS[0]}:{config.BIND_ADDRESS[1]}",
          file=sys.stderr)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    threading.Event().wait()
