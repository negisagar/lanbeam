# LANBeam

Zero-copy local Wi-Fi single-file video pull-streamer connecting **Android Phone**, **macOS**, and **Android TV**.

No cloud, no account, no screen casting, and no whole-folder library exposure — only the single video (and optional `.srt` / `.ass` / `.vtt` subtitle) you pick is exposed over an ephemeral token-scoped HTTP/1.1 byte-range (`206 Partial Content`) endpoint while you continue using or lock your phone or Mac freely.

![LANBeam TV Player Chooser](docs/LANBeam-TV-Chooser.png)

## Components

- **[`core/`](core/)** — Ephemeral token-scoped `SingleFileHttpServer` (`HEAD`, `GET`, `206` byte ranges, `403`/`416` enforcement, concurrent multi-stream serving) and dual-mode `LanDiscovery` (UDP broadcast + probe port `48721` + `_lanbeam._tcp.` mDNS/NSD).
- **[`phone/`](phone/)** — Android sender (`io.github.lostininaka.lanbeam.phone`): vertical 16:9 thumbnail list, resolution/format tags (`4K`, `1080p`, `720p`, `MKV`, `MP4`), clickable folder chips, search, automatic sidecar subtitle detection, `ACTION_SEND` share sheet integration, and foreground `BeamService`.
- **[`tv/`](tv/)** — Android TV receiver (`io.github.lostininaka.lanbeam.tv`): live LAN stream listener with D-pad sound cues and external player handoff (**Choose TV player** dialog by default, or quick-toggle preference for **Next Player**, **Just Player**, **NOVA**, **VLC**, etc.).
- **[`mac/`](mac/)** — Native Swift macOS menu-bar sender (`LANBeam.app`) supporting Finder **Open With -> LANBeam**, drag-free file/subtitle picking, and `--share` / `--sub` CLI flags.

## Download Prebuilt Releases

Download `LANBeam-Phone.apk`, `LANBeam-TV.apk`, `LANBeam-macOS.zip`, and `SHA256SUMS` from the [GitHub Releases](../../releases) page.

## Quick Usage

1. **Android Phone -> Android TV:** Open **LANBeam** on TV and Phone on the same Wi-Fi network, tap a video row (matching `.srt`/`.ass`/`.vtt` subtitles auto-attach), tap **Share with TV**, and pick your TV player (recommended: **Next Player** or **Just Player**).
2. **macOS -> Android TV:** Open `LANBeam.app` -> click the menu-bar icon -> **Share Video File...**, or launch directly from Terminal:
   ```zsh
   ./LANBeam.app/Contents/MacOS/LANBeam --share "/path/to/video.mp4" --sub "/path/to/subtitles.srt"
   ```

## Build & Test From Source

```zsh
# Android unit tests (HTTP range server, concurrency/disconnect resilience, metadata, ShareItem) + Release APKs
gradle :phone:testReleaseUnitTest :phone:assembleRelease :tv:assembleRelease

# macOS app
./mac/build_mac.sh
```

## Protocol & Security Model

- **Discovery:** UDP broadcast & active probe packets on port `48721` plus mDNS/NSD (`_lanbeam._tcp.`) carrying `LANBEAM1` JSON beacons.
- **Access Control:** Every share session generates a fresh 24-hex-character URL token (`/v/<token>/<file>` and `/s/<token>/<sub>`). Requests with a wrong token receive `403 Forbidden`; out-of-bounds byte ranges receive `416 Range Not Satisfiable`.
- **License:** MIT (`LICENSE`).
