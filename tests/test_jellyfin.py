from telly.jellyfin import fetch_catalog, read_credentials


class FakeJellyfin:
    """Answers the calls fetch_catalog makes, from canned items."""

    user_id = "u"
    views = [{"Id": "v1", "Name": "Movies", "CollectionType": "movies"},
             {"Id": "v2", "Name": "Shows", "CollectionType": "tvshows"},
             {"Id": "v3", "Name": "Music", "CollectionType": "music"}]
    titles = {
        "v1": [{"Id": "m", "Type": "Movie", "Name": "Up", "RunTimeTicks": 96 * 60 * 10**7,
                "Genres": ["Animation"], "Studios": [{"Name": "Pixar"}],
                "OfficialRating": "CA-PG", "ProductionYear": 2009,
                "PremiereDate": "2009-05-29T00:00:00Z", "People": [{"Name": "Ed Asner"}]}],
        "v2": [{"Id": "s", "Type": "Series", "Name": "Bluey", "Genres": ["Family"],
                "Studios": [{"Name": "ABC Kids"}], "OfficialRating": "TV-Y"}],
    }
    episodes = {
        "v2": [
            {"Id": "e2", "SeriesId": "s", "Name": "Two", "ParentIndexNumber": 1,
             "IndexNumber": 2, "RunTimeTicks": 7 * 60 * 10**7},
            {"Id": "e1", "SeriesId": "s", "Name": "One", "ParentIndexNumber": 1,
             "IndexNumber": 1, "RunTimeTicks": 7 * 60 * 10**7},
            {"Id": "sp", "SeriesId": "s", "Name": "Special", "ParentIndexNumber": 0,
             "IndexNumber": 1, "RunTimeTicks": 7 * 60 * 10**7},
            {"Id": "v", "SeriesId": "s", "Name": "Missing", "ParentIndexNumber": 1,
             "IndexNumber": 3, "LocationType": "Virtual"},
        ],
    }

    def get(self, path, **params):
        assert path == "/Users/u/Views"
        return {"Items": self.views}

    def items(self, **params):
        if params.get("IncludeItemTypes") == "BoxSet":
            return [{"Id": "box", "Name": "Pixar Films"}]
        if params.get("ParentId") == "box":
            return [{"Id": "m"}]
        if params["IncludeItemTypes"] == "Episode":
            return self.episodes.get(params["ParentId"], [])
        assert params["ParentId"] != "v3", "music isn't read"
        return self.titles.get(params["ParentId"], [])


def test_fetch_catalog():
    cat = fetch_catalog(FakeJellyfin())
    up, bluey = cat.titles["m"], cat.titles["s"]
    assert (up.kind, up.runtime, up.networks, up.libraries, up.collections) == (
        "movie", 96 * 60, ("Pixar",), ("Movies",), ("Pixar Films",))
    assert up.premiere == "2009-05-29" and up.people == ("Ed Asner",)
    assert [e.id for e in bluey.episodes] == ["e1", "e2"]  # no specials, nothing missing
    assert cat.has_item("e1") and cat.has_item("m") and not cat.has_item("sp")


def test_read_credentials(tmp_path):
    path = tmp_path / "jf.env"
    path.write_text('user=telly\npass="se=cret"\n')
    assert read_credentials(path) == ("telly", "se=cret")


def test_catalog_round_trip(tmp_path):
    cat = fetch_catalog(FakeJellyfin())
    cat.save(tmp_path / "c.json")
    again = type(cat).load(tmp_path / "c.json")
    assert again.titles == cat.titles and again.fetched == cat.fetched


def test_intro_and_credits_from_segments_are_kept():
    from telly.playback import Markers, Streams

    second = 10_000_000

    class FakeJf:
        asked = 0

        def get(self, path, **params):
            FakeJf.asked += 1
            assert path == "/MediaSegments/ep1"
            assert params == {"includeSegmentTypes": "Intro,Outro"}
            return {"Items": [{"Type": "Outro", "StartTicks": 1_300 * second},
                              {"Type": "Intro", "StartTicks": 20 * second,
                               "EndTicks": 75 * second}]}

    streams = Streams("http://jf", "http://jf", "u", "p")
    streams._session = lambda room, fresh=False: FakeJf()
    assert streams.markers("ep1", now=1000) == Markers(20, 75, 1300)
    assert streams.markers("ep1", now=2000) == Markers(20, 75, 1300) and FakeJf.asked == 1


def test_a_session_jellyfin_ended_signs_in_again(monkeypatch):
    import io
    import json
    import urllib.error
    import urllib.request

    from telly.jellyfin import Jellyfin

    tokens = iter(["old", "new"])
    seen = []

    def fake_urlopen(request, timeout):
        path, auth = request.full_url.removeprefix("http://jf"), request.headers["Authorization"]
        seen.append((path, auth.rsplit("Token=", 1)[-1] if "Token=" in auth else None))
        if path == "/Users/AuthenticateByName":
            body = {"AccessToken": next(tokens), "User": {"Id": "u"}}
        elif 'Token="old"' in auth:
            raise urllib.error.HTTPError(request.full_url, 401, "Unauthorized", {}, None)
        else:
            body = {"Items": []}
        return io.BytesIO(json.dumps(body).encode())

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)
    jf = Jellyfin("http://jf", "telly", "pw")
    jf.sign_in()
    assert jf.items() == []
    assert [p for p, _ in seen] == ["/Users/AuthenticateByName", "/Users/u/Items",
                                    "/Users/AuthenticateByName", "/Users/u/Items"]
