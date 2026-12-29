#!/usr/bin/env python3
"""Provision pinned LGPL Linux libmpv.so.2 and its companion shared libraries.

Downloads (or reads via --from-portable) the pinned Linux portable tarball listed in
linux/LINUX-NATIVE-INVENTORY.pin.json, verifies the archive SHA-256, verifies every
shared library's size, SHA-256, and absence of GPL/nonfree markers from the canonical
android/scripts/gpl-prohibited-markers.json table, and extracts them cleanly into
linux/.tools/mpv-lgpl/.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import sys
import tarfile
import tempfile
import urllib.error
import urllib.request


EXIT_VERIFICATION_ERROR = 2
EXIT_DOWNLOAD_ERROR = 3


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_PIN_PATH = REPO_ROOT / "linux/LINUX-NATIVE-INVENTORY.pin.json"
DEFAULT_OUTPUT_DIR = REPO_ROOT / "linux/.tools/mpv-lgpl"
GPL_MARKERS_CONFIG_PATH = REPO_ROOT / "android/scripts/gpl-prohibited-markers.json"
PORTABLE_RESOURCE_PREFIX = "DialbirdDesktop/lib/app/resources/"

ENABLED_FEATURES_RE = re.compile(rb"List of enabled features:\s*([^\x00\r\n]+)")
MPV_CONFIGURATION_RE = re.compile(rb"Configuration:\s*([^\x00\r\n]+)")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_forbidden_markers(config_path: Path = GPL_MARKERS_CONFIG_PATH) -> tuple[bytes, ...]:
    data = json.loads(config_path.read_text(encoding="utf-8"))
    markers = tuple(item.encode("ascii") for item in data["forbidden_gpl_markers"])
    if not markers:
        raise ValueError(f"Empty forbidden_gpl_markers in {config_path}")
    return markers


def verify_library_bytes(
    data: bytes,
    filename: str,
    expected_size: int,
    expected_sha256: str,
    forbidden_markers: tuple[bytes, ...],
) -> None:
    if len(data) != expected_size:
        raise ValueError(f"{filename}: size mismatch ({len(data)} != {expected_size})")
    actual_sha = hashlib.sha256(data).hexdigest()
    if actual_sha != expected_sha256.lower():
        raise ValueError(f"{filename}: SHA-256 mismatch ({actual_sha} != {expected_sha256.lower()})")
    lower = data.lower()
    for marker in forbidden_markers:
        if marker.lower() in lower:
            raise ValueError(f"{filename}: forbidden GPL/nonfree marker found: {marker.decode('ascii')}")
    if filename.lower().startswith("libmpv"):
        for feat_match in ENABLED_FEATURES_RE.finditer(data):
            if "gpl" in feat_match.group(1).decode("latin1", "ignore").split():
                raise ValueError(f"{filename}: forbidden mpv 'gpl' feature token found")
        if not any(b"-Dgpl=false" in cfg_match.group(1) for cfg_match in MPV_CONFIGURATION_RE.finditer(data)):
            raise ValueError(f"{filename}: missing positive LGPL evidence ('Configuration: ... -Dgpl=false')")


def is_output_dir_verified(
    pin: dict,
    output_dir: Path,
    forbidden_markers: tuple[bytes, ...],
) -> bool:
    if not output_dir.is_dir():
        return False
    expected = {item["filename"]: item for item in pin["native_libraries"]}
    # Reject any unexpected files, symlinks, or directories (e.g. rogue/stale *.so*).
    for entry in output_dir.iterdir():
        if entry.name not in expected:
            return False
    for filename, item in expected.items():
        candidate = output_dir / filename
        if not candidate.is_file() or candidate.is_symlink():
            return False
        try:
            verify_library_bytes(
                candidate.read_bytes(),
                filename,
                item["size_bytes"],
                item["sha256"],
                forbidden_markers,
            )
        except ValueError:
            return False
    return True


def find_baseline_portable_artifact(pin: dict) -> tuple[str, str]:
    artifacts = pin.get("baseline", {}).get("artifacts", [])
    matches = [item for item in artifacts if str(item.get("url", "")).endswith("-portable.tar.gz")]
    if len(matches) != 1:
        raise ValueError("LINUX-NATIVE-INVENTORY.pin.json must declare exactly one baseline -portable.tar.gz artifact")
    url = str(matches[0]["url"])
    expected_sha = str(matches[0]["sha256"]).lower()
    if not url.startswith("https://") or not re.fullmatch(r"[0-9a-f]{64}", expected_sha):
        raise ValueError("Invalid baseline portable artifact URL or SHA-256 in pin file")
    return url, expected_sha


def provision_from_portable(
    pin: dict,
    portable_tar_gz: Path,
    output_dir: Path,
    expected_archive_sha: str | None = None,
    forbidden_markers: tuple[bytes, ...] | None = None,
) -> list[Path]:
    markers = forbidden_markers if forbidden_markers is not None else load_forbidden_markers()
    if not portable_tar_gz.is_file():
        raise FileNotFoundError(f"Portable tarball not found: {portable_tar_gz}")
    if expected_archive_sha is not None:
        actual_archive_sha = sha256_file(portable_tar_gz)
        if actual_archive_sha != expected_archive_sha.lower():
            raise ValueError(
                f"Portable tarball SHA-256 mismatch ({actual_archive_sha} != {expected_archive_sha.lower()})"
            )

    expected_libs = {item["filename"]: item for item in pin["native_libraries"]}
    extracted: dict[str, bytes] = {}
    try:
        with tarfile.open(portable_tar_gz, "r:gz") as archive:
            for member in archive.getmembers():
                if not member.name.startswith(PORTABLE_RESOURCE_PREFIX):
                    continue
                rel = member.name[len(PORTABLE_RESOURCE_PREFIX):]
                if "/" in rel or rel not in expected_libs:
                    continue
                if not member.isfile():
                    raise ValueError(f"Expected regular file for {member.name}")
                if rel in extracted:
                    raise ValueError(f"Duplicate library entry {rel} in portable archive")
                stream = archive.extractfile(member)
                if stream is None:
                    raise ValueError(f"Could not extract {member.name}")
                data = stream.read()
                item = expected_libs[rel]
                verify_library_bytes(data, rel, item["size_bytes"], item["sha256"], markers)
                extracted[rel] = data
    except tarfile.TarError as exc:
        raise ValueError(f"Corrupt or unreadable Linux portable tarball {portable_tar_gz}: {exc}") from exc

    missing = sorted(set(expected_libs) - set(extracted))
    if missing:
        raise ValueError(f"Portable tarball missing pinned Linux libraries: {missing}")

    output_dir.mkdir(parents=True, exist_ok=True)
    # Remove any unexpected files, symlinks, or subdirectories not in the pinned closure.
    for existing in list(output_dir.iterdir()):
        if existing.name not in expected_libs:
            if existing.is_dir() and not existing.is_symlink():
                shutil.rmtree(existing)
            else:
                existing.unlink()

    staged: list[Path] = []
    for filename in sorted(extracted):
        target = output_dir / filename
        tmp = output_dir / f".{filename}.tmp.{os.getpid()}"
        tmp.write_bytes(extracted[filename])
        tmp.replace(target)
        staged.append(target)
    return staged


class _HttpsOnlyRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if not str(newurl).lower().startswith("https://"):
            raise ValueError(f"Refusing non-HTTPS redirect to {newurl!r}")
        return super().redirect_request(req, fp, code, msg, headers, newurl)


def download_file(url: str, dest: Path) -> None:
    if not url.lower().startswith("https://"):
        raise ValueError(f"Refusing non-HTTPS download URL: {url!r}")
    opener = urllib.request.build_opener(_HttpsOnlyRedirectHandler())
    req = urllib.request.Request(url, headers={"User-Agent": "Dialbird-Linux-LGPL-Provisioner/1.0"})
    with opener.open(req, timeout=180) as response, dest.open("wb") as out:
        shutil.copyfileobj(response, out, length=1 << 20)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--pin", type=Path, default=DEFAULT_PIN_PATH)
    parser.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT_DIR)
    parser.add_argument("--from-portable", type=Path, default=None)
    parser.add_argument("--verify-only", action="store_true")
    parser.add_argument("--skip-archive-hash", action="store_true")
    args = parser.parse_args(argv)

    pin = json.loads(args.pin.read_text(encoding="utf-8"))
    markers = load_forbidden_markers()

    if is_output_dir_verified(pin, args.output_dir, markers):
        print(f"Pinned Linux LGPL closure already verified in {args.output_dir} ({len(pin['native_libraries'])} libraries)")
        return 0
    if args.verify_only:
        print(f"Linux LGPL closure missing or unverified in {args.output_dir}", file=sys.stderr)
        return 1

    if args.from_portable is not None:
        _, expected_sha = find_baseline_portable_artifact(pin)
        staged = provision_from_portable(
            pin,
            args.from_portable,
            args.output_dir,
            expected_archive_sha=None if args.skip_archive_hash else expected_sha,
            forbidden_markers=markers,
        )
        print(f"Provisioned {len(staged)} verified Linux LGPL libraries from {args.from_portable} -> {args.output_dir}")
        return 0

    url, expected_sha = find_baseline_portable_artifact(pin)
    with tempfile.TemporaryDirectory(prefix="dialbird-linux-mpv-") as tmp_dir:
        tarball = Path(tmp_dir) / "linux-portable.tar.gz"
        print(f"Downloading pinned Linux LGPL baseline archive: {url}")
        download_file(url, tarball)
        staged = provision_from_portable(
            pin,
            tarball,
            args.output_dir,
            expected_archive_sha=expected_sha,
            forbidden_markers=markers,
        )
    print(f"Provisioned {len(staged)} verified Linux LGPL libraries -> {args.output_dir}")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except (urllib.error.URLError, TimeoutError, ConnectionError) as exc:
        print(f"ERROR (download): {exc}", file=sys.stderr)
        raise SystemExit(EXIT_DOWNLOAD_ERROR)
    except (ValueError, json.JSONDecodeError, KeyError, FileNotFoundError) as exc:
        print(f"ERROR (verification): {exc}", file=sys.stderr)
        raise SystemExit(EXIT_VERIFICATION_ERROR)
    except Exception as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        raise SystemExit(1)
