"""One rating ladder, in Canadian terms, with US ratings placed on it.

Jellyfin's metadata country is Canada, so an item has its Canadian rating where TMDB
has one ("CA-PG", "14+") and the US one where it doesn't ("PG-13", "TV-MA").
"""

LADDER = ("G", "PG", "14", "18")

_LEVELS = {
    0: ("CA-G", "G", "C", "C8", "CA-E", "E", "TV-Y", "TV-Y7", "TV-Y7-FV", "TV-G"),
    1: ("CA-PG", "PG", "TV-PG"),
    2: ("CA-14A", "14A", "14+", "PG-13", "TV-14"),
    3: ("CA-18A", "18A", "CA-R", "18+", "R", "NC-17", "TV-MA", "CA-A"),
}
_BY_NAME = {name: level for level, names in _LEVELS.items() for name in names}
UNRATED = frozenset({"", "NR", "NOT RATED", "UNRATED", "CA-NR"})


def level(rating: str | None) -> int | None:
    """The rating's step on the ladder (0 = G … 3 = 18), or None when unrated or unknown."""
    return _BY_NAME.get((rating or "").strip().upper())


def known(rating: str | None) -> bool:
    """Whether the ladder can place ``rating`` (unrated counts as known)."""
    name = (rating or "").strip().upper()
    return name in _BY_NAME or name in UNRATED


def allowed(rating: str | None, rating_max: str | None, allow_unrated: bool) -> bool:
    """Whether an item rated ``rating`` may air on a channel limited to ``rating_max``."""
    if rating_max is None:
        return True
    step = level(rating)
    if step is None:
        return allow_unrated
    return step <= LADDER.index(rating_max)
