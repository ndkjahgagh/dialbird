#!/usr/bin/env python3
"""Restamp a verified Linux LGPL companion source archive for a new Dialbird version.

Preserves the reviewed build recipe, source archives, component configurations, and
shared library hashes checked against linux/LINUX-NATIVE-INVENTORY.pin.json while
updating MANIFEST.json app_version (and optional notices/instructions) for a new tag.
"""

from __future__ import annotations

import argparse
import json
from pathlib import Path
import re
import sys


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_PIN_PATH = REPO_ROOT / "linux/LINUX-NATIVE-INVENTORY.pin.json"
SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")

sys.path.insert(0, str(REPO_ROOT / "android/scripts"))
from restamp_source_archive import restamp_sources  # noqa: E402
from verify_linux_inventory import verify_sources  # noqa: E402


def restamp_linux_sources(
    src_zip: Path,
    dst_zip: Path,
    version: str,
    pin_path: Path = DEFAULT_PIN_PATH,
    notices_path: Path | None = None,
) -> Path:
    if not SEMVER_RE.fullmatch(version):
        raise ValueError(f"Expected semantic version X.Y.Z, got {version!r}")
    if not src_zip.is_file():
        raise FileNotFoundError(f"Source Linux LGPL archive not found: {src_zip}")
    if not pin_path.is_file():
        raise FileNotFoundError(f"Linux pin file not found: {pin_path}")
    if notices_path is not None and not notices_path.is_file():
        raise FileNotFoundError(f"Notices file not found: {notices_path}")

    pin = json.loads(pin_path.read_text(encoding="utf-8"))
    # Verify source archive against the reviewed pin BEFORE restamping.
    verify_sources(pin, src_zip)

    with restamp_sources(src_zip, dst_zip, version, "linux", notices_path,
                         validate=lambda staged: verify_sources(pin, staged)):
        pass
    return dst_zip


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("src_zip", type=Path)
    parser.add_argument("dst_zip", type=Path)
    parser.add_argument("version")
    parser.add_argument("--pin", type=Path, default=DEFAULT_PIN_PATH)
    parser.add_argument("--notices", type=Path, default=None)
    args = parser.parse_args(argv)
    restamp_linux_sources(
        src_zip=args.src_zip,
        dst_zip=args.dst_zip,
        version=args.version.strip(),
        pin_path=args.pin,
        notices_path=args.notices,
    )
    print(f"Restamped Linux LGPL companion sources -> {args.dst_zip} (app_version={args.version.strip()})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
