"""Verify Apple release materials and inspect the exact IPAs supplied for upload."""

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePosixPath
import plistlib
import re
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


def macho_identity(binary, members, bundle):
    uuid_output = subprocess.check_output(["xcrun", "dwarfdump", "--uuid", binary], text=True)
    uuids = sorted(re.findall(r"UUID: ([0-9A-Fa-f-]+) \(([^)]+)\)", uuid_output))
    require(uuids, f"Missing Mach-O UUID for {binary.name}")
    linked = subprocess.check_output(["xcrun", "otool", "-L", binary], text=True)
    dependencies = sorted(line.strip().split(" (", 1)[0] for line in linked.splitlines()
                          if " (compatibility version " in line)
    for dependency in dependencies:
        system = dependency.startswith(("/System/Library/", "/usr/lib/"))
        embedded = dependency.startswith("@rpath/") and (
            f"{bundle}/Frameworks/{dependency.removeprefix('@rpath/')}" in members
        )
        require(system or embedded, f"Unexpected Mach-O dependency {dependency!r}")
    return uuids, dependencies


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
            require(identity(binary, members, bundle) == identity(archive_app / relative, members, bundle),
                    f"IPA executable differs from inspected archive: {relative}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    resources = Path(__file__).resolve().parents[1] / "Dialbird/Resources/Licenses"
    modes = parser.add_subparsers(dest="mode", required=True)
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
