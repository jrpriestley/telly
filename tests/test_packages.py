import json
from dataclasses import replace

from helpers import at, house, series

from telly.channels import Channel, Package, Rule
from telly.packages import DARK_SECONDS, expand, groups

NOW = at("2026-12-05 12:00")


def test_one_channel_per_network_however_thin():
    package = Package("Networks", "network", 100)
    assert list(groups(package, house())) == ["ABC Kids", "BBC One", "Channel 4", "FOX"]


def test_merge_and_skip():
    package = Package("Networks", "network", 100, merge={"UK": ("BBC One", "Channel 4")},
                      skip=frozenset({"FOX"}))
    assert groups(package, house()) == {"ABC Kids": ("ABC Kids",),
                                        "UK": ("BBC One", "Channel 4")}


def test_genres_mix_films_and_series_and_need_min_items():
    package = Package("Genres", "genre", 200, min_items=3)
    assert list(groups(package, house())) == ["Animation", "Comedy", "Family"]


def test_numbers_follow_the_alphabet_when_a_network_arrives():
    package = Package("Networks", "network", 100)
    numbers = {}
    first = {c.name: c.number for c in expand([package], [], house(), numbers, NOW)}
    assert first == {"ABC Kids": 100, "BBC One": 101, "Channel 4": 102, "FOX": 103}
    more = house()
    more.titles["planet"] = series("planet", "Planet Earth", networks=("Animal Planet",))
    again = {c.name: c.number for c in expand([package], [], more, numbers, NOW)}
    assert again == {"ABC Kids": 100, "Animal Planet": 101, "BBC One": 102, "Channel 4": 103,
                     "FOX": 104}


def test_shows_sort_past_a_leading_the():
    package = Package("Shows", "show", 400, min_seasons=1)
    more = house()
    more.titles["office"] = series("office", "The Office")
    more.titles["mash"] = series("mash", "M*A*S*H")
    made = [c.name for c in expand([package], [], more, {}, NOW)]
    assert made.index("M*A*S*H") < made.index("The Office")
    assert made == sorted(made, key=lambda n: n.casefold().removeprefix("the "))


def test_a_custom_channel_keeps_its_number():
    custom = Channel(101, "Mine", None, Rule(({"genre": "Comedy"},)))
    made = expand([Package("Networks", "network", 100)], [custom], house(), {}, NOW)
    assert [c.number for c in made] == [100, 102, 103, 104]


def test_a_gone_network_goes_dark_for_a_day_then_is_removed():
    package = Package("Networks", "network", 100)
    numbers = {}
    expand([package], [], house(), numbers, NOW)
    fewer = house()
    del fewer.titles["b99"]
    fewer = type(fewer)(fewer.titles, fewer.fetched)
    dark = [c for c in expand([package], [], fewer, numbers, NOW + 60) if c.name == "FOX"]
    assert dark and dark[0].dark
    later = expand([package], [], fewer, numbers, NOW + 60 + DARK_SECONDS)
    assert "FOX" not in [c.name for c in later] and "FOX" not in numbers["Networks"]


def test_package_channels_carry_its_settings():
    package = Package("G", "genre", 200, type="movie", rating_max="PG", order="shuffle")
    made = expand([package], [], house(), {}, NOW)
    animation = next(c for c in made if c.name == "Animation")
    assert animation.rule.sources == ({"genre": ["Animation"], "type": "movie"},)
    assert animation == replace(animation, package="G", rating_max="PG")


def test_a_channel_per_decade():
    package = Package("Decades", "decade", 300)
    made = {c.name: c.rule.sources for c in expand([package], [], house(), {}, NOW)}
    assert list(made) == ["1970s", "1990s", "2000s", "2010s"]
    assert made["2010s"] == ({"decade": ["2010s"]},)


def test_a_renumbered_channel_takes_its_schedule_with_it():
    from telly import config, sync

    config.SCHEDULE_DIR.mkdir(parents=True, exist_ok=True)
    sync.LINEUP_FILE.write_text(json.dumps({"channels": [
        {"number": 425, "name": "Bluey", "package": "Shows"},
        {"number": 426, "name": "Chernobyl", "package": "Shows"},
    ]}))
    (config.SCHEDULE_DIR / "425.jsonl").write_text("bluey")
    (config.SCHEDULE_DIR / "426.jsonl").write_text("chernobyl")
    rule = Rule(({"series": ["x"]},))
    sync._follow_numbers([Channel(426, "Bluey", None, rule, package="Shows"),
                          Channel(427, "Chernobyl", None, rule, package="Shows")])
    assert (config.SCHEDULE_DIR / "426.jsonl").read_text() == "bluey"
    assert (config.SCHEDULE_DIR / "427.jsonl").read_text() == "chernobyl"
    assert not (config.SCHEDULE_DIR / "425.jsonl").exists()
