"""Pluto TV: its channels, listings and streams, through the same services its web app uses.

homehub keeps one anonymous session (a token that lasts a day) and builds each stream's
address with it, so the TVs play Pluto's own streams, ads included. Unofficial: Pluto's
terms allow its own apps only, and its services change; when they fail, the Pluto view goes
quiet and nothing else is touched."""

import hashlib
import json
import os
import time
import urllib.parse
import urllib.request
import uuid
from datetime import UTC, datetime

from telly import config, schedule

BOOT = "https://boot.pluto.tv/v4/start"
CHANNELS = "https://service-channels.clusters.pluto.tv/v2/guide"
SESSION_FILE = config.STATE_DIR / "pluto-session.json"
CHANNELS_FILE = config.STATE_DIR / "pluto-channels.json"  # the last list Pluto gave
ART_DIR = config.STATE_DIR / "pluto-art"  # programmes' pictures, <key> each, kept on first ask
ART_INDEX = config.STATE_DIR / "pluto-art.json"  # key -> Pluto's address, for what's listed
ART_MAX = 4 * 1024 * 1024
USER_AGENT = "Mozilla/5.0"
SESSION_MAX = 12 * 3600  # the token lasts 24 h; a fresh one well before
LISTINGS_MINUTES = 720  # as far ahead as Pluto lists
BATCH = 40  # channels per listings request
PROMOTIONS = {"Season's Greetings", "New on Pluto TV"}  # Pluto's categories that aren't genres
OTHER = "More"  # the group of a channel in no genre


class PlutoError(Exception):
    pass


def session(now: float | None = None) -> dict:
    """The kept session, or a fresh one when it's old."""
    now = time.time() if now is None else now
    try:
        kept = json.loads(SESSION_FILE.read_text())
        if now - kept["got"] < min(SESSION_MAX, kept.get("refresh", SESSION_MAX)):
            return kept
        client = kept["client"]
    except (FileNotFoundError, ValueError, KeyError):
        client = str(uuid.uuid4())
    query = urllib.parse.urlencode({
        "appName": "web", "appVersion": "9.0.0", "deviceVersion": "120.0.0",
        "deviceModel": "web", "deviceMake": "chrome", "deviceType": "web",
        "clientID": client, "clientModelNumber": "1.0.0", "serverSideAds": "false",
    })
    got = _get(f"{BOOT}?{query}")
    try:
        fresh = {"got": now, "client": client, "token": got["sessionToken"],
                 "stitcher": got["servers"]["stitcher"], "params": got["stitcherParams"],
                 "refresh": int(got.get("refreshInSec") or SESSION_MAX)}
    except (KeyError, TypeError):
        raise PlutoError("Pluto's start service answered without a session") from None
    _save(SESSION_FILE, fresh)
    return fresh


def stream(channel_id: str) -> str:
    """Where a channel's stream is now."""
    s = session()
    return (f"{s['stitcher']}/v2/stitch/hls/channel/{channel_id}/master.m3u8?{s['params']}"
            f"&jwt={s['token']}&masterJWTPassthrough=true")


def channels() -> list[dict]:
    """Pluto's channels ({id, name, logo, group}) by genre in Pluto's order, alphabetical
    within one; the last list when it can't say. A channel's genre is its first in Pluto's
    order, leaving out promotions."""
    try:
        token = session()["token"]
        got = _data(_get(f"{CHANNELS}/channels?channelIds=&offset=0&limit=1000&sort=number%3Aasc",
                         token))
        genres = [c for c in _data(_get(f"{CHANNELS}/categories", token))
                  if isinstance(c, dict) and c.get("name") and c["name"] not in PROMOTIONS]
        group = {}
        for genre in genres:
            for channel_id in genre.get("channelIDs") or []:
                group.setdefault(channel_id, genre["name"].strip())
        order = {name: i for i, name in enumerate(dict.fromkeys(group.values()))}
        found = [{"id": c["id"], "name": c["name"].strip(), "logo": _logo(c),
                  "group": group.get(c["id"], OTHER)}
                 for c in got if isinstance(c, dict) and c.get("id") and c.get("name")
                 and not c.get("plutoOfficeOnly")]
    except (PlutoError, KeyError, TypeError, AttributeError):
        try:
            return json.loads(CHANNELS_FILE.read_text())
        except (FileNotFoundError, ValueError):
            return []
    found.sort(key=lambda c: (order.get(c["group"], len(order)), c["name"].casefold()))
    _save(CHANNELS_FILE, found)
    return found


def listings(ids: list[str], now: float) -> dict[str, list[schedule.Airing]]:
    """What's on each channel from the hour before now, as far as Pluto lists. A programme
    with a picture has the title "art:<key>"; the keys are written to ART_INDEX."""
    start = datetime.fromtimestamp(now - now % 3600 - 3600, UTC).strftime("%Y-%m-%dT%H:%M:%S.000Z")
    token = session()["token"]
    out: dict[str, list[schedule.Airing]] = {}
    art: dict[str, str] = {}
    for i in range(0, len(ids), BATCH):
        part = ",".join(ids[i:i + BATCH])
        got = _get(f"{CHANNELS}/timelines?start={start}&channelIds={part}"
                   f"&duration={LISTINGS_MINUTES}", token)
        for row in got.get("data", []):
            out[row.get("channelId", "")] = [a for t in row.get("timelines", [])
                                             if (a := _airing(t, art)) is not None]
    _save(ART_INDEX, art)
    for path in ART_DIR.glob("*") if ART_DIR.exists() else ():
        if path.name not in art:
            path.unlink()
    return out


def art(key: str) -> bytes | None:
    """A programme's picture: kept, or fetched from Pluto and kept; None if it isn't listed."""
    if not key.isalnum():
        return None
    kept = ART_DIR / key
    if kept.exists():
        return kept.read_bytes()
    try:
        url = json.loads(ART_INDEX.read_text())[key]
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(request, timeout=15) as response:
            data = response.read(ART_MAX + 1)
    except (OSError, ValueError, KeyError):
        return None
    if not data or len(data) > ART_MAX:
        return None
    ART_DIR.mkdir(parents=True, exist_ok=True)
    tmp = kept.with_suffix(".tmp")
    tmp.write_bytes(data)
    os.replace(tmp, kept)
    return data


def _picture(t: dict) -> str:
    """The programme's wide picture: its series' for an episode, its own for a film."""
    episode = t.get("episode") or {}
    for source in (episode.get("series") or {}, episode):
        path = (source.get("featuredImage") or {}).get("path", "")
        if path.startswith("https://") and "/default/" not in path:
            return path
    return ""


def _airing(t: dict, art: dict[str, str]) -> schedule.Airing | None:
    try:
        start, end = _seconds(t["start"]), _seconds(t["stop"])
    except (KeyError, ValueError):
        return None
    if end <= start:
        return None
    episode = t.get("episode") or {}
    series = episode.get("series") or {}
    title = (t.get("title") or "").strip()
    picture = _picture(t)
    key = hashlib.sha256(picture.encode()).hexdigest()[:20] if picture else ""
    if key:
        art[key] = picture
    shown = f"art:{key}" if key else ""
    if series.get("type") == "tv" and episode.get("name"):
        return schedule.Airing(start, end, "live", title=shown, name=episode["name"].strip(),
                               series=series.get("name", title).strip(),
                               season=int(episode.get("season") or 0),
                               episode=int(episode.get("number") or 0))
    return schedule.Airing(start, end, "live", title=shown, name=title or "Live")


def _data(got) -> list:
    return got.get("data", []) if isinstance(got, dict) else got


def _seconds(text: str) -> int:
    return int(datetime.fromisoformat(text.replace("Z", "+00:00")).timestamp())


def _logo(channel: dict) -> str:
    for kind in ("colorLogoPNG", "solidLogoPNG"):
        for image in channel.get("images") or []:
            if image.get("type") == kind and str(image.get("url", "")).startswith("https://"):
                return image["url"]
    return ""


def _get(url: str, token: str | None = None):
    headers = {"User-Agent": USER_AGENT}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    try:
        request = urllib.request.Request(url, headers=headers)
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.loads(response.read())
    except (OSError, ValueError) as error:
        raise PlutoError(f"Pluto: {error}") from None


def _save(path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(".tmp")
    with os.fdopen(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as out:
        json.dump(data, out)
    os.replace(tmp, path)
