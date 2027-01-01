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
import subprocess
import tempfile

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "android/scripts"))
from restamp_source_archive import restamp_sources  # noqa: E402


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def openal_git_archive(revision: str) -> bytes:
    """Pin the source identified by the shipped DLL, even when reusing an older archive."""
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("OpenAL Soft must be pinned to a full commit ID")
    with tempfile.TemporaryDirectory() as temp:
        def git(*args):
            return subprocess.check_output(["git", "-C", temp, *args], timeout=180)
        git("init", "--bare", "--quiet")
        git("fetch", "--depth=1", "--no-tags", "https://github.com/kcat/openal-soft.git", revision)
        return git("archive", "--format=zip", revision)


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

    inventory = json.loads((notices_path.parent / "WINDOWS-NATIVE-INVENTORY.json").read_text(encoding="utf-8"))
    pinned = inventory["lgpl_components"]["openal-soft"]
    with restamp_sources(src_zip, dst_zip, version, "windows", notices_path) as (old, by_name):
        if old["binary_sha256"].lower() != inventory["binary_artifact"]["sha256"].lower():
            raise ValueError("Cannot reuse companion sources for a different libmpv binary")
        if "openal-soft" not in old["sources"]:
            revision = pinned["revision"]
            member = f"sources/openal-soft-{revision}.zip"
            source = openal_git_archive(revision)
            by_name[member] = source
            old["lgpl_components"]["openal-soft"] = pinned
            old["sources"]["openal-soft"] = {"path": member, "sha256": sha256_bytes(source)}
            instruction = str(old["instructions"]["path"]).replace("\\", "/")
            old["instructions"]["path"] = instruction
            by_name[instruction] += (
                f"\nUse the enclosed {member} as the OpenAL Soft source tree for the audio capture dependency.\n"
            ).encode("utf-8")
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
