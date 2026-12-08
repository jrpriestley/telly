from helpers import house

from telly.sources import select


def names(found):
    return [t.name for t in found]


def test_a_genre_takes_films_and_series():
    assert names(select(house(), ({"genre": "comedy"},))) == [
        "Brooklyn Nine-Nine", "Shrek", "Taskmaster", "Unrated Thing"]


def test_network_is_for_series_only():
    assert names(select(house(), ({"network": ["FOX", "Channel 4"]},))) == [
        "Brooklyn Nine-Nine", "Taskmaster"]


def test_keys_in_a_source_must_all_match_and_exclude_drops():
    assert names(select(house(), ({"genre": "Animation", "type": "movie"},))) == ["Shrek", "Up"]
    assert names(select(house(), ({"genre": "Animation"},), ({"series": "Bluey"},))) == [
        "Shrek", "Up"]
    assert names(select(house(), ({"decade": "1970s"},))) == ["Alien"]
    assert names(select(house(), ({"library": "Movies", "genre": "Horror"},))) == ["Alien"]


def test_rating_limit_and_unrated():
    comedy = ({"genre": "Comedy"},)
    assert names(select(house(), comedy, rating_max="G")) == ["Shrek"]
    assert "Unrated Thing" in names(select(house(), comedy, rating_max="G", allow_unrated=True))


def test_added_counts_back_from_the_catalogs_day():
    from dataclasses import replace

    from helpers import catalog

    cat = house()
    fresh = replace(cat.titles["up"], added="2026-12-01")
    old = replace(cat.titles["alien"], added="2026-09-01")
    small = catalog(fresh, old)  # fetched 2026-12-05
    assert names(select(small, ({"added": "30d"},))) == ["Up"]
    assert names(select(small, ({"added": "20w"},))) == ["Alien", "Up"]
