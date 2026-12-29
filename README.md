# MyCS3 Repo

Unified CloudStream 3 repository containing standalone custom plugins with **isolated internal extractors** (no global `registerExtractorAPI` collisions or cross-plugin label hijacking), **Speed Pack** (5-min cache, parallel `amap`, `4s` Pixeldrain timeout, `FSL/R2` top priority), remote auto-domain updates + dead-host blocklist (`domains.json`), editable Home watchlist (`playlist.json`), and **GitHub Actions Auto-Build**.

## Repository URL

```text
https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json
```

## Included Plugins

| Plugin | Version | Source | Highlights |
| --- | --- | --- | --- |
| **ExtraFlix** | v7 | `domains.json` (`e16.extraflix.mobi`) | Remote dead-host blocklist, Speed Pack, auto domain updater, HubCloud `/box/` & `play4u` direct R2 decoding, Pixeldrain `/api/file/<id>?download` + dead 404 skip, Untouched HQ/4K Multi-Audio, Tamil Movies category |
| **MoviesHunt Fix** | v8 | `domains.json` (`movieshunt.cam`) | Remote dead-host blocklist, Speed Pack, auto domain updater, HubCloud `/box/` & `play4u` direct R2 decoding, live Pixeldrain `/info` 404 skip, `lookup.php` JSON search, `h4`/`h5` AbhiLinks series |
| **Movies4u** | v5 | `domains.json` (`movies4u.fan`) | Remote dead-host blocklist, Speed Pack, 30s timeout + retry, auto domain updater, fixed series range-pack detection, `fastdl.beer` direct support, HDR/HEVC/4K/Tamil tags |
| **Mirror Player** | v5 | `playlist.json` + Paste any link | Remote dead-host blocklist, Speed Pack, dynamic GitHub `playlist.json` Home watchlist, HubCloud (`/video/packs/`, `/video/`, `/drive/`, `/box/`), Pixeldrain `/l/` lists & live `/u/` check, GDFlix, HubDrive, `fastdl.beer`, and direct MKV/MP4 URLs |
| **Flicx** | v2 | `domains.json` (`fli.cx`) | Browser UA + `Accept-Language` headers (fixes 403/Retry connection), 30s timeout + auto retry, fast JSON browse & search across 2.9M titles (Tamil Movies, Tamil Series, Malayalam, Telugu, Hindi, 4K), parallel multi-season loading, HLS `.m3u8` + backup mirrors, `.vtt` subtitles |

## Remote Config Files (Edit from Mobile — No Rebuild Needed!)

- **`domains.json`**
  - Update `extraflix`, `movieshunt`, or `movies4u` URL if a site changes domain.
  - Add/remove mirror substrings in **`disabledHosts`** to skip dead or blocked hosts instantly.
- **`playlist.json`**
  - Add any `hubcloud.mov/video/packs/...`, `pixeldrain.dev/l/...`, `hubcloud.mov/drive/...`, or direct `.mkv` URL (keep valid JSON commas `,` between items!). It automatically appears on **Mirror Player**'s Home screen.

## GitHub Actions Auto-Build

- Editing any plugin Kotlin file or bumping `version = N` in `*/build.gradle.kts` automatically triggers **`.github/workflows/build.yml`**.
- The workflow compiles all 4 `.cs3` plugins, verifies ZIP + DEX Adler32/SHA-1 checksums via `.github/scripts/update_manifests.py`, updates `plugins.json` (`version`, `fileSize`, `fileHash`), and commits them back to `main`.
- You can also run it manually anytime from GitHub → **Actions** → **Build CloudStream Plugins** → **Run workflow**.

## Install / Update in CloudStream 3

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository** (or open existing **MyCS3 Repo**).
2. Paste:
   `https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json`
3. Install / update **ExtraFlix (v7)**, **MoviesHunt Fix (v8)**, **Movies4u (v5)**, **Mirror Player (v5)**, and **Flicx (v2)**.
