# Changelog

Every build that goes to Light gets an entry here, newest first. The number in parentheses is the `versionCode` in `tool/lighttool.toml`, which has to go up by one with each build. Each entry has a matching tag, `pocketcasts-v<version>`.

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
