# MyCS3-Repo

Unified CloudStream 3 plugin repository combining:

- **ExtraFlix (v4)** — `e16.extraflix.mobi` (`/api/search.php` JSON search, `Untouched` HQ/4K Multi-Audio, Tamil Movies category, Pixeldrain `/api/file/` fix + dead 404 skip, isolated extractors)
- **MoviesHunt Fix (v5)** — `movieshunt.cam` (`/lookup.php` JSON search, `h4`/`h5` AbhiLinks series support, HubCloud/GDFlix Pack extractors, isolated extractors)

## Install in CloudStream (Mobile / Android TV)

1. Remove the old separate repos (`ExtraFlix Repo` / `MoviesHunt Fix`) if you want a single clean entry (optional, remove old plugin installs first to avoid duplicate entries).
2. Open **CloudStream** → **Settings** → **Extensions** → **Add repository**.
3. Enter:
   - **Name:** `MyCS3 Repo`
   - **Repository URL:**
     ```text
     https://raw.githubusercontent.com/Kinguser1404/MyCS3-Repo/main/repo.json
     ```
4. Tap **Add**, open **MyCS3 Repo**, and install **ExtraFlix (v4)** and **MoviesHunt Fix (v5)**.
5. Both use `language = "en"` and isolated internal extractors, so they appear side by side without label conflicts.
