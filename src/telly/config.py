"""Settings: where things are, and how to reach Jellyfin.

The defaults are homehub's. Any of them can be overridden in /etc/telly/telly.toml
(or the file named by $TELLY_CONFIG); see telly.example.toml for every key.
"""

import os
import tomllib
from pathlib import Path
from zoneinfo import ZoneInfo

CONFIG_FILE = Path(os.environ.get("TELLY_CONFIG", "/etc/telly/telly.toml"))


def _load(path: Path) -> dict:
    try:
        return tomllib.loads(path.read_text())
    except FileNotFoundError:
        return {}


_settings = _load(CONFIG_FILE)


def setting(section: str, key: str, default: object) -> object:
    """Return ``[section] key`` from the settings file, else ``default``."""
    return _settings.get(section, {}).get(key, default)


# [paths]
CHANNELS_FILE = Path(setting("paths", "channels", "/etc/telly/channels.toml"))
STATE_DIR = Path(setting("paths", "state_dir", "/var/lib/telly"))
EMBER_DIR = Path(setting("paths", "ember_dir", "/usr/local/share/ember"))  # not ours to ship
SCHEDULE_DIR = STATE_DIR / "schedule"  # one <number>.jsonl per channel
BACKDROP_DIR = STATE_DIR / "backdrops"  # photos for the TVs' backgrounds, with index.json
LOGO_DIR = STATE_DIR / "logos"  # live channels' logos, <number> each, with index.json
APP_DIR = STATE_DIR / "app"  # the TV app the TVs update to: telly.apk and version.json
CATALOG_FILE = STATE_DIR / "catalog.json"  # what Jellyfin had at the last refresh
NUMBERS_FILE = STATE_DIR / "numbers.json"  # the numbers packages have given out
LOCK_FILE = STATE_DIR / "state.lock"
TV_KEY_FILE = STATE_DIR / "tv-key"  # the TVs' key (telly tv-link); root-only
FAVOURITES_FILE = STATE_DIR / "favourites.json"  # the house's liked films and series
RESUME_FILE = STATE_DIR / "resume.json"  # where each room left what it was watching
WATCH_LOG = STATE_DIR / "watched.jsonl"  # minutes watched, for the stats page

# [web]
BIND_ADDRESS = (str(setting("web", "host", "0.0.0.0")), int(setting("web", "port", 8094)))
TLS_DIR = Path(setting("web", "tls_dir", "/etc/homehub-router/tls"))  # homehub's CA's

# [jellyfin]
JELLYFIN_URL = str(setting("jellyfin", "url", "http://localhost:8096")).rstrip("/")
# user=… and pass=… lines; root-only on homehub
CREDENTIALS_FILE = Path(
    os.path.expanduser(str(setting("jellyfin", "credentials", "/etc/telly/jellyfin.env")))
)
# Jellyfin as the TVs reach it, for streams and art
JELLYFIN_PUBLIC_URL = str(setting("jellyfin", "public_url", "http://10.7.0.1:8096")).rstrip("/")
CATALOG_MAX_AGE = int(setting("jellyfin", "refresh_minutes", 60)) * 60

# [schedule]
TIMEZONE = ZoneInfo(str(setting("schedule", "timezone", "America/Toronto")))
AHEAD_SECONDS = int(setting("schedule", "ahead_hours", 49)) * 3600  # the spec's "48 h ahead"
