"""Settings point at a throwaway directory before telly is imported, so no test can
touch homehub's real files."""

import os
import tempfile
from pathlib import Path

_SANDBOX = Path(tempfile.mkdtemp(prefix="telly-tests-"))
(_SANDBOX / "telly.toml").write_text(
    f"""
[paths]
channels = "{_SANDBOX / "channels.toml"}"
state_dir = "{_SANDBOX / "state"}"
[jellyfin]
credentials = "{_SANDBOX / "jellyfin.env"}"
[schedule]
timezone = "America/Toronto"
ahead_hours = 24
"""
)
os.environ["TELLY_CONFIG"] = str(_SANDBOX / "telly.toml")

import shutil  # noqa: E402

import pytest  # noqa: E402

from telly import config, live  # noqa: E402


@pytest.fixture(autouse=True)
def clean_state(monkeypatch):
    """Each test starts with no state and no channels file, and fetches nothing."""
    monkeypatch.setattr(live, "_get", lambda url: b"logo:" + url.encode())
    shutil.rmtree(config.STATE_DIR, ignore_errors=True)
    config.CHANNELS_FILE.unlink(missing_ok=True)
    yield
