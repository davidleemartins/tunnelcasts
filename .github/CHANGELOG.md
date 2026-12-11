# Changelog

Every build that goes to Light gets an entry here, newest first. The number in parentheses is the `versionCode` in `tool/lighttool.toml`, which has to go up by one with each build. Each entry has a matching tag, `pocketcasts-v<version>`.

## 0.3.0 (build 4) — 2026-12-10

A redesign. Every screen is rebuilt from new comps, so it reads less like a list of settings and more like something made for this phone. Your library, queue, positions and downloads carry over as they are.

- Home is an index now: Podcasts, In progress, Starred, Downloads and Up Next, each with its count. A mini-player sits along the bottom of most screens, so you can pause without opening the player.
- Each show has its own screen and its own settings: which episodes to show, the order, archived episodes, mark all played, and unsubscribe (two taps for those last two)
- Episodes get a proper screen with PLAY, UP NEXT, PLAYED and STAR, and the show notes with their bold, italics, headings and lists kept. Notes are saved once they've loaded, so they open offline.
- Badges moved from Settings into the Podcasts sort and view menu, next to the list and grid choices
- Up Next has its own screen. Move an episode up, down or to the top, or take it out, and the new order syncs.
- The player has a seek bar you can drag, and the sleep timer is a list you pick from instead of a button you tap through
- Settings are grouped, with a default playback speed for new episodes. Clearing downloads and signing out take a second tap.
- Streaming on mobile data asks first. One yes covers the rest of the session, or pick "don't ask again". Downloading is always up to you and works on any connection.
- While an episode plays, your place goes to Pocket Casts every five minutes and whenever you pause or move to another episode, instead of every 15 seconds. Your other devices can be a few minutes behind while you listen, and the phone's radio gets to rest.
- Show artwork, off by default. Turn it on and covers come in over Wi-Fi only, converted to black and white or gray to suit the screen, with small and large grid views for Podcasts. Shows without a cover get their initials on a pattern. About 6 MB for 115 shows, and Settings can clear it.

Known limits: podcast sorting runs each order its natural way only (newest first, A to Z, most recently added), so a reversed order from 0.2.x is dropped. Marking a big show all played syncs one episode at a time in the background, so the web can take a few minutes to catch up.

## 0.2.1 (build 3) — 2026-12-08

A new name and the small stuff that came up once people started using it. It's called Slowcast now, since "Pocket Casts" was never mine to put on it. Nothing about your account or library changes, and it updates in place like before.

- Mark an episode played or unplayed from its screen. Marking the one that's playing moves on to the next thing in Up Next.
- A sleep timer on the player: 15, 30 or 60 minutes, or the end of the episode. It keeps counting with the screen off.
- CLEAR on Up Next, with a second tap to confirm, so a stray one doesn't empty it
- Swipe in from the left edge to go back. Before, that swipe opened whatever row your thumb started on (thanks for the report).
- Refresh takes a few seconds instead of a minute. It now asks only for new episodes and for what changed since last time, using the same calls the Pocket Casts apps make. The first refresh after updating is still the slow one, once.
- The player shows an episode's length before the audio has loaded, instead of 0:00
- Every request now says it's from Slowcast, with a link to this repo, and there's a "not affiliated" line under sign in and at the bottom of Settings

## 0.2.0 (build 2) — 2026-12-07

The first round of things I kept reaching for and not finding. Mostly ways to make a library of 115 shows less of a wall, borrowed straight from the Pocket Casts app.

- Sort podcasts by name, latest release or date added, either direction. Tap the field or the direction in the PODCASTS header.
- Badges on Home, picked in Settings: a count of unfinished episodes (99+ past that) or a dot when a show's newest episode hasn't been started
- Each show remembers its own episode order (newest, oldest, name either way, longest, shortest) and whether its archived episodes are showing
- Archived episodes are dimmed when they're showing
- AUTO-SHOW PLAYER in Settings. Turn it off and PLAY NOW starts the episode without leaving it.
- Lists keep your place when you back out of a show or an episode
- Refresh pulls every show's played and archived state, so badges and archived episodes are right as soon as you sign in instead of once you've opened each show
- Built on Light SDK 0.4.2. Updating keeps your downloads, positions and anything that hasn't synced yet.

Known limits: a full refresh takes a bit longer than it did (about a minute for 115 shows on the emulator), and none of the new display settings sync to your account. Pocket Casts doesn't sync them either.

## 0.1.0 (build 1) — 2026-10-12

The first version. It does the thing I wanted it for: sign in on the phone and carry on with whatever I was listening to elsewhere.

- Sign in with a Pocket Casts email and password
- Subscribed podcasts and their episodes, cached for offline browsing
- Streaming, plus downloads for offline listening
- Playback that keeps going with the screen off or the tool closed
- Listening position synced both ways
- Up Next synced both ways: play next, play last, remove, move to top
- Archive and star
- Play/pause, 15-second skips, playback speed
- Signing out removes the library, queue, unsynced changes and downloads from the phone

Known limits: no Google or Apple sign-in, no search or subscribing from the phone, and changing Up Next while streaming pauses the audio for a second or two while the player reloads.
