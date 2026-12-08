"""Live channels: a broadcaster's own stream, played as it comes. Their guide rows hold
plain "Live" blocks (nothing is known of what's on), and their logos are kept here so the
TVs never fetch from elsewhere. A block's title is "live:<number>": the TVs draw its art."""

import json
import os
import urllib.request
from dataclasses import replace
from pathlib import Path

from telly import schedule

BLOCK = 6 * 3600  # one guide block per six hours, on the hour
LOGO_MAX = 2 * 1024 * 1024
USER_AGENT = "telly"


def airings(number: int, start: float, until: float) -> list[schedule.Airing]:
    t = int(start) - int(start) % BLOCK
    out = []
    while t < until:
        out.append(schedule.Airing(t, t + BLOCK, "live", title=f"live:{number}", name="Live"))
        t += BLOCK
    return out


def top_up(path: Path, number: int, now: float, ahead: int) -> bool:
    """Its guide row from the block before now to ``ahead`` on; whether it changed."""
    _, have = schedule.load(path)
    want = airings(number, now - BLOCK, now + ahead)
    if (have and have[0].start <= want[0].start and have[-1].end >= want[-1].end
            and have[-1].title == want[-1].title):
        return False
    schedule.save(path, {"live": True}, want)
    return True


def fill(number: int, listed: list[schedule.Airing], now: float,
         ahead: int) -> list[schedule.Airing]:
    """[listed] with "Live" blocks round it, from the block before now to ``ahead`` on: what
    isn't listed isn't known."""
    out: list[schedule.Airing] = []
    t = int(now) - int(now) % BLOCK - BLOCK
    for airing in sorted(listed, key=lambda a: a.start):
        if airing.end <= t:
            continue
        if airing.start > t:
            out += [replace(a, end=min(a.end, airing.start))
                    for a in airings(number, t, airing.start)]
        out.append(replace(airing, start=max(airing.start, t),
                           title=airing.title or f"live:{number}"))
        t = airing.end
    out += [replace(a, start=max(a.start, t)) for a in airings(number, t, now + ahead)]
    return out


def fetch_logos(channels: list[tuple[int, str]], folder: Path) -> None:
    """Each channel's logo ((number, address)), fetched when its address is new; one that
    fails stays unknown."""
    folder.mkdir(parents=True, exist_ok=True)
    index_file = folder / "index.json"
    try:
        index = json.loads(index_file.read_text())
    except (FileNotFoundError, ValueError):
        index = {}
    keep = {}
    for number, url in channels:
        key = str(number)
        if not url:
            continue
        if index.get(key) == url and (folder / key).exists():
            keep[key] = url
            continue
        data = _get(url)
        if data:
            tmp = folder / f"{key}.tmp"
            tmp.write_bytes(data)
            os.replace(tmp, folder / key)
            keep[key] = url
    for path in folder.iterdir():
        if path.name != "index.json" and path.name not in keep:
            path.unlink()
    tmp = index_file.with_suffix(".tmp")
    tmp.write_text(json.dumps(keep, indent=1))
    os.replace(tmp, index_file)


def _get(url: str) -> bytes | None:
    try:
        request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
        with urllib.request.urlopen(request, timeout=15) as response:
            data = response.read(LOGO_MAX + 1)
    except OSError:
        return None
    return data if 0 < len(data) <= LOGO_MAX else None
