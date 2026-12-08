"""More like this: titles scored by what they share in telly's catalog.

Jellyfin's own Similar is loose in a small library, so telly scores every title against
the one shown: genres, rare shared keywords (TMDB's, as Jellyfin's tags), the same
franchise or collection, people, and studio or network count for; a wide gap in age
rating counts against, so a children's film doesn't sit beside a horror.
"""

import math
import re
from collections import Counter

from telly import ratings
from telly.catalog import Catalog, Title

_STEM = re.compile(r"^(?:the |a |an )?(.*?)(?:[:\-–].*)?(?:\s+(?:\d+|[ivx]+|part \w+))?$")


def _stem(name: str) -> str:
    """A franchise's root: "The Angry Birds Movie 2" and "...Movie" share "angry birds movie"."""
    found = _STEM.match(name.lower().strip())
    return (found.group(1) if found else name.lower()).strip()


class Likeness:
    """Kept per catalog: how rare each keyword is."""

    def __init__(self, cat: Catalog):
        self.cat = cat
        counts = Counter(tag.lower() for t in cat.titles.values() for tag in set(t.tags))
        n = max(len(cat.titles), 1)
        # A keyword half the library has says nothing; one only two titles share says a lot.
        self.weight = {tag: math.log(n / c) for tag, c in counts.items() if c > 1}

    def _tags(self, t: Title) -> dict[str, float]:
        tags = {tag.lower() for tag in t.tags}
        return {tag: self.weight[tag] for tag in tags if tag in self.weight}

    def score(self, a: Title, b: Title) -> float:
        s = 0.0
        ga, gb = set(a.genres), set(b.genres)
        if ga or gb:
            s += 4 * len(ga & gb) / len(ga | gb)
        ta, tb = self._tags(a), self._tags(b)
        if ta and tb:
            shared = sum(ta[k] for k in ta.keys() & tb.keys())
            s += 4 * shared / math.sqrt(sum(ta.values()) * sum(tb.values()))
        if set(a.collections) & set(b.collections) or _stem(a.name) == _stem(b.name):
            s += 4
        s += min(len(set(a.people) & set(b.people)), 3) * 0.8
        s += min(len(set(a.networks) & set(b.networks)), 2) * 0.6
        la, lb = ratings.level(a.rating), ratings.level(b.rating)
        if la is not None and lb is not None:
            s -= {0: 0, 1: 0.5}.get(abs(la - lb), 3)
        if a.year and b.year and abs(a.year - b.year) <= 10:
            s += 0.4
        if a.kind != b.kind:
            s -= 3
        return s

    def like(self, title: Title, shown: int) -> list[Title]:
        """The [shown] titles most like [title], best first; none that share too little."""
        scored = sorted(((self.score(title, t), t.name, t) for t in self.cat.titles.values()
                         if t.id != title.id and t.playable), key=lambda x: (-x[0], x[1]))
        return [t for s, _, t in scored if s >= MIN_SCORE][:shown]


MIN_SCORE = 1.5  # below it a title shares little more than being in the library
