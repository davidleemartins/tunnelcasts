# Tunnelcasts release notes

Newest first. The release workflow publishes the section whose heading matches the version in `tool/lighttool.toml`. The build number is the `versionCode`, and it has to go up with every release.

## 0.1.0 (build 5)

The first release. It's Slowcast 0.3.0 with one thing added: episodes from shows you pick download through a WireGuard tunnel to a VPN server you choose. Everything else stays on your normal connection.

I've run this on my own Light Phone III. The config loaded, Test tunnel showed the VPN server's location, and an episode downloaded through the tunnel and came back ad-free. It's one phone so far, so it's still early.

- Upload a standard WireGuard `.conf` to the Tunnel config folder in Tool Manager. Tunnelcasts reads it, keeps it encrypted on the phone and deletes the upload, so the file disappearing from the folder means it worked.
- Switch "Download through tunnel" on in a show's settings. Those episodes only download through the tunnel. If it can't connect, the download fails and tells you why instead of using your normal connection, and those shows don't stream.
- Settings, Tunnel has Test tunnel, which shows the country, city and IP the tunnel comes out at.
- After each tunnel download it compares the file's length with the length the host lists and marks the episode "has ads", "ad-free" or "not checked". It's a good guess, not proof.
- A tunnel download that breaks partway picks up where it stopped.

**Installing:** turn on developer mode for your Light account, then in Tool Manager go to Developer, Upload Tools and pick the APK. It installs as its own tool next to Slowcast. If you already have a Tunnelcasts build from CI, this one installs over it and keeps your config.

**Signing:** this APK is signed with the Light SDK's public development key, not by Light. Anyone can sign an APK with that key, so read the signing note in SECURITY.md before you let it onto your phone. `tunnelcasts-0.1.0.apk.sha256` has the checksum if you want to check the download.

**Known limits:** I've only loaded the config over USB, not Wi-Fi. The location sites Test tunnel asks can turn away lookups from busy VPN servers, and it'll say so in plain words if they do.
