# Home KTV

[中文](README.md) | **English**

> Current baseline: `v1.0.83`. A LAN karaoke system for trusted home networks — do not expose it directly to the public internet.

| Home | MV Playback |
| --- | --- |
| ![Home](docs/images/main-screen.png) | ![MV Playback](docs/images/mv-playback.png) |

One **Spring Boot + PostgreSQL + FFmpeg/FFprobe + WebSocket** server powers two clients:
- **Web H5 (`Vue 3`):** Acts as a TV remote console when a TV is online, or as a standalone web KTV player when no TV is connected, plus the admin dashboard.
- **Android TV (`Media3/ExoPlayer`):** Landscape-locked big-screen KTV client replicating IKTV 50.0.4 (Android 8.0 / API 26+).

---

## Key Capabilities

- **Zero-Disk-Cache Streaming & Fast Seek:** Mainstream formats (including compatible single-track MKVs) use HTTP Range streaming; legacy formats (e.g., RM/RMVB) or decode fallbacks transcode in-memory via FFmpeg `pipe:1` into H.264/AAC fMP4 with Intel N5105 VAAPI CQP hardware encoding (automatic CPU fallback), `?start={seconds}` AV-synced seeking, and forced child-process teardown on skip/disconnect.
- **200k-Song Search & HDD Spindown:** Top-N hot-path indexes, zero-duplicate-serialization `WsBroadcaster`, and on-demand probing (`SongProbeService`). Startup/scheduled full-tree scans default to off (`KTV_SCAN_ON_STARTUP=false`, `KTV_SCAN_SCHEDULE_MINUTES=0`) so NAS drives stay spun down.
- **Audio Fidelity & Dual-Mode Playback:** Preserves all tracks in dual-track KTV files and enforces `-ac 2` on dual-channel files; supports seamless original/vocal switching, pitch shift, Web Audio channel separation, 16:9 PiP preview, sound effects, favorites/charts/playlists, and real-time multi-user queue sync.
- **Dual-Line Karaoke Lyrics & Lightweight Alignment:** On-demand per-song word-by-word lyric scraping (Kugou/Netease/QQ) writes strictly to `/data/lyrics/` (never touches read-only NAS media or legacy hardcoded-subtitle libraries). Built-in **`0.86 MB` pure-NumPy `FSMN-VAD`** aligner (`ffmpeg ... pipe:1`, zero disk cache) with one-click alignment, ±0.1s/±0.5s nudge, tap sync, and `[offset:±ms]` support across all clients.
- **Artist Avatars & Face-Centered Cropping:** Read-only `/avatar-library` backfill plus merged 5-provider scraping (`NETEASE/QQ/KUGOU/KUWO/ITUNES`), `4 GB` default cache limit with pre-flight cap guard, and OpenCV YuNet face-centered square cropping / lossless recrop.
- **Android TV Experience:** 10-tile Bento home, 3-column 3×5 song browser, 5-mode D-pad soft keyboard, persistent 11-control dock, MediaCodec hardware decoding, QR ordering, and burn-in-safe standby rotation.
- **Layered Images & Safe Upgrades:** Separates the stable runtime base image (`ktv-home-base`) and immutable ML/dependency layers from `app.jar`, blocks destructive Flyway SQL, and automatically reuses previously signed 32/64-bit TV APKs when `android-tv/` is unchanged.

---

## Architecture & Endpoints

```text
Phone / Browser ── H5 ──┐
                        ├─ HTTP + WebSocket ── Home KTV Server ── PostgreSQL
Android TV (Media3) ────┘                          ├── /source-music (NAS source)
                                                   ├── /music        (MANAGED library)
                                                   └── /data         (data/covers/lyrics)
```

- Web KTV / Remote: `http://<host-ip>:8080/m`
- Admin Dashboard: `http://<host-ip>:8080/m/admin`
- Health / Readiness: `http://<host-ip>:8080/api/health` · `/api/ready`

---

## Quick Start

Copy `.env.example` to `.env` and set `KTV_SOURCE_MUSIC_DIR`, `KTV_DB_PASSWORD`, and `KTV_ADMIN_PASSWORD`.

### Library Modes

- **`EXTERNAL_READ_ONLY` (existing NAS library, recommended):** Use [`docker-compose.nas.yml`](docker-compose.nas.yml). The source mount is read-only. Home KTV indexes, probes, and streams existing files without copying, without moving, without renaming, and without deleting source media, and never transcodes or cleans up files in place.
- **`MANAGED` (import & organize):** Use [`docker-compose.prebuilt.yml`](docker-compose.prebuilt.yml). Keep `KTV_SOURCE_MUSIC_DIR` and `KTV_MUSIC_DIR` separate, and explicitly set `KTV_SOURCE_MUSIC_READ_ONLY=false` in `.env` if you want import cleanup to write to the source directory.

```bash
# EXTERNAL_READ_ONLY
docker compose -f docker-compose.nas.yml up -d --wait

# MANAGED (prebuilt image)
docker compose -f docker-compose.prebuilt.yml up -d --pull always --wait

# MANAGED (build from source)
docker compose up -d --build --wait
```

Allow **`8080/tcp`** (configurable via `KTV_HTTP_PORT`) and **`18888/udp`** (fixed Android TV discovery port) through the firewall.

### Android TV Updates

Release images bundle matching 32-bit (`armeabi-v7a`) and 64-bit (`arm64-v8a`) APKs served at `/api/release/tv/apk/{abi}` and advertised via `GET /api/release`.

The default release notice announces the Android TV APK update and asks users to rescan the library after upgrading. `EXTERNAL_READ_ONLY` libraries must keep the source files unchanged. For `MANAGED` libraries, follow the maintenance instructions shown in the admin UI. Keep the same signing certificate across Release upgrades (uninstall any legacy `.debug` APK once first).

---

## Media, Config & Notes

- **Naming & Lyrics:** Prefer `Artist-Title-Language-Category.mkv`; dual-track convention is track 1 original / track 2 instrumental (`zho`). Sidecar `.lrc` and enhanced word-by-word LRC are served with `Cache-Control: no-cache`; on-demand admin lyric edits persist only under `/data/lyrics/`.
- **Core Env Vars:** `KTV_SOURCE_MUSIC_DIR`, `KTV_MUSIC_DIR`, `KTV_HTTP_PORT` (`8080`), `KTV_LIBRARY_MODE`, `KTV_SCAN_ON_STARTUP` (`false`), `KTV_SCAN_SCHEDULE_MINUTES` (`0`), `KTV_ARTIST_COVER_CACHE_MAX_MB` (`4096`), `KTV_LIVE_TRANSCODE_HWACCEL` (`true`), `KTV_ADMIN_PASSWORD`, `KTV_DB_PASSWORD`, `KTV_RELEASE_IMAGE`. See [`.env.example`](.env.example) for all options.
- **Hardware Transcoding & AI:** Intel `iHD` VAAPI H.264/HEVC is verified (AMD/Rockchip Compose overlays are unverified passthrough templates). Optional OpenAI-compatible AI (`KTV_AI_*`) is disabled by default; API keys are encrypted with AES-256-GCM (`/data/secrets/config.key`).
- **Known Limits:** Trusted LAN only; vocal-removal scripts leave residual vocals; Bluetooth mic latency depends on TV box firmware.

---

## License

[MIT License](LICENSE). Home KTV does not include or distribute copyrighted media. See [README.md](README.md) for the full Chinese reference.
