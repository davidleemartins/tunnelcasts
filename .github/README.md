# Tunnelcasts

Status: working on a real Light Phone III. I loaded a config, Test tunnel showed the VPN server's location, and a tunnel show's episode downloaded and came back ad-free. That's one phone so far, so treat it as early.

Tunnelcasts is [Slowcast](https://github.com/jomurgel/light-pocketcasts), jomurgel's Pocket Casts tool for the Light Phone III, plus one thing: episodes from shows you pick download through a WireGuard tunnel to a VPN server you choose. Some podcasts change their ads by location, so this lets you pick where those episodes come from. Everything else stays on your normal connection.

- **Setup:** load a standard WireGuard `.conf` through Tool Manager, then switch "Download through tunnel" on in a show's settings.
- **Fails closed:** if the tunnel can't be used, the download fails and says why. It never falls back to your normal connection, and those shows don't stream.
- **Ad check:** after each tunnel download it compares the file's length with the length the host lists, through the tunnel, and marks the episode "has ads", "ad-free" or "not checked".
- **Light SDK rules:** the tunnel is plain Kotlin in `tool/`, using only libraries the SDK allows. It installs as its own tool (`com.davidleemartins.tunnelcasts`) next to Slowcast.

**Install:** get the APK from [Releases](https://github.com/davidleemartins/tunnelcasts/releases/latest). With developer mode on for your Light account, open Tool Manager, go to Developer, Upload Tools and pick the APK. It's signed with the Light SDK's public development key, not by Light, so read the signing note in [SECURITY.md](../SECURITY.md) first. Light's [sideloading guide](../docs/sideloading/README.md) covers Developer Keys if your phone won't take it.

The config holds your VPN account's private key. Read [SECURITY.md](../SECURITY.md) before you load one, and never post a config, key or log with one in it anywhere public.

Upstream changes come in as pull requests and get read before they merge. Our code lives in its own files, and every call into it from Slowcast's files is marked `Tunnelcasts`, so `grep -rn Tunnelcasts tool/src/main` shows each spot a merge needs to check.

A note on AI: the Tunnelcasts parts were written by Claude (Anthropic) through Claude Code, to my spec and rules, and every change has to pass CI before it merges. Slowcast itself is jomurgel's work.

---

# Slowcast

A podcast tool for the Light Phone, for your Pocket Casts account.

I've used Pocket Casts for years, and the one thing keeping a smartphone in my pocket was the podcast queue on it. LightOS ships a perfectly good Podcast tool — but it doesn't know what I listened to on my laptop this morning, and I didn't want to go back to dragging MP3s around like it's 2006.

So this is a tool for the Light Phone III that signs into your Pocket Casts account and picks up where your other devices left off. It's called Slowcast now (it started out called Pocket Casts, which wasn't my name to use).

<p>
  <img src="screenshots/home.png" alt="Home: Podcasts with 101 new, In progress, Starred, Downloads and Up Next, each with its count, and the episode playing in a bar along the bottom" width="320">
  <img src="screenshots/player.png" alt="The player: a grayscale cover over the episode and show names, a seek bar with the time played and left, skip back, play and skip forward, and speed, sleep and more along the bottom" width="320">
</p>
<p>
  <img src="screenshots/show.png" alt="A show's screen: its cover, name, host and episode counts, then its episodes newest first, each with its date, length and a play button" width="320">
  <img src="screenshots/episode.png" alt="An episode's screen: the cover, date, title and show, PLAY, UP NEXT, PLAYED and STAR buttons, and the start of its show notes" width="320">
</p>
<p>
  <img src="screenshots/grid.png" alt="The podcasts as a small grid of grayscale covers, with a dot on shows whose newest episode hasn't been started" width="320">
  <img src="screenshots/upnext.png" alt="Up Next: the episode playing with its progress, then three numbered episodes to come and the time they add up to" width="320">
</p>

**This is unofficial.** Slowcast isn't made by, endorsed by, or affiliated with Pocket Casts or Automattic, and you need a Pocket Casts account to use it. It talks to the same API their own apps use, which is undocumented and could change or close whenever they like. If that happens, this tool breaks until someone (probably me) fixes it.

## What it does

- Signs in with your Pocket Casts email and password
- Opens on an index of your library: podcasts, what you're partway through, starred, downloads and Up Next
- Shows your subscribed podcasts and their episodes, cached so the lists open without a connection
- Streams episodes, or downloads them for offline listening. Streaming on mobile data asks first.
- Keeps playing with the screen off or after you leave the tool, with a mini-player on most screens
- Syncs listening position both ways — start on the web, finish on the phone
- Syncs Up Next both ways: play next, play last, move up, down or to the top, remove, clear
- Mark played or unplayed, archive and star, all synced with your account
- Show notes with their formatting (bold, italics, headings, lists), saved so they open offline
- Mark a whole show played, or unsubscribe from it
- A seek bar you can drag, 15-second skips (on the lock screen too), playback speed with a default for new episodes
- A sleep timer: 15, 30 or 60 minutes, or the end of the episode
- Swipe in from the left edge to go back
- Refreshes in a few seconds by asking only for what changed, the way the Pocket Casts apps do
- Sorts your podcasts by latest episode, name or date added
- Badges the way the app does them: a count of unfinished episodes, or a dot when the newest one hasn't been started
- Remembers each show's episode order (the same six Pocket Casts offers), which episodes it lists, and whether its archived episodes are showing
- Optional cover art, converted to black and white or gray and fetched over Wi-Fi only, with list, small grid and large grid views

## What it doesn't do (yet)

- **Google or Apple sign-in.** There's no browser on the phone, so only email-and-password accounts work.
- **Search or subscribe.** Add shows from another device and they turn up here on the next refresh.
- **Auto-download.** Downloads are one episode at a time, by hand.
- Per-show speed, skipping intros and outros, chapters, bookmarks, folders, filters, stats, rating.

## What leaves your phone

The tool talks to four hosts, all run by Pocket Casts, plus whichever server hosts the audio for an episode you play or download. Every request says it's from Slowcast, with a link back to this repo.

| Where | What gets sent |
| --- | --- |
| `api.pocketcasts.com` | Your email and password at sign-in. After that an access token, your listening positions, played/archived/starred state, and Up Next changes. |
| `refresh.pocketcasts.com` | The IDs of your podcasts and of the newest episode the tool has for each, to ask what's new. No account details. |
| `cache.pocketcasts.com` | The ID of a podcast, to fetch its whole episode list the first time, or when lots is new. The ID of an episode, for its show notes. No account details. |
| `static.pocketcasts.com` | Only with Show artwork on, and only over Wi-Fi: the ID of a podcast, for its cover. No account details. |
| The podcast's audio host | A plain request for the audio file, same as any podcast app makes. |

That's all of it. No analytics, no crash reporting, no ads, and nothing goes to me.

Your password is used once to sign in and is never stored. The tokens it's traded for sit in the tool's private storage on the phone. Signing out deletes everything the tool knows about your account from the device — library, queue, unsynced changes, downloads.

The only permissions it asks for are network access and network state (so it can tell you you're offline instead of failing mysteriously).

## How the repo is laid out

This is a copy of [lightphone/light-sdk](https://github.com/lightphone/light-sdk) with the tool living in [`tool/`](../tool). Everything outside `tool/` and `.github/` is Light's, untouched. That's how Light's build server wants it: it takes `tool/build.gradle.kts`, `tool/lighttool.toml` and `tool/src/main/`, and compiles them against its own copy of the SDK.

The parts worth reading, under `tool/src/main/kotlin/com/jomurgel/pocketcasts/`:

- `data/api/` — the Pocket Casts HTTP calls and their JSON shapes
- `data/sync/SyncBackend.kt` — the interface the rest of the tool talks to. Pocket Casts is one implementation; a gpodder-style or plain-RSS one could replace it without touching the UI.
- `data/` — library cache, progress and episode-state outboxes, Up Next, downloads, show notes
- `data/artwork/` — fetching covers and converting them for the screen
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
