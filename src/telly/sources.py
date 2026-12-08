"""Which films and series a channel's sources pick from the catalog.

Sources are rules, not lists: every refresh of the catalog applies them again, so
whatever is added to Jellyfin joins the channels it fits.

Within a source every key must match; a channel takes any of its sources, then drops
anything matching an exclude. Names compare without regard to case, and a list of
names matches any of them.
"""

import datetime as dt

from telly import ratings
from telly.catalog import Catalog, Title


def _names(value: str | list[str]) -> set[str]:
    return {v.casefold() for v in ([value] if isinstance(value, str) else value)}


def _any(wanted: set[str], have: tuple[str, ...]) -> bool:
    return any(h.casefold() in wanted for h in have)


def matches(title: Title, source: dict, today: dt.date | None = None) -> bool:
    """Whether ``title`` fits ``source``; ``today`` is what ``added`` counts back from."""
    for key, value in source.items():
        if key == "added":
            since = (today or dt.date.today()) - dt.timedelta(days=added_days(value))
            if not title.added or title.added < since.isoformat():
                return False
            continue
        wanted = _names(value)
        if key == "type":
            ok = title.kind in wanted
        elif key == "library":
            ok = _any(wanted, title.libraries)
        elif key == "collection":
            ok = _any(wanted, title.collections)
        elif key == "id":
            ok = title.id.casefold() in wanted
        elif key == "series":
            ok = title.kind == "series" and title.name.casefold() in wanted
        elif key == "genre":
            ok = _any(wanted, title.genres)
        elif key == "network":  # a series' network; films have studios, not networks
            ok = title.kind == "series" and _any(wanted, title.networks)
        elif key == "tag":
            ok = _any(wanted, title.tags)
        elif key == "person":
            ok = _any(wanted, title.people)
        elif key == "decade":
            ok = title.year is not None and f"{title.year // 10 * 10}s" in wanted
        else:
            ok = False
        if not ok:
            return False
    return True


def select(
    catalog: Catalog,
    sources: tuple[dict, ...],
    exclude: tuple[dict, ...] = (),
    rating_max: str | None = None,
    allow_unrated: bool = False,
) -> list[Title]:
    """The playable titles the sources pick, by name. ``added`` counts back from the day
    the catalog was fetched, so the same catalog always gives the same answer."""
    today = dt.date.fromtimestamp(catalog.fetched) if catalog.fetched else None
    picked = [
        t for t in catalog.titles.values()
        if t.playable
        and any(matches(t, s, today) for s in sources)
        and not any(matches(t, s, today) for s in exclude)
        and ratings.allowed(t.rating, rating_max, allow_unrated)
    ]
    return sorted(picked, key=lambda t: (t.name.casefold(), t.id))


def added_days(value: str) -> int:
    """ "30d" → 30, "2w" → 14."""
    number, unit = int(value[:-1]), value[-1]
    return number * (7 if unit == "w" else 1)
