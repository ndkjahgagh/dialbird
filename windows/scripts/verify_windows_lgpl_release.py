"""Verify Windows Desktop LGPL libmpv inventory, notices, MSIX payload, and companion source materials."""

import argparse
import io
import json
from pathlib import Path, PurePosixPath
import re
import sys
import tarfile
from urllib.parse import urlsplit
from zipfile import BadZipFile, ZipFile


REPO_ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(REPO_ROOT / "android/scripts"))
from release_common import require, sha256_bytes, sha256_stream as sha256, zip_members  # noqa: E402
from release_media import (  # noqa: E402
    ENABLED_FEATURES_RE,
    FORBIDDEN_NATIVE_MARKERS as FORBIDDEN_GPL_MARKERS,
    FOREIGN_WINDOWS_OFFER_FILES,
    LICENSE_FILES,
    find_forbidden_markers,
    verify_archive,
)

DEFAULT_LICENSES_DIR = REPO_ROOT / "android/app-desktop/src/main/resources/licenses"
INVENTORY_NAME = "WINDOWS-NATIVE-INVENTORY.json"
NOTICES_NAME = "THIRD-PARTY-NOTICES.txt"
OFFER_NAME = "WINDOWS-NATIVE-SOURCE-OFFER.txt"
FORBIDDEN_GPL_LICENSE_NAME = "GPL-3.0.txt"
DEFAULT_INVENTORY_PATH = DEFAULT_LICENSES_DIR / INVENTORY_NAME
DEFAULT_NOTICES_PATH = DEFAULT_LICENSES_DIR / NOTICES_NAME
DEFAULT_DLL_PATH = REPO_ROOT / "windows/.tools/mpv-lgpl/libmpv-2.dll"
EXPECTED_RELEASE_CHANNEL_URL = "https://github.com/ndkjahgagh/dialbird/releases"

REQUIRED_BASE_NOTICES = tuple(sorted(LICENSE_FILES))

# C02: statically linked LGPL library markers that MUST be accounted for in lgpl_components.
REQUIRED_LGPL_DLL_MARKERS = (
    (b"libmp3lame", "lame"),
    (b"libssh", "libssh"),
    (b"soxr_create:", "libsoxr"),
    (b"libiconv", "libiconv"),
    (b"ALSOFT_LOGLEVEL", "openal-soft"),
    (b"libplacebo", "libplacebo"),
    (b"libbluray", "libbluray"),
    (b"fribidi", "fribidi"),
)

# C02: mpv feature tokens -> notice term (None = OS/platform/internal feature requiring no separate third-party notice).
FEATURE_TOKEN_NOTICE_MAP = {
    "amf": None,
    "build-date": None,
    "cplugins": None,
    "cuda-hwaccel": None,
    "cuda-interop": None,
    "d3d-hwaccel": None,
    "d3d11": None,
    "d3d9-hwaccel": None,
    "debug": None,
    "dos-paths": None,
    "dxgi-debug-d3d11": None,
    "egl-angle": None,
    "egl-angle-win32": None,
    "ffmpeg": "ffmpeg",
    "ffnvcodec": None,
    "gl": None,
    "gl-dxinterop": None,
    "gl-dxinterop-d3d9": None,
    "gl-win32": None,
    "glob": None,
    "glob-win32": None,
    "iconv": "libiconv",
    "javascript": "mujs",
    "jpeg": "libjpeg-turbo",
    "lcms2": "lcms2",
    "libarchive": "libarchive",
    "libass": "libass",
    "libavdevice": "ffmpeg",
    "libbluray": "libbluray",
    "libcurl": "libcurl",
    "libplacebo": "libplacebo",
    "luajit": "luajit",
    "sdl2-gamepad": "sdl2",
    "shaderc": "shaderc",
    "sixel": "libsixel",
    "spirv-cross": "spirv-cross",
    "subrandr": "subrandr",
    "uchardet": "uchardet",
    "vaapi": "libva",
    "vaapi-win32": "libva",
    "vapoursynth": "vapoursynth",
    "vector": None,
    "vk-khr-display": None,
    "vulkan": None,
    "wasapi": None,
    "win32": None,
    "win32-desktop": None,
    "win32-smtc": None,
    "win32-threads": None,
    "zimg": "zimg",
    "zimg-st428": "zimg",
    "zlib": "zlib-ng",
}

# C02: external FFmpeg/static library markers that MUST be named in THIRD-PARTY-NOTICES.txt when present in the DLL.
EXTERNAL_LIB_NOTICE_MARKERS = (
    (b"libdav1d", "dav1d"),
    (b"libvpx", "libvpx"),
    (b"libaom", "libaom"),
    (b"libsvtav1", "svt-av1"),
    (b"SVT-AV1", "svt-av1"),
    (b"libmp3lame", "lame"),
    (b"libopus", "libopus"),
    (b"libvorbis", "libvorbis"),
    (b"libspeex", "libspeex"),
    (b"libwebp", "libwebp"),
    (b"libjxl", "libjxl"),
    (b"libopenmpt", "libopenmpt"),
    (b"libaribcaption", "libaribcaption"),
    (b"libuavs3d", "libuavs3d"),
    (b"OpenSSL ", "openssl"),
    (b"libxml2", "libxml2"),
    (b"zlib-ng", "zlib-ng"),
    (b"libjpeg-turbo", "libjpeg-turbo"),
    (b"libpng", "libpng"),
    (b"glslang", "glslang"),
    (b"oneVPL", "onevpl"),
    (b"libmysofa", "libmysofa"),
)

HEX_SHA256 = re.compile(r"[0-9a-f]{64}")
HEX_SHA256_ANYCASE = re.compile(r"[0-9a-fA-F]{64}")
TODO_MARKER_RE = re.compile(r"\btodo\b|todo\s*[:(]|release\s+blocker", re.IGNORECASE)
WINDOWS_DRIVE_RE = re.compile(r"^[A-Za-z]:")
MSIX_FOUR_PART_VERSION_RE = re.compile(r"^(\d+\.\d+\.\d+)\.\d+$")
FORBIDDEN_RUNTIME_DLL_SUBSTRINGS = (
    "libvlc",
    "libmpv",
    "avcodec",
    "avformat",
    "avfilter",
    "avutil",
    "avdevice",
    "swresample",
    "swscale",
    "x264",
    "x265",
    "rubberband",
    "fdk-aac",
    "fdk_aac",
    "dvdcss",
)


def verify_public_https_url(url_text, label):
    require(isinstance(url_text, str) and url_text, f"Missing {label}")
    require(not any(character.isspace() for character in url_text), f"Whitespace in {label}")
    parsed = urlsplit(url_text)
    require(
        parsed.scheme == "https"
        and parsed.hostname
        and not (parsed.username or parsed.password)
        and not (parsed.query or parsed.fragment),
        f"Use a public HTTPS {label} without credentials, query, or fragment",
    )
    return parsed


def verify_inventory(inventory):
    require(isinstance(inventory, dict), "Inventory root must be a JSON object")
    release_url = inventory.get("release_channel_url")
    verify_public_https_url(release_url, "release_channel_url")
    require(
        release_url == EXPECTED_RELEASE_CHANNEL_URL,
        f"Unexpected release_channel_url: {release_url!r}",
    )

    pattern = inventory.get("companion_source_archive_pattern")
    require(
        isinstance(pattern, str)
        and "{version}" in pattern
        and pattern.endswith(".zip")
        and "/" not in pattern
        and "\\" not in pattern
        and not any(ch.isspace() for ch in pattern),
        "Invalid companion_source_archive_pattern",
    )

    artifact = inventory.get("binary_artifact")
    require(isinstance(artifact, dict), "Missing binary_artifact in inventory")
    require(artifact.get("filename") == "libmpv-2.dll", "Expected binary_artifact.filename == 'libmpv-2.dll'")
    size_bytes = artifact.get("size_bytes")
    require(
        isinstance(size_bytes, int) and not isinstance(size_bytes, bool) and size_bytes > 0,
        "Invalid binary_artifact.size_bytes",
    )
    digest = artifact.get("sha256")
    require(isinstance(digest, str) and HEX_SHA256.fullmatch(digest), "Invalid lowercase 64-hex binary_artifact.sha256")
    require(artifact.get("linking") == "dynamic-dll", "Expected binary_artifact.linking == 'dynamic-dll'")
    for key in ("build_origin", "build_tag", "upstream_archive"):
        value = artifact.get(key)
        require(isinstance(value, str) and value and value.strip() == value, f"Invalid binary_artifact.{key}")
    require(artifact.get("configure_mode") == "-Dgpl=false", "Expected binary_artifact.configure_mode == '-Dgpl=false'")
    mpv_cfg = artifact.get("mpv_configuration")
    if mpv_cfg is not None:
        require(
            isinstance(mpv_cfg, str)
            and mpv_cfg.startswith("Configuration: ")
            and "-Dgpl=false" in mpv_cfg
            and "-Dgpl=true" not in mpv_cfg,
            "Invalid binary_artifact.mpv_configuration (must start with 'Configuration: ', include '-Dgpl=false', and omit '-Dgpl=true')",
        )

    notices = inventory.get("notices")
    require(
        isinstance(notices, list) and notices and len(notices) == len(set(notices)),
        "Invalid or duplicate notices list in inventory",
    )
    for name in notices:
        require(
            isinstance(name, str) and name and Path(name).name == name and "/" not in name and "\\" not in name,
            f"Invalid notice filename in inventory: {name!r}",
        )
        require(
            name.casefold() != FORBIDDEN_GPL_LICENSE_NAME.casefold(),
            f"Forbidden {FORBIDDEN_GPL_LICENSE_NAME} listed in inventory notices",
        )
    missing_base = set(REQUIRED_BASE_NOTICES) - set(notices)
    require(not missing_base, f"Missing required base notices in inventory: {sorted(missing_base)}")

    components = inventory.get("lgpl_components")
    require(isinstance(components, dict) and components, "Missing lgpl_components in inventory")
    for comp_name, comp in components.items():
        require(isinstance(comp_name, str) and comp_name, "Invalid component key in lgpl_components")
        require(isinstance(comp, dict), f"Invalid component object for {comp_name}")
        for field in ("version", "revision", "license", "upstream", "binary_marker"):
            val = comp.get(field)
            require(isinstance(val, str) and val and val.strip() == val, f"Invalid {comp_name}.{field} in inventory")
        require("LGPL" in comp["license"], f"Expected LGPL license for {comp_name}, got {comp['license']!r}")
        verify_public_https_url(comp["upstream"], f"{comp_name}.upstream")

    source_components = inventory.get("source_components")
    require(
        isinstance(source_components, list)
        and source_components
        and len(source_components) == len(set(source_components)),
        "Invalid or duplicate source_components list in inventory",
    )
    for item in source_components:
        require(isinstance(item, str) and item and item.strip() == item, f"Invalid source_components item: {item!r}")
    source_set = set(source_components)
    missing_comp_sources = set(components) - source_set
    require(not missing_comp_sources, f"source_components missing LGPL components: {sorted(missing_comp_sources)}")
    require("mpv-winbuild-recipe" in source_set, "source_components must include 'mpv-winbuild-recipe'")
    require("zhongfly-mpv-winbuild-lgpl" in source_set, "source_components must include 'zhongfly-mpv-winbuild-lgpl'")
    for comp_name, comp in components.items():
        if "-dirty" in comp["revision"]:
            allowed_dirty_keys = {f"{comp_name}-build-scripts", f"{comp_name}-patches"}
            require(
                bool(allowed_dirty_keys & source_set),
                f"Dirty revision {comp['revision']!r} for {comp_name} requires one of {sorted(allowed_dirty_keys)} in source_components",
            )
            if comp_name == "libplacebo":
                for sub_key in ("glad", "fast_float"):
                    require(
                        sub_key in source_set,
                        f"Dirty libplacebo revision requires {sub_key!r} in source_components",
                    )


def verify_notices_text(notices_text, inventory, label=NOTICES_NAME):
    require(isinstance(notices_text, str) and notices_text.strip(), f"{label} is empty")
    todo_hit = TODO_MARKER_RE.search(notices_text)
    require(
        todo_hit is None,
        f"{label} contains unresolved TODO or release blocker marker: {todo_hit.group(0) if todo_hit else ''!r}",
    )
    require(INVENTORY_NAME in notices_text, f"{label} must mention {INVENTORY_NAME}")
    require(
        inventory["release_channel_url"] in notices_text,
        f"{label} must mention release_channel_url {inventory['release_channel_url']}",
    )
    require(
        inventory["binary_artifact"]["build_tag"] in notices_text,
        f"{label} must mention build_tag {inventory['binary_artifact']['build_tag']}",
    )
    for comp_name, comp in inventory["lgpl_components"].items():
        require(
            comp["version"] in notices_text,
            f"{label} missing version {comp['version']!r} for component {comp_name}",
        )


def verify_notices_directory(notices_path, inventory):
    require(notices_path.is_file(), f"Missing notices file: {notices_path}")
    licenses_dir = notices_path.parent
    require(licenses_dir.is_dir(), f"Missing licenses directory: {licenses_dir}")
    for entry in licenses_dir.iterdir():
        require(
            entry.name.casefold() != FORBIDDEN_GPL_LICENSE_NAME.casefold(),
            f"Forbidden {FORBIDDEN_GPL_LICENSE_NAME} found in {licenses_dir}",
        )
    for name in inventory["notices"]:
        notice_file = licenses_dir / name
        require(
            notice_file.is_file() and notice_file.stat().st_size > 0,
            f"Missing or empty required notice file: {notice_file}",
        )
    sibling_inventory = licenses_dir / INVENTORY_NAME
    if sibling_inventory.is_file():
        sibling_data = json.loads(sibling_inventory.read_text(encoding="utf-8"))
        require(
            sibling_data == inventory,
            f"{sibling_inventory} differs from supplied inventory",
        )
    verify_notices_text(notices_path.read_text(encoding="utf-8"), inventory, label=str(notices_path))


def _raise_marker_hit(hit, label):
    if hit == "mpv-feature:gpl":
        raise ValueError(f"{label}: forbidden mpv 'gpl' feature token found in 'List of enabled features:'")
    if hit == "missing:-Dgpl=false":
        raise ValueError(f"{label}: missing positive LGPL evidence ('Configuration: ... -Dgpl=false')")
    raise ValueError(f"{label}: forbidden GPL/nonfree marker found: {hit}")


def verify_no_forbidden_gpl_markers(data, label="libmpv-2.dll", filename=""):
    for hit in find_forbidden_markers(data, filename=filename):
        _raise_marker_hit(hit, label)


def verify_dll_bytes(data, inventory, label="libmpv-2.dll", notices_text=None, *, media_already_verified=False):
    hits = () if media_already_verified else find_forbidden_markers(data, filename="libmpv-2.dll")
    for hit in hits:
        if hit != "missing:-Dgpl=false":
            _raise_marker_hit(hit, label)
    expected_size = inventory["binary_artifact"]["size_bytes"]
    require(len(data) == expected_size, f"{label}: DLL size mismatch ({len(data)} != {expected_size})")
    actual_sha = sha256_bytes(data)
    expected_sha = inventory["binary_artifact"]["sha256"].lower()
    require(actual_sha == expected_sha, f"{label}: DLL SHA-256 mismatch ({actual_sha} != {expected_sha})")

    # L223: require positive LGPL build evidence (-Dgpl=false) in mpv Configuration string.
    if "missing:-Dgpl=false" in hits:
        _raise_marker_hit("missing:-Dgpl=false", label)
    # H48: if inventory pins the exact mpv Configuration string, require byte-for-byte match in DLL.
    expected_cfg = inventory["binary_artifact"].get("mpv_configuration")
    if expected_cfg:
        require(
            expected_cfg.encode("utf-8") in data,
            f"{label}: pinned binary_artifact.mpv_configuration not found byte-for-byte in DLL",
        )

    for comp_name, comp in inventory["lgpl_components"].items():
        marker_bytes = comp["binary_marker"].encode("utf-8")
        require(
            marker_bytes in data,
            f"{label}: missing expected binary_marker {comp['binary_marker']!r} for {comp_name}",
        )

    # C02: fail if the DLL contains statically linked LGPL libraries missing from lgpl_components.
    lower_data = data.lower()
    for needle, comp_key in REQUIRED_LGPL_DLL_MARKERS:
        if needle.lower() in lower_data:
            require(
                comp_key in inventory["lgpl_components"],
                f"{label}: detected LGPL library {comp_key!r} (marker {needle.decode('ascii')!r}) missing from inventory lgpl_components",
            )

    # C02: when notices_text is supplied, verify all enabled mpv features and external codec libraries are covered.
    if notices_text is not None:
        lower_notices = notices_text.lower()
        for feat_match in ENABLED_FEATURES_RE.finditer(data):
            for token in feat_match.group(1).decode("latin1", "ignore").split():
                if token in FEATURE_TOKEN_NOTICE_MAP:
                    notice_term = FEATURE_TOKEN_NOTICE_MAP[token]
                    if notice_term is not None:
                        require(
                            notice_term in lower_notices,
                            f"{label}: enabled feature {token!r} requires {notice_term!r} in {NOTICES_NAME}",
                        )
                else:
                    require(
                        token.lower() in lower_notices,
                        f"{label}: unmapped enabled feature {token!r} is missing from {NOTICES_NAME}",
                    )
        for needle, notice_term in EXTERNAL_LIB_NOTICE_MARKERS:
            if needle.lower() in lower_data:
                require(
                    notice_term in lower_notices,
                    f"{label}: bundled library marker {needle.decode('ascii')!r} requires {notice_term!r} in {NOTICES_NAME}",
                )
    return actual_sha


def verify_dll_file(dll_path, inventory, notices_text=None):
    require(dll_path.is_file(), f"Missing Windows LGPL DLL: {dll_path}")
    actual_sha = verify_dll_bytes(dll_path.read_bytes(), inventory, label=str(dll_path), notices_text=notices_text)
    for comp_name, expected_digest in inventory.get("companion_dlls", {}).items():
        require(
            isinstance(comp_name, str)
            and re.fullmatch(r"[a-zA-Z0-9_.+-]+\.dll", comp_name)
            and comp_name.casefold() != "libmpv-2.dll"
            and isinstance(expected_digest, str)
            and HEX_SHA256_ANYCASE.fullmatch(expected_digest),
            f"Invalid companion_dlls inventory entry: {comp_name!r}",
        )
        comp_path = dll_path.parent / comp_name
        require(comp_path.is_file(), f"Missing companion DLL: {comp_path}")
        comp_bytes = comp_path.read_bytes()
        require(
            sha256_bytes(comp_bytes) == expected_digest.lower(),
            f"{comp_path}: companion DLL SHA-256 mismatch",
        )
        verify_no_forbidden_gpl_markers(comp_bytes, label=str(comp_path))
    return actual_sha


def _verify_msix_archive(archive, msix_path, inventory, require_offer=False, expected_offer=None, *, media_already_verified=False):
    members = zip_members(archive)
    for member in members:
        leaf_lower = PurePosixPath(member).name.casefold()
        require(
            leaf_lower != FORBIDDEN_GPL_LICENSE_NAME.casefold(),
            f"{msix_path.name}!/{member}: forbidden {FORBIDDEN_GPL_LICENSE_NAME} packaged in MSIX",
        )
        require(
            leaf_lower not in FOREIGN_WINDOWS_OFFER_FILES,
            f"{msix_path.name}!/{member}: forbidden foreign-OS source offer/inventory packaged in Windows archive",
        )
    prefix = "DialbirdDesktop/" if msix_path.suffix.lower() == ".zip" else ""
    require(all(member.startswith(prefix) and "\\" not in member and ".." not in member.split("/")
                and not member.startswith("/") for member in members), "Unexpected Windows package path")
    require(len(members) == len({name.casefold() for name in members}), "Duplicate Windows package path")
    inv_member = f"{prefix}licenses/{INVENTORY_NAME}"
    require(
        inv_member in members and archive.getinfo(inv_member).file_size > 0,
        f"{msix_path.name}: missing {inv_member}",
    )
    packaged_inventory = json.loads(archive.read(inv_member).decode("utf-8"))
    require(packaged_inventory == inventory, f"{msix_path.name}: packaged {inv_member} differs from inventory")
    for name in inventory["notices"]:
        lic_member = f"{prefix}licenses/{name}"
        require(
            lic_member in members and archive.getinfo(lic_member).file_size > 0,
            f"{msix_path.name}: missing or empty {lic_member}",
        )
    notices_member = f"{prefix}licenses/{NOTICES_NAME}"
    notices_text = archive.read(notices_member).decode("utf-8")
    verify_notices_text(
        notices_text,
        inventory,
        label=f"{msix_path.name}!/{notices_member}",
    )
    dll_member = prefix + inventory["binary_artifact"]["filename"]
    require(dll_member in members, f"{msix_path.name}: missing {dll_member}")
    verify_dll_bytes(
        archive.read(dll_member),
        inventory,
        label=f"{msix_path.name}!/{dll_member}",
        notices_text=notices_text,
        media_already_verified=media_already_verified,
    )
    companions = {name.casefold(): digest.lower() for name, digest in inventory.get("companion_dlls", {}).items()}
    allowed_launchers = {"applauncher.dll", "msvcp140.dll", "vcruntime140.dll", "vcruntime140_1.dll"}
    for member in sorted(members):
        normalized = member[len(prefix):]
        lower_member = normalized.casefold()
        if lower_member.endswith(".dll"):
            if member == dll_member:
                continue
            if lower_member.startswith("runtime/"):
                if not media_already_verified:
                    verify_no_forbidden_gpl_markers(archive.read(member), label=f"{msix_path.name}!/{member}")
                require(
                    lower_member.startswith("runtime/bin/"),
                    f"{msix_path.name}!/{member}: unexpected DLL outside runtime/bin/",
                )
                leaf_name = PurePosixPath(lower_member).name
                require(
                    not any(bad in leaf_name for bad in FORBIDDEN_RUNTIME_DLL_SUBSTRINGS),
                    f"{msix_path.name}!/{member}: unexpected media/prohibited DLL inside runtime/",
                )
                continue
            if lower_member in allowed_launchers:
                if not media_already_verified:
                    verify_no_forbidden_gpl_markers(archive.read(member), label=f"{msix_path.name}!/{member}")
                continue
            data = archive.read(member)
            if not media_already_verified:
                verify_no_forbidden_gpl_markers(data, label=f"{msix_path.name}!/{member}")
            require(lower_member in companions, f"{msix_path.name}!/{member}: unlisted DLL")
            require(sha256_bytes(data) == companions.pop(lower_member),
                    f"{msix_path.name}!/{member}: companion DLL SHA-256 mismatch")
    require(not companions, f"{msix_path.name}: missing companion DLLs {sorted(companions)}")

    offer_member = f"{prefix}licenses/{OFFER_NAME}"
    if require_offer:
        require(
            offer_member in members and archive.getinfo(offer_member).file_size > 0,
            f"{msix_path.name}: missing required {offer_member}",
        )
    if expected_offer is not None and offer_member in members:
        actual_offer = archive.read(offer_member).decode("utf-8").replace("\r\n", "\n")
        require(
            actual_offer == expected_offer.replace("\r\n", "\n"),
            f"{msix_path.name}: {offer_member} differs from expected source offer",
        )


def verify_msix(msix_path, inventory, require_offer=False, expected_offer=None, *, archive=None, media_already_verified=False):
    require(msix_path.is_file(), f"Missing MSIX package: {msix_path}")
    if archive is not None:
        _verify_msix_archive(
            archive, msix_path, inventory,
            require_offer=require_offer, expected_offer=expected_offer,
            media_already_verified=media_already_verified,
        )
        return
    with ZipFile(msix_path) as opened:
        _verify_msix_archive(
            opened, msix_path, inventory,
            require_offer=require_offer, expected_offer=expected_offer,
            media_already_verified=media_already_verified,
        )


def verify_local(
    inventory_path=DEFAULT_INVENTORY_PATH,
    notices_path=DEFAULT_NOTICES_PATH,
    dll_path=None,
    allow_missing_dll=False,
    msix_path=None,
    default_dll_path=DEFAULT_DLL_PATH,
    require_offer=False,
    *,
    skip_dll=False,
    archive=None,
    media_already_verified=False,
):
    require(inventory_path.is_file(), f"Missing Windows native inventory: {inventory_path}")
    inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    verify_inventory(inventory)
    verify_notices_directory(notices_path, inventory)
    notices_text = notices_path.read_text(encoding="utf-8")

    if not skip_dll:
        if dll_path is not None:
            verify_dll_file(dll_path, inventory, notices_text=notices_text)
        elif default_dll_path is not None and default_dll_path.is_file():
            verify_dll_file(default_dll_path, inventory, notices_text=notices_text)
        elif not allow_missing_dll:
            raise ValueError(f"Missing Windows LGPL DLL: {default_dll_path}")

    if msix_path is not None:
        verify_msix(
            msix_path, inventory,
            require_offer=require_offer,
            archive=archive,
            media_already_verified=media_already_verified,
        )
    return inventory


def verify_materials(
    materials_path,
    inventory,
    expected_sha,
    source_url,
    app_version=None,
    msix_path=None,
    require_msix_offer=False,
    write_offer_path=None,
):
    verify_inventory(inventory)
    require(
        isinstance(expected_sha, str) and HEX_SHA256_ANYCASE.fullmatch(expected_sha),
        "Expected a 64-character hexadecimal SHA-256 digest for companion materials",
    )
    expected_sha_lower = expected_sha.lower()
    parsed_url = verify_public_https_url(source_url, "materials source URL")

    allowed_versions = None
    if app_version is not None:
        require(
            isinstance(app_version, str)
            and app_version
            and app_version.strip() == app_version
            and "/" not in app_version
            and "\\" not in app_version
            and not any(ch.isspace() for ch in app_version),
            f"Invalid app_version: {app_version!r}",
        )
        normalized_version = MSIX_FOUR_PART_VERSION_RE.sub(r"\1", app_version)
        allowed_versions = {app_version, normalized_version} - {""}
        allowed_names = {
            inventory["companion_source_archive_pattern"].format(version=ver) for ver in allowed_versions
        }
        url_filename = PurePosixPath(parsed_url.path).name
        require(
            url_filename in allowed_names,
            f"Materials URL filename {url_filename!r} does not match expected {sorted(allowed_names)}",
        )

    require(materials_path.is_file(), f"Missing companion materials ZIP: {materials_path}")
    with materials_path.open("rb") as stream:
        actual_zip_sha = sha256(stream)
    require(
        actual_zip_sha == expected_sha_lower,
        f"Companion materials ZIP SHA-256 mismatch ({actual_zip_sha} != {expected_sha_lower})",
    )

    with ZipFile(materials_path) as archive:
        members = zip_members(archive)
        require("MANIFEST.json" in members, "Companion materials ZIP missing MANIFEST.json")
        manifest = json.loads(archive.read("MANIFEST.json").decode("utf-8"))
        require(isinstance(manifest, dict), "MANIFEST.json root must be a JSON object")
        if allowed_versions is not None:
            manifest_app_version = manifest.get("app_version")
            require(
                isinstance(manifest_app_version, str) and manifest_app_version in allowed_versions,
                f"MANIFEST.json app_version {manifest_app_version!r} does not match {sorted(allowed_versions)}",
            )

        manifest_bin_sha = manifest.get("binary_sha256")
        require(
            isinstance(manifest_bin_sha, str)
            and manifest_bin_sha.lower() == inventory["binary_artifact"]["sha256"].lower(),
            "MANIFEST.json binary_sha256 does not match inventory binary_artifact.sha256",
        )
        require(
            manifest.get("build_tag") == inventory["binary_artifact"]["build_tag"],
            "MANIFEST.json build_tag does not match inventory binary_artifact.build_tag",
        )

        manifest_components = manifest.get("lgpl_components")
        require(isinstance(manifest_components, dict), "MANIFEST.json missing lgpl_components object")
        require(
            set(manifest_components) == set(inventory["lgpl_components"]),
            "MANIFEST.json lgpl_components keys differ from inventory",
        )
        for comp_name, inv_comp in inventory["lgpl_components"].items():
            comp_entry = manifest_components[comp_name]
            if isinstance(comp_entry, str):
                comp_revision = comp_entry
            elif isinstance(comp_entry, dict) and isinstance(comp_entry.get("revision"), str):
                comp_revision = comp_entry["revision"]
                if "version" in comp_entry:
                    require(
                        comp_entry["version"] == inv_comp["version"],
                        f"MANIFEST.json version mismatch for {comp_name}",
                    )
                if "license" in comp_entry:
                    require(
                        comp_entry["license"] == inv_comp["license"],
                        f"MANIFEST.json license mismatch for {comp_name}",
                    )
            else:
                raise ValueError(f"Invalid MANIFEST.json lgpl_components entry for {comp_name}")
            require(
                comp_revision == inv_comp["revision"],
                f"MANIFEST.json revision mismatch for {comp_name}: {comp_revision!r} != {inv_comp['revision']!r}",
            )

        manifest_sources = manifest.get("sources")
        require(isinstance(manifest_sources, dict), "MANIFEST.json missing sources mapping")
        require(
            set(manifest_sources) == set(inventory["source_components"]),
            "MANIFEST.json sources differ from inventory source_components",
        )
        instructions = manifest.get("instructions")
        require(isinstance(instructions, dict), "MANIFEST.json missing instructions entry")

        entries = [("instructions", instructions), *manifest_sources.items()]
        verified = set()
        for label, entry in entries:
            require(
                isinstance(entry, dict)
                and isinstance(entry.get("path"), str)
                and isinstance(entry.get("sha256"), str)
                and HEX_SHA256_ANYCASE.fullmatch(entry["sha256"]),
                f"Invalid MANIFEST.json entry for {label}",
            )
            member = entry["path"]
            relative = PurePosixPath(member)
            require(
                member in members
                and relative.as_posix() == member
                and not relative.is_absolute()
                and ".." not in relative.parts
                and "." not in relative.parts
                and "\\" not in member
                and not WINDOWS_DRIVE_RE.match(member)
                and member != "MANIFEST.json",
                f"Invalid materials path {member!r}",
            )
            require(member not in verified, f"Materials path reused: {member}")
            verified.add(member)
            require(archive.getinfo(member).file_size > 0, f"Empty materials file: {member}")
            with archive.open(member) as stream:
                require(
                    sha256(stream) == entry["sha256"].lower(),
                    f"Materials file SHA-256 mismatch: {member}",
                )

            if label == "openal-soft":
                revision = inventory["lgpl_components"][label]["revision"]
                with ZipFile(io.BytesIO(archive.read(member))) as source:
                    require(source.comment == revision.encode("ascii"), "Unexpected OpenAL Soft git archive revision")
                    for required in ("alc/alc.cpp", "CMakeLists.txt", "COPYING"):
                        require(required in source.namelist() and source.getinfo(required).file_size > 0,
                                f"OpenAL Soft archive missing {required}")

        # H48: verify instructions do not reference the nonexistent 'ninja mpv-lgpl' target.
        inst_text = archive.read(instructions["path"]).decode("utf-8", "replace")
        require(
            "ninja mpv-lgpl" not in inst_text.lower(),
            f"{instructions['path']}: invalid build instruction 'ninja mpv-lgpl' (target does not exist; use compile-lgpl-libmpv.patch + ninja mpv)",
        )

        # H48: verify MANIFEST mpv_configuration matches pinned inventory configuration when present.
        inv_mpv_cfg = inventory["binary_artifact"].get("mpv_configuration")
        if inv_mpv_cfg:
            require(
                manifest.get("mpv_configuration") == inv_mpv_cfg,
                "MANIFEST.json mpv_configuration missing or does not match inventory binary_artifact.mpv_configuration",
            )

        # H48: verify the LGPL build overlay/recipe inside the companion archive actually configures -Dgpl=false
        # and removes --enable-gpl (rather than shipping an unpatched stock GPL recipe).
        lgpl_overlay_entry = manifest_sources.get("zhongfly-mpv-winbuild-lgpl") or manifest_sources.get("mpv-winbuild-recipe")
        if lgpl_overlay_entry:
            overlay_bytes = archive.read(lgpl_overlay_entry["path"])
            has_dgpl_false = False
            removes_enable_gpl = False
            has_active_enable_gpl = False
            try:
                with tarfile.open(fileobj=io.BytesIO(overlay_bytes), mode="r:*") as tf:
                    for tmember in tf.getmembers():
                        if not tmember.isfile():
                            continue
                        extracted = tf.extractfile(tmember)
                        if extracted is None:
                            continue
                        text = extracted.read().decode("utf-8", "ignore")
                        if "-Dgpl=false" in text:
                            has_dgpl_false = True
                        if tmember.name.endswith(".patch"):
                            if re.search(r"^-\s*--enable-gpl\b", text, re.M):
                                removes_enable_gpl = True
                        elif tmember.name.endswith("ffmpeg.cmake"):
                            if re.search(r"^\s*--enable-gpl\b", text, re.M):
                                has_active_enable_gpl = True
            except (tarfile.TarError, OSError) as exc:
                raise ValueError(
                    f"{lgpl_overlay_entry['path']}: invalid or unreadable LGPL build recipe archive: {exc}"
                ) from exc
            require(
                has_dgpl_false,
                f"{lgpl_overlay_entry['path']}: LGPL build recipe/overlay does not configure '-Dgpl=false'",
            )
            require(
                removes_enable_gpl or not has_active_enable_gpl,
                f"{lgpl_overlay_entry['path']}: LGPL build recipe/overlay still has active '--enable-gpl' without removing it",
            )

    offer = f"Windows LGPL corresponding source materials\n\n{source_url}\nSHA-256 {expected_sha_lower}\n"
    if write_offer_path is not None:
        write_offer_path.parent.mkdir(parents=True, exist_ok=True)
        write_offer_path.write_text(offer, encoding="utf-8", newline="\n")
    if msix_path is not None:
        verify_msix(msix_path, inventory, require_offer=require_msix_offer, expected_offer=offer)
    return offer


def verify_package_paths(inputs, outputs, staging=()):
    """Compare names and file identity, including junctions, short names and hard links."""
    checked = list(inputs)
    for reserved in staging:
        # A caller's sole source archive can otherwise disappear when a previous
        # app image or MSIX layout is cleaned, before publication even starts.
        root = str(reserved.resolve()).casefold()
        for path in (*checked, *outputs):
            resolved = path.resolve()
            if (any(str(p).casefold() == root for p in (resolved, *resolved.parents))
                    or (reserved.exists() and path.exists() and reserved.samefile(path))):
                raise ValueError(f"Package path {path} overlaps staging at {reserved}. Use distinct paths.")
    for output in outputs:
        canonical = str(output.resolve()).casefold()
        for path in checked:
            if (canonical == str(path.resolve()).casefold()
                    or (output.exists() and path.exists() and output.samefile(path))):
                raise ValueError(f"Package output {output} aliases {path}. Use distinct paths.")
        checked.append(output)


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--package-output", action="append", type=Path,
                        help="Check a package destination for conflicts before staging")
    parser.add_argument("--package-input", action="append", type=Path, default=[],
                        help="Input file that package destinations must preserve")
    parser.add_argument("--package-staging", action="append", type=Path, default=[],
                        help="File or directory replaced during package staging")
    parser.add_argument("--verify-local", action="store_true", help="Run Windows LGPL inventory/notices/DLL preflight")
    parser.add_argument(
        "--verify-materials",
        dest="verify_materials",
        type=Path,
        help="Verify companion Windows LGPL corresponding-source ZIP archive",
    )
    parser.add_argument("--inventory", type=Path, default=DEFAULT_INVENTORY_PATH)
    parser.add_argument("--notices", type=Path, default=DEFAULT_NOTICES_PATH)
    parser.add_argument("--dll", type=Path, default=None)
    parser.add_argument("--allow-missing-dll", action="store_true")
    parser.add_argument("--skip-local-dll", action="store_true",
                        help="Skip re-reading the on-disk DLL when already verified in an earlier step")
    parser.add_argument("--msix", type=Path, default=None)
    parser.add_argument("--verify-media", action="store_true",
                        help="Check media, nested JARs, licenses, and locales alongside the Windows package checks")
    parser.add_argument("--expected-sha256", default=None)
    parser.add_argument("--source-url", default=None)
    parser.add_argument("--app-version", default=None)
    parser.add_argument("--write-offer", type=Path, default=None)
    parser.add_argument("--expected-offer-file", type=Path, default=None,
                        help="Verify the packaged source offer matches a previously written offer file")
    parser.add_argument("--require-msix-offer", action="store_true")
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    if args.skip_local_dll and args.dll is not None:
        parser.error("--skip-local-dll cannot be combined with --dll")
    if args.verify_media and (not args.verify_local or not args.msix or args.msix.suffix.lower() not in (".zip", ".msix")):
        parser.error("--verify-media requires --verify-local and --msix <.msix|.zip>")
    if args.package_output:
        try:
            verify_package_paths(args.package_input, args.package_output, args.package_staging)
        except (OSError, RuntimeError, ValueError) as error:
            parser.exit(1, f"Unsafe Windows packaging paths: {error}\n")
        if not args.verify_local and args.verify_materials is None:
            return 0
    if not args.verify_local and args.verify_materials is None:
        parser.error("Specify --verify-local and/or --verify-materials <zip>")
    if args.require_msix_offer and args.msix is None:
        parser.error("--require-msix-offer requires --msix")
    if args.expected_offer_file is not None:
        if args.msix is None:
            parser.error("--expected-offer-file requires --msix")
        if args.verify_materials is not None:
            parser.error("--expected-offer-file cannot be combined with --verify-materials")
    if args.verify_materials is not None:
        if not args.expected_sha256 or not args.source_url:
            parser.error("--verify-materials requires --expected-sha256 and --source-url")

    try:
        if args.verify_local:
            inventory = verify_local(
                inventory_path=args.inventory,
                notices_path=args.notices,
                dll_path=args.dll,
                allow_missing_dll=args.allow_missing_dll,
                skip_dll=args.skip_local_dll,
            )
            print(
                f"Windows LGPL preflight passed: {len(inventory['lgpl_components'])} LGPL components, "
                f"{len(inventory['notices'])} notices verified."
            )
        else:
            require(args.inventory.is_file(), f"Missing Windows native inventory: {args.inventory}")
            inventory = json.loads(args.inventory.read_text(encoding="utf-8"))
            verify_inventory(inventory)

        expected_offer = None
        if args.verify_materials is not None:
            expected_offer = verify_materials(
                materials_path=args.verify_materials,
                inventory=inventory,
                expected_sha=args.expected_sha256,
                source_url=args.source_url,
                app_version=args.app_version,
                write_offer_path=args.write_offer,
            )
            print(
                f"Windows LGPL companion materials verified: {args.verify_materials.name} "
                f"(SHA-256 {args.expected_sha256.lower()})"
            )
        elif args.expected_offer_file is not None:
            require(args.expected_offer_file.is_file(), f"Missing expected offer file: {args.expected_offer_file}")
            expected_offer = args.expected_offer_file.read_text(encoding="utf-8")

        if args.msix is not None:
            if args.verify_media:
                # Require the staged inventory to match the repository inventory and scan the open archive once.
                require(inventory == verify_local(skip_dll=True),
                        "Staged inventory differs from the repository inventory")
                with ZipFile(args.msix) as archive:
                    verify_msix(
                        args.msix,
                        inventory,
                        require_offer=args.require_msix_offer,
                        expected_offer=expected_offer,
                        archive=archive,
                        media_already_verified=True,
                    )
                    verify_archive(archive, args.msix)
            else:
                verify_msix(
                    args.msix,
                    inventory,
                    require_offer=args.require_msix_offer,
                    expected_offer=expected_offer,
                )
    except (ValueError, KeyError, OSError, BadZipFile, tarfile.TarError, json.JSONDecodeError) as error:
        parser.exit(1, f"Windows LGPL release verification failed: {error}\n")
    return 0


if __name__ == "__main__":
    main()
