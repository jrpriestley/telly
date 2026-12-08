"""The admin page (spec, "Admin page"), at https://homehub:8094/.

Signed in with homehub's login-only accounts, checked against /etc/shadow: ``admins``
(bo-web) change channels, packages and rooms; ``viewers`` (al) see the guide only.
Every change is checked as channels.toml would be (channels.parse), written back
(tomlout), and synced at once, so the TVs have it within a minute.

Pages are plain HTML from the server; the only script adds a suggestion to a sources
box. Forms post back here, and a session cookie (Secure, HttpOnly, SameSite=Strict)
plus a check of Origin keeps other sites from posting.
"""

import ctypes
import ctypes.util
import datetime as dt
import hashlib
import hmac
import html
import secrets
import tempfile
import threading
import time
import tomllib
import urllib.parse
from dataclasses import dataclass, field
from importlib import resources
from pathlib import Path

from telly import (
    __version__,
    channels,
    config,
    packages,
    ratings,
    schedule,
    sync,
    tomlout,
    watching,
)
from telly.catalog import Catalog
from telly.sources import select

ADMINS = frozenset(config.setting("web", "admins", ["bo-web"]))
VIEWERS = frozenset(config.setting("web", "viewers", ["al"])) - ADMINS
SHADOW_FILE = Path("/etc/shadow")
SESSION_COOKIE = "telly_session"
SESSION_SECONDS = 12 * 3600
MAX_FAILURES = 5
LOCKOUT_SECONDS = 600
PREVIEW_HOURS = 24
GUIDE_HOURS = 4

esc = html.escape


@dataclass
class Reply:
    status: int = 200
    body: str = ""
    headers: dict = field(default_factory=dict)
    content_type: str = "text/html; charset=utf-8"

    @classmethod
    def redirect(cls, to: str, **headers: str) -> "Reply":
        return cls(303, "", {"Location": to, **headers})


class Shadow:
    """Passwords checked against /etc/shadow through the system's libcrypt (Python has no
    crypt module since 3.13). crypt() isn't thread-safe, so calls share a lock."""

    def __init__(self, path: Path = SHADOW_FILE):
        self.path = path
        self.lock = threading.Lock()
        self.libcrypt = ctypes.CDLL(ctypes.util.find_library("crypt") or "libcrypt.so.1")
        self.libcrypt.crypt.restype = ctypes.c_char_p
        self.libcrypt.crypt.argtypes = [ctypes.c_char_p, ctypes.c_char_p]

    def verify(self, user: str, password: str) -> bool:
        if user not in ADMINS | VIEWERS:
            return False
        stored = next((line.split(":")[1] for line in self.path.read_text().splitlines()
                       if line.split(":")[0] == user), "")
        if not stored.startswith("$"):
            return False  # locked, or no password
        with self.lock:
            computed = self.libcrypt.crypt(password.encode(), stored.encode())
        return bool(computed) and hmac.compare_digest(computed.decode(), stored)


class Sessions:
    """Who is signed in (in memory: a restart signs everyone out), and failed sign-ins per
    address, which lock it out for a while after five."""

    def __init__(self):
        self.lock = threading.Lock()
        self.tokens: dict[str, tuple[float, str]] = {}  # token's hash -> (expiry, user)
        self.failures: dict[str, list[float]] = {}

    def create(self, user: str) -> str:
        token = secrets.token_urlsafe(32)
        with self.lock:
            now = time.time()
            self.tokens = {k: v for k, v in self.tokens.items() if v[0] > now}
            self.tokens[_hashed(token)] = (now + SESSION_SECONDS, user)
        return token

    def user(self, token: str | None) -> str | None:
        with self.lock:
            held = self.tokens.get(_hashed(token or ""))
        return held[1] if held and held[0] > time.time() else None

    def end(self, token: str | None) -> None:
        with self.lock:
            self.tokens.pop(_hashed(token or ""), None)

    def locked_out(self, address: str) -> bool:
        with self.lock:
            recent = [t for t in self.failures.get(address, []) if t > time.time() - LOCKOUT_SECONDS]
            self.failures[address] = recent
            return len(recent) >= MAX_FAILURES

    def failed(self, address: str) -> None:
        with self.lock:
            self.failures.setdefault(address, []).append(time.time())


def _hashed(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


# Sources as text: one source a line, "key: value" parts joined by ";", alternatives by "|".


def sources_text(sources: list[dict]) -> str:
    def part(k: str, v: object) -> str:
        return f"{k}: {' | '.join(v) if isinstance(v, list) else v}"

    return "\n".join("; ".join(part(k, v) for k, v in s.items()) for s in sources)


def sources_from_text(text: str) -> list[dict]:
    found = []
    for line in text.splitlines():
        source: dict = {}
        for part in line.split(";"):
            if not part.strip():
                continue
            k, sep, v = part.partition(":")
            if not sep:
                raise ValueError(f"“{part.strip()}”: a source is key: value, like genre: Comedy")
            names = [n.strip() for n in v.split("|") if n.strip()]
            source[k.strip().lower()] = names[0] if len(names) == 1 else names
        if source:
            found.append(source)
    return found


def views_text(views: list[dict]) -> str:
    return "\n".join(
        f"{v['name']} = " + ", ".join([str(n) for n in v.get("channels", [])]
                                      + list(v.get("packages", [])))
        for v in views)


def views_from_text(text: str) -> list[dict]:
    """ "All = 1, 2, Networks" lines: numbers are channels, the rest packages."""
    views = []
    for line in text.splitlines():
        name, sep, parts = line.partition("=")
        if not line.strip():
            continue
        if not sep:
            raise ValueError(f"“{line.strip()}”: a view is Name = 1, 2, Package")
        items = [p.strip() for p in parts.split(",") if p.strip()]
        view: dict = {"name": name.strip()}
        numbers = [int(p) for p in items if p.isdigit()]
        names = [p for p in items if not p.isdigit()]
        if numbers:
            view["channels"] = numbers
        if names:
            view["packages"] = names
        views.append(view)
    return views


class Web:
    def __init__(self, shadow: Shadow | None = None):
        self.shadow = shadow or Shadow()
        self.sessions = Sessions()
        self.watching = watching.Watching(watching.Library())
        self.seen: dict[str, float] = {}  # room -> when its TV last asked anything

    # Routing

    def handle(self, method: str, path: str, query: dict, form: dict, cookie: str | None,
               address: str, origin_ok: bool) -> Reply:
        if path == "/admin.css":
            return Reply(body=CSS, content_type="text/css; charset=utf-8",
                         headers={"Cache-Control": "max-age=3600"})
        if path == "/login":
            return self.login(method, form, address)
        user = self.sessions.user(cookie)
        if user is None:
            return Reply.redirect("/login")
        if method == "POST" and not origin_ok:
            return Reply(403, page("Refused", "<p>That form came from another site.</p>", user))
        if path == "/logout" and method == "POST":
            self.sessions.end(cookie)
            return Reply.redirect("/login", **{"Set-Cookie": _cookie("", 0)})
        if path == "/guide":
            return Reply(body=self.guide(user))
        if user not in ADMINS:
            return Reply.redirect("/guide")
        try:
            if path == "/":
                return Reply(body=self.overview(user, query.get("note", "")))
            if path == "/channel":
                return self.channel(user, method, query, form)
            if path == "/packages":
                return self.packages(user, method, form)
            if path == "/rooms":
                return self.rooms(user, method, form)
            if path == "/stats":
                return Reply(body=self.stats(user, query.get("days", "7")))
            if path == "/rebuild" and method == "POST":
                number = int(form.get("number", "0"))
                sync.run(rebuild={number})
                return Reply.redirect(f"/?note=Channel+{number}+planned+afresh")
        except FileNotFoundError:
            return Reply(503, page("Not yet", "<p>No schedule yet: telly sync hasn't run.</p>", user))
        return Reply(404, page("Not here", "<p>There's no such page.</p>", user))

    # Stats

    def stats(self, user: str, days_text: str) -> str:
        days = int(days_text) if days_text in ("1", "7", "30", "365") else 7
        names = {c["number"]: c["name"] for c in sync.saved_lineup()["channels"]}
        got = self.watching.stats(days, names)
        spans = " ".join(
            f'<a href="/stats?days={d}"{" class=on" if d == days else ""}>{label}</a>'
            for d, label in ((1, "Today"), (7, "7 days"), (30, "30 days"), (365, "A year")))

        def hours(minutes: float) -> str:
            return f"{minutes / 60:.1f} h" if minutes >= 90 else f"{minutes:.0f} min"

        def table(heading: str, rows: list, limit: int = 15) -> str:
            if not rows:
                return ""
            most = rows[0][1] or 1
            body = "".join(
                f"<tr><td>{esc(str(name))}</td><td class=bar><span style='width:{100 * m / most:.0f}%'>"
                f"</span></td><td class=num>{hours(m)}</td></tr>" for name, m in rows[:limit])
            return f"<div class=card><h2>{heading}</h2><table class='list stats'>{body}</table></div>"

        if not got["minutes"]:
            body = "<p class=dim>Nothing watched in this time yet. The TVs report as they play.</p>"
        else:
            body = (f"<p class=lead>{hours(got['minutes'])} watched.</p>"
                    + table("Channels", got["channels"]) + table("Rooms", got["rooms"])
                    + table("Shows and films", got["titles"], 20)
                    + table("By day", [(d, m) for d, m in got["by_day"]][::-1], 31))
        return page("Stats", f"""
<div class=bar><h1>Stats</h1><span class=spans>{spans}</span></div>
{body}""", user, current="stats")

    # Signing in

    def login(self, method: str, form: dict, address: str) -> Reply:
        problem = ""
        if method == "POST":
            if self.sessions.locked_out(address):
                problem = "Too many tries. Wait ten minutes."
            elif self.shadow.verify(form.get("user", ""), form.get("password", "")):
                token = self.sessions.create(form["user"])
                return Reply.redirect("/", **{"Set-Cookie": _cookie(token, SESSION_SECONDS)})
            else:
                self.sessions.failed(address)
                problem = "That isn't right."
        body = f"""
<form method="post" action="/login" class="login card">
  <h1>telly</h1>
  {f'<p class="problem">{esc(problem)}</p>' if problem else ''}
  <label>Account <input name="user" autocomplete="username" autofocus></label>
  <label>Password <input name="password" type="password" autocomplete="current-password"></label>
  <button>Sign in</button>
</form>"""
        return Reply(401 if problem else 200, page("Sign in", body, None))

    # Channels

    def overview(self, user: str, note: str) -> str:
        lineup = sync.saved_lineup()
        now = time.time()
        rows = []
        custom = {c["number"]: c for c in _raw().get("channel", [])}
        for ch in lineup["channels"]:
            path = config.SCHEDULE_DIR / f"{ch['number']}.jsonl"
            current, following = schedule.on_at(path, now)
            on = (f"{esc(current.label)} <span class=dim>until {_clock(current.end)}</span>"
                  if current else "—")
            after = f"{_clock(following.start)} {esc(following.label)}" if following else ""
            kind = (f'<a href="/channel?n={ch["number"]}">edit</a>' if ch["number"] in custom
                    else f'<span class=dim>{esc(ch["package"] or "")}</span>')
            rows.append(f"""<tr{' class=dark' if ch['dark'] else ''}>
  <td class=num>{ch['number']}</td><td><b>{esc(ch['name'])}</b></td>
  <td>{on}</td><td class=dim>{after}</td><td>{kind}</td>
  <td><form method=post action=/rebuild><input type=hidden name=number value={ch['number']}>
      <button class=small title="Plan afresh from the end of what's on">rebuild</button></form></td>
</tr>""")
        body = f"""
{f'<p class="note">{esc(note)}</p>' if note else ''}
<div class=bar><h1>Channels</h1><a class=button href="/channel?new=1">Add a channel</a></div>
<table class=list>
<tr><th>#</th><th>Channel</th><th>On now</th><th>Next</th><th></th><th></th></tr>
{''.join(rows)}
</table>"""
        return page("Channels", body, user, "channels")

    def channel(self, user: str, method: str, query: dict, form: dict) -> Reply:
        data = _raw()
        was = int(form.get("was") or query.get("n") or 0)
        existing = next((c for c in data.get("channel", []) if c.get("number") == was), None)
        if not existing and not (query.get("new") or form.get("new")):
            return Reply(404, page("Not here", "<p>No such channel.</p>", user))
        if method == "GET":
            return Reply(body=self._channel_page(user, existing or _new_channel(data), data, was))
        action = form.get("action", "preview")
        if action == "delete" and existing:
            data["channel"] = [c for c in data["channel"] if c is not existing]
            _renumber_in_views(data, was, None)
            return self._save(user, data, f"Channel {was} deleted")
        try:
            edited = _channel_from_form(form, existing, data.get("rooms", {}))
        except ValueError as error:
            return Reply(400, self._channel_page(user, existing or {}, data, was, [str(error)],
                                                 form=form))
        others = [c for c in data.get("channel", []) if c is not existing]
        trial = {**data, "channel": others + [edited]}
        if existing and edited["number"] != was:
            trial["view"] = [dict(v) for v in data.get("view", [])]
            _renumber_in_views(trial, was, edited["number"])
        try:
            lineup = channels.parse(trial)
        except channels.ChannelsError as error:
            return Reply(400, self._channel_page(user, edited, data, was, error.problems))
        if action == "save":
            trial["channel"] = sorted(trial["channel"], key=lambda c: c["number"])
            return self._save(user, trial, f"Channel {edited['number']} saved")
        checked = next(c for c in lineup.channels if c.number == edited["number"])
        return Reply(body=self._channel_page(user, edited, data, was, preview=checked))

    def _channel_page(self, user: str, ch: dict, data: dict, was: int,
                      problems: list[str] | None = None, preview: channels.Channel | None = None,
                      form: dict | None = None) -> str:
        cat = _catalog()
        val = (lambda k, d="": form.get(k, d)) if form else (lambda k, d="": ch.get(k, d))
        rooms = data.get("rooms", {})
        chosen = ch.get("rooms", "all")
        room_boxes = "".join(
            f'<label class=check><input type=checkbox name=room value="{esc(r)}"'
            f'{" checked" if chosen == "all" or r in chosen else ""}> {esc(r)}</label>'
            for r in rooms)
        order = val("order", "shuffle")
        rating = val("rating_max", "") or ""
        sources = form.get("sources", "") if form else sources_text(ch.get("sources", []))
        exclude = form.get("exclude", "") if form else sources_text(ch.get("exclude", []))
        blocks = ch.get("block", [])
        block_note = (f'<p class=dim>{len(blocks)} time slot{"s" if len(blocks) > 1 else ""} '
                      f'({", ".join(esc(f"{b.get("days")} {b.get("from")}–{b.get("to")}") for b in blocks)}) '
                      f'kept as they are; change them in channels.toml.</p>' if blocks else "")
        body = f"""
<div class=bar><h1>{esc(ch.get('name') or 'A new channel')}</h1><a href="/">Back to channels</a></div>
{_problems(problems)}
<form method=post action=/channel class="card editor">
  <input type=hidden name=was value="{was or ''}">
  {'' if was else '<input type=hidden name=new value=1>'}
  <div class=row>
    <label class=narrow>Number <input name=number value="{esc(str(val('number', '')))}" inputmode=numeric></label>
    <label class=wide>Name <input name=name value="{esc(str(val('name', '')))}"></label>
  </div>
  <label>Sources <span class=dim>one a line; any line can match. Within a line, “;” joins
    what must all match and “|” separates choices: <code>genre: Comedy | Crime; type: movie</code></span>
    <textarea name=sources id=sources rows=4 spellcheck=false>{esc(sources)}</textarea></label>
  {_suggestions(cat)}
  <label>Leave out <span class=dim>(the same way)</span>
    <textarea name=exclude rows=2 spellcheck=false>{esc(exclude)}</textarea></label>
  <div class=row>
    <label>Order <select name=order>{_options(channels.ORDERS, order)}</select></label>
    <label>Rated at most <select name=rating_max>{_options(('',) + ratings.LADDER, rating, {'': 'any'})}</select></label>
    <label class=narrow>Days before a film repeats <input name=no_repeat_days value="{esc(str(val('no_repeat_days', channels.DEFAULT_NO_REPEAT_DAYS)))}" inputmode=numeric></label>
  </div>
  <label class=check><input type=checkbox name=allow_unrated{' checked' if val('allow_unrated', False) else ''}> Unrated titles too, when rated at most is set</label>
  <div class=rooms><span>Rooms</span> {room_boxes}</div>
  {block_note}
  <div class=actions>
    <button name=action value=preview class=secondary>Preview</button>
    <button name=action value=save>Save</button>
    {'<button name=action value=delete class=danger>Delete</button>' if was else ''}
  </div>
</form>
{self._preview(preview, cat) if preview else ''}"""
        return page(ch.get("name") or "New channel", body, user, "channels")

    def _preview(self, ch: channels.Channel, cat: Catalog) -> str:
        """What the channel would take, and its next day, planned but not saved."""
        rules = ([ch.rule] if ch.rule else []) + [b.rule for b in ch.blocks]
        taken = {t.id: t for r in rules
                 for t in select(cat, r.sources, r.exclude, ch.rating_max, ch.allow_unrated)}
        films = sum(t.kind == "movie" for t in taken.values())
        with tempfile.TemporaryDirectory() as scratch:
            path = Path(scratch) / "preview.jsonl"
            schedule.extend(ch, cat, path, time.time(), PREVIEW_HOURS * 3600, config.TIMEZONE)
            airings = schedule.load(path)[1]
        listing = "".join(
            f"<li><span class=time>{_clock(a.start, day=True)}</span> {esc(a.label)}</li>"
            for a in airings[:60])
        names = ", ".join(esc(t.name) for t in sorted(taken.values(), key=lambda t: t.name)[:40])
        more = f" and {len(taken) - 40} more" if len(taken) > 40 else ""
        return f"""
<section class=card>
  <h2>Preview: not saved yet</h2>
  <p><b>{films} films, {len(taken) - films} series</b>. {names}{more}</p>
  <ol class=schedule>{listing or '<li>Nothing matches: off air.</li>'}</ol>
</section>"""

    # Packages

    def packages(self, user: str, method: str, form: dict) -> Reply:
        data = _raw()
        problems = None
        if method == "POST" and "views" in form:
            try:
                trial = {**data, "view": views_from_text(form["views"])}
                if not trial["view"]:
                    del trial["view"]
                channels.parse(trial)
                return self._save(user, trial, "Views saved", to="/packages")
            except (ValueError, channels.ChannelsError) as error:
                problems = getattr(error, "problems", None) or [str(error)]
        elif method == "POST":
            was = form.get("was", "")
            existing = data.get("package", [])
            if form.get("action") == "delete":
                data["package"] = [p for p in existing if p.get("name") != was]
                return self._save(user, data, f"Package {was} deleted", to="/packages")
            try:
                edited = _package_from_form(form)
                names = [p.get("name") for p in existing]
                in_place = (existing[:names.index(was)] + [edited] + existing[names.index(was) + 1:]
                            if was in names else existing + [edited])  # an edit keeps its place
                trial = {**data, "package": in_place}
                channels.parse(trial)
                return self._save(user, trial, f"Package {edited['name']} saved", to="/packages")
            except (ValueError, channels.ChannelsError) as error:
                problems = getattr(error, "problems", None) or [str(error)]
        cat = _catalog()
        lineup = channels.parse(data)
        cards = [self._package_card(raw, pkg, cat)
                 for raw, pkg in zip(data.get("package", []), lineup.packages, strict=True)]
        cards.append(self._package_card({"name": "", "make": "genre", "numbers": 400}, None, cat))
        views = f"""
<form method=post action=/packages class="card editor">
  <h2>The guide's views</h2>
  <p class=dim>What the guide's tabs show, and what ▲ ▼ flip through on the TV; the first is
    the default. One view a line: its name, then channel numbers and package names, in order.</p>
  <label><textarea name=views rows=5 spellcheck=false>{esc(views_text(data.get("view", [])))}</textarea></label>
  <div class=actions><button name=action value=save>Save the views</button></div>
</form>"""
        body = f"""
<div class=bar><h1>Packages</h1></div>
<p class=dim>Each makes a channel per network (series), genre or decade (films and series),
and keeps up as Jellyfin changes. Channels are numbered alphabetically.</p>
{_problems(problems)}
{views}
{''.join(cards)}"""
        return Reply(400 if problems else 200, page("Packages", body, user, "packages"))

    def _package_card(self, raw: dict, pkg: channels.Package | None, cat: Catalog) -> str:
        made = packages.groups(pkg, cat) if pkg else {}
        made_list = ", ".join(esc(g) for g in made) or "none yet"
        merge = "\n".join(f"{g} = {' | '.join(m)}" for g, m in raw.get("merge", {}).items())
        title = esc(raw["name"]) if raw.get("name") else "A new package"
        return f"""
<form method=post action=/packages class="card editor">
  <h2>{title}</h2>
  {f'<p class=dim>{len(made)} channels: {made_list}</p>' if pkg else ''}
  <input type=hidden name=was value="{esc(raw.get('name', ''))}">
  <div class=row>
    <label class=wide>Name <input name=name value="{esc(raw.get('name', ''))}"></label>
    <label>A channel per <select name=make>{_options(channels.MAKES, raw.get('make', 'genre'))}</select></label>
    <label class=narrow>Numbered from <input name=numbers value="{raw.get('numbers', '')}" inputmode=numeric></label>
  </div>
  <div class=row>
    <label>Films or series <select name=type>{_options(('', 'movie', 'series'), raw.get('type', ''), {'': 'both'})}</select></label>
    <label class=narrow>Fewest titles for a channel <input name=min_items value="{raw.get('min_items', 1)}" inputmode=numeric></label>
    <label>Order <select name=order>{_options(channels.ORDERS, raw.get('order', 'sequential' if raw.get('make') == 'network' else 'shuffle'))}</select></label>
    <label>Rated at most <select name=rating_max>{_options(('',) + ratings.LADDER, raw.get('rating_max', ''), {'': 'any'})}</select></label>
    <label class=narrow>Days before a film repeats <input name=no_repeat_days value="{raw.get('no_repeat_days', channels.DEFAULT_NO_REPEAT_DAYS)}" inputmode=numeric></label>
  </div>
  <div class=row>
    <label class=narrow>Fewest seasons (shows) <input name=min_seasons value="{raw.get('min_seasons', 4)}" inputmode=numeric></label>
    <label class=wide>Always a channel (shows) <span class=dim>one series a line</span>
      <textarea name=include rows=2 spellcheck=false>{esc(chr(10).join(raw.get('include', [])))}</textarea></label>
  </div>
  <label>Merge <span class=dim>one group a line: <code>BBC = BBC One | BBC Two</code></span>
    <textarea name=merge rows=2 spellcheck=false>{esc(merge)}</textarea></label>
  <label>Skip <span class=dim>one name a line</span>
    <textarea name=skip rows=2 spellcheck=false>{esc(chr(10).join(raw.get('skip', [])))}</textarea></label>
  <div class=actions>
    <button name=action value=save>{'Save' if pkg else 'Add'}</button>
    {'<button name=action value=delete class=danger>Delete</button>' if pkg else ''}
  </div>
</form>"""

    # Rooms

    def rooms(self, user: str, method: str, form: dict) -> Reply:
        data = _raw()
        problems = None
        if method == "POST":
            rooms = {}
            for line in form.get("rooms", "").splitlines():
                name, sep, address = line.partition("=")
                if line.strip() and not sep:
                    problems = [f"“{line.strip()}”: a room is name = address"]
                    break
                if sep:
                    rooms[name.strip()] = address.strip()
            if not problems:
                trial = {**data, "rooms": rooms}
                try:
                    channels.parse(trial)
                    return self._save(user, trial, "Rooms saved", to="/rooms")
                except channels.ChannelsError as error:
                    problems = error.problems
        rows = []
        for room, address in data.get("rooms", {}).items():
            seen = self.seen.get(room)
            when = _ago(time.time() - seen) if seen else "not since telly started"
            rows.append(f"<tr><td><b>{esc(room)}</b></td><td>{esc(address)}</td>"
                        f"<td class=dim>{when}</td></tr>")
        text = "\n".join(f"{r} = {a}" for r, a in data.get("rooms", {}).items())
        body = f"""
<div class=bar><h1>Rooms</h1></div>
{_problems(problems)}
<table class=list><tr><th>Room</th><th>TV's address</th><th>Last asked</th></tr>{''.join(rows)}</table>
<form method=post action=/rooms class="card editor">
  <label>Rooms <span class=dim>one a line: <code>main = 10.7.2.5</code>. A TV is known by its
    fixed address; one that isn't here gets nothing.</span>
    <textarea name=rooms rows=5 spellcheck=false>{esc(text)}</textarea></label>
  <div class=actions><button name=action value=save>Save</button></div>
</form>"""
        return Reply(400 if problems else 200, page("Rooms", body, user, "rooms"))

    # The house's guide

    def guide(self, user: str) -> str:
        lineup = sync.saved_lineup()
        now = time.time()
        start = now - now % 1800
        end = start + GUIDE_HOURS * 3600
        marks = "".join(f'<span style="left:{(t - start) / (end - start) * 100:.3f}%">{_clock(t)}</span>'
                        for t in range(int(start), int(end), 1800))
        rows = []
        for ch in lineup["channels"]:
            cells = []
            for a in schedule.window(config.SCHEDULE_DIR / f"{ch['number']}.jsonl", start, end):
                left = (max(a.start, start) - start) / (end - start) * 100
                width = (min(a.end, end) - max(a.start, start)) / (end - start) * 100
                cls = "cell now" if a.start <= now < a.end else "cell"
                cells.append(f'<div class="{cls}" style="left:{left:.3f}%;width:{width:.3f}%" '
                             f'title="{_clock(a.start)}–{_clock(a.end)} {esc(a.label)}">'
                             f'{esc(a.label)}</div>')
            rows.append(f'<div class=grow><div class=tile><span class=dim>{ch["number"]}</span> '
                        f'{esc(ch["name"])}</div><div class=track>{"".join(cells)}</div></div>')
        line = (now - start) / (end - start) * 100
        body = f"""
<div class=bar><h1>Guide</h1><span class=dim>the next {GUIDE_HOURS} hours, as every TV sees them</span></div>
<div class=guide>
  <div class=grow><div class=tile></div><div class="track marks">{marks}</div></div>
  {''.join(rows)}
  <div class=nowline style="left:calc(190px + (100% - 190px) * {line / 100:.5f})"></div>
</div>"""
        return page("Guide", body, user, "guide")

    # Saving

    def _save(self, user: str, data: dict, note: str, to: str = "/") -> Reply:
        """Check, write channels.toml, and sync now so the TVs have it within a minute."""
        try:
            channels.parse(data)
        except channels.ChannelsError as error:
            return Reply(400, page("Not saved", _problems(error.problems), user))
        text = tomlout.dump(data)
        with sync.locked():
            tmp = config.CHANNELS_FILE.with_suffix(".tmp")
            tmp.write_text(text)
            tmp.replace(config.CHANNELS_FILE)
        report = sync.run()
        if report.warning:
            note += f" ({report.warning})"
        sep = "&" if "?" in to else "?"
        return Reply.redirect(f"{to}{sep}note={urllib.parse.quote_plus(note)}")


def _raw() -> dict:
    return tomllib.loads(config.CHANNELS_FILE.read_text())


def _catalog() -> Catalog:
    return sync.catalog()[0]


def _renumber_in_views(data: dict, was: int, now: int | None) -> None:
    """A channel renumbered (or deleted: ``now`` None) stays right in every view."""
    for view in data.get("view", []):
        if was in view.get("channels", []):
            numbers = [now if n == was else n for n in view["channels"]]
            view["channels"] = [n for n in numbers if n is not None]
            if not view["channels"]:
                del view["channels"]


def _new_channel(data: dict) -> dict:
    taken = {c.get("number") for c in data.get("channel", [])}
    number = next(n for n in range(1, 100) if n not in taken)
    return {"number": number, "name": "", "sources": [], "order": "shuffle"}


def _number(form: dict, key: str, what: str, default: int | None = None) -> int:
    text = form.get(key, "").strip()
    if not text and default is not None:
        return default
    if not text.isdigit():
        raise ValueError(f"{what} is a whole number")
    return int(text)


def _channel_from_form(form: dict, existing: dict | None, rooms: dict) -> dict:
    chosen = form.get("room", [])
    chosen = [chosen] if isinstance(chosen, str) else chosen
    ch: dict = {"number": _number(form, "number", "The number"),
                "name": form.get("name", "").strip()}
    if not rooms or set(chosen) >= set(rooms) or not chosen:
        ch["rooms"] = "all"
    else:
        ch["rooms"] = sorted(chosen)
    if ch["rooms"] == "all":
        del ch["rooms"]
    sources = sources_from_text(form.get("sources", ""))
    if sources or not (existing and existing.get("block")):
        ch["sources"] = sources
    exclude = sources_from_text(form.get("exclude", ""))
    if exclude:
        ch["exclude"] = exclude
    ch["order"] = form.get("order", "shuffle")
    if form.get("rating_max"):
        ch["rating_max"] = form["rating_max"]
    if form.get("allow_unrated"):
        ch["allow_unrated"] = True
    days = _number(form, "no_repeat_days", "Days before a film repeats", channels.DEFAULT_NO_REPEAT_DAYS)
    if days != channels.DEFAULT_NO_REPEAT_DAYS:
        ch["no_repeat_days"] = days
    for kept in ("pad", "filler", "block"):  # set in channels.toml only
        if existing and kept in existing:
            ch[kept] = existing[kept]
    return ch


def _package_from_form(form: dict) -> dict:
    pkg: dict = {"name": form.get("name", "").strip(), "make": form.get("make", "genre"),
                 "numbers": _number(form, "numbers", "Numbered from")}
    if form.get("type"):
        pkg["type"] = form["type"]
    min_items = _number(form, "min_items", "Fewest titles for a channel", 1)
    if min_items != 1:
        pkg["min_items"] = min_items
    pkg["order"] = form.get("order", "shuffle")
    if form.get("rating_max"):
        pkg["rating_max"] = form["rating_max"]
    days = _number(form, "no_repeat_days", "Days before a film repeats", channels.DEFAULT_NO_REPEAT_DAYS)
    if days != channels.DEFAULT_NO_REPEAT_DAYS:
        pkg["no_repeat_days"] = days
    merge = {}
    for line in form.get("merge", "").splitlines():
        group, sep, members = line.partition("=")
        if line.strip() and not sep:
            raise ValueError(f"“{line.strip()}”: a merge is Group = Name | Name")
        if sep:
            merge[group.strip()] = [m.strip() for m in members.split("|") if m.strip()]
    if merge:
        pkg["merge"] = merge
    skip = [s.strip() for s in form.get("skip", "").splitlines() if s.strip()]
    if skip:
        pkg["skip"] = skip
    if pkg["make"] == "show":
        pkg["min_seasons"] = _number(form, "min_seasons", "Fewest seasons", 4)
        include = [s.strip() for s in form.get("include", "").splitlines() if s.strip()]
        if include:
            pkg["include"] = include
    return pkg


def _suggestions(cat: Catalog) -> str:
    """What Jellyfin has, to click into the sources box."""
    def names(pick) -> list[str]:
        found: dict[str, int] = {}
        for title in cat.titles.values():
            for name in pick(title):
                found[name] = found.get(name, 0) + 1
        return sorted(found, key=str.casefold)

    groups = [
        ("genre", names(lambda t: t.genres)),
        ("network", names(lambda t: t.networks if t.kind == "series" else ())),
        ("decade", names(lambda t: (f"{t.year // 10 * 10}s",) if t.year else ())),
        ("library", names(lambda t: t.libraries)),
        ("series", names(lambda t: (t.name,) if t.kind == "series" else ())),
        ("type", ["movie", "series"]),
        ("added", ["7d", "30d", "90d"]),
    ]
    blocks = "".join(
        f'<details><summary>{k}</summary>'
        + "".join(f'<button type=button class=chip data-add="{esc(k)}: {esc(n)}">{esc(n)}</button>'
                  for n in ns)
        + "</details>"
        for k, ns in groups if ns)
    return f"""<div class=suggest><span class=dim>Jellyfin has:</span>{blocks}</div>
<script>
document.querySelectorAll('[data-add]').forEach(b => b.addEventListener('click', () => {{
  const box = document.getElementById('sources');
  box.value = (box.value.trim() ? box.value.trim() + '\\n' : '') + b.dataset.add;
  box.focus();
}}));
</script>"""


def _options(values, chosen, labels: dict | None = None) -> str:
    labels = labels or {}
    return "".join(f'<option value="{esc(v)}"{" selected" if v == chosen else ""}>'
                   f'{esc(labels.get(v, v))}</option>' for v in values)


def _problems(problems: list[str] | None) -> str:
    if not problems:
        return ""
    return ('<div class=problem><b>Not saved:</b><ul>'
            + "".join(f"<li>{esc(p)}</li>" for p in problems) + "</ul></div>")


def _clock(t: float, day: bool = False) -> str:
    when = dt.datetime.fromtimestamp(t, config.TIMEZONE)
    today = dt.datetime.now(config.TIMEZONE).date()
    if day and when.date() != today:
        return when.strftime("%a %H:%M")
    return when.strftime("%H:%M")


def _ago(seconds: float) -> str:
    if seconds < 90:
        return "just now"
    if seconds < 5400:
        return f"{round(seconds / 60)} min ago"
    if seconds < 129600:
        return f"{round(seconds / 3600)} h ago"
    return f"{round(seconds / 86400)} days ago"


def _cookie(token: str, seconds: int) -> str:
    return (f"{SESSION_COOKIE}={token}; Max-Age={seconds}; Path=/; Secure; HttpOnly; "
            "SameSite=Strict")


def page(title: str, body: str, user: str | None, current: str = "") -> str:
    tabs = [("channels", "/", "Channels"), ("packages", "/packages", "Packages"),
            ("rooms", "/rooms", "Rooms"), ("guide", "/guide", "Guide"),
            ("stats", "/stats", "Stats")]
    if user and user not in ADMINS:
        tabs = [t for t in tabs if t[0] == "guide"]
    nav = "".join(f'<a href="{href}"{" class=on" if key == current else ""}>{label}</a>'
                  for key, href, label in tabs) if user else ""
    out = (f'<form method=post action=/logout><button class="small secondary">Sign out '
           f'{esc(user)}</button></form>' if user else "")
    return f"""<!doctype html>
<html lang=en><head><meta charset=utf-8>
<meta name=viewport content="width=device-width, initial-scale=1">
<title>{esc(title)} · telly</title>
<link rel=stylesheet href=/admin.css>
</head><body>
<header><span class=logo>telly</span><nav>{nav}</nav><span class=version>{__version__}</span>{out}</header>
<main>{body}</main>
</body></html>"""


CSS = (resources.files("telly") / "admin.css").read_text()  # a real file, served as /admin.css
