import tomllib
from pathlib import Path

import pytest

from telly.channels import ChannelsError, load, parse

EXAMPLE = Path(__file__).parent.parent / "channels.example.toml"


def test_the_example_is_valid():
    lineup = load(EXAMPLE)
    assert [c.number for c in lineup.channels] == [1, 2, 3]
    kids = lineup.channels[2]
    assert kids.rooms is None and kids.rating_max == "G"
    assert kids.blocks[0].days == {5, 6} and kids.blocks[0].start == 7 * 60
    assert [(p.make, p.type) for p in lineup.packages] == [
        ("network", None), ("genre", "series"), ("genre", "movie"), ("show", None)]
    shows = lineup.packages[3]
    assert shows.min_seasons == 4 and "Gavin & Stacey" in shows.include
    assert [v.name for v in lineup.views] == ["All", "Networks", "TV genres",
                                              "Movie genres", "Shows", "Live"]
    assert lineup.views[0].channels == (1, 2, 3)
    assert lineup.views[0].packages == ("Networks", "Movie genres")
    assert lineup.rooms["loft"] == "10.7.2.4"


def test_every_problem_is_reported_at_once():
    data = tomllib.loads("""
[rooms]
main = "10.7.2.5"
[[channel]]
number = 2
name = "A"
sources = [{ genre = "Comedy", colour = "red" }]
order = "random"
rooms = ["attic"]
[[channel]]
number = 2
name = "B"
pad = "filler"
sources = [{ type = "film" }]
[[channel]]
number = 3
name = "C"
  [[channel.block]]
  days = "caturday"
  from = "25:00"
  to = "11:00"
  sources = [{ decade = "199x" }]
[[package]]
name = "N"
make = "network"
type = "movie"
numbers = 100
""")
    with pytest.raises(ChannelsError) as error:
        parse(data)
    text = str(error.value)
    for expected in ("unknown source key 'colour'", "order is one of", "no room 'attic'",
                     "channel 2: also 'A'", 'pad = "filler" needs filler',
                     "type is movie or series",
                     "days are like", "from and to are times", 'decade is like "1990s"',
                     "networks are for series"):
        assert expected in text, expected


def test_days_wrap_round_the_week_and_blocks_past_midnight():
    lineup = parse(tomllib.loads("""
[[channel]]
number = 1
name = "Late"
  [[channel.block]]
  days = "fri-mon"
  from = "22:00"
  to = "02:00"
  sources = [{ genre = "Horror" }]
"""))
    block = lineup.channels[0].blocks[0]
    assert block.days == {4, 5, 6, 0} and block.minutes == 240
    assert lineup.channels[0].rule is None  # off air outside the block


def test_the_fingerprint_ignores_name_and_rooms():
    def one(extra: str):
        return parse(tomllib.loads(f"""
[rooms]
main = "10.7.2.5"
[[channel]]
number = 1
sources = [{{ genre = "Comedy" }}]
{extra}
""")).channels[0].fingerprint

    assert one('name = "A"') == one('name = "B"\nrooms = ["main"]')
    assert one('name = "A"') != one('name = "A"\norder = "sequential"')


def test_added_and_decade_packages_are_checked():
    lineup = parse(tomllib.loads("""
[[channel]]
number = 1
name = "New"
sources = [{ added = "30d" }]
[[package]]
name = "Decades"
make = "decade"
numbers = 300
"""))
    assert lineup.packages[0].make == "decade"
    with pytest.raises(ChannelsError, match="added is how recently"):
        parse(tomllib.loads('[[channel]]\nnumber = 1\nname = "N"\nsources = [{ added = "soon" }]'))


def test_views_name_real_channels_and_packages():
    with pytest.raises(ChannelsError) as error:
        parse(tomllib.loads("""
[[channel]]
number = 1
name = "A"
sources = [{ genre = "Comedy" }]
[[view]]
name = "V"
channels = [1, 9]
packages = ["Nope"]
[[view]]
name = "Empty"
"""))
    text = str(error.value)
    assert "no channel 9" in text and "no package 'Nope'" in text
    assert "view 'Empty': needs channels, packages, live or pluto" in text


def test_live_channels_are_checked():
    data = {
        "live": [{"number": 801, "name": "News", "url": "https://example.ca/live.m3u8"},
                 {"number": 801, "name": "Again", "url": "http://plain"},
                 {"name": "", "url": "https://x", "logo": "ftp://y", "extra": 1}],
        "view": [{"name": "Live", "live": True}, {"name": "Bad", "live": "yes"}],
    }
    with pytest.raises(ChannelsError) as error:
        parse(data)
    text = str(error.value)
    assert "channel 801: also 'News'" in text
    assert "live 801: url is the stream's https:// address" in text
    assert "logo is an https:// address" in text and "unknown setting 'extra'" in text
    assert "view 'Bad': live is true or false" in text
    lineup = parse({"live": data["live"][:1], "view": data["view"][:1]})
    assert lineup.live[0].name == "News" and lineup.views[0].live
