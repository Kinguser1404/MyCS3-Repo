#!/usr/bin/env python3
"""Verify built CloudStream .cs3 packages, copy to repo root, and update plugins.json."""
import hashlib
import json
import shutil
import struct
import sys
import zipfile
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PLUGINS_JSON = ROOT / "plugins.json"
REPO_JSON = ROOT / "repo.json"

MODULES = [
    ("ExtraFlix", "ExtraFlix.cs3"),
    ("MoviesHuntFix", "MoviesHuntFix.cs3"),
    ("Movies4u", "Movies4u.cs3"),
    ("MirrorPlayer", "MirrorPlayer.cs3"),
    ("TamilGun", "TamilGun.cs3"),
    ("MoviesDrive", "MoviesDrive.cs3"),
    ("TamilDhool", "TamilDhool.cs3"),
    ("TamilYogi", "TamilYogi.cs3"),
    ("Hamyra", "Hamyra.cs3"),
    ("DuaFile", "DuaFile.cs3"),
    ("TenBitClub", "TenBitClub.cs3"),
    ("MkvBase", "MkvBase.cs3"),
]


def verify_cs3(path: Path) -> tuple[dict, int, str]:
    raw = path.read_bytes()
    size = len(raw)
    sha256 = hashlib.sha256(raw).hexdigest()

    with zipfile.ZipFile(path) as zf:
        bad = zf.testzip()
        if bad is not None:
            raise RuntimeError(f"{path}: corrupt ZIP entry {bad}")
        manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
        dex = zf.read("classes.dex")

    adler_stored = struct.unpack("<I", dex[8:12])[0]
    adler_calc = zlib.adler32(dex[12:]) & 0xFFFFFFFF
    if adler_stored != adler_calc:
        raise RuntimeError(f"{path}: DEX Adler32 checksum mismatch")

    if dex[12:32] != hashlib.sha1(dex[32:]).digest():
        raise RuntimeError(f"{path}: DEX SHA-1 checksum mismatch")

    return manifest, size, f"sha256-{sha256}"


def main() -> int:
    # Validate remote JSON config files first so bad edits are caught early.
    for cfg in ("domains.json", "playlist.json", "repo.json"):
        cfg_path = ROOT / cfg
        if cfg_path.exists():
            json.loads(cfg_path.read_text(encoding="utf-8"))
            print(f"OK JSON: {cfg}")

    plugins = json.loads(PLUGINS_JSON.read_text(encoding="utf-8"))
    by_internal = {p["internalName"]: p for p in plugins}

    for module, cs3_name in MODULES:
        built = ROOT / module / "build" / f"{module}.cs3"
        if not built.exists():
            print(f"SKIP (not built): {built}")
            continue

        manifest, size, file_hash = verify_cs3(built)
        dst = ROOT / cs3_name
        shutil.copyfile(built, dst)

        entry = by_internal.get(module)
        if entry is None:
            raise RuntimeError(f"No plugins.json entry found for internalName={module}")

        entry["version"] = manifest["version"]
        entry["fileSize"] = size
        entry["fileHash"] = file_hash
        print(f"OK {cs3_name:18s} v{manifest['version']} | {size:6d} B | {file_hash[:23]}...")

    PLUGINS_JSON.write_text(json.dumps(plugins, indent=2) + "\n", encoding="utf-8")

    # Keep repo.json versions summary in sync if present.
    if REPO_JSON.exists():
        repo = json.loads(REPO_JSON.read_text(encoding="utf-8"))
        summary = ", ".join(
            f"{p['name']} (v{p['version']})" for p in plugins
        )
        repo["description"] = (
            f"Unified CloudStream 3 repository with {summary} — "
            "remote dead-host blocklist, Speed Pack, auto domain updater, playlist.json."
        )
        REPO_JSON.write_text(json.dumps(repo, indent=2) + "\n", encoding="utf-8")

    return 0


if __name__ == "__main__":
    sys.exit(main())
