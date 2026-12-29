# MyCS3 Repo

Unified CloudStream 3 repository containing standalone custom plugins with **isolated internal extractors** (no global `registerExtractorAPI` collisions or cross-plugin label hijacking), remote auto-domain updates (`domains.json`), and an editable Home watchlist (`playlist.json`).

## Repository URL

```text
https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json
```

## Included Plugins

| Plugin | Version | Source | Highlights |
| --- | --- | --- | --- |
| **ExtraFlix** | v5 | `domains.json` (`e16.extraflix.mobi`) | Auto domain updater, HubCloud `/box/` & `play4u` direct R2 decoding, Pixeldrain `/api/file/<id>?download` + dead 404 skip, Untouched HQ/4K Multi-Audio, Tamil Movies category |
| **MoviesHunt Fix** | v6 | `domains.json` (`movieshunt.cam`) | Auto domain updater, HubCloud `/box/` & `play4u` direct R2 decoding, live Pixeldrain `/info` 404 skip, `lookup.php` JSON search, `h4`/`h5` AbhiLinks series |
| **Movies4u** | v2 | `domains.json` (`movies4u.fan`) | Auto domain updater, fixed series range-pack episode detection (`17-20` no longer mislabeled as single Ep 17), `fastdl.beer` direct support, parallel `amap` loading, HDR/HEVC/4K/Tamil tags |
| **Mirror Player** | v2 | `playlist.json` + Paste any link | Dynamic GitHub `playlist.json` Home watchlist, HubCloud (`/video/packs/`, `/video/`, `/drive/`, `/box/`), Pixeldrain `/l/` lists & live `/u/` check, GDFlix, HubDrive, `fastdl.beer`, and direct MKV/MP4 URLs |

## Remote Config Files (Edit from Mobile — No Rebuild Needed!)

- **`domains.json`** — If `extraflix`, `movieshunt`, or `movies4u` changes its domain, edit `domains.json` directly on GitHub. All plugins fetch it automatically on next refresh.
- **`playlist.json`** — Add any `hubcloud.mov/video/packs/...`, `pixeldrain.dev/l/...`, `hubcloud.mov/drive/...`, or direct `.mkv` URL to `playlist.json` on GitHub. It automatically appears on **Mirror Player**'s Home screen!

## Install / Update in CloudStream 3

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository** (or open existing **MyCS3 Repo**).
2. Paste:
   `https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json`
3. Install / update **ExtraFlix (v5)**, **MoviesHunt Fix (v6)**, **Movies4u (v2)**, and **Mirror Player (v2)**.
