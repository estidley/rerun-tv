# Plex and Jellyfin in one Rerun app

Status: initial feasibility review; Android implementation now exists on `feat/jellyfin-compatibility`. See the [2026-10-30 integration and validation notes](../plans/2026-10-30-jellyfin.md) for the current behavior and outstanding live-server checks.
Reviewed 2026-10-28. Source baseline: `review` at `2f744fb`; investigation branch:
`feat/jellyfin-provider`. The baseline includes main through merged PR #14 plus
the review-branch fixes and the Samsung/Tizen port.

## Recommendation

Support Plex and Jellyfin as two media providers in the same Rerun application.
Keep the channel artwork, guide, scheduler, channel editor, and television-style
playback experience shared. A development branch is useful while building this;
a permanent Jellyfin fork or second Android APK is unnecessary.

The existing Android app can support this, but adding two login buttons alone
would leave playback and library import tied to Plex. Extract those service
dependencies behind a small provider interface, then add Jellyfin.

## Proposed setup and return visits

1. Show the Rerun splash, then a service picker: **Plex** / **Jellyfin**.
2. Plex opens the existing link-code and server-selection flow.
3. Jellyfin discovers servers on the local network and offers a manual server
   address. Connect to a server before requesting authentication.
4. Offer Quick Connect when enabled: show the code and authorize it from an
   already signed-in Jellyfin browser/app. Offer username/password as a fallback.
   An ordinary user's login is sufficient; do not ask for a server administrator
   API key. Retain the resulting token securely, not the entered password.
5. Select regular libraries and an optional separate commercials library, import
   metadata, build the guide, and start watching.

Recommended behavior: remember the service and skip the picker on normal return
visits, preserving Rerun's instant-on behavior. Add **Media service** in Settings
to change it. Existing signed-in installations migrate to Plex automatically.
Showing the picker on every launch is possible but adds a remote-control step
every time; this is a product choice, not a technical requirement.

The owner clarified on 2026-10-30: use one active service/server/user at a
time, signing out before selecting the other. Sign-out clears that connection's
local catalog, lineup, schedules and credentials while retaining display settings.
Independent saved profiles are not part of this implementation. Combining
Plex and Jellyfin media in a single channel is additional work involving duplicate
titles, unavailable sources, permissions and cross-server playback; the proposed
picker does not require that feature.

## What carries over, and what needs adaptation

| Rerun feature | Assessment |
| --- | --- |
| Guide, 90s artwork, CRT effects, channel numbers, remote controls | Reusable. These are Rerun features. |
| Schedule, shuffle, episode sequencing, start-over, wall-clock tuning | Reusable after importing normalized items. Playback must correctly translate the scheduled offset into Jellyfin streaming/seek parameters. |
| Movies, episodes and music | Jellyfin exposes these through user-scoped library/item APIs. Import needs pagination, duration conversion, episode/show inheritance and playable-source filtering. |
| Toonuki / anime | Preserve the Anime-genre rule. Jellyfin library metadata must actually contain Anime; do not broaden it to all animation. |
| Network channels and shared TMDB snapshot | Reuse the bundled snapshot using movie or series TMDB IDs. Episodes must inherit the series ID, not their own episode TMDB ID. Studios are not reliable broadcast networks. Missing IDs/tags can produce different channel membership. |
| Marvel/DC and Marvelous Timeline | Reuse the curated matching and universe order. Map Jellyfin tags and collection membership deliberately; Plex labels are not automatically transferred. Keep series/season identity consistent. |
| Commercials and Buy Me Maybe | Feasible using a separate Jellyfin video library. Replace the current Plex-path requirement for ad clips; retain the distinct ad catalog and program deadlines. |
| Audio languages and subtitles | Supported by Jellyfin metadata/playback APIs, but needs new track selection, external subtitle URLs and burn-in handling. Device-incompatible subtitles may force video transcoding. |
| HDR / SDR conversion | Feasible, device and server dependent. A Fire TV capability profile must drive negotiation. Jellyfin documents HDR-to-SDR tone mapping for transcoding; native HDR requires a compatible playback path. Test Dolby Vision separately. |
| Normalize loudness | The existing switch calls Plex-specific behavior. It cannot simply be reused for Jellyfin. Initially show it as unsupported for Jellyfin unless a separate, verified equivalent is implemented. Music normalization metadata alone does not establish equivalent movie/ad normalization. |
| Keep watch history untouched | Must explicitly preserve this invariant. Jellyfin's standard start/progress/stop reports update play counts, resume positions and watched state. Streaming-session cleanup must be tested independently of history reports. |
| Plex account discovery and relay fallback | Service-specific. Jellyfin setup needs a reachable server address or LAN discovery; do not present a Plex account/relay flow as available for Jellyfin. Remote access depends on the server's network setup. |
| Samsung/Tizen | The latest repository contains a separate JavaScript implementation, with older feature coverage documented in README. An Android Kotlin adapter will not automatically add Jellyfin to it. Plan an explicit second implementation and device validation. |

## Red-team findings

### 1. Switching services can corrupt the wrong local lineup

The current app has one global server connection and stores item keys without a
provider/account namespace. Settings, selected libraries, channel rules, shuffle
state, saved entries, ads and metadata/image caches must all be scoped to the
active profile. Switching only the API client would leave stale Plex item keys in
Jellyfin playback and could reveal an old user's cached catalog.

Use a stable profile identity comprising provider, server identity and user
identity. Cancel and join imports/tunes before switching; reject late results
from the old profile. Preserve existing Plex data with an explicit migration,
and test switching away and back without losing custom channels or sign-in.

### 2. A playable URL is not enough for linear TV

Jellyfin media may have multiple sources or versions. Negotiate a usable source
using device capabilities, user permissions and selected audio/subtitle tracks.
Do not pass a server-local filesystem Path to the TV. Convert API ticks to
milliseconds correctly (10,000 ticks per millisecond), and distinguish player
seeking into a full file from a server-offset transcode to avoid double seeking.

Channel changes must cancel the old request and release its transcode without
stopping the new one. Buffering and slow transcode startup must still honor the
next program's scheduled start. Test repeated rapid channel changes, server
disconnects and app backgrounding; a successfully fetched movie is insufficient.

### 3. Ordinary playback reporting violates Rerun's history promise

The inspected Jellyfin v12.4 SessionManager increments play counts at playback
start and saves user data during progress and stop handling. Do not copy normal
client reporting without reviewing these side effects. Verify play count,
watched flag, last-played time and resume position before/after direct play,
transcoding, seeking, stopping and switching channels. Also verify server jobs
are cleaned up. Missing dashboard progress/remote-session features may be a
tradeoff; do not promise them or invisible server activity.

### 4. Metadata errors can silently empty or misroute channels

Explicitly request provider IDs, genres, tags, studios and series relationships.
Load collection membership separately where needed. Some metadata describes
missing/virtual items rather than playable files; exclude those. Respect user
library permissions and keep server data read-only. Reuse the same content
minimums and avoid studio-owner guesses for comic channels. Treat an interrupted
scan as a failure, not an empty catalog that overwrites the saved lineup.

### 5. Authentication and networking cannot reuse Plex trust rules

Jellyfin user tokens belong only to their selected server/profile. Confine auth
headers across redirects and include image, subtitle, HLS playlist and segment
requests. Do not attach Plex credentials to Jellyfin or put real tokens in logs,
URLs or persisted playlists. Preserve reverse-proxy base paths such as
`/jellyfin`; handle local HTTP and remote HTTPS explicitly without globally
disabling certificate validation. Quick Connect may be disabled or expire, and
LAN discovery may fail across VPNs/VLANs: manual URL and password login are
necessary fallbacks.

### 6. SDK/server version mismatch can break otherwise valid installs

The current official Kotlin SDK release checked was v1.9.4. Its release notes
declare minimum server API 12.0.0 and recommended 12.4.0. Do not silently require
an upgrade by selecting the latest SDK. Establish the intended server-version
range first, then pin a compatible SDK or use a small supported REST subset with
version/capability detection. The online Dokka pages identify themselves as
latest-SNAPSHOT; released schemas and integration tests must govern implementation.

## Proposed code boundaries

```text
Rerun setup -> saved active provider/server/user profile
                         |
                MediaProvider interface
                   /             \
             PlexProvider     JellyfinProvider
                   \             /
                 normalized catalog + playback plan
                         |
             shared channels / schedule / guide
                         |
                 existing Media3 player
```

- Separate provider login, library enumeration/import, item metadata/artwork and
  playback negotiation/cleanup. Return capabilities so unsupported controls can
  be disabled with accurate explanations.
- `RerunApp` currently constructs Plex singletons directly. `LibrarySync` uses
  Plex library URLs and parsers. `TunerEngine` builds Plex metadata/transcode
  requests. These need provider boundaries, not UI-level service conditionals.
- `MediaItem` is already useful to the scheduler, but `partKey`, playback plan
  types and ad validation are Plex-shaped. Introduce an opaque media reference
  and provider-owned source resolution rather than fabricating Plex-style paths.
- `Settings`, `Db.kt`, `ScheduleRepo`, artwork fetching, and metadata caching need
  profile ownership. Preserve existing Room migrations and encrypted credentials.
- Keep the existing scheduling-v2 roadmap separate from introducing a provider;
  both can build on the same normalized catalog.

## Implementation order and acceptance

1. Extract the Plex provider boundary and profile ownership with no Plex behavior
   change. Test an upgrade from an existing signed-in install and source switching.
2. Add the post-splash chooser and Jellyfin discovery/manual URL, Quick Connect
   and password fallback. Test cancellation, expired codes and revoked tokens.
3. Import Jellyfin movies/episodes/music and an optional ad library. Exercise
   pagination, missing metadata, absent files, restricted users, failed scans,
   collection mapping, Toonuki and Marvel/DC fixtures.
4. Integrate playback: direct play, audio-only conversion, HLS, text/image
   subtitles, audio language selection, HDR/SDR, exact scheduled offsets, ad
   boundaries, start-over and transcode cleanup. Verify no watch-history changes
   against a real test server/account and Fire TV before calling parity complete.
5. Run Plex regression tests alongside Jellyfin tests. Add explicit Samsung/Tizen
   support as a separate implementation step, with its own transport and device
   checks, while keeping the same setup and feature contracts.

First live proof: one movie, one episode, one music track and one ad clip on a
test Jellyfin server, including a forced transcode and an unchanged-watch-history
comparison. No Jellyfin server has been connected in this investigation.

## Checkout readiness

- Fetched all configured remote branches and tags; fast-forwarded `review` and
  created `feat/jellyfin-provider` at its latest commit `2f744fb`.
- No local tracked changes or stashes were present in this checkout.
- Restored the machine-specific SDK path in ignored `local.properties`.
- Passed `:core:test`, `:app:testDebugUnitTest` (382 tests total, zero failures or
  errors), `:tmdb:assemble`, `:app:assembleDebug`, and `:app:lintDebug`.
- Tizen JavaScript syntax and widget XML parsing passed; no Tizen runtime/device
  validation was performed. No Jellyfin dependency was added or deployed.

## Primary sources

- [Official Kotlin SDK setup and discovery](https://kotlin-sdk.jellyfin.org/guide/getting-started.html)
- [Authentication and Quick Connect API guide](https://kotlin-sdk.jellyfin.org/guide/authentication.html)
- [Quick Connect user flow](https://jellyfin.org/docs/general/server/quick-connect/)
- [SDK v1.9.4 compatibility](https://github.com/jellyfin/jellyfin-sdk-kotlin/releases/tag/v1.9.4)
- [Jellyfin networking](https://jellyfin.org/docs/general/networking/index.html)
- [Transcoding and HDR](https://jellyfin.org/docs/general/post-install/transcoding/)
- [Codec and subtitle support](https://jellyfin.org/docs/general/clients/codec-support/)
- [Item DTO fields](https://kotlin-sdk.jellyfin.org/dokka/jellyfin-model/org.jellyfin.sdk.model.api/-base-item-dto/index.html)
- [Playback negotiation fields](https://kotlin-sdk.jellyfin.org/dokka/jellyfin-model/org.jellyfin.sdk.model.api/-playback-info-dto/index.html)
- [Released v12.4 library enumeration](https://github.com/jellyfin/jellyfin/blob/v12.4/Jellyfin.Api/Controllers/ItemsController.cs)
- [Released v12.4 user views](https://github.com/jellyfin/jellyfin/blob/v12.4/Jellyfin.Api/Controllers/UserViewsController.cs)
- [Released v12.4 watch-state side effects](https://github.com/jellyfin/jellyfin/blob/v12.4/Emby.Server.Implementations/Session/SessionManager.cs)
