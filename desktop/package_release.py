#!/usr/bin/env python3
"""Build the reproducible MusicVault desktop plugin ZIP.

The archive contains ``plugin.json``, the NDJSON sidecar, its configuration
and ``MusicVault.py`` at the ZIP root, ready for a desktop host application's
"Install from ZIP" / plugin catalog.

The ZIP is byte-for-byte reproducible (fixed timestamps, fixed entry order,
fixed permissions) so its SHA-256 can be pinned in a host plugin catalog
manifest ``plugin.json`` and verified by the release workflow.

Usage:
    python desktop/package_release.py
    python desktop/package_release.py --output dist/MusicVault-desktop-0.0.4.zip
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

FIXED_DATE_TIME = (2020, 1, 1, 0, 0, 0)

# (name inside the ZIP, path relative to the repository root)
ENTRIES = [
    ("plugin.json", "desktop/plugin.json"),
    ("musicvault_desktop.py", "desktop/musicvault_desktop.py"),
    ("MusicVault.py", "app/src/main/python/MusicVault.py"),
    ("config.json", "desktop/config.json"),
    ("requirements.txt", "desktop/requirements.txt"),
]


def build_zip(repo_root: Path, output: Path, version: str | None) -> tuple[str, int]:
    manifest_path = repo_root / "desktop" / "plugin.json"
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    resolved_version = version or str(manifest.get("version") or "0.0.0")

    output.parent.mkdir(parents=True, exist_ok=True)
    # ZIP_STORED (nessuna compressione) per una riproducibilita' byte-per-byte
    # garantita anche tra versioni diverse di zlib/macchine diverse.
    with zipfile.ZipFile(output, "w", compression=zipfile.ZIP_STORED) as archive:
        for arcname, rel in ENTRIES:
            source = repo_root / rel
            if not source.is_file():
                raise FileNotFoundError(f"file richiesto assente: {source}")
            info = zipfile.ZipInfo(filename=arcname, date_time=FIXED_DATE_TIME)
            info.compress_type = zipfile.ZIP_STORED
            info.create_system = 0
            info.external_attr = 0o100644 << 16
            info.flag_bits |= 0x800  # UTF-8 filenames
            archive.writestr(info, source.read_bytes())

    data = output.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    print(f"version: {resolved_version}")
    print(f"output:  {output}")
    print(f"size:    {len(data)}")
    print(f"sha256:  sha256:{digest}")
    return digest, len(data)


def main() -> int:
    parser = argparse.ArgumentParser(description="Package MusicVault desktop plugin ZIP")
    parser.add_argument("--version", default=None, help="override plugin.json version")
    parser.add_argument(
        "--output",
        default=None,
        help="output ZIP path (default: desktop/dist/MusicVault-desktop-<version>.zip)",
    )
    args = parser.parse_args()

    script_dir = Path(__file__).resolve().parent
    repo_root = script_dir.parent
    manifest = json.loads((repo_root / "desktop" / "plugin.json").read_text(encoding="utf-8"))
    version = args.version or str(manifest.get("version") or "0.0.0")
    output = Path(args.output) if args.output else script_dir / "dist" / f"MusicVault-desktop-{version}.zip"
    build_zip(repo_root, output, version)
    return 0


if __name__ == "__main__":
    sys.exit(main())
