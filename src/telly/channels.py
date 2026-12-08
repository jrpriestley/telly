"""The channel settings, channels.toml: rooms, channels, packages, live channels and the
guide's views.

Read and checked here; every mistake is reported at once (ChannelsError), and a file
with any is never used.
"""

import hashlib
import json
import tomllib
from dataclasses import dataclass, field
from pathlib import Path

from telly.ratings import LADDER

ORDERS = ("shuffle", "sequential", "chronological")
PADS = ("run-over", "cut", "filler")
MAKES = ("network", "genre", "decade", "show")
SOURCE_KEYS = ("library", "collection", "series", "genre", "network", "tag", "person", "decade",
               "added", "type")
TYPES = ("movie", "series")
DAYS = ("mon", "tue", "wed", "thu", "fri", "sat", "sun")
DEFAULT_NO_REPEAT_DAYS = 7


class ChannelsError(Exception):
    def __init__(self, problems: list[str]):
        super().__init__("\n".join(problems))
        self.problems = problems


@dataclass(frozen=True)
class Rule:
    """What to play: any of ``sources``, none of ``exclude``, picked in ``order``."""

    sources: tuple[dict, ...]
    exclude: tuple[dict, ...] = ()
    order: str = "shuffle"


@dataclass(frozen=True)
class Block:
    """A slot in the week with its own rule. ``start``/``end`` are minutes after midnight;
    an end at or before the start runs past midnight."""

    days: frozenset[int]  # 0 = Monday
    start: int
    end: int
    rule: Rule

    @property
    def minutes(self) -> int:
        return self.end - self.start if self.end > self.start else self.end + 1440 - self.start


@dataclass(frozen=True)
class Channel:
    number: int
    name: str
    rooms: frozenset[str] | None  # None: every room
    rule: Rule | None  # None: off air outside its blocks
    blocks: tuple[Block, ...] = ()
    pad: str = "run-over"
    filler: tuple[dict, ...] = ()
    rating_max: str | None = None
    allow_unrated: bool = False
    no_repeat_days: int = DEFAULT_NO_REPEAT_DAYS
    package: str | None = None  # the package that made it
    dark: bool = False  # its package's genre or network has gone; removed after a day

    @property
    def fingerprint(self) -> str:
        """Changes whenever something that decides the schedule changes (not name or rooms)."""
        shape = [self.rule, self.blocks, self.pad, self.filler, self.rating_max,
                 self.allow_unrated, self.no_repeat_days, self.dark]
        text = json.dumps(shape, default=_plain, sort_keys=True)
        return hashlib.sha256(text.encode()).hexdigest()[:16]


@dataclass(frozen=True)
class Package:
    """A rule that makes a channel per network (series), per genre or per decade (films and
    series), or per show: a series with ``min_seasons`` seasons or more, or named in
    ``include``, in order on a channel of its own."""

    name: str
    make: str
    numbers: int
    type: str | None = None
    min_items: int = 1
    rooms: frozenset[str] | None = None
    order: str = "sequential"
    merge: dict[str, tuple[str, ...]] = field(default_factory=dict)
    skip: frozenset[str] = frozenset()
    rating_max: str | None = None
    allow_unrated: bool = False
    no_repeat_days: int = DEFAULT_NO_REPEAT_DAYS
    min_seasons: int = 4  # show
    include: frozenset[str] = frozenset()  # show: series that get a channel anyway


@dataclass(frozen=True)
class View:
    """A way through the channels, for the guide (and ▲ ▼ on the TV): hand-made channels
    by number and packages by name, in that order. The first view is the TV's default."""

    name: str
    channels: tuple[int, ...] = ()
    packages: tuple[str, ...] = ()
    live: bool = False  # every live channel, after the rest
    pluto: bool = False  # every Pluto TV channel, after those


@dataclass(frozen=True)
class Live:
    """A broadcaster's own free stream, played as it comes: no schedule, no listings."""

    number: int
    name: str
    url: str
    logo: str = ""  # where its logo is; "": none known
    rooms: frozenset[str] | None = None


@dataclass
class Lineup:
    rooms: dict[str, str]  # name -> the TV's address
    channels: list[Channel]  # the hand-made ones
    packages: list[Package]
    views: list[View] = field(default_factory=list)
    live: list[Live] = field(default_factory=list)
    pluto: int | None = None  # Pluto TV's channels, numbered alphabetically from here; None: off


def _plain(value: object) -> object:
    if isinstance(value, frozenset | set):
        return sorted(value)
    if hasattr(value, "__dataclass_fields__"):
        return {k: getattr(value, k) for k in value.__dataclass_fields__}
    raise TypeError(type(value))


def load(path: Path) -> Lineup:
    """Read and check channels.toml."""
    try:
        data = tomllib.loads(path.read_text())
    except FileNotFoundError:
        raise ChannelsError([f"{path}: no such file"]) from None
    except tomllib.TOMLDecodeError as error:
        raise ChannelsError([f"{path}: {error}"]) from None
    return parse(data)


def parse(data: dict) -> Lineup:
    problems: list[str] = []
    rooms = data.get("rooms", {})
    if not isinstance(rooms, dict) or not all(isinstance(v, str) for v in rooms.values()):
        problems.append('[rooms]: each room is name = "address"')
        rooms = {}
    _no_unknown(data, ("rooms", "channel", "package", "view", "live", "pluto"), "the file",
                problems)
    channels = [_channel(raw, rooms, problems) for raw in data.get("channel", [])]
    packages = [_package(raw, rooms, problems) for raw in data.get("package", [])]
    live = [_live(raw, rooms, problems) for raw in data.get("live", [])]
    views = [_view(raw, channels, packages, problems) for raw in data.get("view", [])]
    view_names = [v.name for v in views]
    for name in {n for n in view_names if view_names.count(n) > 1}:
        problems.append(f"view {name!r}: two views have this name")
    seen: dict[int, str] = {}
    for channel in [*channels, *live]:
        if channel.number in seen:
            problems.append(f"channel {channel.number}: also {seen[channel.number]!r}")
        seen[channel.number] = channel.name
    names = [p.name for p in packages]
    for name in {n for n in names if names.count(n) > 1}:
        problems.append(f"package {name!r}: two packages have this name")
    pluto = _pluto(data.get("pluto"), problems)
    if problems:
        raise ChannelsError(problems)
    return Lineup(dict(rooms), channels, packages, views, live, pluto)


def _pluto(raw: object, problems: list[str]) -> int | None:
    if raw is None:
        return None
    if not isinstance(raw, dict):
        problems.append("[pluto]: a table with first = <number>")
        return None
    _no_unknown(raw, ("first",), "[pluto]", problems)
    first = raw.get("first")
    if not isinstance(first, int) or isinstance(first, bool) or not 1 <= first <= 8000:
        problems.append("[pluto]: first must be a whole number from 1 to 8000")
        return None
    return first


def _view(raw: dict, channels: list[Channel], packages: list[Package],
          problems: list[str]) -> View:
    where = f"view {raw.get('name', '?')!r}"
    _no_unknown(raw, ("name", "channels", "packages", "live", "pluto"), where, problems)
    name = raw.get("name")
    if not isinstance(name, str) or not name.strip():
        problems.append(f"{where}: needs a name")
        name = "?"
    numbers = raw.get("channels", [])
    if not isinstance(numbers, list) or not all(isinstance(n, int) for n in numbers):
        problems.append(f"{where}: channels is a list of channel numbers")
        numbers = []
    names = raw.get("packages", [])
    if not isinstance(names, list) or not all(isinstance(n, str) for n in names):
        problems.append(f"{where}: packages is a list of package names")
        names = []
    known = {c.number for c in channels}
    for number in numbers:
        if number not in known:
            problems.append(f"{where}: no channel {number}")
    for package in names:
        if package not in {p.name for p in packages}:
            problems.append(f"{where}: no package {package!r}")
    live = raw.get("live", False)
    if not isinstance(live, bool):
        problems.append(f"{where}: live is true or false")
        live = False
    pluto = raw.get("pluto", False)
    if not isinstance(pluto, bool):
        problems.append(f"{where}: pluto is true or false")
        pluto = False
    if not numbers and not names and not live and not pluto:
        problems.append(f"{where}: needs channels, packages, live or pluto")
    return View(name.strip(), tuple(numbers), tuple(names), live, pluto)


def _live(raw: dict, rooms: dict, problems: list[str]) -> Live:
    where = f"live {raw.get('number', raw.get('name', '?'))}"
    _no_unknown(raw, ("number", "name", "url", "logo", "rooms"), where, problems)
    number = raw.get("number")
    if not isinstance(number, int) or isinstance(number, bool) or not 1 <= number <= 9999:
        problems.append(f"{where}: number must be a whole number from 1 to 9999")
        number = 0
    name = raw.get("name")
    if not isinstance(name, str) or not name.strip():
        problems.append(f"{where}: needs a name")
        name = "?"
    url, logo = raw.get("url"), raw.get("logo", "")
    if not isinstance(url, str) or not url.startswith("https://"):
        problems.append(f"{where}: url is the stream's https:// address")
        url = ""
    if not isinstance(logo, str) or (logo and not logo.startswith("https://")):
        problems.append(f"{where}: logo is an https:// address")
        logo = ""
    return Live(number, name.strip(), url, logo,
                _rooms(raw.get("rooms", "all"), rooms, where, problems))


def _channel(raw: dict, rooms: dict, problems: list[str]) -> Channel:
    where = f"channel {raw.get('number', raw.get('name', '?'))}"
    _no_unknown(raw, ("number", "name", "rooms", "sources", "exclude", "order", "block", "pad",
                      "filler", "rating_max", "allow_unrated", "no_repeat_days"), where, problems)
    number = raw.get("number")
    if not isinstance(number, int) or isinstance(number, bool) or not 1 <= number <= 9999:
        problems.append(f"{where}: number must be a whole number from 1 to 9999")
        number = 0
    name = raw.get("name")
    if not isinstance(name, str) or not name.strip():
        problems.append(f"{where}: needs a name")
        name = "?"
    blocks = tuple(_block(b, f"{where} block {i + 1}", problems)
                   for i, b in enumerate(raw.get("block", [])))
    rule = None
    if "sources" in raw:
        rule = _rule(raw, where, problems)
    elif not blocks:
        problems.append(f"{where}: needs sources, or blocks")
    pad = raw.get("pad", "run-over")
    if pad not in PADS:
        problems.append(f"{where}: pad is one of {', '.join(PADS)}")
    filler = _sources(raw.get("filler", []), f"{where} filler", problems)
    if pad == "filler" and not filler:
        problems.append(f'{where}: pad = "filler" needs filler sources')
    return Channel(
        number=number,
        name=name.strip(),
        rooms=_rooms(raw.get("rooms", "all"), rooms, where, problems),
        rule=rule,
        blocks=blocks,
        pad=pad,
        filler=filler,
        rating_max=_rating_max(raw, where, problems),
        allow_unrated=bool(raw.get("allow_unrated", False)),
        no_repeat_days=_days_count(raw, where, problems),
    )


def _block(raw: dict, where: str, problems: list[str]) -> Block:
    _no_unknown(raw, ("days", "from", "to", "sources", "exclude", "order"), where, problems)
    start, end = _clock(raw.get("from"), where, problems), _clock(raw.get("to"), where, problems)
    if "sources" not in raw:
        problems.append(f"{where}: needs sources")
    return Block(_days(raw.get("days", "all"), where, problems), start, end,
                 _rule(raw, where, problems))


def _rule(raw: dict, where: str, problems: list[str]) -> Rule:
    order = raw.get("order", "shuffle")
    if order not in ORDERS:
        problems.append(f"{where}: order is one of {', '.join(ORDERS)}")
    sources = _sources(raw.get("sources", []), where, problems)
    if "sources" in raw and not sources:
        problems.append(f"{where}: sources is empty")
    return Rule(sources, _sources(raw.get("exclude", []), f"{where} exclude", problems), order)


def _sources(raw: object, where: str, problems: list[str]) -> tuple[dict, ...]:
    if not isinstance(raw, list) or not all(isinstance(s, dict) for s in raw):
        problems.append(f"{where}: sources are a list of {{ key = value }}")
        return ()
    for source in raw:
        if not source:
            problems.append(f"{where}: an empty source matches nothing")
        for key, value in source.items():
            if key not in SOURCE_KEYS:
                problems.append(f"{where}: unknown source key {key!r}")
            elif key == "type" and value not in TYPES:
                problems.append(f"{where}: type is movie or series")
            elif key == "decade" and not _decade_ok(value):
                problems.append(f'{where}: decade is like "1990s"')
            elif key == "added":
                if not (isinstance(value, str) and len(value) >= 2 and value[:-1].isdigit()
                        and value[-1] in "dw" and int(value[:-1]) > 0):
                    problems.append(f'{where}: added is how recently, like "30d" or "2w"')
            elif not (isinstance(value, str) or (
                    isinstance(value, list) and value and all(isinstance(v, str) for v in value))):
                problems.append(f"{where}: {key} is a name or a list of names")
    return tuple(dict(s) for s in raw)


def _decade_ok(value: object) -> bool:
    values = value if isinstance(value, list) else [value]
    return all(isinstance(v, str) and len(v) == 5 and v.endswith("s") and v[:4].isdigit()
               and v[3] == "0" for v in values)


def _package(raw: dict, rooms: dict, problems: list[str]) -> Package:
    where = f"package {raw.get('name', '?')!r}"
    _no_unknown(raw, ("name", "make", "numbers", "type", "min_items", "rooms", "order", "merge",
                      "skip", "rating_max", "allow_unrated", "no_repeat_days", "min_seasons",
                      "include"), where, problems)
    if not isinstance(raw.get("name"), str) or not raw["name"].strip():
        problems.append(f"{where}: needs a name")
    make = raw.get("make")
    if make not in MAKES:
        problems.append(f"{where}: make is one of {', '.join(MAKES)}")
    numbers = raw.get("numbers")
    if not isinstance(numbers, int) or not 1 <= numbers <= 9999:
        problems.append(f"{where}: numbers is the first channel number, 1 to 9999")
        numbers = 1
    kind = raw.get("type")
    if kind is not None and kind not in TYPES:
        problems.append(f"{where}: type is movie or series")
    if make in ("network", "show") and kind == "movie":
        problems.append(f"{where}: {make}s are for series; films go by genre")
    min_seasons = raw.get("min_seasons", 4)
    if not isinstance(min_seasons, int) or min_seasons < 1:
        problems.append(f"{where}: min_seasons is 1 or more")
        min_seasons = 4
    include = raw.get("include", [])
    if not isinstance(include, list) or not all(isinstance(s, str) for s in include):
        problems.append(f"{where}: include is a list of series names")
        include = []
    min_items = raw.get("min_items", 1)
    if not isinstance(min_items, int) or min_items < 1:
        problems.append(f"{where}: min_items is 1 or more")
        min_items = 1
    order = raw.get("order", "sequential" if make in ("network", "show") else "shuffle")
    if order not in ORDERS:
        problems.append(f"{where}: order is one of {', '.join(ORDERS)}")
    merge_raw = raw.get("merge", {})
    merge: dict[str, tuple[str, ...]] = {}
    if isinstance(merge_raw, dict):
        for group, members in merge_raw.items():
            if isinstance(members, str):
                members = [members]
            if not isinstance(members, list) or not all(isinstance(m, str) for m in members):
                problems.append(f"{where}: merge {group!r} is a list of names")
                continue
            merge[group] = tuple(members)
    else:
        problems.append(f'{where}: merge is {{ "Group" = ["Name", ...] }}')
    skip = raw.get("skip", [])
    if not isinstance(skip, list) or not all(isinstance(s, str) for s in skip):
        problems.append(f"{where}: skip is a list of names")
        skip = []
    return Package(
        name=str(raw.get("name", "?")).strip(),
        make=make or "genre",
        numbers=numbers,
        type=kind,
        min_items=min_items,
        rooms=_rooms(raw.get("rooms", "all"), rooms, where, problems),
        order=order,
        merge=merge,
        skip=frozenset(skip),
        rating_max=_rating_max(raw, where, problems),
        allow_unrated=bool(raw.get("allow_unrated", False)),
        no_repeat_days=_days_count(raw, where, problems),
        min_seasons=min_seasons,
        include=frozenset(include),
    )


def _rooms(raw: object, rooms: dict, where: str, problems: list[str]) -> frozenset[str] | None:
    if raw == "all":
        return None
    if not isinstance(raw, list) or not all(isinstance(r, str) for r in raw):
        problems.append(f'{where}: rooms is "all" or a list of rooms')
        return None
    for room in raw:
        if room not in rooms:
            problems.append(f"{where}: no room {room!r} in [rooms]")
    return frozenset(raw)


def _rating_max(raw: dict, where: str, problems: list[str]) -> str | None:
    value = raw.get("rating_max")
    if value is not None and value not in LADDER:
        problems.append(f"{where}: rating_max is one of {', '.join(LADDER)}")
        return None
    return value


def _days_count(raw: dict, where: str, problems: list[str]) -> int:
    value = raw.get("no_repeat_days", DEFAULT_NO_REPEAT_DAYS)
    if not isinstance(value, int) or value < 0:
        problems.append(f"{where}: no_repeat_days is 0 or more")
        return DEFAULT_NO_REPEAT_DAYS
    return value


def _clock(raw: object, where: str, problems: list[str]) -> int:
    try:
        hours, minutes = str(raw).split(":")
        value = int(hours) * 60 + int(minutes)
        if not (0 <= int(minutes) < 60 and 0 <= value <= 1440):
            raise ValueError
        return value
    except ValueError:
        problems.append(f'{where}: from and to are times like "07:00"')
        return 0


def _days(raw: object, where: str, problems: list[str]) -> frozenset[int]:
    """"all", "daily", "weekdays", "weekends", "sat,sun", "mon-fri"."""
    named = {"all": "mon-sun", "daily": "mon-sun", "weekdays": "mon-fri", "weekends": "sat,sun"}
    text = named.get(str(raw).strip().lower(), str(raw).strip().lower())
    days: set[int] = set()
    for part in text.split(","):
        first, _, last = part.strip().partition("-")
        if first not in DAYS or (last and last not in DAYS):
            problems.append(f'{where}: days are like "sat,sun", "mon-fri" or "weekdays"')
            return frozenset(range(7))
        a, b = DAYS.index(first), DAYS.index(last or first)
        days.update(range(a, b + 1) if a <= b else [*range(a, 7), *range(0, b + 1)])
    return frozenset(days)


def _no_unknown(raw: dict, keys: tuple[str, ...], where: str, problems: list[str]) -> None:
    for key in raw:
        if key not in keys:
            problems.append(f"{where}: unknown setting {key!r}")
