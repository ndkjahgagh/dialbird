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


def _load_forbidden_markers() -> tuple[bytes, ...]:
    data = json.loads(_GPL_MARKERS_CONFIG.read_text(encoding="utf-8"))
    markers = tuple(item.encode("ascii") for item in data["forbidden_gpl_markers"])
    if not markers:
        raise ValueError(f"Empty forbidden_gpl_markers in {_GPL_MARKERS_CONFIG}")
    return markers


FORBIDDEN = _load_forbidden_markers()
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


def check_native(data, filename, location, metadata):
    lower = data.lower()
    for marker in FORBIDDEN:
        if marker.lower() in lower:
            raise ValueError(f"{location}: prohibited media build marker {marker.decode()}")
    feat_match = ENABLED_FEATURES_RE.search(data)
    if feat_match:
        tokens = feat_match.group(1).decode("latin1", "ignore").split()
        if "gpl" in tokens:
            raise ValueError(f"{location}: prohibited mpv 'gpl' feature token in 'List of enabled features:'")
    if filename.lower().startswith("libmpv"):
        cfg_match = MPV_CONFIGURATION_RE.search(data)
        if cfg_match is None or b"-Dgpl=false" not in cfg_match.group(1):
            raise ValueError(f"{location}: missing positive LGPL evidence ('Configuration: ... -Dgpl=false')")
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
                  or path.suffix.lower() in (".jnilib", ".dylib", ".dll", ".exe", ".so")):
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-custom-seed", action="store_true")
    parser.add_argument("packages", type=Path, nargs="+")
    args = parser.parse_args()
    for package in args.packages:
        counts = Counter()
        locales = set()
        metadata = set()
        with zipfile.ZipFile(package) as archive:
            license_dir = LICENSE_DIRS.get(package.suffix.lower())
            if license_dir:
                entries = {entry.filename for entry in archive.infolist() if entry.file_size}
                required = set(LICENSE_FILES)
                if package.suffix.lower() in (".apk", ".aab"):
                    required |= ANDROID_EXTRA_LICENSE_FILES
                missing = {name for name in required if f"{license_dir}/{name}" not in entries}
                if missing:
                    raise ValueError(f"{package}: missing license files {sorted(missing)}")
            scan_archive(archive, package.name, counts, locales, metadata, allow_custom_seed=args.allow_custom_seed)
        if not counts["native"]:
            raise ValueError(f"{package}: no native entries scanned")
        if license_dir:
            if package.suffix.lower() == ".zip":
                # The portable jpackage image carries Compose tables but has no AppxManifest.xml.
                sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "windows/scripts"))
                from verify_windows_lgpl_release import verify_local
                verify_local(msix_path=package, allow_missing_dll=True)
            if not counts["Compose tables"] or (package.suffix.lower() != ".zip" and not counts["other resource tables/manifests"]):
                raise ValueError(f"{package}: release resources missing")
            if locales != RELEASE_LOCALES:
                raise ValueError(f"{package}: unexpected set of packaged Compose locales: {sorted(locales)}")
        print(f"{package.name}: " + ", ".join(f"{n} {k}" for k, n in sorted(counts.items())))
        for name, literal in sorted(metadata):
            print(f"  {name}: {literal}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        sys.exit(str(exc))
