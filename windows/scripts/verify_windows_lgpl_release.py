"""Verify Windows Desktop LGPL libmpv inventory, notices, MSIX payload, and companion source materials."""

import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
from urllib.parse import urlsplit
from zipfile import BadZipFile, ZipFile


REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_LICENSES_DIR = REPO_ROOT / "android/app-desktop/src/main/resources/licenses"
INVENTORY_NAME = "WINDOWS-NATIVE-INVENTORY.json"
NOTICES_NAME = "THIRD-PARTY-NOTICES.txt"
OFFER_NAME = "WINDOWS-NATIVE-SOURCE-OFFER.txt"
FORBIDDEN_GPL_LICENSE_NAME = "GPL-3.0.txt"
DEFAULT_INVENTORY_PATH = DEFAULT_LICENSES_DIR / INVENTORY_NAME
DEFAULT_NOTICES_PATH = DEFAULT_LICENSES_DIR / NOTICES_NAME
DEFAULT_DLL_PATH = REPO_ROOT / "windows/.tools/mpv-lgpl/libmpv-2.dll"
EXPECTED_RELEASE_CHANNEL_URL = "https://gitlab.com/dialbird-app/dialbird/-/releases"

REQUIRED_BASE_NOTICES = (
    "Apache-2.0.txt",
    "LGPL-2.1.txt",
    "LGPL-3.0.txt",
    "LGPL-3.0-GPL-reference.txt",
    "OFL-IBM-Plex-Sans.txt",
    "THIRD-PARTY-NOTICES.txt",
)

FORBIDDEN_GPL_MARKERS = (
    b"--enable-gpl",
    b"--enable-nonfree",
    b"-Dgpl=true",
    b"libx264",
    b"x264_encoder_open",
    b"libx265",
    b"x265_encoder_open",
    b"This build of mpv is licensed under the GPL",
)

HEX_SHA256 = re.compile(r"[0-9a-f]{64}")
HEX_SHA256_ANYCASE = re.compile(r"[0-9a-fA-F]{64}")
TODO_MARKER_RE = re.compile(r"\btodo\b|todo\s*[:(]|release\s+blocker", re.IGNORECASE)
WINDOWS_DRIVE_RE = re.compile(r"^[A-Za-z]:")
MSIX_FOUR_PART_VERSION_RE = re.compile(r"^(\d+\.\d+\.\d+)\.\d+$")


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
    for comp_name, comp in components.items():
        if "-dirty" in comp["revision"]:
            patch_key = f"{comp_name}-patches"
            require(
                patch_key in source_set,
                f"Dirty revision {comp['revision']!r} for {comp_name} requires {patch_key!r} in source_components",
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


def verify_no_forbidden_gpl_markers(data, label="libmpv-2.dll"):
    lower = data.lower()
    for marker in FORBIDDEN_GPL_MARKERS:
        require(
            marker.lower() not in lower,
            f"{label}: forbidden GPL/nonfree marker found: {marker.decode('ascii')}",
        )


def verify_dll_bytes(data, inventory, label="libmpv-2.dll"):
    verify_no_forbidden_gpl_markers(data, label=label)
    expected_size = inventory["binary_artifact"]["size_bytes"]
    require(len(data) == expected_size, f"{label}: DLL size mismatch ({len(data)} != {expected_size})")
    actual_sha = hashlib.sha256(data).hexdigest()
    expected_sha = inventory["binary_artifact"]["sha256"].lower()
    require(actual_sha == expected_sha, f"{label}: DLL SHA-256 mismatch ({actual_sha} != {expected_sha})")
    for comp_name, comp in inventory["lgpl_components"].items():
        marker_bytes = comp["binary_marker"].encode("utf-8")
        require(
            marker_bytes in data,
            f"{label}: missing expected binary_marker {comp['binary_marker']!r} for {comp_name}",
        )
    return actual_sha


def verify_dll_file(dll_path, inventory):
    require(dll_path.is_file(), f"Missing Windows LGPL DLL: {dll_path}")
    return verify_dll_bytes(dll_path.read_bytes(), inventory, label=str(dll_path))


def verify_msix(msix_path, inventory, require_offer=False, expected_offer=None):
    require(msix_path.is_file(), f"Missing MSIX package: {msix_path}")
    with ZipFile(msix_path) as archive:
        members = zip_members(archive)
        for member in members:
            require(
                PurePosixPath(member).name.casefold() != FORBIDDEN_GPL_LICENSE_NAME.casefold(),
                f"{msix_path.name}!/{member}: forbidden {FORBIDDEN_GPL_LICENSE_NAME} packaged in MSIX",
            )
        inv_member = f"licenses/{INVENTORY_NAME}"
        require(
            inv_member in members and archive.getinfo(inv_member).file_size > 0,
            f"{msix_path.name}: missing {inv_member}",
        )
        packaged_inventory = json.loads(archive.read(inv_member).decode("utf-8"))
        require(packaged_inventory == inventory, f"{msix_path.name}: packaged {inv_member} differs from inventory")
        for name in inventory["notices"]:
            lic_member = f"licenses/{name}"
            require(
                lic_member in members and archive.getinfo(lic_member).file_size > 0,
                f"{msix_path.name}: missing or empty {lic_member}",
            )
        notices_member = f"licenses/{NOTICES_NAME}"
        verify_notices_text(
            archive.read(notices_member).decode("utf-8"),
            inventory,
            label=f"{msix_path.name}!/{notices_member}",
        )
        dll_member = inventory["binary_artifact"]["filename"]
        require(dll_member in members, f"{msix_path.name}: missing {dll_member}")
        verify_dll_bytes(archive.read(dll_member), inventory, label=f"{msix_path.name}!/{dll_member}")
        for member in sorted(members):
            normalized = member.replace("\\", "/").lstrip("/")
            lower_member = normalized.casefold()
            if lower_member.endswith(".dll") and not lower_member.startswith("runtime/"):
                if member == dll_member:
                    continue
                verify_no_forbidden_gpl_markers(archive.read(member), label=f"{msix_path.name}!/{member}")

        offer_member = f"licenses/{OFFER_NAME}"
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


def verify_local(
    inventory_path=DEFAULT_INVENTORY_PATH,
    notices_path=DEFAULT_NOTICES_PATH,
    dll_path=None,
    allow_missing_dll=False,
    msix_path=None,
    default_dll_path=DEFAULT_DLL_PATH,
    require_offer=False,
):
    require(inventory_path.is_file(), f"Missing Windows native inventory: {inventory_path}")
    inventory = json.loads(inventory_path.read_text(encoding="utf-8"))
    verify_inventory(inventory)
    verify_notices_directory(notices_path, inventory)

    if dll_path is not None:
        verify_dll_file(dll_path, inventory)
    elif default_dll_path is not None and default_dll_path.is_file():
        verify_dll_file(default_dll_path, inventory)
    elif not allow_missing_dll:
        raise ValueError(f"Missing Windows LGPL DLL: {default_dll_path}")

    if msix_path is not None:
        verify_msix(msix_path, inventory, require_offer=require_offer)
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

    offer = f"Windows LGPL corresponding source materials\n\n{source_url}\nSHA-256 {expected_sha_lower}\n"
    if write_offer_path is not None:
        write_offer_path.parent.mkdir(parents=True, exist_ok=True)
        write_offer_path.write_text(offer, encoding="utf-8", newline="\n")
    if msix_path is not None:
        verify_msix(msix_path, inventory, require_offer=require_msix_offer, expected_offer=offer)
    return offer


def build_parser():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--verify-local", action="store_true", help="Run Windows LGPL inventory/notices/DLL preflight")
    parser.add_argument(
        "--verify-materials",
        "--materials",
        dest="verify_materials",
        type=Path,
        help="Verify companion Windows LGPL corresponding-source ZIP archive",
    )
    parser.add_argument("--inventory", type=Path, default=DEFAULT_INVENTORY_PATH)
    parser.add_argument("--notices", type=Path, default=DEFAULT_NOTICES_PATH)
    parser.add_argument("--dll", type=Path, default=None)
    parser.add_argument("--allow-missing-dll", action="store_true")
    parser.add_argument("--msix", type=Path, default=None)
    parser.add_argument("--expected-sha256", default=None)
    parser.add_argument("--source-url", default=None)
    parser.add_argument("--app-version", default=None)
    parser.add_argument("--write-offer", type=Path, default=None)
    parser.add_argument("--require-msix-offer", action="store_true")
    return parser


def main(argv=None):
    parser = build_parser()
    args = parser.parse_args(argv)
    if not args.verify_local and args.verify_materials is None:
        parser.error("Specify --verify-local and/or --verify-materials <zip>")
    if args.require_msix_offer and args.msix is None:
        parser.error("--require-msix-offer requires --msix")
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
                msix_path=args.msix if args.verify_materials is None else None,
                require_offer=args.require_msix_offer,
            )
            print(
                f"Windows LGPL preflight passed: {len(inventory['lgpl_components'])} LGPL components, "
                f"{len(inventory['notices'])} notices verified."
            )
        else:
            require(args.inventory.is_file(), f"Missing Windows native inventory: {args.inventory}")
            inventory = json.loads(args.inventory.read_text(encoding="utf-8"))
            verify_inventory(inventory)

        if args.verify_materials is not None:
            verify_materials(
                materials_path=args.verify_materials,
                inventory=inventory,
                expected_sha=args.expected_sha256,
                source_url=args.source_url,
                app_version=args.app_version,
                msix_path=args.msix,
                require_msix_offer=args.require_msix_offer,
                write_offer_path=args.write_offer,
            )
            print(
                f"Windows LGPL companion materials verified: {args.verify_materials.name} "
                f"(SHA-256 {args.expected_sha256.lower()})"
            )
    except (ValueError, KeyError, OSError, BadZipFile, json.JSONDecodeError) as error:
        parser.exit(1, f"Windows LGPL release verification failed: {error}\n")
    return 0


if __name__ == "__main__":
    main()
