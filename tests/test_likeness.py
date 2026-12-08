from telly.catalog import Catalog, Episode, Title
from telly.likeness import Likeness, _stem


def film(
    key, name, genres=(), tags=(), rating="PG", year=2010, people=(), studios=(), collections=()
):
    return Title(
        key,
        "movie",
        name,
        year=year,
        rating=rating,
        runtime=5400,
        genres=genres,
        tags=tags,
        people=people,
        networks=studios,
        collections=collections,
    )


def catalog(*titles):
    return Catalog({t.id: t for t in titles})


def ids(titles):
    return [t.id for t in titles]


def test_stem_finds_a_franchise():
    assert _stem("The Angry Birds Movie 2") == _stem("The Angry Birds Movie")
    assert _stem("Shrek 2") == "shrek" and _stem("Alien: Covenant") == "alien"
    assert _stem("Home") != _stem("Home Alone")


def test_a_childrens_film_is_not_like_a_horror_sharing_a_keyword():
    shrek = film(
        "shrek", "Shrek", ("Animation", "Comedy", "Family"), ("fairy tale", "ogre", "villain")
    )
    shrek2 = film(
        "shrek2", "Shrek 2", ("Animation", "Comedy", "Family"), ("fairy tale", "ogre", "sequel")
    )
    home = film(
        "home",
        "Home",
        ("Animation", "Comedy", "Family"),
        ("alien", "villain"),
        studios=("DreamWorks",),
    )
    shining = film(
        "shining", "The Shining", ("Horror",), ("villain", "hotel"), rating="R", year=1980
    )
    alien = film(
        "alien", "Alien", ("Horror", "Science Fiction"), ("alien", "space"), rating="R", year=1979
    )
    filler = [
        film(f"f{i}", f"Filler {i}", ("Drama",), ("hotel",) if i % 2 else ("space",), rating="14A")
        for i in range(6)
    ]
    like = Likeness(catalog(shrek, shrek2, home, shining, alien, *filler))
    assert ids(like.like(shrek, 5))[:2] == ["shrek2", "home"]
    assert "shining" not in ids(like.like(shrek, 5)) and "alien" not in ids(like.like(home, 5))
    assert ids(like.like(shining, 5))[0] == "alien"


def test_too_little_in_common_gives_nothing():
    a = film("a", "A", ("Drama",))
    b = film("b", "B", ("Western",), rating="R")
    assert Likeness(catalog(a, b)).like(a, 5) == []


def test_series_stay_with_series_unless_a_film_is_far_closer():
    s = Title("s", "series", "Show", genres=("Comedy",), episodes=(Episode("e", "x", 1, 1, 60),))
    s2 = Title(
        "s2", "series", "Show Two", genres=("Comedy",), episodes=(Episode("e2", "y", 1, 1, 60),)
    )
    m = film("m", "Comic", ("Comedy",))
    assert ids(Likeness(catalog(s, s2, m)).like(s, 5)) == ["s2"]
