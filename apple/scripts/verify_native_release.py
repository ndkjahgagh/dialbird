"""Verify Apple release materials and inspect the exact IPAs supplied for upload."""

import argparse
import hashlib
import json
import mmap
import os
from pathlib import Path, PurePosixPath
import plistlib
import re
import shutil
import subprocess
import tempfile
from urllib.parse import urlsplit
from zipfile import BadZipFile, ZipFile


INVENTORY_NAME = "APPLE-NATIVE-INVENTORY.json"
OFFER_NAME = "NATIVE-SOURCE-OFFER.txt"
PLATFORMS = {"ios": "iphoneos", "tvos": "appletvos"}
FRAMEWORK_OBJECT = re.compile(r"/([^/]+)\.framework/[^/(]+\(")
SWIFTPM_ARTIFACT = re.compile(r"/SourcePackages/artifacts/[^/]+/([^/]+)/")
ARCHIVE_OBJECT = re.compile(r"/([^/]+)\.a\(")
OBJECT_ENTRY = re.compile(r"^\[\s*\d+\]\s+(.+)$")
SWIFT_BINARY_TARGET = re.compile(
    r'\.binaryTarget\(\s*name:\s*"([^"]+)",\s*url:\s*"([^"]+)",\s*checksum:\s*"([^"]+)"\s*\)'
)
EXPECTED_APPLE_LOCALES = {
    "ar", "de", "el", "en", "es", "fr", "hi", "it", "ja",
    "ko", "nl", "pl", "pt-BR", "ru", "sv", "tr", "uk", "zh-Hans",
}
UNTRANSLATABLE_APPLE_KEYS = {
    "privacy_policy_url", "player_aspect_16_9", "player_aspect_4_3", "source_mac_placeholder",
}
PROSE_KEYS_REQUIRING_TRANSLATION = {
    "onboarding_welcome_body_1", "modules_at_least_one_required",
    "plex_connected_toast", "plex_disconnected_toast", "plex_endpoint_unreachable",
    "plex_err_auth_failed", "plex_err_direct_stream_rejected", "plex_err_home_switch_failed",
    "plex_err_no_server_found", "plex_err_pin_expired", "plex_err_playback_failed",
    "plex_not_connected", "companion_title", "player_start_over",
    "home_plex_downloads", "vod_offline_downloads_title", "settings_dvr_smb_status_off",
    "settings_plex_av_title", "vod_downloads_tvos_cache_warning",
}
NON_LATIN_LOCALES = {"ar", "el", "hi", "ja", "ko", "ru", "uk", "zh-Hans"}
XML_ENTITY_RE = re.compile(r"&#x?[0-9a-fA-F]+;")
FMT_TOKEN_RE = re.compile(r"%\d+\$[@a-zA-Z]+|%[@a-zA-Z]")
SWIFT_LOC_KEY_RE = re.compile(
    r'(?:\bloc|\bpluralLoc|\bplural|\bformatString|\bappleString|\bstringResource|\bNSLocalizedString|\blocalized)\(\s*"([a-z][a-z0-9_]+)"'
    r'|String\(localized:\s*"([a-z][a-z0-9_]+)"'
)
TOPSHELF_MAX_XCSTRINGS_BYTES = 65536
SHARED_KOTLIN_MODULES = ("core-data", "core-model", "core-player-api", "core-vm")
REQUIRED_APPLE_LICENSES = (
    "Apache-2.0.txt",
    "LGPL-2.1.txt",
    "LGPL-3.0.txt",
    "LGPL-3.0-GPL-reference.txt",
    "OFL-IBM-Plex-Sans.txt",
    "THIRD-PARTY-NOTICES.txt",
)
ATS_OVERRIDE_KEYS = {
    "NSAllowsArbitraryLoadsForMedia",
    "NSAllowsArbitraryLoadsInWebContent",
    "NSAllowsLocalNetworking",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def sha256(stream):
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(1024 * 1024), b""):
        digest.update(chunk)
    return digest.hexdigest()


def zip_members(archive):
    members = [item.filename for item in archive.infolist() if not item.is_dir()]
    require(len(members) == len(set(members)), "ZIP contains duplicate file names")
    return set(members)


def verify_materials(path, inventory, revision, expected_sha, source_url):
    url = urlsplit(source_url)
    require(url.scheme == "https" and url.hostname and not (url.username or url.password)
            and not (url.query or url.fragment), "Use a public HTTPS materials URL without credentials")
    require(not any(character.isspace() for character in source_url), "Whitespace in materials URL")
    with path.open("rb") as stream:
        require(sha256(stream) == expected_sha.lower(), "Native materials ZIP SHA-256 mismatch")
    with ZipFile(path) as archive:
        members = zip_members(archive)
        manifest = json.loads(archive.read("MANIFEST.json"))
        require(manifest["app_revision"] == revision, "Native materials target a different app revision")
        require(manifest["packages"] == inventory["packages"], "Native materials package versions differ")
        require(manifest["package_revisions"] == inventory["package_revisions"],
                "Native materials package revisions differ")
        require(set(manifest["sources"]) == set(inventory["source_components"]),
                "Native materials source inventory differs")
        require(set(manifest["relink"]) == set(PLATFORMS), "Expected iOS and tvOS relink materials")
        reviews = manifest["distribution_reviews"]
        require(set(reviews) == set(inventory.get("distribution_reviews", [])),
                "Expected all component distribution review records")
        entries = [
            manifest["instructions"],
            *manifest["sources"].values(),
            *manifest["relink"].values(),
            *reviews.values(),
        ]
        verified = set()
        for entry in entries:
            member = entry["path"]
            relative = PurePosixPath(member)
            require(member in members and relative.as_posix() == member and not relative.is_absolute()
                    and ".." not in relative.parts and "\\" not in member and member != "MANIFEST.json",
                    f"Invalid materials path {member!r}")
            require(member not in verified, f"Materials path reused: {member}")
            verified.add(member)
            require(archive.getinfo(member).file_size > 0, f"Empty materials file: {member}")
            with archive.open(member) as stream:
                require(sha256(stream) == entry["sha256"], f"Materials file SHA-256 mismatch: {member}")
    return f"Apple native source and relink materials\n\n{source_url}\nSHA-256 {expected_sha.lower()}\n"


def verify_package_pins(path, inventory):
    resolved = json.loads(path.read_text(encoding="utf-8"))
    pins = {pin["identity"]: pin["state"]["version"] for pin in resolved["pins"]}
    sources = {pin["identity"]: pin["location"] for pin in resolved["pins"]}
    test_only = set(inventory.get("build_only_packages", []))
    if "swift-atomics" in pins and "swift-atomics" in test_only:
        require(sources["swift-atomics"].removesuffix(".git") == "https://github.com/apple/swift-atomics",
                "Unexpected Swift Atomics package origin")
    native_pins = {name: version for name, version in pins.items() if name not in test_only}
    require(native_pins == inventory["packages"], "Resolved SwiftPM packages do not match the native inventory")
    revisions = {pin["identity"]: pin["state"]["revision"] for pin in resolved["pins"]
                 if pin["identity"] not in test_only}
    require(revisions == inventory["package_revisions"], "Resolved SwiftPM source revisions differ")


def verify_mpv_artifacts(path, inventory):
    manifest = path.read_text(encoding="utf-8")
    resolved = {name: {"url": url, "sha256": digest} for name, url, digest in SWIFT_BINARY_TARGET.findall(manifest)}
    expected = inventory["binary_artifacts"]
    require(set(expected) == set(inventory["static_artifacts"]), "MPVKit artifact inventory is incomplete")
    for name, artifact in expected.items():
        require(resolved.get(name) == artifact, f"Resolved SwiftPM artifact does not match the inventory: {name}")


def verify_link_map(path, inventory):
    allowed = set(inventory["static_artifacts"]) | set(inventory["frameworks"])
    allowed.update(("libMPVKit", "lib_MPVKit", "lib_FFmpeg"))
    known_names = {name.casefold(): name for name in allowed}
    developer_dir = os.environ.get("DEVELOPER_DIR")
    toolchain = Path(developer_dir).resolve() if developer_dir else None
    linked = set()
    reading_objects = False
    with path.open("r", encoding="utf-8", errors="surrogateescape") as stream:
        for raw_line in stream:
            line = raw_line.rstrip("\r\n")
            if line == "# Object files:":
                reading_objects = True
            elif line == "# Sections:" or (line.startswith("#") and reading_objects):
                break
            elif reading_objects and (match := OBJECT_ENTRY.match(line)):
                obj = match[1]
                for package in inventory.get("build_only_packages", []):
                    marker = package.casefold().replace("-", "")
                    require(marker not in obj.casefold().replace("-", ""),
                            f"Build-only Swift package was linked into the application: {package}")
                artifact = SWIFTPM_ARTIFACT.search(obj) or FRAMEWORK_OBJECT.search(obj) or ARCHIVE_OBJECT.search(obj)
                if artifact:
                    archive = obj.split("(", 1)[0]
                    if toolchain and archive.startswith("/") and Path(archive).resolve().is_relative_to(toolchain):
                        continue
                    name = artifact[1]
                    linked.add(known_names.get(name.casefold(), name))
    require("Libmpv" in linked, "No static Libmpv objects in the application link map")
    require(linked <= allowed, f"Uninventoried link-map artifacts: {sorted(linked - allowed)}")
    return sorted(linked)


def resolve_apple_tool_commands(tool, *args, which=shutil.which, developer_dir=None):
    """Build ordered tool invocation candidates with xcrun fallback for otool, nm, and dwarfdump."""
    dev_dir = developer_dir if developer_dir is not None else os.environ.get("DEVELOPER_DIR")
    candidates = []

    def add(cmd):
        key = tuple(str(part) for part in cmd)
        if not any(tuple(str(part) for part in existing) == key for existing in candidates):
            candidates.append(cmd)

    xcrun = which("xcrun")
    direct = which(tool)
    dev_tools = []
    if dev_dir:
        dev_root = Path(dev_dir)
        for rel in (
            Path("Toolchains/XcodeDefault.xctoolchain/usr/bin") / tool,
            Path("usr/bin") / tool,
        ):
            candidate = dev_root / rel
            if candidate.is_file():
                dev_tools.append(str(candidate))

    if dev_dir:
        add([xcrun or "xcrun", tool, *args])
        for dev_tool in dev_tools:
            add([dev_tool, *args])
        if direct:
            add([direct, *args])
    else:
        if direct:
            add([direct, *args])
        add([xcrun or "xcrun", tool, *args])

    return candidates


def run_apple_tool(tool, *args, runner=subprocess.check_output, which=shutil.which, developer_dir=None):
    """Run an Apple Mach-O inspection tool (otool, nm, dwarfdump) with xcrun fallback."""
    candidates = resolve_apple_tool_commands(tool, *args, which=which, developer_dir=developer_dir)
    last_error = None
    for cmd in candidates:
        try:
            return runner(cmd, text=True)
        except (FileNotFoundError, subprocess.CalledProcessError) as error:
            last_error = error
    raise last_error


def macho_identity(binary, members, bundle, tool_runner=run_apple_tool):
    uuid_output = tool_runner("dwarfdump", "--uuid", binary)
    uuids = sorted(re.findall(r"UUID: ([0-9A-Fa-f-]+) \(([^)]+)\)", uuid_output))
    require(uuids, f"Missing Mach-O UUID for {binary.name}")
    linked = tool_runner("otool", "-L", binary)
    dependencies = sorted(line.strip().split(" (", 1)[0] for line in linked.splitlines()
                          if " (compatibility version " in line)
    for dependency in dependencies:
        system = dependency.startswith(("/System/Library/", "/usr/lib/"))
        embedded = dependency.startswith("@rpath/") and (
            f"{bundle}/Frameworks/{dependency.removeprefix('@rpath/')}" in members
        )
        require(system or embedded, f"Unexpected Mach-O dependency {dependency!r}")
    return uuids, dependencies


def verify_gc_helper_binary(binary, *, debug):
    # Also catch a linked helper that was hidden from the public ObjC header or export table.
    with binary.open("rb") as stream, mmap.mmap(stream.fileno(), 0, access=mmap.ACCESS_READ) as image:
        require(image.find(b"DialbirdAppleContainer") >= 0, f"Missing DialbirdCore class metadata in {binary}")
        require((image.find(b"AppleRuntimeGcHelper") >= 0) == debug,
                f"Unexpected AppleRuntimeGcHelper presence in {binary} (expected {debug})")


def verify_core_framework(path, configuration, tool_runner=run_apple_tool):
    """Check both CI simulator Debug or device Release slices before Xcode consumes them."""
    require(configuration in ("debug", "release"), "Expected debug or release")
    debug = configuration == "debug"
    variant = "simulator" if debug else ""
    libraries = plistlib.loads((path / "Info.plist").read_bytes())["AvailableLibraries"]
    require(len(libraries) == 2 and {lib["SupportedPlatform"] for lib in libraries} == set(PLATFORMS),
            "Expected exactly one iOS and one tvOS slice")
    for lib in libraries:
        platform = lib["SupportedPlatform"]
        identifier = f"{platform}-arm64" + ("-simulator" if debug else "")
        require(lib["LibraryIdentifier"] == identifier and lib["LibraryPath"] == "DialbirdCore.framework"
                and lib["SupportedArchitectures"] == ["arm64"] and lib.get("SupportedPlatformVariant", "") == variant,
                f"Unexpected {configuration} slice for {platform}: {lib}")
        framework = path / identifier / "DialbirdCore.framework"
        binary = framework / "DialbirdCore"
        verify_gc_helper_binary(binary, debug=debug)
        header = (framework / "Headers/DialbirdCore.h").read_text(encoding="utf-8")
        exports = tool_runner("nm", "-gU", binary)
        for source, contents in (("header", header), ("exports", exports)):
            require("DialbirdAppleContainer" in contents, f"Missing DialbirdAppleContainer in {identifier} {source}")
            require(("AppleRuntimeGcHelper" in contents) == debug,
                    f"Unexpected AppleRuntimeGcHelper presence in {identifier} {source} (expected {debug})")


def _extract_xcstrings_texts(loc_obj):
    if not isinstance(loc_obj, dict):
        return []
    su = (loc_obj.get("stringUnit") or {}).get("value", "")
    if su != "":
        return [su]
    plural_map = (loc_obj.get("variations") or {}).get("plural") or {}
    if isinstance(plural_map, dict):
        return [
            (form_obj.get("stringUnit") or {}).get("value", "")
            for form_obj in plural_map.values()
            if isinstance(form_obj, dict)
        ]
    return []


def _verify_xcstrings_catalog(xc_path):
    require(xc_path.is_file() and xc_path.stat().st_size > 0, f"Missing or empty string catalog: {xc_path}")
    xc = json.loads(xc_path.read_text(encoding="utf-8"))
    strings = xc.get("strings", {})
    require(isinstance(strings, dict) and bool(strings), f"Empty or invalid string catalog: {xc_path}")

    missing_locales = []
    xml_entity_hits = []
    untranslated_prose = []
    for key, entry in strings.items():
        if key in UNTRANSLATABLE_APPLE_KEYS:
            continue
        locs_map = entry.get("localizations", {})
        miss = EXPECTED_APPLE_LOCALES - set(locs_map.keys())
        if miss:
            missing_locales.append(f"{key}: missing {sorted(miss)}")
        for loc, loc_obj in locs_map.items():
            for val in _extract_xcstrings_texts(loc_obj):
                if XML_ENTITY_RE.search(val):
                    xml_entity_hits.append(f"{key}[{loc}]={val!r}")
        en_obj = locs_map.get("en") or {}
        en_plural = (en_obj.get("variations") or {}).get("plural") or {}
        if en_plural:
            en_other = ((en_plural.get("other") or {}).get("stringUnit") or {}).get("value", "").strip()
            en_words = re.findall(r"[A-Za-z]{2,}", FMT_TOKEN_RE.sub(" ", en_other))
            for loc in sorted(EXPECTED_APPLE_LOCALES - {"en"}):
                loc_plural = ((locs_map.get(loc) or {}).get("variations") or {}).get("plural") or {}
                if not loc_plural:
                    untranslated_prose.append(f"{key}[{loc}] (empty plural variations)")
                    continue
                for form_name, form_obj in loc_plural.items():
                    val = ((form_obj or {}).get("stringUnit") or {}).get("value", "").strip()
                    if not val:
                        untranslated_prose.append(f"{key}[{loc}.{form_name}] (empty)")
                    elif form_name == "other" and en_other and val == en_other and (
                        len(en_words) >= 4 or key in PROSE_KEYS_REQUIRING_TRANSLATION
                    ):
                        untranslated_prose.append(f"{key}[{loc}.{form_name}]={val!r}")
        else:
            en_val = ((en_obj.get("stringUnit") or {}).get("value", "")).strip()
            en_words = re.findall(r"[A-Za-z]{2,}", FMT_TOKEN_RE.sub(" ", en_val))
            for loc in sorted(EXPECTED_APPLE_LOCALES - {"en"}):
                val = ((locs_map.get(loc) or {}).get("stringUnit") or {}).get("value", "").strip()
                if not val:
                    untranslated_prose.append(f"{key}[{loc}] (empty)")
                elif val == en_val and (
                    len(en_words) >= 4
                    or key in PROSE_KEYS_REQUIRING_TRANSLATION
                    or (key == "settings_backup_json_label" and loc in NON_LATIN_LOCALES)
                ):
                    untranslated_prose.append(f"{key}[{loc}]={val!r}")

    require(not missing_locales, f"Missing Apple locales in {xc_path.name}: {missing_locales[:15]}")
    require(not xml_entity_hits, f"Literal XML numeric entities found in {xc_path.name}: {xml_entity_hits[:15]}")
    require(not untranslated_prose, f"Untranslated English prose found in non-en Apple locales in {xc_path.name}: {untranslated_prose[:20]}")
    return strings


def _extract_kotlin_enum_keys(text):
    """Extract lowercased UPPER_SNAKE_CASE entry names declared in Kotlin `enum class` blocks."""
    keys = set()
    for match in re.finditer(r"\benum\s+class\s+[A-Za-z_]\w*[^{;]*\{", text):
        idx = match.end()
        depth = 1
        body_chars = []
        while idx < len(text) and depth > 0:
            ch = text[idx]
            if ch == "{":
                depth += 1
            elif ch == "}":
                depth -= 1
                if depth == 0:
                    break
            if depth == 1:
                body_chars.append(ch)
            idx += 1
        entries_section = "".join(body_chars).split(";", 1)[0]
        # Strip line and block comments so commented names do not count as live enum keys.
        entries_section = re.sub(r"//[^\n]*|/\*.*?\*/", " ", entries_section, flags=re.S)
        for name in re.findall(r"\b([A-Z][A-Z0-9_]+)\b", entries_section):
            keys.add(name.lower())
    return keys


def find_unused_catalog_keys(apple_root, strings):
    """List catalog keys named by neither the Apple app nor the Kotlin compiled into DialbirdCore.

    Swift sources contribute quoted lowercase key literals (and plists contribute tokens).
    Shared Kotlin modules contribute enum constants (e.g. VmStringKey / VmPluralKey / SyncStringKey)
    plus quoted key literals inside appleMain bridges, deliberately ignoring Room @Entity / SQL
    table names in commonMain/nativeMain so dead catalog entries cannot masquerade as used.
    Without the Kotlin tree the answer would be incomplete, so nothing is reported.
    """
    android_root = apple_root.parent / "android"
    if not android_root.is_dir():
        return []
    named = set()
    for folder in ("Dialbird", "DialbirdTopShelf"):
        for swift_path in (apple_root / folder).rglob("*.swift"):
            text = swift_path.read_text(encoding="utf-8")
            named.update(re.findall(r'"([a-z][a-z0-9_]+)"', text))
        for plist_path in (apple_root / folder).rglob("*.plist"):
            named.update(re.findall(r"[a-z0-9_]+", plist_path.read_text(encoding="utf-8").lower()))
    for module in SHARED_KOTLIN_MODULES:
        for source_set in ("commonMain", "nativeMain", "appleMain"):
            src_dir = android_root / module / "src" / source_set
            if not src_dir.is_dir():
                continue
            for kt_path in src_dir.rglob("*.kt"):
                text = kt_path.read_text(encoding="utf-8")
                named.update(_extract_kotlin_enum_keys(text))
                if source_set == "appleMain":
                    named.update(re.findall(r'"([a-z][a-z0-9_]+)"', text))
    return sorted(key for key in strings if key.lower() not in named)


def verify_static(apple_root):
    root = Path(apple_root)
    xc_path = root / "Dialbird/Resources/Localizable.xcstrings"
    strings = _verify_xcstrings_catalog(xc_path)

    tvos_warn_el = (
        (strings.get("vod_downloads_tvos_cache_warning") or {})
        .get("localizations", {})
        .get("el", {})
        .get("stringUnit", {})
        .get("value", "")
        .strip()
    )
    require(
        tvos_warn_el != "Το tvOS αποθηκεύει στοιχεία εκτός σύνδεσης σε προσωρινή μνήμη cache.",
        f"Truncated Greek tvOS offline cache warning lacks storage-eviction clause: {tvos_warn_el}",
    )

    topshelf_xc_path = root / "DialbirdTopShelf/Resources/TopShelf.xcstrings"
    topshelf_strings = _verify_xcstrings_catalog(topshelf_xc_path)
    require(
        topshelf_xc_path.stat().st_size <= TOPSHELF_MAX_XCSTRINGS_BYTES,
        f"TopShelf.xcstrings is unexpectedly large ({topshelf_xc_path.stat().st_size} bytes > {TOPSHELF_MAX_XCSTRINGS_BYTES}); keep only TopShelf keys",
    )
    for key, entry in topshelf_strings.items():
        require(
            key in strings and entry == strings[key],
            f"TopShelf.xcstrings key {key!r} does not match Localizable.xcstrings",
        )

    used_keys = set()
    topshelf_used_keys = set()
    for swift_path in sorted(root.rglob("*.swift")):
        rel_parts = swift_path.relative_to(root).parts
        if any(part in {"build", "DerivedData", "Frameworks"} for part in rel_parts):
            continue
        text = swift_path.read_text(encoding="utf-8")
        require("allowAirPlay" not in text and "Int64(bitPattern: Unmanaged" not in text,
                f"Disallowed tvOS/unsafe API in {swift_path}")
        is_topshelf = rel_parts[0] == "DialbirdTopShelf"
        for match in SWIFT_LOC_KEY_RE.finditer(text):
            key = match.group(1) or match.group(2)
            used_keys.add(key)
            if is_topshelf:
                topshelf_used_keys.add(key)
    missing_keys = sorted(used_keys - set(strings.keys()))
    require(not missing_keys, f"Missing Apple localization keys: {missing_keys}")
    missing_topshelf_keys = sorted(topshelf_used_keys - set(topshelf_strings.keys()))
    require(not missing_topshelf_keys, f"Missing TopShelf localization keys in TopShelf.xcstrings: {missing_topshelf_keys}")

    gpl_files = [str(p) for p in sorted(root.rglob("*")) if p.is_file() and p.name.casefold() == "gpl-3.0.txt"]
    require(not gpl_files, f"GPL-3.0.txt must not be present in apple/: {gpl_files}")

    for plist_name in ("Info-iOS.plist", "Info-tvOS.plist"):
        ats = plistlib.loads((root / "Dialbird" / plist_name).read_bytes()).get("NSAppTransportSecurity") or {}
        if ats.get("NSAllowsArbitraryLoads") is True:
            require(
                not (ATS_OVERRIDE_KEYS & set(ats)),
                f"{plist_name}: NSAllowsArbitraryLoads=true must not be combined with {sorted(ATS_OVERRIDE_KEYS)}: {ats}",
            )
        else:
            require(
                ats.get("NSAllowsLocalNetworking") is True,
                f"{plist_name}: NSAppTransportSecurity must enable NSAllowsArbitraryLoads or NSAllowsLocalNetworking: {ats}",
            )

    lic_dir = root / "Dialbird/Resources/Licenses"
    inventory_path = lic_dir / INVENTORY_NAME
    require(inventory_path.is_file() and inventory_path.stat().st_size > 0,
            f"Missing or empty Apple native inventory: {inventory_path}")
    inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    inventory_notices = inventory.get("notices")
    require(isinstance(inventory_notices, list) and bool(inventory_notices),
            f"Missing or empty notices list in Apple native inventory: {inventory_path}")
    require(bool(inventory.get("source_components")),
            f"Missing or empty source_components in Apple native inventory: {inventory_path}")

    required_lics = tuple(dict.fromkeys((*REQUIRED_APPLE_LICENSES, *inventory_notices)))
    for req in required_lics:
        require(isinstance(req, str) and Path(req).name == req, f"Invalid Apple notice filename in inventory: {req!r}")
        lic_path = lic_dir / req
        require(lic_path.is_file() and lic_path.stat().st_size > 0,
                f"Missing or empty required Apple licence asset: {lic_path}")

    project_text = (root / "project.yml").read_text(encoding="utf-8")
    if (root.parent / "android").is_dir():
        for rel_asset in re.findall(r"^\s*-\s*path:\s*(\.\./\S+)\s*$", project_text, flags=re.M):
            resolved_asset = (root / rel_asset).resolve()
            require(
                resolved_asset.is_file() and resolved_asset.stat().st_size > 0,
                f"apple/project.yml references missing or empty shared asset: {rel_asset}",
            )
    for name, version in (inventory.get("packages") or {}).items():
        require(f'exactVersion: "{version}"' in project_text,
                f"apple/project.yml is missing exactVersion pin {version!r} for package {name!r}")
    topshelf_block_match = re.search(
        r"(?ms)^  DialbirdTopShelf:\n(.*?)(?=^  \S|\Z)",
        project_text,
    )
    if topshelf_block_match:
        topshelf_block = topshelf_block_match.group(1)
        require(
            "Dialbird/Resources/Localizable.xcstrings" not in topshelf_block,
            "DialbirdTopShelf must embed DialbirdTopShelf/Resources/TopShelf.xcstrings, not full Localizable.xcstrings",
        )
        require(
            "DialbirdTopShelf/Resources/TopShelf.xcstrings" in topshelf_block,
            "DialbirdTopShelf is missing DialbirdTopShelf/Resources/TopShelf.xcstrings in apple/project.yml",
        )

    provenance = inventory.get("source_provenance")
    require(isinstance(provenance, dict) and bool(provenance),
            f"Missing or empty source_provenance in Apple native inventory: {inventory_path}")
    missing_provenance = sorted(set(inventory["source_components"]) - set(provenance.keys()))
    require(not missing_provenance,
            f"Inventory source_provenance is missing entries for source_components: {missing_provenance}")
    reference_exemptions = inventory.get("reference_exemptions") or {}
    require(isinstance(reference_exemptions, dict),
            f"Inventory reference_exemptions must be a JSON object: {inventory_path}")
    for comp, meta in provenance.items():
        require(isinstance(meta, dict), f"Inventory source_provenance.{comp} must be an object")
        refs = meta.get("references")
        require(isinstance(refs, list), f"Inventory source_provenance.{comp}.references must be a list")
        valid_refs = [ref for ref in refs if isinstance(ref, str) and ref.strip()]
        require(len(valid_refs) == len(refs),
                f"Inventory source_provenance.{comp}.references contains blank or non-string items")
        if not valid_refs:
            exemption = reference_exemptions.get(comp)
            require(
                isinstance(exemption, str) and bool(exemption.strip()),
                f"Inventory source_provenance.{comp} has empty references without explicit reference_exemptions entry",
            )

    # M216: App Store Guideline 5.1.1(i) — privacy_policy_url must be referenced in Apple Swift UI sources.
    if (root / "Dialbird/Sources").is_dir() and "privacy_policy_url" in strings:
        require(
            "privacy_policy_url" in used_keys,
            "Apple Swift UI sources must reference 'privacy_policy_url' (App Store Guideline 5.1.1(i))",
        )

    # M265: Every VmStringKey / VmPluralKey from core-vm Strings.kt must exist in Localizable.xcstrings.
    strings_kt = root.parent / "android/core-vm/src/commonMain/kotlin/com/dialbird/app/vm/core/Strings.kt"
    if strings_kt.is_file():
        sk_text = strings_kt.read_text(encoding="utf-8")
        missing_vm_keys = []
        for enum_name in ("VmStringKey", "VmPluralKey"):
            m_enum = re.search(rf"enum class {enum_name}\s*\{{(.*?)\}}", sk_text, re.S)
            if m_enum:
                for entry in re.findall(r"\b([A-Z][A-Z0-9_]+)\b", m_enum.group(1)):
                    key_lower = entry.lower()
                    if key_lower not in strings:
                        missing_vm_keys.append(key_lower)
        require(
            not missing_vm_keys,
            f"Localizable.xcstrings is missing VmStringKey/VmPluralKey entries: {sorted(missing_vm_keys)}",
        )

    unused_keys = find_unused_catalog_keys(root, strings)
    require(
        not unused_keys,
        f"Localizable.xcstrings has keys that no Apple Swift or shared Kotlin source names: {unused_keys[:20]}",
    )

    # H46: Validate PrivacyInfo.xcprivacy manifests for app, TopShelf extension, and DialbirdCore framework.
    if (root / "Dialbird/Sources").is_dir() and (root / "project.yml").is_file():
        privacy_specs = [
            (
                root / "Dialbird/Resources/PrivacyInfo.xcprivacy",
                {"NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPICategorySystemBootTime", "NSPrivacyAccessedAPICategoryDiskSpace"},
            ),
            (
                root / "DialbirdTopShelf/Resources/PrivacyInfo.xcprivacy",
                {"NSPrivacyAccessedAPICategoryUserDefaults"},
            ),
            (
                root / "DialbirdCore/PrivacyInfo.xcprivacy",
                {"NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPICategorySystemBootTime", "NSPrivacyAccessedAPICategoryDiskSpace"},
            ),
        ]
        for manifest_path, req_cats in privacy_specs:
            require(manifest_path.is_file(), f"Missing required Apple privacy manifest: {manifest_path}")
            plist = plistlib.loads(manifest_path.read_bytes())
            require(plist.get("NSPrivacyTracking") is False, f"{manifest_path} must declare NSPrivacyTracking=false")
            api_types = plist.get("NSPrivacyAccessedAPITypes") or []
            declared = {entry.get("NSPrivacyAccessedAPIType") for entry in api_types if isinstance(entry, dict)}
            disk = "NSPrivacyAccessedAPICategoryDiskSpace"
            if disk in req_cats:
                require(any(
                    isinstance(entry, dict) and entry.get("NSPrivacyAccessedAPIType") == disk
                    and "E174.1" in (entry.get("NSPrivacyAccessedAPITypeReasons") or [])
                    for entry in api_types
                ), f"{manifest_path} missing DiskSpace reason E174.1")
            missing_cats = sorted(req_cats - declared)
            require(not missing_cats, f"{manifest_path} missing required API categories: {missing_cats}")

    return {
        "xcstrings_keys": len(strings),
        "topshelf_keys": len(topshelf_strings),
        "swift_keys": len(used_keys),
        "locales": len(EXPECTED_APPLE_LOCALES),
        "licenses": len(required_lics),
    }


def verify_ipa(path, platform, archive_app, resource_dir, inventory, identity=macho_identity):
    with ZipFile(path) as archive, tempfile.TemporaryDirectory() as tmp:
        members = zip_members(archive)
        [bundle_plist] = [member for member in members if re.fullmatch(r"Payload/[^/]+\.app/Info.plist", member)]
        bundle = bundle_plist.rsplit("/", 1)[0]
        app = plistlib.loads(archive.read(bundle_plist))
        require(app["DTPlatformName"] == PLATFORMS[platform], "IPA platform does not match its export slot")
        for name in [INVENTORY_NAME, OFFER_NAME, *inventory["notices"]]:
            notice = (resource_dir / name).read_bytes()
            require(notice and archive.read(f"{bundle}/{name}") == notice, f"IPA notice differs: {name}")
        framework_prefix = f"{bundle}/Frameworks/"
        framework_paths = {member.removeprefix(framework_prefix).split("/", 1)[0]
                           for member in members if member.startswith(framework_prefix)}
        frameworks = {item.removesuffix(".framework") for item in framework_paths if item.endswith(".framework")}
        require(frameworks == set(inventory["frameworks"]), f"IPA embedded frameworks differ: {sorted(frameworks)}")
        unknown = {item for item in framework_paths if not item.endswith(".framework")
                   and not re.fullmatch(r"libswift[^/]+\.dylib", item)}
        require(not unknown, f"Unexpected embedded IPA libraries: {sorted(unknown)}")
        extensions = {member.removeprefix(f"{bundle}/").rsplit("/", 1)[0] for member in members
                      if re.fullmatch(re.escape(bundle) + r"/PlugIns/[^/]+\.appex/Info.plist", member)}
        expected_extensions = {"PlugIns/DialbirdTopShelf.appex"} if platform == "tvos" else set()
        require(extensions == expected_extensions, f"Unexpected IPA extensions: {sorted(extensions)}")
        binaries = [app["CFBundleExecutable"], *(f"Frameworks/{f}.framework/{f}" for f in sorted(frameworks))]
        for extension in sorted(extensions):
            info = plistlib.loads(archive.read(f"{bundle}/{extension}/Info.plist"))
            binaries.append(f"{extension}/{info['CFBundleExecutable']}")
        for index, relative in enumerate(binaries):
            require(re.fullmatch(r"[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*", relative)
                    and ".." not in relative.split("/"), "Invalid executable member path")
            binary = Path(tmp) / str(index)
            binary.write_bytes(archive.read(f"{bundle}/{relative}"))
            if relative == "Frameworks/DialbirdCore.framework/DialbirdCore":
                verify_gc_helper_binary(binary, debug=False)
            require(identity(binary, members, bundle) == identity(archive_app / relative, members, bundle),
                    f"IPA executable differs from inspected archive: {relative}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    apple_root = Path(__file__).resolve().parents[1]
    resources = apple_root / "Dialbird/Resources/Licenses"
    modes = parser.add_subparsers(dest="mode", required=True)
    static = modes.add_parser("static")
    static.add_argument("--apple-root", type=Path, default=apple_root)
    framework = modes.add_parser("framework")
    framework.add_argument("configuration", choices=("debug", "release"))
    framework.add_argument("xcframework", type=Path)
    materials = modes.add_parser("materials")
    for field in ("revision", "sha256", "url"):
        materials.add_argument(f"--{field}", required=True)
    materials.add_argument("zip", type=Path)
    ipa = modes.add_parser("ipa")
    ipa.add_argument("platform", choices=PLATFORMS)
    for field in ("ipa", "archive_app", "resolved", "link_map", "mpv_manifest"):
        ipa.add_argument(field, type=Path)
    args = parser.parse_args()
    try:
        if args.mode == "framework":
            verify_core_framework(args.xcframework, args.configuration)
            print(f"Verified DialbirdCore {args.configuration} GC helper policy for iOS and tvOS.")
            return
        if args.mode == "static":
            summary = verify_static(args.apple_root)
            print(
                f"Apple static audit passed: {summary['xcstrings_keys']} xcstrings keys, "
                f"{summary['topshelf_keys']} TopShelf keys, "
                f"{summary['swift_keys']} Swift keys verified across {summary['locales']} locales "
                f"and {summary['licenses']} license files."
            )
            return
        inventory = json.loads((resources / INVENTORY_NAME).read_text(encoding="utf-8"))
        if args.mode == "materials":
            offer = verify_materials(args.zip, inventory, args.revision, args.sha256, args.url)
            (resources / OFFER_NAME).write_text(offer, encoding="utf-8")
        else:
            verify_package_pins(args.resolved, inventory)
            verify_mpv_artifacts(args.mpv_manifest, inventory)
            linked = verify_link_map(args.link_map, inventory)
            verify_ipa(args.ipa, args.platform, args.archive_app, resources, inventory)
            with args.ipa.open("rb") as stream:
                print(f"{args.platform} IPA SHA-256 {sha256(stream)}")
            print(f"{args.platform} linked objects from {', '.join(linked)}")
    except (ValueError, KeyError, OSError, BadZipFile, subprocess.CalledProcessError) as error:
        parser.exit(1, f"Apple native release verification failed: {error}\n")


if __name__ == "__main__":
    main()
