"""How the syncs are going, for `telly check` and the TVs."""

from telly import sync

NOW = 1_800_000_000.0


def test_a_recent_sync_is_no_problem():
    sync.save_health(synced=NOW - 600, warning=None, failed=None)
    assert sync.problem(NOW) is None


def test_two_missed_hourly_syncs_are_a_problem():
    sync.save_health(synced=NOW - 3 * 3600, warning=None, failed=None)
    assert sync.problem(NOW) == "no sync for 3 h"


def test_a_sync_on_an_old_catalog_says_why():
    sync.save_health(synced=NOW - 600, failed=None,
                     warning="Jellyfin unreachable; using the catalog from 5 h ago")
    assert sync.problem(NOW).startswith("Jellyfin unreachable")


def test_a_failure_after_the_last_good_sync_is_reported_until_one_succeeds():
    sync.save_health(synced=NOW - 600, warning=None, failed=None)
    sync.save_health(failed={"at": NOW - 60, "problem": "connection refused"})
    assert sync.problem(NOW) == "sync failing: connection refused"
    sync.save_health(synced=NOW, warning=None, failed=None)
    assert sync.problem(NOW) is None


def test_no_sync_yet_is_not_a_problem():
    assert sync.problem(NOW) is None
