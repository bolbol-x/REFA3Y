# REFA3Y

A streaming server that runs on your PC and plays on every screen in your home.
Open it in any browser on your Wi-Fi, or connect a Jellyfin app on your TV or phone.
REFA3Y hosts no content: you choose the sources.

## Download

Get the latest release: https://github.com/bolbol-x/REFA3Y/releases/latest

- **Windows:** `REFA3Y-setup-<version>.exe` (needs Java 17+)
- **Arch Linux:** `sudo pacman -U refa3y-<version>-1-x86_64.pkg.tar.zst` (needs `java-runtime>=17`)

SHA256 checksums are in `SHA256SUMS.txt` on the release page.

## Use it

1. Start REFA3Y on your PC.
2. On any device on the same Wi-Fi, open **http://refa3y.local:8787**
   (or the IP address shown in the app, e.g. `http://192.168.1.6:8787`).
3. Pick an app on the homescreen:
   - **REFA3Y-Movies & Tv-Shows** - browse, search and play from your sources.
   - **Refa3y-tube** - add YouTube channels and watch or download their videos.

If other devices cannot connect, allow Java through Windows Firewall on your
**Private** network (TCP 8787), and make sure the PC and device share the same Wi-Fi.

## Features

- Apps homescreen with Movies & TV Shows and Refa3y-tube
- Categorized sources: Fast Direct, Third-Party Web Mirrors, Extensions, Stremio Addons
- CloudStream-style JavaScript extensions and repositories, plus experimental Android `.cs3` plugins
- Refa3y-tube: per-channel sidebar, all videos/shorts/playlists/live, download and cache, REFA3Y player
- Jellyfin-compatible server for TV and phone apps, with shared watch history
- Stream proxy and video cache, subtitles, per-device quality limits
- My Library for your own files, collections, watch later, history
- Optional PIN lock, tray app, connect-by-name (`refa3y.local`)

## Build from source

Needs JDK 17+.

```bat
gradlew.bat installDist
build\install\CloudStreamPC\bin\CloudStreamPC.bat
```

Data lives in `%APPDATA%\CloudStreamPC` (override with `CSPC_DATA`).
Port defaults to 8787 (override with `CSPC_PORT`).

## Troubleshooting

- **Page does not load on phone/TV:** same Wi-Fi? Firewall allowed? Try the IP instead of `refa3y.local`.
- **A source fails:** open the Sources menu health dashboard and try another source; sources break and recover often.
- **Video stalls:** pick a lower quality, or download/cache it first in Refa3y-tube.

## Legal

REFA3Y is a player and server for sources you configure. It hosts nothing and
includes no content. You are responsible for what you add and watch.
