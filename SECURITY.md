# Security notes for Tunnelcasts

Tunnelcasts is a copy of Slowcast for the Light Phone III. The one new thing it does is download episodes from shows you pick through a WireGuard tunnel to a VPN server. That means the phone holds a WireGuard config, and the config holds a private key. These notes are how I keep track of what that key is, where it lives, what protects it, and what doesn't.

I update this file at the end of every phase of the work. Anything marked **not built yet** or **untested** means exactly that.

Status: **Phase 5, plus a speed pass, a hardening pass and Slowcast 0.3.0 merged in** (the tool can take the config from Tool Manager, encrypt it with a Keystore key, test the tunnel and remove the config again, and shows you switch to "Download through tunnel" download only through it and never stream. After each of their downloads it checks whether ads were added by comparing the file's length with the length the host lists. The tunnel and the routing are tested in CI against a real WireGuard peer, and the config handling on the Android emulator. Nothing has been tested on a Light Phone III yet).

## What needs protecting

A WireGuard `.conf` from a VPN provider has two secrets in it:

- `PrivateKey` in `[Interface]`. This is the key the VPN provider knows the device by. Anyone who has it can connect to the provider as you from anywhere, use the account's bandwidth and locations, and whatever they do comes out of the provider's servers looking like it was you.
- `PresharedKey` in `[Peer]`, if the config has one. On its own it's less useful to someone, but together with the private key it's the whole login, so treat it the same.

The rest of the file (the server's public key, the endpoint hostname and port, the tunnel address, the DNS server) isn't secret, but don't post it in issues, logs or screenshots either, because it says which server and account slot is in use.

My Pocket Casts password and tokens are a separate thing. Slowcast already keeps them in the tool's private storage. Tunnelcasts never sends them, or any Pocket Casts traffic, through the tunnel.

## Where the config lives at each step

| Step | Where it is | What protects it |
| --- | --- | --- |
| On your computer | The WireGuard config file you download from the VPN provider | Your computer's own login and disk encryption. Delete it after uploading. |
| Uploading to the phone | Tool Manager in your computer's browser, over Wi-Fi (or USB if your LightOS build offers it) | Tool Manager signs every request with the key in its URL, and uses HTTPS. See the gaps below about that HTTPS. |
| In the upload folder | `files/shared/tunnel-config` inside the tool, shown in Tool Manager as "Tunnel config". It's the only part of the tool Tool Manager can see. | The tool reads it, checks it, stores it encrypted and deletes the uploaded file. That happens when Tunnelcasts opens, when you open the Tunnel screen or tap "Check for upload" there, when you press "Load config" in Tool Manager, or right away if the tool is already running when the upload lands. If you upload while the tool is closed and don't do any of those, the file waits in the folder until you do. |
| Stored by the tool | `files/tunnel/config.tcc` in the tool's private storage, outside `files/shared` | Encrypted with AES-256-GCM. The key is `tunnelcasts-tunnel-config` in the Android Keystore and can't be read out of the phone. Not in Light's backups. |

Only one config is kept. A new upload replaces the old one.

## What the code does to protect it

All of the tunnel code is in `tool/src/main/kotlin/com/jomurgel/pocketcasts/tunnel/`. It's written from the WireGuard whitepaper, and the crypto itself comes from Bouncy Castle, which is on Light's list of allowed libraries. Built so far:

- **Config errors never show key material.** `WgConfig.kt`, `WgConfigParser.parse`: every error names the line number and the setting, never its value. If a file is rejected after a key was already decoded, the decoded bytes are zeroed before the error goes up. Files over 16 KB are refused without being parsed.
- **The config never prints its keys.** `WgConfig.kt`, `WgConfig.toString` shows the address, DNS and endpoint and says the keys are redacted. Keys are kept as byte arrays, not strings, so they can be zeroed.
- **Keys are wiped when the tunnel closes.** `WgTunnel.kt`, `WgTunnel.close` zeroes the session keys, any handshake in progress, the cookie state and the tunnel's own copy of the config. `WgHandshake.wipe` zeroes the handshake's ephemeral key and chaining key as soon as a handshake finishes. Each session keeps one cipher per direction for its packets (`WgPacketCipher` in `WgCrypto.kt`), and Bouncy Castle keeps a copy of the key inside it, so `WgKeypair.wipe` re-keys both ciphers with zeros when the keys are zeroed. Caveat: the JVM can leave copies of arrays behind when it moves memory around, so this narrows the window rather than guaranteeing nothing is left in RAM.
- **Only the real server's packets get in.** `WgHandshake.consumeResponse` checks the response's MAC and AEAD tag before using anything in it, and a forged response can't spoil the real one. `WgTunnel.onData` drops any packet that doesn't decrypt, is a replay (`WgReplayWindow.accept`), uses keys older than three minutes, or comes from an address outside the config's `AllowedIPs`.
- **Keys are renewed every two minutes.** `WgTunnel.sendWith` and `WgTunnel.onTick` start a new handshake at 120 seconds, and keys older than 180 seconds are refused, as WireGuard requires.
- **Packets inside the tunnel are checked too.** `NetStack.kt`, `NetStack.deliver` drops anything that isn't addressed to the tunnel's own address, is a fragment, or has a bad IP, TCP or UDP checksum, and a TCP packet has to match a connection the tunnel opened (`TcpConnection.onSegment` also checks sequence numbers before it accepts a reset, as RFC 5961 says).
- **Name lookups for tunnelled downloads go through the tunnel.** `TunnelDns.kt`, `TunnelDns.lookup` asks the DNS server from the config, over UDP inside the tunnel. They never use the phone's normal DNS.
- **HTTPS is checked normally.** `Tunnel.kt`, `TunnelSession` gives OkHttp a socket factory (`TunnelSocket.kt`) and the tunnel's DNS, and nothing else. TLS, certificate checks and host name checks are OkHttp's and Android's own, unchanged. CI checks that a download fails with an unknown certificate and with the wrong host name.
- **Redirects stay inside the tunnel.** A redirect is followed by the same OkHttp client, so it uses the same tunnel sockets and DNS. A redirect can't fall back to the normal connection.
- **Stopping a download closes the tunnel.** `Tunnel.withSession`: cancelling the download closes its sockets, the WireGuard session and wipes the keys it held. CI checks that it stops within a moment.
- **The speed work adds no new way in or out.** Selective acknowledgements (SACK, `TcpConnection.sackBlocks`) only change what our ACKs say about which data arrived, and only when the server offers SACK too. The receive window is now always 2 MiB, so up to 2 MiB of a download can sit unread in memory, as it already could on a phone that gave the tunnel a large UDP buffer. The log line at start-up gives the window and the UDP buffer size, nothing else.
- **Nothing in the logs.** The tunnel's log lines are counts, timings and exception class names. No key, packet contents or exception message goes in a log line.

- **The upload is read, checked, encrypted and deleted.** `TunnelConfigStore.kt`, `TunnelConfigStore.importWaiting` reads every file in the upload folder (at most 16 KB each), parses it with `WgConfigParser`, and deletes each file whether it was good or not. If more than one is waiting, the last good one wins. A bad file is rejected with the parser's error, which never contains a value from the file. If the upload can't be deleted, the tool says so on the Tunnel screen. A file that looks like a writer's half-finished temp file (it starts with a dot and ends in `.tmp`) is left alone, so an import that runs while an upload is still landing can't read part of it or delete it from under the writer. "Load config" in Tool Manager reports what happened in its own words, never anything from the file. If the tool had already loaded the upload by itself, the button says the config is already loaded instead of saying the file is missing.
- **The stored copy is encrypted with a Keystore key.** `TunnelConfigStorage.kt`, `AndroidKeystoreConfigKey` makes a 256-bit AES key in the Android Keystore for GCM only, with random IVs enforced by the Keystore. `TunnelConfigStore.importWaiting` (through `seal` and `writeAtomically`) writes `config.tcc` as a fresh IV plus the encrypted config, the upload time and the endpoint host, and authenticates a fixed label with it so a file from somewhere else won't be accepted. The file is written to a temporary name first and then renamed, so a crash can't leave half a config. If the Keystore fails, the config isn't stored any other way: the upload is still deleted and the screen says the Keystore failed.
- **Not in Light's backups.** Light only backs up Tool Manager folders that a tool marks as backed up, and only inside `files/shared`. `TunnelcastsToolManager.kt`, `tunnelcastsToolManagerManifest` marks the "Tunnel config" folder `canBeBackedUp = false`, and the stored config is outside `files/shared`. A tool can't change Android's own backup setting, which belongs to LightOS. Even if Android's backup copied `config.tcc`, it's useless without the Keystore key, which never leaves the phone.
- **The screen shows only what's safe.** `TunnelScreen.kt` shows whether a config is loaded, when it was uploaded and the endpoint host name. `TunnelConfigStore.summary` returns only those two things. Errors are in the tool's own words (for example "The VPN server didn't answer"), or an exception's class name, never an exception's message from the network.
- **Test tunnel.** `TunnelViewModel.testTunnel` decrypts the config, asks ipinfo.io through the tunnel for the country, city and IP, and wipes the decrypted config afterwards.
- **Remove config.** `TunnelConfigStore.remove` deletes `config.tcc`, its temporary file, any waiting upload and the Keystore key. It takes two taps on the Tunnel screen. CI checks that putting the old encrypted file back afterwards doesn't bring the config back, because its key is gone.
- **Nothing in the logs.** The import job's messages say what happened ("Config loaded", "Rejected: …"), never what was in the file.

Per-show downloads (Phase 4):

- **Off by default, per show.** A show's settings (opened from the show's screen) have "Download through tunnel" in their own Tunnel section. `TunnelShows.kt` keeps the setting in the tool's own settings store, and only stores shows that are switched on. The setting isn't secret and the config is never kept there.
- **Fail closed.** `DownloadManager.process` hands every download to `TunnelDownloader.downloadIfTunneled` first. That returns "not mine" only after it has read the show's setting and found it off. For a tunnel show there is no direct route in `TunnelDownloader.kt` at all: if no config is loaded, the stored config can't be opened, the setting can't be read, the tunnel doesn't connect, or the download through it stops, the episode is marked failed and nothing is fetched any other way. CI checks this both in unit tests (with a normal download source that would record any direct request) and against a real WireGuard peer.
- **A clear message.** The reason is saved per episode and shown on the episode's screen, for example "Tunnel download failed: no tunnel config is loaded." Messages are the tool's own wording plus an HTTP status code at most; nothing from the config goes in them.
- **The config is opened only for the download.** Each tunnel download decrypts the config, uses it for that one WireGuard session and wipes it when the download ends, succeeds or not.
- **Pocket Casts never goes through the tunnel.** Sign-in, sync and every other Pocket Casts request use Slowcast's own client, which never touches the tunnel. The tunnel's client sends no Pocket Casts token or cookie, only the same User-Agent the normal downloads send. As a second guard, `TunnelDownloader.checkAddress` refuses to send anything on a Pocket Casts domain through the tunnel, and that episode fails instead.
- **Redirects** from the episode's address are followed inside the tunnel, as before.
- **No streaming for tunnel shows.** Slowcast streams an episode that isn't downloaded. For a tunnel show, Tunnelcasts never does that. Play on such an episode, on its own screen or in an episode list, refuses with "This show downloads through the tunnel, so it plays only after it's downloaded." If one reaches the player another way, such as through Up Next or a queue synced from another device, `PlaybackController` gives the player a stand-in file that can't exist (`playback/TunnelcastsPlayback.kt`) instead of the episode's web address, so the player stops on it and fetches nothing. The player screen says why, and once you download the episode the player switches to the file. If the show's setting can't be read, the episode is treated as a tunnel show and doesn't stream.

The ad check (Phase 5):

- **What it does.** After a tunnel show's episode is saved, `TunnelDownloader.afterDownload` runs `AdCheck.run` (`tunnel/AdCheck.kt`). It takes the Spreaker episode number from the download's final address after redirects, or from the nearest redirect before it if the final one is a CDN address with no number. It asks Spreaker for the episode's listed length, measures the file with Android's `MediaMetadataRetriever`, and marks the episode "has ads" if the file is more than 5 seconds longer, otherwise "ad-free". Episodes that aren't on Spreaker, or whose length can't be read, are marked "not checked" with the reason. The episode's screen shows both lengths and offers "Download again" when it has ads, and the show's episode list marks each tunnel download "has ads" or "ad-free".
- **The length lookup goes through the tunnel.** `AdCheck.spreakerListedDurationThroughTunnel` decrypts the config again, opens a short WireGuard session of its own after the download's session has closed, and makes one HTTPS request through it to `api.spreaker.com/v2/episodes/NUMBER` (`Tunnel.get`), with normal certificate checks and the same User-Agent as other downloads. The config is wiped when the lookup ends, whether it worked or not. If no config can be opened, the lookup isn't made at all and the episode is marked "not checked". The request sends the episode number and nothing else: no config, no key, no Pocket Casts token or cookie. Before the hardening pass this lookup went over the phone's normal connection.
- **The check can't break a download.** It runs after the download is already marked done, and any error in it is dropped, so the episode stays downloaded either way.
- **What's logged.** One line per check, under the tag `Tunnelcasts`: the episode's ID, the two lengths in milliseconds and the result. No address, config or key.
- **What's stored.** The result and the two lengths, per episode, in the same settings store as the per-show setting. A new download of the episode clears it.

The hardening pass:

- **Broken downloads pick up where they stopped.** `Tunnel.fetchResuming` and `Tunnel.transfer`: if a tunnel download breaks after it started (the connection drops, the tunnel goes quiet, the server ends the file early), it waits two seconds, opens a fresh WireGuard session and asks for the rest with an HTTP `Range` request, up to three times. Every attempt goes through the tunnel; there is still no direct route. The rest is only asked for if the server gave the file a strong ETag or a Last-Modified date, and that goes in `If-Range`, so if the file changed in between, the server sends the whole new file and the download starts over. A server that answers with a different part than the one asked for also makes it start over. A download that fails before any of it arrived (the tunnel doesn't connect, say) isn't retried, so failing closed is as quick as before. An HTTP error like a 404, a bad certificate or a wrong host name is never retried, at any point. The finished file has to be exactly the length the server gave, or the download fails. Tunnel downloads now also ask for the file uncompressed (`Accept-Encoding: identity`), so byte counts match the file on the server.
- **One tunnel session at a time.** `Tunnel.gate`: a download, the ad check's lookup and Test tunnel all use the same keys, and two WireGuard sessions with the same keys at once confuse the server about which one is current. So a second download, or the ad check, waits for the one running to finish. Test tunnel doesn't wait: while a download is running it says "A tunnel download is running. Try again when it's finished." (`TunnelBusyException`, `TunnelScreen.kt`).
- **Fuzz tests.** `FuzzTest` throws random and mangled input at everything in the tunnel that reads data from outside: the config parser, the IP and TCP layer (including mangled segments injected in the middle of 4 MiB downloads, where the stack may end the download but never crash), the DNS reader, the handshake (mangled cookie replies and responses), and the small readers for `Content-Range`, ETags, the stored ad check result and Spreaker's answer. Each one may only ever reject the input with its own error, never crash, and a config error never holds key text. They run 2,000 rounds in a local build and 20,000 in CI.
- **The CI actions are pinned.** Every GitHub Action in `.github/workflows/tunnelcasts.yml` is named by the exact commit of the version it uses, not by a tag that its owner could move. Dependabot (`.github/dependabot.yml`) opens a pull request when one of them has a new version, and CI runs on that before it merges. Slowcast's own `pr-check.yml` is left as upstream has it.

The Slowcast 0.3.0 merge:

- **Same rules, new screens.** Slowcast 0.3.0 redesigned its screens, so Tunnelcasts' controls moved with them: the per-show switch to the show's settings, the tunnel notes and "Download again" to the new episode screen, the ad check marks to the show's episode list, the player's note under the new player's times, and the Tunnel screen to Settings, drawn with Slowcast's own rows. Slowcast's new play buttons all go through `PlaybackController.playNow`, so the streaming block covers them without a new hook.
- **The Tunnel screen opens from the sign-in screen too.** Slowcast 0.3.0 opens straight on its sign-in screen when no one is signed in, with no way to Settings. Tunnelcasts adds a "Set up tunnel" row under the sign-in form, so the config can be loaded and tested before signing in. That's also how the emulator test in CI reaches it, since it has no Pocket Casts account.
- **The cancel fix stays.** Slowcast 0.3.0 still cancels downloads without a lock, so a request being queued or a transfer just starting can slip past a cancel. Tunnelcasts keeps its own fix in `DownloadManager` (each cancel starts a new generation, under a lock).
- **Tunnel downloads have a size cap, like Slowcast's.** Slowcast 0.3.0 stops a direct download that runs past its stated size by more than a tenth, or past 2 GiB when it gives no size. `Tunnel.transfer` now does the same for tunnel downloads: it stops one that sends more than the size the server gave, or more than 2 GiB when it gave none (`TunnelTooLargeException`). That's never retried, so a server that never stops can't fill the phone three times over. The episode screen says "the server sent more than the episode's size".
- **No mobile data prompt for a tunnel show.** Slowcast asks before streaming on mobile data when its setting is "ask". A tunnel show's episode that isn't downloaded never streams whatever the answer, so its play buttons skip that prompt (`tunnelWontStream`, one marked line in each of `PlayControl`, `PlayerScreen` and `MiniPlayerModel`). Play on an episode says it plays only after it's downloaded, the player shows the same note, and the mini player opens the player so the note shows there. Other shows still get the prompt. If the per-show setting can't be read, the episode counts as one that won't stream, the same as the streaming block.

## What isn't protected

I'd rather know the gaps than pretend there aren't any.

- **Tool Manager's HTTPS doesn't really protect uploads over Wi-Fi.** The Tool Manager URL is on `*.my.local-ip.co`, and local-ip.co publishes the private key for that certificate on its own homepage ([local-ip.co](https://local-ip.co/), "certificate key" link). So someone on the same Wi-Fi who can put themselves in the middle could read what you upload. Request signing stops them from changing your files without the key in the URL, but it doesn't hide the upload. So only upload on a Wi-Fi network you trust, or over USB.
- **A rooted or compromised phone.** If something gets root on the phone, it can read the tool's storage and, while the tunnel is up, the key in memory. The Keystore makes the stored copy useless off the phone, but not on a compromised one.
- **Debug builds.** A debuggable APK lets anyone with USB access and `adb` read the tool's private files (`run-as`). The stored config is encrypted with a Keystore key that can't be copied out, so the file alone isn't enough, but install a release build, not a debug one, for real use.
- **The VPN provider sees the tunneled traffic.** Everything that goes through the tunnel is visible to the provider once it leaves their server: which audio host the phone is downloading from and how much. For an HTTPS download that's about all they see; for a plain HTTP one they'd see the whole file.
- **The VPN provider answers the tunnel's DNS.** The DNS server in a provider's config is usually the provider's own, so they see the names looked up through the tunnel. That's the same as their seeing the traffic.
- **The endpoint hostname is looked up on the normal connection.** Before the tunnel exists, the phone asks its normal DNS where the VPN server is. The ISP, or whoever runs that DNS, can see that the phone is connecting to that provider.
- **Earlier downloads stay as they were.** Episodes downloaded before you switched a show to the tunnel came over the normal connection. Delete and download them again to get them through the tunnel.
- **The route is decided when a download starts.** Switching a show on or off doesn't change a download that's already running.
- **Spreaker can link the lookup to the download.** Both come from the VPN server's address within a few seconds of each other, so Spreaker can tell that whoever downloaded the episode also asked for its length. It doesn't see your real IP address for either.
- **A resumed download asks for the rest of the file.** The server sees a second request for the same episode, starting at the byte where the first one stopped. Both go through the tunnel.
- **The ad check is only as good as the listed length.** A file can be longer for reasons other than ads, and a host could list a length that already includes ads. Treat "has ads" and "ad-free" as a good guess, not proof.
- **Light's dev signing key is public.** The APK this repo builds by default is signed with the dev key that ships in the Light SDK. Anyone can sign an APK with that key, so allowing it in Tool Manager's Developer Keys lets any APK signed with it install as if Light approved it. Sign real installs with your own key.

## Uploading the config safely

Built, but only tested on the emulator so far.

1. Generate a WireGuard config on the VPN provider's site.
2. Connect the phone by USB if your LightOS has the USB option for Tool Manager, otherwise use a Wi-Fi network you trust. Never public or shared Wi-Fi.
3. Open Tool Manager, go to Tunnelcasts, open "Tunnel config" and upload the `.conf`. Then press "Load config", or just open Tunnelcasts on the phone. If Tunnelcasts is already open on the phone, it loads the file as soon as it lands, and "Load config" will say the config is already loaded.
4. On the phone: Settings, Tunnel (or "Set up tunnel" under the sign-in form, if you aren't signed in yet). It should say "Config loaded" with the upload time and server. In Tool Manager the "Tunnel config" folder should be empty again.
5. Tap "Test tunnel" and check the country.
6. Delete the `.conf` from your computer.

## Removing the config, and what to do if it leaks

- On the phone: Settings, Tunnel, "Remove config", then tap again to confirm. That deletes the stored config, anything waiting in the upload folder and the Keystore key. Uninstalling the tool also removes all of them.
- At the VPN provider: revoke or delete the key pair in the account's WireGuard settings. That's how you cut off a key you think leaked. Then generate a new config with a new key pair and upload that.

## What's been tested

| What | How | Status |
| --- | --- | --- |
| Config parser rejects bad input without echoing keys | Unit tests (`WgConfigTest`) | Passes |
| Crypto primitives match published test vectors (RFC 7693, RFC 8439, RFC 7748, XChaCha20 draft) | Unit tests (`WgCryptoTest`) | Passes |
| The reused packet cipher matches the one-shot one byte for byte, rejects tampering, and no longer has the key once wiped | Unit tests (`WgCryptoTest`) | Passes |
| Encryption and decryption speed for full-size packets | CI (`wireguard` job, `crypto` harness command) | Passed: about 1,901 Mbit/s to encrypt and 1,314 Mbit/s to decrypt (1,844 and 1,307 with a new cipher per packet) |
| Handshake, preshared key, cookie replies, forged responses, replay window | Unit tests (`WgHandshakeTest`) | Passes |
| Handshake and data with a real WireGuard peer, including a run past three minutes for rekeying | CI (`wireguard` job) | Passes (kernel WireGuard peer: 250 of 250 pings over 3 handshakes) |
| TCP over a simulated link with loss, duplication, corruption and reordering; every byte checked | Unit tests (`TcpOverLossyLinkTest`) | Passes |
| SACK: agreed only when the server offers it, a block starts right after a lost segment and never covers it, duplicates come back as D-SACK | Unit tests (`TcpOverLossyLinkTest`, with a test server that reads SACK) | Passes |
| DNS queries and answers, including bad and empty answers | Unit tests (`TunnelDnsTest`) | Passes |
| 50 MiB HTTPS download by host name through a real peer, hash checked | CI (`wireguard` job) | Passed: 52,428,800 bytes in 1.98 s (about 212 Mbit/s), hash matches |
| Same download over a lossy link (netem: 40 ms delay, 1% loss) | CI (`wireguard` job) | Passed: 94.82 s (about 4.4 Mbit/s) |
| Same download over a rough link (netem: 40 ms delay, 15 ms jitter that also reorders packets, 2% loss) | CI (`wireguard` job) | Passed: 196.04 s (about 2.1 Mbit/s) |
| HTTP to HTTPS redirect stays in the tunnel | CI (`wireguard` job) | Passes (1.84 s, hash matches) |
| Cancel in the middle of a download | CI (`wireguard` job) | Passes (stopped 7 ms after the cancel, at about 5 MB) |
| HTTPS refuses an unknown certificate and a wrong host name | CI (`wireguard` job) | Passes (unknown certificate fails with PKIX, wrong host name fails with SSLPeerUnverifiedException) |
| ipinfo.io probe through a real peer | CI (`wireguard` job) | Passes (ipinfo.io answered through the peer) |
| Store: import, rejecting bad files, deleting uploads, wrong key, tampered file, Remove config | Unit tests (`TunnelConfigStoreTest`, with a stand-in key) | Passes |
| Reading the ipinfo.io answer | Unit tests (`TunnelProbeTest`) | Passes |
| Upload is deleted after import and the stored file holds no key | Emulator in CI (real Android Keystore) | Passes (upload gone within seconds; stored file 341 bytes, starts with the TCC1 header, no key in it raw or base64) |
| Tunnel screen shows the config, Test tunnel shows country, city and IP | Emulator in CI | Passes (Config loaded, server host and upload time shown; Test tunnel showed country, city and IP through the throwaway peer) |
| Remove config leaves nothing, and the old file can't be read back | Emulator in CI | Passes (no files left in either folder; the saved encrypted copy put back after removal didn't open) |
| No key in the logs (base64, raw or hex) | Emulator in CI (whole logcat) | Passes (about 140 KB of logcat, no key as base64, raw or hex) |
| Per-show routing: tunnel shows through the tunnel, other shows unchanged, fail closed with a message, Pocket Casts addresses refused, config wiped after use | Unit tests (`TunnelDownloaderTest`, `TunnelDownloadManagerTest`) | Passes |
| Per-show setting is off by default and kept per show | Unit tests (`TunnelShowsTest`, `TunnelcastsControlsTest`) | Passes |
| Routing against a real peer: through the tunnel with the hash checked, no config, a server that doesn't answer, setting off | CI (`wireguard` job, `route` harness command) | Passes (setting on: downloaded through the tunnel in 1.83 s, hash matches; setting off: left to the normal download; no config: failed with the "no tunnel config" message; server that doesn't answer: failed after 20.35 s with the "didn't connect" message; no data written in either failure) |
| Tunnel shows never stream: Play refuses, a queued episode gets the stand-in file and never its web address, the player switches to the download once it lands, other shows still stream, an unreadable setting blocks streaming | Unit tests (`TunnelPlaybackTest`, `TunnelcastsControlsTest`) | Passes |
| Ad check: the 5-second margin, finding the Spreaker episode number in addresses and redirect chains, reading Spreaker's answer, "not checked" reasons, the stored result, and that a broken check leaves the download done | Unit tests (`AdCheckTest`, `TunnelDownloaderTest`, `TunnelDownloadManagerTest`, `TunnelShowsTest`, `TunnelcastsControlsTest`) | Passes |
| The redirect chain the ad check reads, from a real HTTP to HTTPS redirect through the tunnel | CI (`wireguard` job) | Passes (final address first: the HTTPS address, then the HTTP one it was redirected from) |
| The ad check's lookup goes through the tunnel, wipes the config after, and isn't made with no config | Unit tests (`TunnelResumeTest`) | Passes |
| Resume: carries on with a strong ETag or Last-Modified, starts over when the file changed, there's no validator or the server sends the wrong part, a short file counts as broken, gives up after three tries, doesn't retry a 404, a tunnel that never came up, or a certificate or host name problem | Unit tests (`TunnelResumeTest`) | Passes |
| Size cap: a download with no size stops at the cap, one under it finishes, a resume that runs past the file's total stops, neither is retried | Unit tests (`TunnelResumeTest`) | Passes |
| No mobile data prompt for a tunnel show: on mobile data with "ask", a tunnel episode that isn't downloaded skips the prompt, other shows still get it, a downloaded one or an unreadable setting is handled the same as the streaming block | Unit tests (`TunnelPlaybackTest`) | Passes |
| "Load config" after the tool already loaded the upload says it's loaded, with nothing stored it says so, its messages never carry the file, and a writer's half-finished temp file is left alone | Unit tests (`TunnelConfigStoreTest`) | Passes locally (16 store tests); runs in CI |
| A download whose tunnel session is closed at about 20 MB carries on in a new session and matches | CI (`wireguard` job, `resume` harness command) | Passes (broke at 19,680 KiB, carried on from there in a second session, 50 MiB in 2.10 s, hash matches) |
| Test tunnel during a download: turned away, download untouched | Unit tests (`TunnelResumeTest`) and CI (`wireguard` job, `overlap` harness command) | Passes (turned away at once; the download finished in 1.62 s with no resumes and the hash matches). For comparison, CI also runs it without the guard: the second session got its answer, but the download stalled until a new handshake and took 30.36 s instead of about 2. It still finished and matched. |
| Fuzz tests: config parser, IP and TCP layer, TCP mid-download, DNS reader, handshake, small readers | Unit tests (`FuzzTest`, 20,000 rounds in CI) | Passes |
| Spreaker's real answer and redirect chain, and `MediaMetadataRetriever` on LightOS | A real Light Phone III (this project's CI can't reach Spreaker) | Needs the real phone |
| The setting, the failure message, the player's note and the ad check marks on the phone's screens | A real Light Phone III (the emulator in CI has no Pocket Casts account to show episodes) | Needs the real phone |
| Keystore works on LightOS | A real Light Phone III | Needs the real phone |
| Tool Manager upload of the config (Wi-Fi and USB) | A real Light Phone III | Needs the real phone |
| Tunnel shows the right location from the phone | A real Light Phone III | Needs the real phone |

The two lossy rows look slow, and that's mostly the server's side. On a link that drops packets at random, how fast a download goes is set by the sender's congestion control, not by the receiver. The CI test server most likely uses cubic, Linux's usual default, which slows down on every loss (that's a guess; the run doesn't print it). In local runs with cubic as the sender for both builds, a 40 ms, 1% loss link gave 2.9 Mbit/s before and after the speed pass. With a BBR sender on the same link it went from 17.3 to 123.2 Mbit/s, because SACK and the bigger window let it keep sending while holes get filled. Which one a podcast host's server uses isn't something Tunnelcasts can choose.
