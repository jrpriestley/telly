
import pytest
from helpers import house, write_channels

from telly import cli, config, sync


@pytest.fixture
def synced(monkeypatch):
    write_channels(config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    cli.main(["sync"])


def test_sync_then_channels_guide_and_rooms(synced, capsys):
    capsys.readouterr()
    cli.main(["channels"])
    out = capsys.readouterr().out
    assert "    2  Movies" in out and "  100  ABC Kids" in out and "  200  Comedy" in out
    cli.main(["guide", "100", "--hours", "1"])
    assert "Bluey · S1E" in capsys.readouterr().out
    cli.main(["rooms"])
    assert "loft       10.7.2.4" in capsys.readouterr().out
    cli.main(["channels", "--room", "master"])
    assert "Loft Only" not in capsys.readouterr().out


def test_rebuild_and_unknown_channels(synced, capsys):
    cli.main(["rebuild", "2"])
    assert "1 schedules changed" in capsys.readouterr().out
    with pytest.raises(SystemExit, match="no channel 77"):
        cli.main(["rebuild", "77"])


def test_sync_refuses_a_broken_channels_file(capsys):
    config.CHANNELS_FILE.write_text('[[channel]]\nnumber = "two"\n')
    with pytest.raises(SystemExit, match="has problems"):
        cli.main(["sync"])


def test_check_lists_networks(monkeypatch, capsys):
    write_channels(config.CHANNELS_FILE)
    monkeypatch.setattr(sync, "fetch", house)
    cli.main(["check", "--networks"])
    out = capsys.readouterr().out
    assert "fine. Jellyfin: 4 films, 4 series." in out
    assert "package 'Networks': 4 channels from 100" in out
    assert "unrated (1" in out and "Unrated Thing" in out
    assert "networks (series):" in out and "1  FOX" in out


def test_check_lists_titles_jellyfin_knows_little_about():
    from helpers import house, series

    from telly.cli import metadata_gaps

    cat = house()
    cat.titles["bare"] = series("bare", "Bare Show")
    gaps = metadata_gaps(cat)
    assert "Bare Show" in gaps["genres"] and "Bare Show" in gaps["network"]
