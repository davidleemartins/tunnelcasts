# Tunnelcasts

Tunnelcasts is a copy of [Slowcast](https://github.com/jomurgel/light-pocketcasts), jomurgel's Pocket Casts tool for the Light Phone III, with one thing added: episodes from shows you pick can download through a WireGuard tunnel to a VPN server you choose. Everything below this section is Slowcast's own README, kept as it is.

Why: certain podcasts have different ads depending on location. With Tunnelcasts you choose where those episodes come from. Everything else, including Pocket Casts sync, other shows and the rest of the phone, stays on your normal connection.

It works with any VPN provider that gives you a standard WireGuard `.conf` file. The tunnel is written in Kotlin inside `tool/`, using only libraries Light's SDK allows, so it builds under the same rules as any other Light tool. It installs as its own tool (`com.davidleemartins.tunnelcasts`), next to Slowcast rather than replacing it.

How it works: load your `.conf` once through Tool Manager, then open a show and switch "Download through tunnel" on. That show's downloads go through the tunnel and nowhere else. If the tunnel can't be used, the download fails and the episode says why; it never falls back to your normal connection. Those shows don't stream either: an episode plays once it's downloaded.

After a tunnel download, Tunnelcasts makes a rough check for added ads. For episodes from a podcast host it knows how to ask, it compares the downloaded file's length with the length the host lists for the episode. A file more than 5 seconds longer usually means ads were added, so the episode is marked "has ads" and you can download it again. Otherwise it's marked "ad-free". Episodes from other hosts are marked "not checked". The length lookup goes to the host over your normal connection, not the tunnel, and SECURITY.md explains what that means.

Status: in progress, and not ready for everyday use yet. The tunnel and the per-show routing work in CI against a real WireGuard server, and loading, testing and removing the config works on the Android emulator in CI. Nothing has been tested on a real Light Phone III yet. I'll add install steps once there's a build worth installing.

The WireGuard config holds the private key for your VPN account, so how it gets onto the phone and how it's stored matters. [SECURITY.md](../SECURITY.md) covers all of that, including what isn't protected. Please read it before you load a config.

Upstream Slowcast changes come in as pull requests in this repo and are read before they merge. To keep those merges simple, the Tunnelcasts code lives in its own files (`tunnel/`, `TunnelcastsGraph.kt`, `TunnelcastsJobs.kt`, `TunnelcastsToolManager.kt`, `data/TunnelShows.kt`, `ui/TunnelScreen.kt`, `ui/TunnelcastsControls.kt`, `playback/TunnelcastsPlayback.kt`), and Slowcast's own files only call into it. Each of those calls is marked with a `Tunnelcasts` comment, so `grep -rn Tunnelcasts tool/src/main` lists every place a merge needs a look. The other changes to Slowcast's files are the tool's id and name, the two libraries in `tool/build.gradle.kts`, and a fix to cancelling downloads in `DownloadManager.kt`.

Never post a config, a key or a log that contains one anywhere public.

A note on AI: the Tunnelcasts parts of this repo (the WireGuard tunnel, the Tunnel screen, the CI and these docs) were written by Claude, Anthropic's AI model, through Claude Code. I wrote the spec, made the decisions and set the rules it had to follow, and every change has to pass the tests in CI before it merges. Slowcast itself is jomurgel's work. If you'd rather not run AI-written code, it's better to know that up front.

---

# Slowcast

A podcast tool for the Light Phone, for your Pocket Casts account.

I've used Pocket Casts for years, and the one thing keeping a smartphone in my pocket was the podcast queue on it. LightOS ships a perfectly good Podcast tool — but it doesn't know what I listened to on my laptop this morning, and I didn't want to go back to dragging MP3s around like it's 2006.

So this is a tool for the Light Phone III that signs into your Pocket Casts account and picks up where your other devices left off. It's called Slowcast now (it started out called Pocket Casts, which wasn't my name to use).

<p>
  <img src="screenshots/library.png" alt="The library screen listing subscribed podcasts by name, with a dot on shows whose newest episode hasn't been started" width="320">
  <img src="screenshots/player.png" alt="The Now Playing screen streaming an episode, with Up Next, the sleep timer and playback speed" width="320">
</p>
<p>
  <img src="screenshots/episodes.png" alt="A show's episode list sorted by name, with its archived episodes hidden" width="320">
  <img src="screenshots/episode.png" alt="An episode's actions: play now, play next, play last, mark played, archive, star and download" width="320">
</p>

**This is unofficial.** Slowcast isn't made by, endorsed by, or affiliated with Pocket Casts or Automattic, and you need a Pocket Casts account to use it. It talks to the same API their own apps use, which is undocumented and could change or close whenever they like. If that happens, this tool breaks until someone (probably me) fixes it.

## What it does

- Signs in with your Pocket Casts email and password
- Shows your subscribed podcasts and their episodes, cached so the list opens without a connection
- Streams episodes, or downloads them for offline listening
- Keeps playing with the screen off or after you leave the tool
- Syncs listening position both ways — start on the web, finish on the phone
- Syncs Up Next both ways: play next, play last, remove, move to top, clear
- Mark played or unplayed, archive and star, all synced with your account
- Play/pause, 15-second skips (on the lock screen too), playback speed
- A sleep timer: 15, 30 or 60 minutes, or the end of the episode
- Swipe in from the left edge to go back
- Refreshes in a few seconds by asking only for what changed, the way the Pocket Casts apps do
- Sorts your podcasts by name, latest release or date added, either direction
- Badges the way the app does them: a count of unfinished episodes, or a dot when the newest one hasn't been started
- Remembers each show's episode order (the same six Pocket Casts offers) and whether its archived episodes are showing
- Optionally stays on the episode when you hit play instead of jumping to the player

## What it doesn't do (yet)

- **Google or Apple sign-in.** There's no browser on the phone, so only email-and-password accounts work.
- **Search or subscribe.** Add shows from another device and they turn up here on the next refresh.
- **Auto-download.** Downloads are one episode at a time, by hand.
- Show notes, chapters, bookmarks, folders, filters, stats, rating.

## What leaves your phone

The tool talks to three hosts, all run by Pocket Casts, plus whichever server hosts the audio for an episode you play or download. Every request says it's from Slowcast, with a link back to this repo.

| Where | What gets sent |
| --- | --- |
| `api.pocketcasts.com` | Your email and password at sign-in. After that an access token, your listening positions, played/archived/starred state, and Up Next changes. |
| `refresh.pocketcasts.com` | The IDs of your podcasts and of the newest episode the tool has for each, to ask what's new. No account details. |
| `cache.pocketcasts.com` | The ID of a podcast, to fetch its whole episode list the first time, or when lots is new. No account details. |
| The podcast's audio host | A plain request for the audio file, same as any podcast app makes. |

That's all of it. No analytics, no crash reporting, no ads, and nothing goes to me.

Your password is used once to sign in and is never stored. The tokens it's traded for sit in the tool's private storage on the phone. Signing out deletes everything the tool knows about your account from the device — library, queue, unsynced changes, downloads.

The only permissions it asks for are network access and network state (so it can tell you you're offline instead of failing mysteriously).

## How the repo is laid out

This is a copy of [lightphone/light-sdk](https://github.com/lightphone/light-sdk) with the tool living in [`tool/`](../tool). Everything outside `tool/` and `.github/` is Light's, untouched. That's how Light's build server wants it: it takes `tool/build.gradle.kts`, `tool/lighttool.toml` and `tool/src/main/`, and compiles them against its own copy of the SDK.

The parts worth reading, under `tool/src/main/kotlin/com/jomurgel/pocketcasts/`:

- `data/api/` — the Pocket Casts HTTP calls and their JSON shapes
- `data/sync/SyncBackend.kt` — the interface the rest of the tool talks to. Pocket Casts is one implementation; a gpodder-style or plain-RSS one could replace it without touching the UI.
- `data/` — library cache, progress and episode-state outboxes, Up Next, downloads
- `playback/` — the one player the tool owns, and the logic keeping it in step with Up Next
- `ui/` — screens, built with Light's UI library

## Building it

You need Android Studio (or a JDK 17+ and the Android SDK). Light's own [README](../README.md) and [docs](../docs) cover the environment and the LightOS emulator in detail.

```bash
./gradlew :tool:testDebugUnitTest   # unit tests
./gradlew :tool:assembleDebug       # debug APK
```

To run it on the LightOS emulator, swap the `serverPackage` line in `tool/lighttool.toml` for the commented one above it, then:

```bash
./gradlew :tool:installDebug -DlightSdk.allowAltServerPackage=true
```

Don't commit that swap. Light's build server only accepts `com.lightos`.

## Status

It works against my own account on the LightOS emulator. It has not yet run on a real Light Phone III or Light Flip (waiting on an order) — I'll update this the day it does.

Bugs and pull requests are welcome. If something here misbehaves with your account, an issue with the steps is the most useful thing you can send me. Please don't paste tokens or passwords into it.

## License

MIT, same as the SDK it's built on. See [LICENSE](../LICENSE).
