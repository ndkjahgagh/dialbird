#!/usr/bin/env python3
"""Restamp a verified Linux LGPL companion source archive for a new Dialbird version.

Preserves the reviewed build recipe, source archives, component configurations, and
shared library hashes checked against linux/LINUX-NATIVE-INVENTORY.pin.json while
updating MANIFEST.json app_version (and optional notices/instructions) for a new tag.
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_PIN_PATH = REPO_ROOT / "linux/LINUX-NATIVE-INVENTORY.pin.json"
SEMVER_RE = re.compile(r"^\d+\.\d+\.\d+$")

sys.path.insert(0, str(REPO_ROOT / "android/scripts"))
from verify_linux_inventory import verify_sources  # noqa: E402


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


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

    entries: list[tuple[zipfile.ZipInfo, bytes]] = []
    by_name: dict[str, bytes] = {}
    notices_bytes = notices_path.read_bytes() if notices_path is not None else None

    with zipfile.ZipFile(src_zip, "r") as zin:
        for info in zin.infolist():
            norm_name = info.filename.replace("\\", "/")
            data = zin.read(info.filename)
            if norm_name in ("BUILD-AND-REPLACEMENT-INSTRUCTIONS.txt", "BUILD-INSTRUCTIONS.txt"):
                text = data.decode("utf-8")
                text = re.sub(r"Dialbird Desktop \d+\.\d+\.\d+", f"Dialbird Desktop {version}", text)
                text = re.sub(
                    r"DialbirdDesktop-\d+\.\d+\.\d+-linux-x86_64",
                    f"DialbirdDesktop-{version}-linux-x86_64",
                    text,
                )
                data = text.encode("utf-8")
            elif notices_bytes is not None and norm_name == "licenses/THIRD-PARTY-NOTICES.txt":
                data = notices_bytes

            new_info = zipfile.ZipInfo(filename=norm_name, date_time=info.date_time)
            new_info.compress_type = zipfile.ZIP_DEFLATED
            new_info.external_attr = info.external_attr
            entries.append((new_info, data))
            by_name[norm_name] = data

    dst_zip.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(dst_zip, "w", compression=zipfile.ZIP_DEFLATED) as zout:
        for info, data in entries:
            data = by_name.get(info.filename, data)
            if info.filename == "MANIFEST.json":
                manifest = json.loads(data.decode("utf-8"))
                manifest["app_version"] = version
                instructions = manifest.get("instructions")
                if isinstance(instructions, dict):
                    inst_path = str(instructions.get("path", "")).replace("\\", "/")
                    if inst_path in by_name:
                        instructions["sha256"] = sha256_bytes(by_name[inst_path])
                notices_meta = manifest.get("notices")
                if isinstance(notices_meta, dict):
                    n_path = str(notices_meta.get("path", "")).replace("\\", "/")
                    if n_path in by_name:
                        notices_meta["sha256"] = sha256_bytes(by_name[n_path])
                data = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
            zout.writestr(info, data)

    # Verify the restamped archive still passes verify_sources cleanly.
    verify_sources(pin, dst_zip)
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
