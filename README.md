# telly

A home's own TV channels, made from its Jellyfin library. A small server decides what's on every
channel, ahead of time and for the whole house; a native Fire TV app tunes in, so every room sees
the same programme at the same second, like broadcast TV.

| Watching | The guide |
|---|---|
| ![A film playing, with the banner up: what's on, Up next and the actions](docs/watching.png) | ![The guide: channels, what's on and a live preview](docs/guide.png) |
| **The Library** | **A film's page** |
| ![The Library's films](docs/library.png) | ![A film's page: details, cast and more like it](docs/title.png) |

The pictures use made-up data: invented films and shows, with drawn art.

**This is for reading, not installing.** It is a published copy of part of a private project, and
it depends on one house's setup. See [Caveats](#caveats).

## What it does

- **Channels are rules, never lists**: a channel takes films or series by genre, network, decade,
  rating, show or "added in the last 30 days", so whatever joins the library joins the channels it
  fits within hours.
- **Packages** make whole runs of channels at once (one per genre, network or show), and keep each
  channel's number when it comes and goes.
- **A real guide**: grid, list and row views, a live preview, Up next, Earlier, Start over, Skip,
  Live and Last channel, all from the remote's few keys.
- **On demand too**: a Library, Search, Favourites and Continue, resumed where each room left off.
- **Live channels** (HLS) and free streaming channels beside the house's own.
- **Subtitles and audio tracks** kept by language, a sleep timer that puts the TV to sleep, and
  calm breaks between programmes.
- **One admin page** for channels, packages and rooms, and a command line for the same.

## How it is made

- **The server is Python's standard library only**: `http.server`, JSON Lines schedules, no
  database. It reads Jellyfin and nothing else; when metadata is wrong it is fixed in Jellyfin,
  where every app sees the fix.
- **What's on is a pure function of channel and wall-clock time.** Schedules are written at least
  48 hours ahead and never reshuffled under a programme that's playing. Shuffles are seeded by
  channel and day, so rebuilding after a crash gives the same day back.
- **One clock**: every answer carries the server's time, and the app plays to that, so a TV whose
  clock is wrong still shows the right second.
- **The app is native Kotlin with Media3 (ExoPlayer)**, no WebView, built to stay smooth on a TV
  stick. It updates itself from the server, and trusts the house's own CA for that host only.

```sh
uv run pytest -q                 # the server
uv run ruff check src tests
cd tv && ./gradlew :telly:testReleaseUnitTest    # the guide's movement rules
```

The app's build reads `tv/local.properties`: `sdk.dir`, `telly.key` and optionally `telly.url`.
Replace `tv/telly/src/main/res/raw/homehub_ca.crt`, a stand-in, with your own CA's certificate.

## Caveats

- It expects **Jellyfin** for the media and streams, a **private certificate authority**, and
  **Fire TV** (Fire OS 7) sideloading over adb.
- The specification, the deploy script and the house's own channel settings are left out.

Names, addresses and hosts are replaced with made-up ones.

## How it was built

Designed and directed by me, with the code written with
[Claude Code](https://claude.com/claude-code). It has run a real house since December 2026.

## Licence

[MIT](LICENSE).
