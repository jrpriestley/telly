import gzip
import http.client
import io
import json
import ssl
import threading
import time
import urllib.parse
import urllib.request

import pytest
from helpers import house, write_channels

from telly import cli, config, pluto, schedule, server, sync

BREAK_MS = schedule.BREAK * 1000


class FakeStreams:
    def __init__(self):
        self.asked = []
        self.user_data = {}  # Jellyfin's, by item: what on demand wrote
        self.next_up = []

    def about(self, item):
        return {"overview": f"All about {item}.", "tagline": ""}

    def markers(self, item):
        from telly.playback import Markers
        return Markers(30, 90, 1200) if item == "alien" else Markers()  # Jellyfin's segments

    def user_id(self):
        return "u1"

    def fetch(self, path, **params):
        if path == "/Users/u1/Items" and params.get("ParentId"):
            return {"Items": [{"UserData": {"LastPlayedDate": "2026-12-01T20:00:00Z"}}]}
        if path == "/Users/u1/Items":
            return {"Items": [{"Id": "alien", "Overview": "In space."}]}
        if path == "/Users/u1/Items/b99":
            return {"Overview": "Cops.", "Taglines": ["Cool cool."], "Studios": [{"Name": "FOX"}],
                    "CommunityRating": 8.4,
                    "People": [{"Id": "p1", "Name": "Andy Samberg", "Role": "Jake",
                                "Type": "Actor", "PrimaryImageTag": "x"},
                               {"Id": "p2", "Name": "Dan Goor", "Type": "Writer"}]}
        if path == "/Items/b99/Similar":
            return {"Items": [{"Id": "alien"}, {"Id": "not-here"}]}
        if path == "/Shows/b99/Seasons":
            return {"Items": [{"Id": "b99-s1", "IndexNumber": 1, "ImageTags": {"Primary": "t"}}]}
        if path.endswith("/Seasons"):
            return {"Items": []}
        if path == "/Shows/b99/Episodes":
            return {"Items": [{"Id": "b99-s1e1", "Overview": "Pilot.",
                               "UserData": self.user_data.get("b99-s1e1", {})}]}
        if path == "/Users/u1/Items/Resume":
            return {"Items": [{"Id": i, "UserData": d} for i, d in self.user_data.items()
                              if d.get("PlaybackPositionTicks")]}
        if path == "/Shows/NextUp":
            return {"Items": [{"Id": i, "SeriesId": "b99"} for i in self.next_up]}
        if path.startswith("/Users/u1/Items/"):
            return {"UserData": self.user_data.get(path.split("/")[-1], {})}
        if path.endswith("/Similar"):
            return {"Items": []}
        raise AssertionError(path)

    def send(self, path, body, **params):
        assert path.startswith(("/UserItems/", "/UserPlayedItems/"))
        assert params == {"userId": "u1"}
        item = path.split("/")[2]
        if path.startswith("/UserPlayedItems/"):
            self.user_data[path.split("/")[2]] = {"Played": True}
            return {}
        self.user_data[item] = self.user_data.get(item, {}) | body
        return {}

    def remove(self, path, **params):
        assert path.startswith("/UserPlayedItems/") and params == {"userId": "u1"}
        self.user_data[path.split("/")[2]] = {"Played": False}
        return {}

    def play(self, room, item, offset_ms):
        self.asked.append((room, item, offset_ms))
        return {"method": "direct", "url": f"http://jf/Videos/{item}/stream", "starts_at_ms": 0,
                "seekable": True}


@pytest.fixture
def running(monkeypatch):
    """A synced house and a plain-HTTP server on a free port; yields a GET function."""
    write_channels(config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    cli.main(["sync"])
    key = server.new_tv_key()
    streams = FakeStreams()
    server.Handler.api = server.Api(streams)
    httpd = server.TlsServer(("127.0.0.1", 0), None)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()

    def get(path, key=key, gzip_ok=False):
        conn = http.client.HTTPConnection("127.0.0.1", httpd.server_address[1], timeout=10)
        headers = {"Authorization": f"Bearer {key}"}
        if gzip_ok:
            headers["Accept-Encoding"] = "gzip"
        conn.request("GET", path, headers=headers)
        response = conn.getresponse()
        data = response.read()
        if response.getheader("Content-Encoding") == "gzip":
            data = gzip.decompress(data)
        return response.status, json.loads(data)

    get.streams = streams
    get.port = httpd.server_address[1]
    get.key = key

    def post(path, form):
        conn = http.client.HTTPConnection("127.0.0.1", httpd.server_address[1], timeout=10)
        conn.request("POST", path, body=urllib.parse.urlencode(form),
                     headers={"Authorization": f"Bearer {key}",
                              "Content-Type": "application/x-www-form-urlencoded"})
        response = conn.getresponse()
        return response.status, json.loads(response.read())

    get.post = post
    get.streams = streams
    yield get
    httpd.shutdown()


def test_the_key_is_needed(running):
    status, body = running("/api/lineup?room=main", key="wrong")
    assert status == 401


def test_an_unknown_address_is_refused(running, monkeypatch):
    monkeypatch.setattr(server, "_room_of", lambda address: None)
    status, body = running("/api/lineup")  # 127.0.0.1 without ?room=
    assert status == 403


def test_lineup_is_the_rooms_channels(running):
    status, body = running("/api/lineup?room=master")
    assert status == 200 and body["room"] == "master"
    numbers = [c["number"] for c in body["channels"]]
    assert 4 not in numbers and 2 in numbers and 100 in numbers  # Loft Only isn't
    assert body["jellyfin"] == config.JELLYFIN_PUBLIC_URL


def test_now_gives_the_offset_and_how_to_play(running):
    status, body = running("/api/now?room=main&ch=100")
    airing = body["airing"]
    assert status == 200 and airing["start"] <= body["at"] < airing["end"]
    assert body["offset_ms"] == body["at"] - airing["start"]
    assert body["next"]["start"] == airing["end"] + BREAK_MS
    assert body["play"]["method"] == "direct"
    assert running.streams.asked[-1] == ("main", airing["item"], body["offset_ms"])


def test_now_at_a_time_off_live(running):
    _, live = running("/api/now?room=main&ch=100")
    later = live["airing"]["end"]  # ahead of live: the schedule is settled a day on; then a break
    status, body = running(f"/api/now?room=main&ch=100&at={later}")
    assert status == 200 and body["airing"]["start"] == later + BREAK_MS and body["offset_ms"] == 0
    assert body["previous"] == live["airing"]


def test_now_refuses_a_channel_the_room_lacks(running):
    status, _ = running("/api/now?room=master&ch=4")
    assert status == 404
    status, _ = running("/api/now?room=main")
    assert status == 400


def test_guide_covers_every_channel_compressed(running):
    status, body = running("/api/guide?room=main&hours=2", gzip_ok=True)
    assert status == 200 and len(body["channels"]) == 10
    for channel in body["channels"]:
        airings = channel["airings"]
        assert airings[0]["start"] <= body["from"] + BREAK_MS  # it may fall in a break
        assert airings[-1]["end"] >= body["to"]


def test_events_say_when_a_sync_changed_things(running):
    _, lineup = running("/api/lineup?room=main")
    assert server.Api(None).events(lineup["version"], wait=0.1)["changed"] is False
    cli.main(["sync"])
    assert server.Api(None).events(lineup["version"], wait=0.1)["changed"] is True


def test_tv_link_keeps_the_key_until_new(capsys):
    cli.main(["tv-link"])
    first = capsys.readouterr().out
    cli.main(["tv-link"])
    assert capsys.readouterr().out == first
    cli.main(["tv-link", "--new"])
    assert capsys.readouterr().out != first
    assert oct(config.TV_KEY_FILE.stat().st_mode)[-3:] == "600"


def test_fonts_come_from_homehubs_copy(running, monkeypatch, tmp_path):
    (tmp_path / "ember-400.ttf").write_bytes(b"\x00\x01font")
    monkeypatch.setattr(config, "EMBER_DIR", tmp_path)
    conn = http.client.HTTPConnection("127.0.0.1", running.port, timeout=5)
    conn.request("GET", "/fonts/ember-400.ttf?room=main",
                 headers={"Authorization": f"Bearer {running.key}"})
    response = conn.getresponse()
    assert response.status == 200 and response.read() == b"\x00\x01font"
    status, _ = running("/fonts/passwd?room=main")
    assert status == 404


def test_backdrops_come_from_the_state_dir(running, monkeypatch, tmp_path):
    (tmp_path / "helix.jpg").write_bytes(b"\xff\xd8photo")
    (tmp_path / "index.json").write_text('{"photos": []}')
    monkeypatch.setattr(config, "BACKDROP_DIR", tmp_path)
    conn = http.client.HTTPConnection("127.0.0.1", running.port, timeout=5)
    conn.request("GET", "/backdrops/helix.jpg")
    response = conn.getresponse()
    assert response.status == 200 and response.getheader("Content-Type") == "image/jpeg"
    assert response.read() == b"\xff\xd8photo"
    status, body = running("/backdrops/index.json")
    assert status == 200 and body == {"photos": []}
    (tmp_path / "river.mp4").write_bytes(b"\x00\x00\x00\x18ftyp")
    conn.request("GET", "/backdrops/river.mp4")
    response = conn.getresponse()
    assert response.status == 200 and response.getheader("Content-Type") == "video/mp4"
    assert response.read() == b"\x00\x00\x00\x18ftyp"
    for bad in ("/backdrops/../tv-key", "/backdrops/tv-key", "/backdrops/missing.jpg"):
        status, _ = running(bad)
        assert status == 404


def test_the_tv_app_comes_from_the_state_dir(running, monkeypatch, tmp_path):
    (tmp_path / "telly.apk").write_bytes(b"PK\x03\x04app")
    (tmp_path / "version.json").write_text('{"code": 63, "name": "0.23.0"}')
    monkeypatch.setattr(config, "APP_DIR", tmp_path)
    conn = http.client.HTTPConnection("127.0.0.1", running.port, timeout=5)
    conn.request("GET", "/app/telly.apk")
    response = conn.getresponse()
    assert response.status == 200 and response.read() == b"PK\x03\x04app"
    status, body = running("/app/version.json")
    assert status == 200 and body == {"code": 63, "name": "0.23.0"}
    for bad in ("/app/../tv-key", "/app/tv-key", "/app/"):
        status, _ = running(bad)
        assert status == 404


def test_about_gives_the_description(running):
    status, body = running("/api/about?room=main&item=abc123")
    assert status == 200 and body["overview"] == "All about abc123."
    status, _ = running("/api/about?room=main&item=../x")
    assert status == 400


def test_lineup_gives_the_rooms_views(running):
    _, main = running("/api/lineup?room=main")
    views = {v["name"]: v["channels"] for v in main["views"]}
    # No film genre in the test catalog has 3 films, so Movie genres is empty: left out.
    assert list(views) == ["All", "Networks", "TV genres", "Live", "Favourites"]
    assert views["All"][:3] == [1, 2, 3] and 100 in views["All"]
    assert 200 not in views["All"] and views["TV genres"][0] == 200
    numbers = {c["number"] for c in main["channels"]}
    assert all(n in numbers for v in views.values() for n in v)


def test_lineup_says_what_kind_each_channel_is(running):
    _, main = running("/api/lineup?room=main")
    kinds = {c["number"]: c["kind"] for c in main["channels"]}
    assert kinds[1] == "own" and kinds[100] == "network" and kinds[200] == "series"


def test_now_gives_the_programme_after_next_and_credits(running):
    _, now = running("/api/now?room=main&ch=2")
    assert now["next"] and now["after"] and now["after"]["start"] == now["next"]["end"] + BREAK_MS
    assert now["credits_ms"] == (1_200_000 if now["airing"]["item"] == "alien" else 0)


def test_progress_then_continue_watching(running):
    post = running.post
    _, now = running("/api/now?room=main&ch=2")
    item = now["airing"]["item"]
    for minute in range(11):
        status, _ = post("/api/progress?room=main",
                         {"item": item, "ch": "2", "position_ms": str((10 + minute) * 60_000),
                          "played_ms": "60000"})
        assert status == 200
    _, resume = running("/api/resume?room=main")
    assert [e["item"] for e in resume["items"]] == [item]
    _, played = running(f"/api/play?room=main&item={item}&at=600000")
    assert played["item"]["item"] == item and played["offset_ms"] == 600000
    post("/api/forget?room=main", {"item": item})
    assert running("/api/resume?room=main")[1]["items"] == []
    status, body = post("/api/progress?room=main", {"item": "nope", "position_ms": "1"})
    assert status == 400


def test_credits_and_intro_from_media_segments_when_no_chapter(running):
    _, played = running("/api/play?room=main&item=alien&at=0")
    assert played["item"]["credits_ms"] == 1_200_000
    assert (played["item"]["intro_start_ms"], played["item"]["intro_end_ms"]) == (30_000, 90_000)


def test_a_title_says_where_it_is_on_now(running):
    _, now = running("/api/now?room=main&ch=2")
    item = now["airing"]["item"]
    _, title = running(f"/api/title?room=main&id={now['airing']['title']}")
    assert {"channel": 2, "item": item} in [{"channel": o["channel"], "item": o["item"]}
                                             for o in title["on_now"]]


def test_mark_watched_and_unwatched_in_jellyfin(running):
    post, streams = running.post, running.streams
    assert post("/api/watched?room=main", {"item": "alien", "played": "1"})[0] == 200
    assert streams.user_data["alien"] == {"Played": True}
    status, body = post("/api/watched?room=main", {"series": "b99", "season": "1", "played": "0"})
    assert status == 200 and body["items"] >= 1
    assert streams.user_data["b99-s1e1"] == {"Played": False}
    assert post("/api/watched?room=main", {"item": "nope", "played": "1"})[0] == 400
    _, state = running("/api/state?room=main&item=alien")
    assert state["played"] is True and state["liked"] is False
    assert running("/api/state?room=main&item=b99")[1]["title"] == "b99"


def test_library_lists_every_title_with_its_overview(running):
    status, body = running("/api/library?room=main", gzip_ok=True)
    titles = {t["id"]: t for t in body["titles"]}
    assert status == 200 and titles["alien"]["overview"] == "In space."
    assert titles["b99"]["kind"] == "series" and titles["b99"]["first"] == "b99-s1e1"


def test_title_gives_cast_crew_similar_and_seasons(running):
    status, body = running("/api/title?room=main&id=b99")
    assert status == 200 and body["tagline"] == "Cool cool." and body["studios"] == ["FOX"]
    assert body["cast"] == [{"id": "p1", "name": "Andy Samberg", "role": "Jake", "photo": True}]
    assert body["writers"] == ["Dan Goor"] and isinstance(body["similar"], list)
    assert body["seasons"] == [1] and body["liked"] is False
    assert body["season_covers"] == [{"season": 1, "id": "b99-s1", "poster": True, "years": ""}]
    assert running("/api/title?room=main&id=nope")[0] == 404


def test_on_demand_progress_is_jellyfins(running):
    post = running.post
    streams = running.streams
    post("/api/progress?room=main", {"item": "b99-s1e1", "ch": "", "position_ms": "300000",
                                      "played_ms": "60000"})
    assert streams.user_data["b99-s1e1"]["PlaybackPositionTicks"] == 300_000 * 10_000
    assert "Played" not in streams.user_data["b99-s1e1"]
    _, resume = running("/api/resume?room=main")
    assert [(e["item"], e["from"], e["position_ms"]) for e in resume["items"]] == [
        ("b99-s1e1", "jellyfin", 300_000)]
    post("/api/progress?room=main", {"item": "b99-s1e1", "ch": "", "position_ms": "36000000",
                                      "played_ms": "60000"})
    assert streams.user_data["b99-s1e1"]["Played"] is True


def test_live_viewing_leaves_jellyfin_alone(running):
    _, now = running("/api/now?room=main&ch=2")
    item = now["airing"]["item"]
    running.post("/api/progress?room=main", {"item": item, "ch": "2",
                                              "position_ms": "600000", "played_ms": "60000"})
    assert running.streams.user_data == {}


def test_episodes_say_which_are_seen(running):
    running.streams.user_data["b99-s1e1"] = {"Played": True}
    status, body = running("/api/episodes?room=main&series=b99&season=1")
    first = body["episodes"][0]
    assert status == 200 and first["overview"] == "Pilot." and first["seen"] is True
    assert body["episodes"][1]["seen"] is False and first["aired"] == ""


def test_continue_ends_with_next_up_and_next_follows_the_series(running):
    running.streams.next_up = ["b99-s1e2"]
    _, resume = running("/api/resume?room=main")
    assert [(e["item"], e["from"]) for e in resume["items"]] == [("b99-s1e2", "next")]
    assert resume["items"][0]["at"] == 1_796_155_200_000  # when the show was last watched
    running.streams.user_data["b99-s1e3"] = {"PlaybackPositionTicks": 600_000_000}
    server.Handler.api.jellyfin_progress._forget()  # Jellyfin's answers are kept a while
    _, resume = running("/api/resume?room=main")
    assert [e["item"] for e in resume["items"]] == ["b99-s1e3"]  # part-way: no Next Up as well
    del running.streams.user_data["b99-s1e3"]
    _, after = running("/api/next?room=main&item=b99-s1e1")
    assert after["next"]["item"] == "b99-s1e2"
    _, last = running("/api/next?room=main&item=b99-s1e4")
    assert last["next"] is None


def test_a_live_channel_plays_its_stream_at_the_live_point(running):
    _, body = running("/api/lineup?room=main")
    live = next(c for c in body["channels"] if c["number"] == 801)
    assert live["kind"] == "live"
    assert 801 in body["views"][0]["channels"]
    assert next(v for v in body["views"] if v["name"] == "Live")["channels"] == [801]
    status, now = running("/api/now?room=main&ch=801")
    assert status == 200 and now["play"]["method"] == "live" and not now["play"]["seekable"]
    assert now["play"]["url"].endswith("master.m3u8")
    assert now["airing"]["kind"] == "live" and now["airing"]["name"] == "Live"
    assert now["airing"]["title"] == "live:801"
    assert now["airing"]["start"] <= now["at"] < now["airing"]["end"]
    assert now["next"] is None and now["previous"] is None
    _, guide = running("/api/guide?room=main&hours=3")
    row = next(c for c in guide["channels"] if c["number"] == 801)
    assert row["airings"] and all(a["kind"] == "live" for a in row["airings"])


def test_live_logos_are_kept_on_homehub(running):
    conn = http.client.HTTPConnection("127.0.0.1", running.port, timeout=5)
    conn.request("GET", "/logos/801")
    response = conn.getresponse()
    assert response.status == 200 and response.read().startswith(b"logo:https://")
    for bad in ("/logos/../tv-key", "/logos/index.json", "/logos/999"):
        status, _ = running(bad)
        assert status == 404


def fake_pluto(url, token=None):
    if url.startswith(pluto.BOOT):
        return {"sessionToken": "tok", "stitcher": "https://stitch.example",
                "servers": {"stitcher": "https://stitch.example"}, "stitcherParams": "a=1",
                "refreshInSec": 3600}
    if "/guide/channels" in url:
        assert token == "tok"
        return {"data": [{"id": "zz", "name": "Zebra TV", "images": []},
                {"id": "aa", "name": "Anime All Day", "images": [
                    {"type": "colorLogoPNG", "url": "https://images.example/aa.png"}]},
                {"id": "xx", "name": "Staff Only", "plutoOfficeOnly": True}]}
    if "/guide/categories" in url:
        return {"data": [{"name": "New on Pluto TV", "channelIDs": ["aa"]},
                         {"name": "Sports", "channelIDs": ["zz"]},
                         {"name": "Anime", "channelIDs": ["aa", "zz"]}]}
    if "/guide/timelines" in url:
        t0 = int(time.time())
        iso = lambda s: time.strftime("%Y-%m-%dT%H:%M:%S.000Z", time.gmtime(s))  # noqa: E731
        show = {"start": iso(t0 - 600), "stop": iso(t0 + 1800), "title": "Robots",
                "episode": {"name": "Pilot", "season": 1, "number": 2,
                            "series": {"name": "Robots", "type": "tv", "featuredImage":
                                       {"path": "https://images.example/robots.jpg"}}}}
        film = {"start": iso(t0 + 1800), "stop": iso(t0 + 7200), "title": "Big Film (1999)",
                "episode": {"series": {"type": "film"}}}
        return {"data": [{"channelId": "aa", "timelines": [show, film]}]}
    raise AssertionError(url)


def test_pluto_channels_play_pluto_with_listings_and_art(monkeypatch):
    write_channels(config.CHANNELS_FILE)
    with config.CHANNELS_FILE.open("a") as f:
        f.write('\n[pluto]\nfirst = 2001\n\n[[view]]\nname = "Pluto"\npluto = true\n')
    monkeypatch.setattr(sync, "fetch", house)
    monkeypatch.setattr(pluto, "_get", fake_pluto)
    cli.main(["sync"])
    saved = {c["number"]: c for c in sync.saved_lineup()["channels"] if c["kind"] == "pluto"}
    assert [(n, c["name"], c["group"]) for n, c in sorted(saved.items())] == [
        (2001, "Zebra TV", "Sports"), (2002, "Anime All Day", "Anime")]
    api = server.Api(None)
    assert api.lineup("main")["channels"][-1]["group"] == "Anime"
    now = api.now("main", 2002, None)
    assert now["play"]["method"] == "live"
    assert now["play"]["url"] == ("https://stitch.example/v2/stitch/hls/channel/aa/master.m3u8"
                                  "?a=1&jwt=tok&masterJWTPassthrough=true")
    assert now["airing"]["series"] == "Robots" and now["airing"]["episode"] == 2
    key = now["airing"]["title"].removeprefix("art:")
    assert now["airing"]["title"].startswith("art:")
    later = api.now("main", 2001, None)
    assert later["airing"]["name"] == "Live" and later["airing"]["title"] == "live:2001"
    monkeypatch.setattr(urllib.request, "urlopen", lambda *a, **k: io.BytesIO(b"\xff\xd8jpg"))
    assert pluto.art(key) == b"\xff\xd8jpg" and pluto.art(key) == b"\xff\xd8jpg"
    assert pluto.art("../tv-key") is None and pluto.art("nope") is None
    views = {v["name"]: v["channels"] for v in sync.saved_lineup()["views"]}
    assert views["Pluto"] == [2001, 2002] and 2001 not in views["All"]


def test_a_live_channel_can_be_liked_into_favourites(running, monkeypatch):
    monkeypatch.setattr(server.Api, "resync", staticmethod(lambda: sync.run()))
    _, body = running("/api/lineup?room=main")
    live = next(c for c in body["channels"] if c["number"] == 801)
    assert live["key"] == "live:801"
    status, got = running("/api/liked?room=main&item=channel:live:801")
    assert got.get("liked") is False, (status, got)
    status, _ = running.post("/api/favourite?room=main", {"item": "channel:live:801", "on": "1"})
    assert status == 200
    _, got = running("/api/liked?room=main&item=channel:live:801")
    assert got["liked"] is True
    sync.run()
    _, body = running("/api/lineup?room=main")
    assert 801 in next(v for v in body["views"] if v["name"] == "Favourites")["channels"]
    status, _ = running.post("/api/favourite?room=main", {"item": "channel:nope:1", "on": "1"})
    assert status == 400


def test_plain_http_on_the_https_port_goes_to_https():
    httpd = server.TlsServer(("127.0.0.1", 0), ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER))
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    conn = http.client.HTTPConnection("127.0.0.1", httpd.server_address[1], timeout=10)
    conn.request("GET", "/guide", headers={"Host": "telly"})
    response = conn.getresponse()
    assert response.status == 301 and response.getheader("Location") == "https://telly/"
    httpd.shutdown()
