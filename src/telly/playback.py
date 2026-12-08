"""How a TV plays an airing. Jellyfin's PlaybackInfo, given what a Fire TV can play,
decides between direct play (the file as it is, seekable anywhere) and an HLS
transcode that starts at the offset asked for (to seek, the TV asks again).

Each room has its own Jellyfin session (device ``telly-<room>``), so two TVs never
share a transcode, and Jellyfin's dashboard shows what each room is playing.
"""

import threading
import time
import urllib.parse
from collections.abc import Callable
from dataclasses import dataclass

from telly.jellyfin import Jellyfin, JellyfinError

TICKS_PER_MS = 10_000
ABOUT_KEPT = 5000
MARKERS_FOUND_KEPT = 86400
MARKERS_NONE_KEPT = 3600


@dataclass(frozen=True)
class Markers:
    """Seconds into an item: its opening titles (0, 0 when not known) and where its end
    credits start (0 when not known)."""
    intro_start: int = 0
    intro_end: int = 0
    credits: int = 0

    @property
    def found(self) -> bool:
        return bool(self.intro_end or self.credits)

# What Media3 plays with the Fire TV's hardware decoders. Anything else (DTS audio, an
# odd container) is transcoded by Jellyfin to H.264/HEVC with AAC/AC3 in HLS.
FIRE_TV_PROFILE = {
    "Name": "telly Fire TV",
    "MaxStreamingBitrate": 120_000_000,
    "MaxStaticBitrate": 120_000_000,
    "DirectPlayProfiles": [
        {"Type": "Video", "Container": "mp4,m4v,mkv,webm,mov",
         "VideoCodec": "h264,hevc,vp9", "AudioCodec": "aac,ac3,eac3,mp3,opus,flac,vorbis"},
    ],
    "TranscodingProfiles": [
        {"Type": "Video", "Container": "ts", "Protocol": "hls", "Context": "Streaming",
         "VideoCodec": "h264,hevc", "AudioCodec": "aac,ac3,eac3", "MaxAudioChannels": "6",
         "MinSegments": 1, "BreakOnNonKeyFrames": True},
    ],
    "ContainerProfiles": [],
    "CodecProfiles": [],
    "SubtitleProfiles": [
        {"Format": "srt", "Method": "External"},
        {"Format": "subrip", "Method": "Embed"},
        {"Format": "ass", "Method": "Embed"},
        {"Format": "ssa", "Method": "Embed"},
        {"Format": "pgssub", "Method": "Embed"},
    ],
}


class Streams:
    """One signed-in Jellyfin session per room, made when first needed and again if it
    lapses."""

    def __init__(self, url: str, public_url: str, user: str, password: str):
        self.url, self.public_url, self.user, self.password = url, public_url, user, password
        self._sessions: dict[str, Jellyfin] = {}
        self._about: dict[str, dict] = {}  # oldest first
        self._markers: dict[str, tuple[Markers, float]] = {}  # item -> (markers, when asked)
        self._lock = threading.Lock()

    def _session(self, room: str, fresh: bool = False) -> Jellyfin:
        with self._lock:
            jf = self._sessions.get(room)
            if jf is None or fresh:
                jf = Jellyfin(self.url, self.user, self.password, device=room, timeout=15)
                jf.sign_in()
                self._sessions[room] = jf
            return jf

    def _as_homehub(self, call: Callable[[Jellyfin], dict]) -> dict:
        """A call as homehub's session, signing in again if it has lapsed."""
        try:
            return call(self._session("homehub"))
        except JellyfinError as error:
            if error.status != 401:
                raise
            return call(self._session("homehub", fresh=True))

    def fetch(self, path: str, **params: str) -> dict:
        return self._as_homehub(lambda jf: jf.get(path, **params))

    def send(self, path: str, body: dict, **params: str) -> dict:
        return self._as_homehub(lambda jf: jf.post(path, body, **params))

    def remove(self, path: str, **params: str) -> dict:
        return self._as_homehub(lambda jf: jf.delete(path, **params))

    def user_id(self) -> str:
        return self._session("homehub").user_id

    def about(self, item: str) -> dict:
        """An item's description and tagline, from Jellyfin (kept: they rarely change)."""
        with self._lock:
            if item in self._about:
                return self._about[item]
        jf = self._session("homehub")
        try:
            raw = jf.get(f"/Users/{jf.user_id}/Items/{item}")
        except JellyfinError as error:
            if error.status != 401:
                raise
            jf = self._session("homehub", fresh=True)
            raw = jf.get(f"/Users/{jf.user_id}/Items/{item}")
        found = {"overview": raw.get("Overview") or "",
                 "tagline": (raw.get("Taglines") or [""])[0]}
        with self._lock:
            if len(self._about) > ABOUT_KEPT:
                self._about.pop(next(iter(self._about)))
            self._about[item] = found
        return found

    def markers(self, item: str, now: float | None = None) -> Markers:
        """``item``'s intro and end credits, from Jellyfin's media segments (as the Intro
        Skipper plugin finds them). Kept: a day when found, an hour when not, since the
        plugin works through new additions slowly."""
        now = time.time() if now is None else now
        with self._lock:
            kept = self._markers.get(item)
            if kept and now - kept[1] < (MARKERS_FOUND_KEPT if kept[0].found
                                         else MARKERS_NONE_KEPT):
                return kept[0]
        try:
            raw = self.fetch(f"/MediaSegments/{item}", includeSegmentTypes="Intro,Outro")
        except JellyfinError as error:
            if error.status != 404:  # 404: no segments API, or an item it doesn't know
                raise
            raw = {}
        found = _markers(raw.get("Items") or ())
        with self._lock:
            if len(self._markers) > ABOUT_KEPT:
                self._markers.pop(next(iter(self._markers)))
            self._markers[item] = (found, now)
        return found

    def play(self, room: str, item: str, offset_ms: int) -> dict:
        """How ``room``'s TV plays ``item`` from ``offset_ms`` in."""
        try:
            return self._play(self._session(room), item, offset_ms)
        except JellyfinError as error:
            if error.status != 401:
                raise
            return self._play(self._session(room, fresh=True), item, offset_ms)

    def _play(self, jf: Jellyfin, item: str, offset_ms: int) -> dict:
        info = jf.post(
            f"/Items/{item}/PlaybackInfo",
            {"DeviceProfile": FIRE_TV_PROFILE, "StartTimeTicks": offset_ms * TICKS_PER_MS,
             "EnableDirectPlay": True, "EnableDirectStream": True, "EnableTranscoding": True,
             "AutoOpenLiveStream": False, "UserId": jf.user_id},
            UserId=jf.user_id,
        )
        source = info["MediaSources"][0]
        video = next((s for s in source.get("MediaStreams", []) if s.get("Type") == "Video"), {})
        about = {"container": source.get("Container"), "video": video.get("Codec"),
                 "width": video.get("Width"), "height": video.get("Height"),
                 "fps": video.get("RealFrameRate") or video.get("AverageFrameRate"),
                 "play_session": info.get("PlaySessionId")}
        if source.get("SupportsDirectPlay"):
            query = urllib.parse.urlencode({
                "static": "true", "mediaSourceId": source["Id"], "api_key": jf.token,
                "PlaySessionId": info.get("PlaySessionId", ""),
            })
            return {"method": "direct", "url": f"{self.public_url}/Videos/{item}/stream?{query}",
                    "starts_at_ms": 0, "seekable": True, **about}
        if not source.get("TranscodingUrl"):
            raise JellyfinError(f"Jellyfin can't play {item} on a Fire TV")
        return {"method": "transcode", "url": self.public_url + source["TranscodingUrl"],
                "starts_at_ms": offset_ms, "seekable": False, **about}


def _markers(segments) -> Markers:
    def seconds(ticks: int) -> int:
        return int(ticks / (TICKS_PER_MS * 1000))
    intros = [s for s in segments if s.get("Type") == "Intro"]
    outros = [s["StartTicks"] for s in segments if s.get("Type") == "Outro"]
    intro = min(intros, key=lambda s: s["StartTicks"]) if intros else None
    return Markers(intro_start=seconds(intro["StartTicks"]) if intro else 0,
                   intro_end=seconds(intro["EndTicks"]) if intro else 0,
                   credits=seconds(min(outros)) if outros else 0)
