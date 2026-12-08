from helpers import house, write_channels
from test_server import FakeStreams, running  # noqa: F401 (fixture)

from telly import cli, favourites, schedule, server, sync


def test_a_liked_series_gets_its_own_channel_and_films_share_one(monkeypatch):
    write_channels(sync.config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    assert favourites.set_liked("b99", "series", True)
    assert favourites.set_liked("alien", "movie", True)
    assert not favourites.set_liked("alien", "movie", True)
    cli.main(["sync"])
    saved = sync.saved_lineup()
    by_number = {c["number"]: c for c in saved["channels"]}
    assert by_number[500]["name"] == "Favourite movies" and by_number[500]["kind"] == "favourite"
    assert by_number[501]["name"] == "Brooklyn Nine-Nine"
    view = saved["views"][-1]
    assert view["name"] == "Favourites" and view["channels"] == [500, 501]
    _, airings = schedule.load(sync.config.SCHEDULE_DIR / "501.jsonl")
    assert airings and all(a.item.startswith("b99-") for a in airings)


def test_unliking_frees_the_channel(monkeypatch):
    write_channels(sync.config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    favourites.set_liked("b99", "series", True)
    favourites.set_liked("b99", "series", False)
    cli.main(["sync"])
    assert 501 not in {c["number"] for c in sync.saved_lineup()["channels"]}
    assert sync.saved_lineup()["views"][-1]["channels"] == []


def test_like_by_any_item_of_the_title(running, monkeypatch):  # noqa: F811
    monkeypatch.setattr(server.Api, "resync", staticmethod(lambda: None))
    status, body = running.post("/api/favourite?room=main", {"item": "b99-s1e2", "on": "1"})
    assert status == 200 and body == {"title": "b99", "liked": True}
    _, body = running("/api/liked?room=main&item=b99-s1e1")
    assert body["liked"] is True
    _, lineup = running("/api/lineup?room=master")
    assert {"name": "Favourites", "channels": [], "favourites": True} in lineup["views"]


def test_liked_series_are_numbered_alphabetically_and_keep_their_schedules(monkeypatch):
    write_channels(sync.config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    favourites.set_liked("taskmaster", "series", True)
    cli.main(["sync"])
    first = schedule.load(sync.config.SCHEDULE_DIR / "501.jsonl")[1]
    favourites.set_liked("bluey", "series", True)  # liked later, but B comes before T
    cli.main(["sync"])
    names = {c["number"]: c["name"] for c in sync.saved_lineup()["channels"]
             if 500 < c["number"] < 800}
    assert names == {501: "Bluey", 502: "Taskmaster"}
    moved = schedule.load(sync.config.SCHEDULE_DIR / "502.jsonl")[1]
    assert moved[0] == first[0]  # Taskmaster carried on, its schedule moved with it
