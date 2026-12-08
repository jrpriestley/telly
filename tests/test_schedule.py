import tomllib
from dataclasses import replace

from helpers import TZ, at, catalog, house, movie, series

from telly import schedule
from telly.channels import parse

NOW = at("2026-12-05 19:40")  # a Saturday
DAY = 86400


def channel(toml: str):
    return parse(tomllib.loads(f"[[channel]]\nnumber = 7\nname = \"T\"\n{toml}")).channels[0]


def run(ch, cat, path, now=NOW, ahead=DAY, **kw):
    schedule.extend(ch, cat, path, now, ahead, TZ, **kw)
    return schedule.load(path)[1]


def test_settled_ahead_from_the_half_hour_with_a_break_after_each(tmp_path):
    airings = run(channel('sources = [{ genre = "Comedy" }]'), house(), tmp_path / "7.jsonl")
    assert airings[0].start == at("2026-12-05 19:30")
    assert airings[-1].end >= NOW + DAY
    gaps = {b.start - a.end for a, b in zip(airings, airings[1:], strict=False)}
    assert gaps == {schedule.BREAK}


def test_the_same_from_the_same_point(tmp_path):
    ch = channel('sources = [{ genre = "Comedy" }]')
    assert run(ch, house(), tmp_path / "a.jsonl") == run(ch, house(), tmp_path / "b.jsonl")


def test_sequential_plays_a_series_in_order_and_starts_again(tmp_path):
    cat = catalog(series("s", "Show", episodes=3, seasons=2))
    airings = run(channel('sources = [{ series = "Show" }]\norder = "sequential"'), cat,
                  tmp_path / "7.jsonl")
    places = [(a.season, a.episode) for a in airings[:8]]
    assert places == [(1, 1), (1, 2), (1, 3), (2, 1), (2, 2), (2, 3), (1, 1), (1, 2)]


def test_sequential_series_take_turns(tmp_path):
    cat = catalog(series("a", "A"), series("b", "B"))
    airings = run(channel('sources = [{ type = "series" }]\norder = "sequential"'), cat,
                  tmp_path / "7.jsonl")
    assert [(a.series, a.episode) for a in airings[:4]] == [("A", 1), ("B", 1), ("A", 2),
                                                             ("B", 2)]


def test_shuffle_never_repeats_straight_away_or_a_film_too_soon(tmp_path):
    cat = catalog(*(movie(f"m{i}", f"M{i}", 100) for i in range(30)))
    airings = run(channel('sources = [{ type = "movie" }]\nno_repeat_days = 3'), cat,
                  tmp_path / "7.jsonl", ahead=2 * DAY)
    first = {}
    for airing in airings:
        if airing.title in first:
            assert airing.start - first[airing.title] >= 3 * DAY
        first[airing.title] = airing.start
    assert len(airings) == len(first)  # 30 films, ~29 slots in two days: none twice


def test_shuffle_with_every_film_recent_takes_the_oldest(tmp_path):
    cat = catalog(movie("a", "A", 60), movie("b", "B", 60), movie("c", "C", 60))
    airings = run(channel('sources = [{ type = "movie" }]\nno_repeat_days = 7'), cat,
                  tmp_path / "7.jsonl", ahead=6 * 3600)
    titles = [a.title for a in airings]
    assert titles[3:6] == titles[0:3]  # round and round in the same order


def test_chronological_goes_by_air_date(tmp_path):
    cat = catalog(movie("new", "New", year=2020), movie("old", "Old", year=1980),
                  movie("mid", "Mid", year=2000))
    airings = run(channel('sources = [{ type = "movie" }]\norder = "chronological"'), cat,
                  tmp_path / "7.jsonl", ahead=6 * 3600)
    assert [a.name for a in airings[:4]] == ["Old", "Mid", "New", "Old"]


def test_a_changed_channel_keeps_what_is_on_and_rebuilds_after(tmp_path):
    path = tmp_path / "7.jsonl"
    cat = catalog(series("a", "A", 20), series("b", "B", 20))
    before = run(channel('sources = [{ series = "A" }]\norder = "sequential"'), cat, path)
    later = NOW + 3600
    after = run(channel('sources = [{ series = "B" }]\norder = "sequential"'), cat, path,
                now=later)
    current = next(a for a in before if a.start <= later < a.end)
    assert current in after
    following = [a for a in after if a.start >= current.end]
    assert following and all(a.series == "B" for a in following)
    assert following[0].start == current.end + schedule.BREAK


def test_rebuilding_undoes_the_progress_of_what_was_dropped(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ series = "Show" }]\norder = "sequential"')
    cat = catalog(series("s", "Show", episodes=200))
    run(ch, cat, path)
    airings = run(ch, cat, path, rebuild=True)
    current = next(a for a in airings if a.start <= NOW < a.end)
    following = airings[airings.index(current) + 1]
    assert following.episode == current.episode + 1


def test_an_item_gone_from_jellyfin_ends_now_and_the_next_fills_in(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ type = "movie" }]')
    cat = catalog(movie("a", "A", 120), movie("b", "B", 120), movie("c", "C", 120))
    airings = run(ch, cat, path)
    current = next(a for a in airings if a.start <= NOW < a.end)
    fewer = catalog(*(t for t in cat.titles.values() if t.id != current.title))
    after = run(ch, fewer, path)
    cut = next(a for a in after if a.title == current.title)
    assert cut.end == NOW
    assert all(a.title != current.title for a in after if a.start >= NOW)
    assert all(b.start - a.end == (0 if a.kind == "off" else schedule.BREAK)
               for a, b in zip(after, after[1:], strict=False))


def test_old_airings_are_dropped_but_series_keep_their_place(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ series = "Show" }]\norder = "sequential"\nno_repeat_days = 1')
    cat = catalog(series("s", "Show", episodes=2000, minutes=30))
    run(ch, cat, path)
    airings = run(ch, cat, path, now=NOW + 5 * DAY)
    assert airings[0].start >= NOW + 5 * DAY - 2 * DAY - 1800
    assert all(a.episode == b.episode - 1 for a, b in zip(airings, airings[1:], strict=False))
    header = schedule.load(path)[0]
    assert header["carry"]["series"]["s"][1] == airings[0].episode - 1


WEEKEND = """
sources = [{ type = "movie" }]
pad = "%s"
filler = [{ series = "Short" }]
  [[channel.block]]
  days = "sat,sun"
  from = "21:00"
  to = "23:00"
  sources = [{ series = "Show" }]
  order = "sequential"
"""


def test_a_block_takes_over_in_its_slot(tmp_path):
    cat = catalog(movie("m", "Film", 100), series("s", "Show", 50, minutes=30),
                  series("short", "Short", 20, minutes=5))
    airings = run(channel(WEEKEND % "run-over"), cat, tmp_path / "7.jsonl")
    in_block = [a for a in airings if at("2026-12-05 21:00") <= a.start < at("2026-12-05 23:00")]
    assert in_block and all(a.series == "Show" for a in in_block)
    assert all(a.rule == "block 1" for a in in_block)


def test_run_over_lets_a_film_run_past_the_block(tmp_path):
    cat = catalog(movie("m", "Film", 100), series("s", "Show", 50, minutes=30))
    airings = run(channel(WEEKEND % "run-over"), cat, tmp_path / "7.jsonl")
    crossing = [a for a in airings if a.start < at("2026-12-05 21:00") < a.end]
    assert crossing and crossing[0].kind == "movie"


def test_cut_stops_at_the_boundary(tmp_path):
    cat = catalog(movie("m", "Film", 100), series("s", "Show", 50, minutes=30))
    airings = run(channel(WEEKEND % "cut"), cat, tmp_path / "7.jsonl")
    assert any(a.end == at("2026-12-05 21:00") for a in airings)
    assert not any(a.start < at("2026-12-05 21:00") < a.end for a in airings)


def test_filler_fills_up_to_the_boundary(tmp_path):
    cat = catalog(movie("m", "Film", 100), series("s", "Show", 50, minutes=30),
                  series("short", "Short", 20, minutes=5))
    airings = run(channel(WEEKEND % "filler"), cat, tmp_path / "7.jsonl")
    boundary = at("2026-12-05 21:00")
    assert any(a.end == boundary for a in airings)
    assert not any(a.start < boundary < a.end for a in airings)
    assert any(a.rule == "filler" and a.series == "Short" for a in airings)


def test_off_air_with_nothing_to_show_or_when_dark(tmp_path):
    airings = run(channel('sources = [{ genre = "Nothing" }]'), house(), tmp_path / "a.jsonl")
    assert {a.kind for a in airings} == {"off"}
    dark = replace(channel('sources = [{ genre = "Comedy" }]'), dark=True)
    assert {a.kind for a in run(dark, house(), tmp_path / "b.jsonl")} == {"off"}


def test_on_at_and_window(tmp_path):
    path = tmp_path / "7.jsonl"
    airings = run(channel('sources = [{ genre = "Comedy" }]'), house(), path)
    current, following = schedule.on_at(path, NOW)
    assert current.start <= NOW < current.end and following.start == current.end + schedule.BREAK
    assert schedule.window(path, NOW, NOW + 1)[0] == current
    assert airings[0] in schedule.window(path, NOW - 600, NOW)


def test_new_content_joins_after_the_firm_hours(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ type = "movie" }]')
    cat = catalog(movie("a", "A", 60), movie("b", "B", 60))
    before = run(ch, cat, path)
    more = catalog(movie("a", "A", 60), movie("b", "B", 60), movie("new", "New", 60))
    after = run(ch, more, path)
    firm = [a for a in before if a.start < NOW + schedule.FIRM]
    assert after[: len(firm)] == firm  # the next six hours as promised
    assert any(a.title == "new" for a in after if a.start >= NOW + schedule.FIRM)


def test_the_same_content_changes_nothing(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ type = "movie" }]')
    cat = catalog(movie("a", "A", 60), movie("b", "B", 60))
    run(ch, cat, path)
    assert not schedule.extend(ch, cat, path, NOW, DAY, TZ)


def test_off_air_ends_as_soon_as_there_is_something_to_show(tmp_path):
    path = tmp_path / "7.jsonl"
    ch = channel('sources = [{ type = "movie" }]')
    assert {a.kind for a in run(ch, catalog(series("s", "S")), path)} == {"off"}
    after = run(ch, catalog(movie("a", "A", 60)), path)
    on_now = next(a for a in after if a.start <= NOW < a.end)
    assert on_now.kind == "movie" and on_now.start == NOW
    assert all(b.start - a.end == (0 if a.kind == "off" else schedule.BREAK)
               for a, b in zip(after, after[1:], strict=False))
