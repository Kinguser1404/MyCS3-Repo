# MyCS3 Repo

Unified CloudStream 3 repository containing standalone custom plugins with **isolated internal extractors** (no global `registerExtractorAPI` collisions or cross-plugin label hijacking).

## Repository URL

```text
https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json
```

## Included Plugins

| Plugin | Version | Source | Highlights |
| --- | --- | --- | --- |
| **ExtraFlix** | v4 | `e16.extraflix.mobi` | Pixeldrain `/api/file/<id>?download` fix + dead 404 skip, Untouched HQ/4K Multi-Audio, Tamil Movies category, isolated extractors |
| **MoviesHunt Fix** | v5 | `movieshunt.cam` | Isolated extractors, `lookup.php` JSON search, `h4`/`h5` AbhiLinks series, HubCloud/GDFlix pack support |
| **Movies4u** | v1 | `movies4u.fan` | Tamil, Multi-Audio, Dual Audio, Hindi, Hollywood, South Indian, 4K & Web Series (`mdrive.mom`), isolated HubCloud (`/box/` & `/drive/`), HubDrive, GDFlix, and live Pixeldrain extraction |
| **Mirror Player** | v1 | Paste any link | Paste any HubCloud (`/video/packs/`, `/video/`, `/drive/`, `/box/`), GDFlix, HubDrive, Pixeldrain, or direct MKV/MP4 URL into Search to stream directly. Packs auto-expand into full episode lists. |

## Install in CloudStream 3

1. Open **CloudStream** → **Settings** → **Extensions** → **Add repository**.
2. Paste:
   `https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json`
3. Open **MyCS3 Repo** and install/update **ExtraFlix**, **MoviesHunt Fix**, **Movies4u**, and **Mirror Player**.
