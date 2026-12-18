#!/usr/bin/env python3
"""Restamp an existing verified Windows LGPL companion source archive for a new Dialbird version.

Used by the Windows release workflow when the exact release tag does not yet have a
pre-attached `DialbirdDesktop-<version>-windows-x86_64-lgpl-sources.zip` asset while
the pinned `libmpv-2.dll` binary artifact is unchanged.
"""

from __future__ import annotations

import hashlib
import json
import pathlib
import re
import sys
import zipfile


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def restamp_archive(
    src_zip: pathlib.Path,
    dst_zip: pathlib.Path,
    notices_path: pathlib.Path,
    version: str,
) -> pathlib.Path:
    if not re.fullmatch(r"\d+\.\d+\.\d+", version):
        raise ValueError(f"Expected semantic version X.Y.Z, got {version!r}")
    if not src_zip.is_file():
        raise FileNotFoundError(f"Source LGPL archive not found: {src_zip}")
    if not notices_path.is_file():
        raise FileNotFoundError(f"Notices file not found: {notices_path}")

    entries: list[tuple[zipfile.ZipInfo, bytes]] = []
    by_name: dict[str, bytes] = {}
    notices_bytes = notices_path.read_bytes()

    with zipfile.ZipFile(src_zip, "r") as zin:
        for info in zin.infolist():
            norm_name = info.filename.replace("\\", "/")
            data = zin.read(info.filename)
            if norm_name in ("BUILD-AND-REPLACEMENT-INSTRUCTIONS.txt", "BUILD-INSTRUCTIONS.txt"):
                text = data.decode("utf-8")
                text = re.sub(r"Dialbird Desktop \d+\.\d+\.\d+", f"Dialbird Desktop {version}", text)
                text = re.sub(
                    r"DialbirdDesktop-\d+\.\d+\.\d+-windows-x86_64",
                    f"DialbirdDesktop-{version}-windows-x86_64",
                    text,
                )
                data = text.encode("utf-8")
            elif norm_name == "licenses/THIRD-PARTY-NOTICES.txt":
                data = notices_bytes

            new_info = zipfile.ZipInfo(filename=norm_name, date_time=info.date_time)
            new_info.compress_type = zipfile.ZIP_DEFLATED
            new_info.external_attr = info.external_attr
            entries.append((new_info, data))
            by_name[norm_name] = data

    dst_zip.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(dst_zip, "w", compression=zipfile.ZIP_DEFLATED) as zout:
        for info, data in entries:
            if info.filename == "MANIFEST.json":
                manifest = json.loads(data.decode("utf-8"))
                manifest["app_version"] = version
                instructions = manifest.get("instructions")
                if isinstance(instructions, dict):
                    inst_path = str(instructions.get("path", "BUILD-AND-REPLACEMENT-INSTRUCTIONS.txt")).replace("\\", "/")
                    if inst_path in by_name:
                        instructions["sha256"] = sha256_bytes(by_name[inst_path])
                notices_meta = manifest.get("notices")
                if isinstance(notices_meta, dict):
                    n_path = str(notices_meta.get("path", "licenses/THIRD-PARTY-NOTICES.txt")).replace("\\", "/")
                    if n_path in by_name:
                        notices_meta["sha256"] = sha256_bytes(by_name[n_path])
                data = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
            zout.writestr(info, data)
    return dst_zip


def main(argv: list[str]) -> int:
    if len(argv) != 5:
        print(
            f"Usage: {argv[0]} <src_zip> <dst_zip> <notices_path> <version>",
            file=sys.stderr,
        )
        return 2
    src_zip, dst_zip, notices_path = map(pathlib.Path, argv[1:4])
    version = argv[4].strip()
    restamp_archive(src_zip, dst_zip, notices_path, version)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
