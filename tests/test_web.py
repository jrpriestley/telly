import http.client
import json
import threading
import time
import tomllib
import urllib.parse

import pytest
from helpers import house, write_channels

from telly import cli, config, server, sync, web


class FakeShadow:
    def verify(self, user, password):
        return (user, password) in {("bo-web", "right"), ("al", "right")}


@pytest.fixture
def site(monkeypatch):
    """A synced house and the server (plain HTTP) with a fake /etc/shadow."""
    write_channels(config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    cli.main(["sync"])
    server.Handler.api = server.Api(None)
    server.Handler.web = web.Web(shadow=FakeShadow())
    httpd = server.TlsServer(("127.0.0.1", 0), None)
    threading.Thread(target=httpd.serve_forever, daemon=True).start()
    host = f"127.0.0.1:{httpd.server_address[1]}"

    class Browser:
        cookie = ""

        def request(self, method, path, form=None, origin=f"http://{host}"):
            conn = http.client.HTTPConnection(host, timeout=10)
            headers = {"Cookie": self.cookie}
            body = None
            if form is not None:
                body = urllib.parse.urlencode(form, doseq=True)
                headers |= {"Content-Type": "application/x-www-form-urlencoded",
                            "Origin": origin}
            conn.request(method, path, body=body, headers=headers)
            response = conn.getresponse()
            text = response.read().decode()
            set_cookie = response.getheader("Set-Cookie")
            if set_cookie:
                self.cookie = set_cookie.split(";")[0]
            return response.status, response.getheader("Location"), text

        def sign_in(self, user="bo-web", password="right"):
            return self.request("POST", "/login", {"user": user, "password": password})

    yield Browser()
    httpd.shutdown()


def test_signing_in(site):
    status, to, _ = site.request("GET", "/")
    assert status == 303 and to == "/login"
    status, _, text = site.sign_in(password="wrong")
    assert status == 401 and "That isn" in text
    status, to, _ = site.sign_in()
    assert status == 303 and to == "/"
    status, _, text = site.request("GET", "/")
    assert status == 200 and "New Arrivals" in text and "ABC Kids" in text


def test_five_wrong_tries_lock_the_address_out(site):
    for _ in range(5):
        site.sign_in(password="wrong")
    status, _, text = site.sign_in()
    assert status == 401 and "Wait ten minutes" in text


def test_a_viewer_sees_only_the_guide(site):
    site.sign_in("al")
    status, to, _ = site.request("GET", "/")
    assert status == 303 and to == "/guide"
    status, _, text = site.request("GET", "/guide")
    assert status == 200 and "as every TV sees them" in text and "Packages" not in text


def test_preview_then_save_a_channel(site):
    site.sign_in()
    form = {"was": "", "new": "1", "number": "7", "name": "Crime Time",
            "sources": "genre: Crime | Drama; type: series", "order": "sequential",
            "rating_max": "", "no_repeat_days": "7", "action": "preview"}
    status, _, text = site.request("POST", "/channel", form)
    assert status == 200 and "Preview: not saved yet" in text and "0 films, 2 series" in text
    assert "Sherlock" in text
    saved = tomllib.loads(config.CHANNELS_FILE.read_text())["channel"]
    assert 7 not in [c["number"] for c in saved]
    status, to, _ = site.request("POST", "/channel", form | {"action": "save"})
    assert status == 303 and "Channel+7+saved" in to
    saved = {c["number"]: c for c in tomllib.loads(config.CHANNELS_FILE.read_text())["channel"]}
    assert saved[7]["sources"] == [{"genre": ["Crime", "Drama"], "type": "series"}]
    assert 7 in [c["number"] for c in sync.saved_lineup()["channels"]]  # synced at once


def test_a_bad_channel_is_not_saved(site):
    site.sign_in()
    form = {"was": "", "new": "1", "number": "2", "name": "Clash", "sources": "genre: Comedy",
            "order": "shuffle", "action": "save"}
    status, _, text = site.request("POST", "/channel", form)
    assert status == 400 and "channel 2: also" in text
    status, _, text = site.request("POST", "/channel", form | {"sources": "nonsense"})
    assert status == 400 and "a source is key: value" in text


def test_editing_keeps_what_the_page_cannot_show(site):
    site.sign_in()
    _, _, text = site.request("GET", "/channel?n=3")
    assert "time slot" in text  # Kids' weekend block
    form = {"was": "3", "number": "3", "name": "Little Ones", "rating_max": "G",
            "sources": "genre: Animation", "order": "shuffle", "no_repeat_days": "7",
            "action": "save"}
    site.request("POST", "/channel", form)
    kids = next(c for c in tomllib.loads(config.CHANNELS_FILE.read_text())["channel"]
                if c["number"] == 3)
    assert kids["name"] == "Little Ones" and kids["block"][0]["from"] == "07:00"


def test_delete_a_channel(site):
    site.sign_in()
    site.request("POST", "/channel", {"was": "1", "action": "delete"})
    numbers = [c["number"] for c in tomllib.loads(config.CHANNELS_FILE.read_text())["channel"]]
    assert 1 not in numbers


def test_a_post_from_another_site_is_refused(site):
    site.sign_in()
    status, _, _ = site.request("POST", "/channel", {"was": "1", "action": "delete"},
                                origin="https://elsewhere.example")
    assert status == 403
    assert 1 in [c["number"] for c in tomllib.loads(config.CHANNELS_FILE.read_text())["channel"]]


def test_packages_page_and_save(site):
    site.sign_in()
    status, _, text = site.request("GET", "/packages")
    assert status == 200 and "ABC Kids" in text
    form = {"was": "Networks", "name": "Networks", "make": "network", "numbers": "100",
            "type": "", "min_items": "1", "order": "sequential", "rating_max": "",
            "no_repeat_days": "7", "merge": "UK = BBC One | Channel 4", "skip": "FOX",
            "action": "save"}
    status, to, _ = site.request("POST", "/packages", form)
    assert status == 303
    networks = tomllib.loads(config.CHANNELS_FILE.read_text())["package"][0]
    assert networks["merge"] == {"UK": ["BBC One", "Channel 4"]} and networks["skip"] == ["FOX"]


def test_rooms_save(site):
    site.sign_in()
    status, _, text = site.request("POST", "/rooms", {"rooms": "main = 10.7.2.5"})
    assert status == 400 and "no room &#x27;loft&#x27;" in text  # Loft Only names it
    rooms = {"rooms": "main = 10.7.2.5\nloft = 10.7.2.4\nden = 10.7.2.9"}
    status, _, _ = site.request("POST", "/rooms", rooms)
    assert status == 303
    assert tomllib.loads(config.CHANNELS_FILE.read_text())["rooms"] == {
        "main": "10.7.2.5", "loft": "10.7.2.4", "den": "10.7.2.9"}


def test_sources_text_round_trips():
    sources = [{"genre": ["Comedy", "Crime"], "type": "movie"}, {"series": "Bluey"}]
    assert web.sources_from_text(web.sources_text(sources)) == sources


def test_views_save_from_text(site):
    site.sign_in()
    text = "Everything = 1, 2, 3, 4, Networks\nKids first = 3, Movie genres"
    status, _, _ = site.request("POST", "/packages", {"views": text})
    assert status == 303
    views = tomllib.loads(config.CHANNELS_FILE.read_text())["view"]
    assert views == [{"name": "Everything", "channels": [1, 2, 3, 4], "packages": ["Networks"]},
                     {"name": "Kids first", "channels": [3], "packages": ["Movie genres"]}]
    status, _, text = site.request("POST", "/packages", {"views": "Bad = 99"})
    assert status == 400 and "no channel 99" in text


def test_deleting_a_channel_takes_it_out_of_views(site):
    site.sign_in()
    site.request("POST", "/channel", {"was": "1", "action": "delete"})
    mixed = tomllib.loads(config.CHANNELS_FILE.read_text())["view"][0]
    assert mixed["channels"] == [2, 3]


def test_stats_page(site):
    site.sign_in()
    status, _, text = site.request("GET", "/stats")
    assert status == 200 and "Nothing watched" in text
    row = {"t": int(time.time()), "room": "main", "ch": 2, "item": "alien", "s": 3600}
    server.Handler.web.watching.log.write_text(json.dumps(row) + "\n")
    status, _, text = site.request("GET", "/stats?days=30")
    assert "60 min watched" in text and "2  Movies" in text and "Alien (1979)" in text
