"""Shared release verification and archive helpers for Dialbird Python scripts."""
from __future__ import annotations

import hashlib
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import ZipFile

_SHA1_HEX_RE = re.compile(r"[0-9a-f]{40}")


def require(condition, message: str) -> None:
    if not condition:
        raise ValueError(message)


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_stream(stream, chunk_size: int = 1024 * 1024) -> str:
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(chunk_size), b""):
        digest.update(chunk)
    return digest.hexdigest()


def sha256_file(path: Path, chunk_size: int = 1024 * 1024) -> str:
    with path.open("rb") as stream:
        return sha256_stream(stream, chunk_size=chunk_size)


def zip_members(archive: ZipFile) -> set[str]:
    members = [item.filename for item in archive.infolist() if not item.is_dir()]
    require(len(members) == len(set(members)), "ZIP contains duplicate file names")
    return set(members)


def git_archive_zip(
    repo_url: str,
    revision: str,
    *,
    timeout: int = 180,
    verify_commit: bool = False,
    submodules: dict | None = None,
) -> bytes:
    if not repo_url.startswith("https://") or not _SHA1_HEX_RE.fullmatch(revision):
        raise ValueError("Invalid source pin")
    with tempfile.TemporaryDirectory() as directory:
        def git(*args: str) -> bytes:
            return subprocess.check_output(["git", "-C", directory, *args], timeout=timeout)

        git("init", "--bare", "--quiet")
        git("fetch", "--no-tags", "--depth=1", repo_url, revision)
        target = revision
        if verify_commit:
            commit = git("rev-parse", "FETCH_HEAD^{commit}").decode("ascii").strip()
            if commit != revision:
                raise ValueError(f"Source revision mismatch for {repo_url}")
            target = commit
        if submodules:
            gitlinks = {}
            for row in git("ls-tree", "-r", target).decode("utf-8").splitlines():
                if row.startswith("160000 commit "):
                    metadata, path = row.split("\t", 1)
                    gitlinks[path] = metadata.split()[-1]
            if gitlinks != {path: pin["revision"] for path, pin in submodules.items()}:
                raise ValueError(f"Unexpected submodule revisions for {repo_url}")
        return git("archive", "--format=zip", target)


def read_gradle_properties(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, value = line.split("=", 1)
            props[key.strip()] = value.strip()
    return props


def read_dialbird_version(gradle_properties_path: Path) -> str:
    version = read_gradle_properties(gradle_properties_path).get("dialbirdVersionName", "")
    if not version:
        raise ValueError(f"dialbirdVersionName missing from {gradle_properties_path}")
    return version
