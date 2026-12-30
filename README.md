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
| **Mirror Player** | v6 | `playlist.json` + Paste any link | GDFlix R2 (`.r2.dev`), Direct MGT (`indexserver.shop`), `workers.dev` (`%20` fix), GDFlix & PixelDrain fallback mirrors, strict 401 skip for dead HubCloud R2, browser UA, size tags, `playlist.json` Home watchlist, HubCloud packs, Pixeldrain `/l/`, HubDrive, `fastdl.beer`, and direct MKV/MP4 URLs |
| **TamilGun** | v2 | `domains.json` (`tamilgun.now`) | Pure Tamil-first HD Movies, Dubbed Movies, Web Series & Malayalam; auto domain updater, CinemaScope 4K/1080p/720p width+height detection, trailing backslash fix, live verified HLS `.m3u8` |
| **MoviesDrive** | v1 | `domains.json` (`new8.moviesdrive.cyou`) | 4K DS4K / 1080p / HEVC Multi-Audio & Tamil movies/series; auto domain updater + dead-host blocklist, fast Typesense search (`/search.php`), Speed Pack, HubCloud/GDFlix/PixelDrain/FastDL |
| **TamilDhool** | v1 | `domains.json` (`www.tamildhool.tech`) | Pure Tamil TV Shows & Serials (Vijay TV, Sun TV, Zee Tamil, *Neeya Naana*, same-day uploads); direct **720p HD** + **480p BunnyCDN** HLS `.m3u8` (zero ads/redirects), auto domain updater |
| **TamilYogi** | v2 | `domains.json` (`tamilyogi.equipment`) | Pure Tamil Movies, Tamil Dubbed, Anime & Malayalam; multi-server parallel extraction (**VidHide**, **VidMoly**, **Vidara API + subtitles**), CinemaScope width+height detection, live verified HLS `.m3u8`, auto domain updater |
| **Hamyra** | v2 | `domains.json` (`api.hamyra.xyz`) | 4K/1080p/720p Movies, Web Series, Dramas & Anime (**Tamil Dubbed**, Tamil, Multi-Audio, Malayalam, Telugu, Hindi, Bangla, Dual Audio, English, Korean); highest-quality-first sorting, adaptive multi-audio HLS + direct seekable MKV |
| **DuaFile** | v2 | `domains.json` (`download.duafile.com`) | Huge TMDB/IMDb catalog of Movies, Web Series & Animation; merges `movilax` v1+v2 multi-server 4K/1080p/720p HLS streams with language tags (**Tamil/Multi prioritized**) + multi-language VTT subtitles (`sub.vdrk.site`), auto domain updater |
| **10bit Club** | v3 | `domains.json` (`10bitclub.site`) | 4K/1080p/720p 10bit x265 HEVC Movies & TV Series (**Tamil**, Malayalam, Telugu, Hindi, Kannada, Hollywood, Korean, Japanese); GDFlix fallback (`new12.gdflix.io`/`gdflix.dev`/`gdflix.dad`), PixelDrain `.com`/`.dev` fallback, R2 / Direct MGT / `workers.dev` (`%20` fix), strict 401 skip for dead HubCloud R2, CineStream + legacy + packs |
| **MkvBase** | v3 | `domains.json` (`mkvbase.site`) | Strict target-episode filtering inside HubCloud/GDFlix packs & file headers (fixes wrong episodes playing when clicking a specific episode), episode tag labels (`[4K S01E68]`), isolated internal extractors, remote dead-host blocklist (`domains.json`), safe cookie/URL decoding, optimized lock-free PoW |

## Remote Config Files (Edit from Mobile — No Rebuild Needed!)

- **`domains.json`**
  - Update `extraflix`, `movieshunt`, `movies4u`, `tamilgun`, `moviesdrive`, `tamildhool`, `tamilyogi`, `hamyra`, `duafile`, `tenbitclub`, or `mkvbase` URL if a site changes domain.
  - Add/remove mirror substrings in **`disabledHosts`** to skip dead or blocked hosts instantly.
- **`playlist.json`**
  - Add any `hubcloud.mov/video/packs/...`, `pixeldrain.dev/l/...`, `hubcloud.mov/drive/...`, or direct `.mkv` URL (keep valid JSON commas `,` between items!). It automatically appears on **Mirror Player**'s Home screen.

## GitHub Actions Auto-Build

- Editing any plugin Kotlin file or bumping `version = N` in `*/build.gradle.kts` automatically triggers **`.github/workflows/build.yml`**.
- The workflow compiles all 12 `.cs3` plugins, verifies ZIP + DEX Adler32/SHA-1 checksums via `.github/scripts/update_manifests.py`, updates `plugins.json` (`version`, `fileSize`, `fileHash`), and commits them back to `main`.
- You can also run it manually anytime from GitHub → **Actions** → **Build CloudStream Plugins** → **Run workflow**.

## Install / Update in CloudStream 3

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository** (or open existing **MyCS3 Repo**).
2. Paste:
   `https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json`
3. Install / update **ExtraFlix (v7)**, **MoviesHunt Fix (v8)**, **Movies4u (v5)**, **Mirror Player (v6)**, **TamilGun (v2)**, **MoviesDrive (v1)**, **TamilDhool (v1)**, **TamilYogi (v2)**, **Hamyra (v2)**, **DuaFile (v2)**, and **10bit Club (v3)**.
