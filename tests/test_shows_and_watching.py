import json

from helpers import at, catalog, movie, series

from telly import watching
from telly.channels import Package
from telly.jellyfin import credits_start
from telly.packages import expand, groups, show_name


def shows_catalog():
    return catalog(
        series("simpsons", "The Simpsons", 3, seasons=5, genres=("Comedy",)),
        series("bluey", "Bluey (2018)", 3, seasons=4, genres=("Family",)),
        series("gavin", "Gavin & Stacey", 3, seasons=3, genres=("Comedy",)),
        series("short", "Brass Eye", 6, seasons=1, genres=("Comedy",)),
        movie("up", "Up", 96),
    )


def test_a_show_channel_per_long_series_and_those_named():
    package = Package("Shows", "show", 400, include=frozenset({"gavin & stacey"}))
    assert list(groups(package, shows_catalog())) == ["Bluey", "Gavin & Stacey", "The Simpsons"]
    made = expand([package], [], shows_catalog(), {}, at("2026-12-05 12:00"))
    assert [(c.number, c.name) for c in made] == [(400, "Bluey"), (401, "Gavin & Stacey"),
                                                  (402, "The Simpsons")]
    assert made[0].rule.sources == ({"series": ["Bluey (2018)"]},)
    assert made[0].rule.order == "sequential"


def test_show_names_lose_the_year():
    assert show_name("Bluey (2018)") == "Bluey" and show_name("1923") == "1923"


def test_credits_come_from_a_late_chapter_named_for_them():
    ticks = 10_000_000
    raw = {"RunTimeTicks": 1800 * ticks, "Chapters": [
        {"Name": "Chapter 1", "StartPositionTicks": 0},
        {"Name": "Credits", "StartPositionTicks": 60 * ticks},  # too early: an opening
        {"Name": "End Credits", "StartPositionTicks": 1700 * ticks}]}
    assert credits_start(raw) == 1700
    assert credits_start({"RunTimeTicks": 1800 * ticks, "Chapters": [
        {"Name": "Chapter 5", "StartPositionTicks": 1700 * ticks}]}) == 0


def library(tmp_path):
    path = tmp_path / "catalog.json"
    shows_catalog().save(path)
    return watching.Library(path)


def test_continue_watching_needs_real_watching(tmp_path):
    w = watching.Watching(library(tmp_path), tmp_path / "resume.json", tmp_path / "w.jsonl")
    now = at("2026-12-05 20:00")
    w.report("main", "up", 2, 20 * 60, 60, now)  # a minute: channel surfing
    assert w.resume("main", now) == []
    for minute in range(12):
        w.report("main", "up", 2, (20 + minute) * 60, 60, now + minute * 60)
    shown = w.resume("main", now + 720)
    assert [e["item"] for e in shown] == ["up"] and shown[0]["position_ms"] == 31 * 60_000
    assert w.resume("loft", now) == []  # each room its own
    w.report("main", "up", None, 93 * 60, 60, now + 800)  # near the end: finished
    assert w.resume("main", now + 800) == []


def test_resume_forgets_after_two_weeks_and_when_asked(tmp_path):
    w = watching.Watching(library(tmp_path), tmp_path / "resume.json", tmp_path / "w.jsonl")
    now = at("2026-12-05 20:00")
    w.report("main", "simpsons-s1e1", 400, 11 * 60, 600, now)  # claims 10 min: counts 2
    assert w.resume("main", now) == []
    for minute in range(10):
        w.report("main", "up", 2, (30 + minute) * 60, 60, now + minute * 60)
    assert [e["item"] for e in w.resume("main", now + 600)] == ["up"]
    assert w.resume("main", now + 15 * 86400) == []  # two weeks on
    w.forget("main", "up")
    assert w.resume("main", now + 600) == []


def test_stats_add_up_minutes(tmp_path):
    w = watching.Watching(library(tmp_path), tmp_path / "resume.json", tmp_path / "w.jsonl")
    now = at("2026-12-05 20:00")
    for minute in range(30):
        w.report("main", "up", 2, minute * 60, 60, now + minute * 60)
    w.report("loft", "bluey-s1e1", 400, 60, 60, now)
    stats = w.stats(7, {2: "Movies", 400: "Bluey"}, now + 3600)
    assert round(stats["minutes"]) == 31
    assert stats["channels"][0] == ("2  Movies", 30.0)
    assert dict(stats["rooms"]) == {"main": 30.0, "loft": 1.0}
    assert dict(stats["titles"])["Bluey (2018)"] == 1.0
    assert w.stats(7, {}, now + 8 * 86400)["minutes"] == 0
    assert json.loads((tmp_path / "w.jsonl").read_text().splitlines()[0])["s"] == 60


def test_a_skipped_group_goes_at_once_not_dark():
    from dataclasses import replace

    from helpers import house

    from telly.channels import Package
    from telly.packages import expand

    package = Package(name="Networks", make="network", numbers=100)
    numbers: dict = {}
    first = expand([package], [], house(), numbers, now=1000)
    name = first[0].name
    later = expand([replace(package, skip=(name,))], [], house(), numbers, now=1001)
    assert name not in {c.name for c in later} and name not in numbers["Networks"]


def test_the_watch_log_drops_reports_older_than_the_stats_ask(tmp_path, monkeypatch):
    log = tmp_path / "w.jsonl"
    w = watching.Watching(library(tmp_path), tmp_path / "resume.json", log)
    now = at("2026-12-05 20:00")
    old = now - watching.LOG_KEEP_SECONDS - 86400
    old_report = {"t": int(old), "room": "main", "ch": 2, "item": "up", "s": 60}
    log.write_text(json.dumps(old_report) + "\n")
    monkeypatch.setattr(watching, "LOG_TRIM_BYTES", 10)
    w.report("main", "up", 2, 600, 60, now)
    rows = [json.loads(line) for line in log.read_text().splitlines()]
    assert [r["t"] for r in rows] == [int(now)]
