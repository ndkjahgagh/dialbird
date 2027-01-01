"""Verify the native media and localization contents of Dialbird release archives."""
import argparse
import base64
import io
import json
import re
import sys
import zipfile
from collections import Counter
from pathlib import Path, PurePosixPath


_GPL_MARKERS_CONFIG = Path(__file__).resolve().with_name("gpl-prohibited-markers.json")


def _load_gpl_markers_config() -> tuple[tuple[bytes, ...], frozenset[str]]:
    data = json.loads(_GPL_MARKERS_CONFIG.read_text(encoding="utf-8"))
    markers = tuple(item.encode("ascii") for item in data["forbidden_gpl_markers"])
    if not markers:
        raise ValueError(f"Empty forbidden_gpl_markers in {_GPL_MARKERS_CONFIG}")
    foreign = frozenset(name.casefold() for name in data.get("foreign_windows_offer_files", ()))
    return markers, foreign


FORBIDDEN_NATIVE_MARKERS, FOREIGN_WINDOWS_OFFER_FILES = _load_gpl_markers_config()
FORBIDDEN_NATIVE_MARKERS_LOWER = tuple(m.lower() for m in FORBIDDEN_NATIVE_MARKERS)
ENABLED_FEATURES_RE = re.compile(rb"List of enabled features:\s*([^\x00\r\n]+)")
MPV_CONFIGURATION_RE = re.compile(rb"Configuration:\s*([^\x00\r\n]+)")

CODEC_NAME = re.compile(rb"x26[45]", re.I)
OBSOLETE_ENGINE = "LibVLC"
RESOURCE_NEEDLES = tuple(OBSOLETE_ENGINE.lower().encode(enc) for enc in ("ascii", "utf-16-le", "utf-16-be"))
# Exact printable strings reviewed in FFmpeg's H.264 decoder, format tags and mpv's decoder settings.
AVCODEC = {
    b"x264_build", b"x264 - core %d", b"x264 - core 0000",
    b"Assume this x264 version if no x264 version found in any SEI",
}
AVFORMAT = {b"x264", b"X264"}
MPV = {b"x264_build", b"vd-lavc-assume-old-x264"}
REVIEWED = {
    "libavcodec.so": AVCODEC, "libavformat.so": AVFORMAT, "libmpv.so": MPV,
    "libmpv-2.dll": AVCODEC | AVFORMAT | MPV,
}
NATIVE_MAGICS = (b"MZ", b"\x7fELF", b"\xfe\xed\xfa\xce", b"\xce\xfa\xed\xfe",
                 b"\xfe\xed\xfa\xcf", b"\xcf\xfa\xed\xfe")
LICENSE_FILES = {"Apache-2.0.txt", "LGPL-2.1.txt", "LGPL-3.0.txt", "LGPL-3.0-GPL-reference.txt",
                 "OFL-IBM-Plex-Sans.txt", "THIRD-PARTY-NOTICES.txt"}
ANDROID_EXTRA_LICENSE_FILES = {"ANDROID-NATIVE-INVENTORY.json", "ANDROID-NATIVE-SOURCE-OFFER.txt"}
LICENSE_DIRS = {".apk": "assets/licenses", ".aab": "base/assets/licenses", ".msix": "licenses",
                ".zip": "DialbirdDesktop/licenses"}
RELEASE_LOCALES = {"values", "values-es", "values-fr", "values-hi", "values-ar", "values-pt-rBR", "values-zh-rCN"}


def check_text(data, location):
    lower = data.lower()
    if any(needle in lower for needle in RESOURCE_NEEDLES):
        raise ValueError(f"{location}: obsolete media engine reference")


def check_stream(prefix, stream, location):
    overlap = max(map(len, RESOURCE_NEEDLES)) - 1
    tail = prefix
    while chunk := stream.read(64 * 1024):
        data = tail + chunk
        check_text(data, location)
        tail = data[-overlap:]
    check_text(tail, location)


def check_cvr(data, location):
    check_text(data, location)
    lines = data.splitlines()
    if not lines or lines[0] != b"version:0":
        raise ValueError(f"{location}: unsupported Compose resource version")
    for line in lines[1:]:
        if not line.strip():
            continue
        kind, key, value = line.split(b"|", 2)
        if kind == b"plurals":
            fields = [item.split(b":", 1)[1] for item in value.split(b",")]
        elif kind == b"string":
            fields = [value]
        elif kind == b"string-array":
            fields = value.split(b",")
        else:
            raise ValueError(f"{location}: unsupported Compose value type {kind!r}")
        for field in fields:
            check_text(base64.b64decode(field, validate=True), f"{location} {key.decode()}")


def find_forbidden_markers(data: bytes, filename: str = "") -> list[str]:
    lower = data.lower()
    hits = [
        marker.decode("ascii")
        for marker, needle in zip(FORBIDDEN_NATIVE_MARKERS, FORBIDDEN_NATIVE_MARKERS_LOWER)
        if needle in lower
    ]
    for feat_match in ENABLED_FEATURES_RE.finditer(data):
        tokens = feat_match.group(1).decode("latin1", "ignore").split()
        if "gpl" in tokens:
            hits.append("mpv-feature:gpl")
            break
    if filename.lower().startswith("libmpv"):
        if not any(b"-Dgpl=false" in cfg_match.group(1) for cfg_match in MPV_CONFIGURATION_RE.finditer(data)):
            hits.append("missing:-Dgpl=false")
    return hits


def check_native(data, filename, location, metadata):
    hits = find_forbidden_markers(data, filename)
    if hits:
        raise ValueError(f"{location}: prohibited media markers or missing LGPL evidence {hits}")
    check_text(data, location)
    allowed = REVIEWED.get(filename, set())
    for hit in CODEC_NAME.finditer(data):
        start, end = hit.span()
        while start and 32 <= data[start - 1] <= 126:
            start -= 1
        while end < len(data) and 32 <= data[end] <= 126:
            end += 1
        literal = data[start:end]
        if literal not in allowed:
            raise ValueError(f"{location}: unreviewed codec string {literal[:160]!r}")
        metadata.add((filename, literal.decode()))


def scan_archive(archive, label, counts, locales, metadata, allow_custom_seed=False):
    check_text(archive.comment, label)
    for entry in archive.infolist():
        check_text(entry.filename.encode(), label)
        check_text(entry.comment, label)
        if entry.is_dir():
            continue
        path = PurePosixPath(entry.filename)
        location = f"{label}!/{entry.filename}"
        if path.name.casefold() == "gpl-3.0.txt":
            raise ValueError(f"{location}: forbidden license filename")
        if not allow_custom_seed and path.name.casefold() == "dialbird_custom_seed.json":
            raise ValueError(f"{location}: forbidden custom seed payload in standard release artifact")
        if any(match in path.name.lower() for match in ("libvlc", "x264", "x265", "rubberband", "fdk-aac", "fdk_aac", "dvdcss")):
            raise ValueError(f"{location}: forbidden library name")
        with archive.open(entry) as stream:
            prefix = stream.read(8)
            if path.suffix.lower() in (".jar", ".zip", ".aar"):
                with zipfile.ZipFile(io.BytesIO(prefix + stream.read())) as nested:
                    scan_archive(nested, location, counts, locales, metadata, allow_custom_seed=allow_custom_seed)
            elif (prefix.startswith(NATIVE_MAGICS)
                  or (prefix[:4] == b"\xca\xfe\xba\xbe" and 0 < int.from_bytes(prefix[4:8], "big") < 32)
                  or path.name.lower().endswith((".jnilib", ".dylib", ".dll", ".exe", ".so"))):
                check_native(prefix + stream.read(), path.name, location, metadata)
                counts["native"] += 1
            elif path.suffix == ".cvr":
                check_cvr(prefix + stream.read(), location)
                counts["Compose tables"] += 1
                if (path.parent.parent.name == "com.dialbird.shared.ui.generated.resources"
                        and path.name == "strings.commonMain.cvr"):
                    locales.add(path.parent.name)
            elif path.name in ("resources.arsc", "resources.pb", "resources.pri", "AppxManifest.xml"):
                check_stream(prefix, stream, location)
                counts["other resource tables/manifests"] += 1
            else:
                check_stream(prefix, stream, location)


def verify_archive(archive, package, allow_custom_seed=False):
    """Validate media, resources, license files and locales using the caller's open archive."""
    counts = Counter()
    locales = set()
    metadata = set()
    license_dir = LICENSE_DIRS.get(package.suffix.lower())
    if license_dir:
        entries = {entry.filename for entry in archive.infolist() if entry.file_size}
        required = set(LICENSE_FILES)
        if package.suffix.lower() in (".apk", ".aab"):
            required |= ANDROID_EXTRA_LICENSE_FILES
        missing = {name for name in required if f"{license_dir}/{name}" not in entries}
        if missing:
            raise ValueError(f"{package}: missing license files {sorted(missing)}")
    scan_archive(archive, package.name, counts, locales, metadata, allow_custom_seed=allow_custom_seed)
    if not counts["native"]:
        raise ValueError(f"{package}: no native entries scanned")
    if license_dir:
        if not counts["Compose tables"] or (package.suffix.lower() != ".zip" and not counts["other resource tables/manifests"]):
            raise ValueError(f"{package}: release resources missing")
        if locales != RELEASE_LOCALES:
            raise ValueError(f"{package}: unexpected set of packaged Compose locales: {sorted(locales)}")
    print(f"{package.name}: " + ", ".join(f"{n} {k}" for k, n in sorted(counts.items())))
    for name, literal in sorted(metadata):
        print(f"  {name}: {literal}")


def scan_native_files(paths: list[Path]) -> int:
    if not paths:
        raise ValueError("No native files supplied to scan")
    for path in paths:
        if not path.is_file():
            raise ValueError(f"Native library not found: {path}")
        hits = find_forbidden_markers(path.read_bytes(), filename=path.name)
        if hits:
            raise ValueError(f"{path}: prohibited media markers or missing LGPL evidence {hits}")
    print(f"LGPL native marker scan passed across {len(paths)} file(s).")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "--scan-files",
        type=Path,
        nargs="+",
        required=True,
        metavar="FILE",
        help="Scan native binaries on disk for prohibited GPL/nonfree markers and libmpv -Dgpl=false",
    )
    args = parser.parse_args(argv)
    return scan_native_files(args.scan_files)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError) as exc:
        sys.exit(str(exc))
