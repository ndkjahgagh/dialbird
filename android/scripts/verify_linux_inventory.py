#!/usr/bin/env python3
"""Validate a Linux source offer and, optionally, the reviewed portable binary baseline.

Tag builds can restamp release-specific source-offer metadata. The reviewed
recipe, source archives, component configurations and library hashes stay fixed.
Run with --portable to check the exact public baseline artifacts offline.
"""
import argparse
import hashlib
import json
from pathlib import Path
import tarfile
import zipfile


def digest(stream):
    h = hashlib.sha256()
    for part in iter(lambda: stream.read(1 << 20), b""):
        h.update(part)
    return h.hexdigest()


def require(condition, reason):
    if not condition:
        raise ValueError(reason)


def verify_sources(pin, source_zip):
    with zipfile.ZipFile(source_zip) as z:
        require(len(z.namelist()) == len(set(z.namelist())), "duplicate archive entries")
        manifest = json.loads(z.read("MANIFEST.json"))
        require(manifest["platform"] == f"{pin['platform']}-{pin['arch']}", "wrong source platform")
        require(manifest["lgpl_configuration"] == pin["lgpl_configuration"], "component configuration mismatch")
        recipe = pin["build_recipe"]
        require(manifest["build_recipe"] == recipe["filename"], "wrong build recipe")
        with z.open(recipe["filename"]) as f:
            require(digest(f) == recipe["sha256"], "build recipe hash mismatch")
        by_name = lambda x: x["filename"]
        require(sorted(manifest["source_archives"], key=by_name) == sorted(pin["source_archives"], key=by_name),
                "source archive list mismatch")
        for item in pin["source_archives"]:
            with z.open(item["filename"]) as f:
                require(digest(f) == item["sha256"] and f.tell() == item["size_bytes"],
                        f"source bytes mismatch for {item['filename']}")
        libs = []
        for item in pin["native_libraries"]:
            component = pin["lgpl_configuration"][item["component"]]
            for k in ("version", "license"):
                require(item[k] and item[k] == component[k], f"{item['filename']} has inconsistent {k}")
            libs.append({"filename": item["source_filename"], "size_bytes": item["size_bytes"], "sha256": item["sha256"]})
        require(libs and sorted(manifest["bundled_shared_libraries"], key=by_name) == sorted(libs, key=by_name),
                "bundled shared libraries do not match the reviewed inventory")


def verify_baseline(pin, source_zip, portable):
    baseline = pin["baseline"]
    for path, suffix in ((source_zip, "-lgpl-sources.zip"), (portable, "-portable.tar.gz")):
        expected, = (i["sha256"] for i in baseline["artifacts"] if i["url"].endswith(suffix))
        with path.open("rb") as f:
            require(digest(f) == expected, f"baseline hash mismatch for {path.name}")
    prefix = "DialbirdDesktop/lib/app/resources/"
    libraries = {item["filename"]: item for item in pin["native_libraries"]}
    seen = set()
    inventory = None
    # No extraction or execution of release contents.
    with tarfile.open(portable, "r|gz") as archive:
        for member in archive:
            if member.name == prefix + "licenses/LINUX-NATIVE-INVENTORY.json":
                require(inventory is None and member.isfile(), "invalid portable inventory")
                inventory = json.load(archive.extractfile(member))
            elif member.name.startswith(prefix) and ".so" in member.name:
                name = member.name[len(prefix):]
                require(member.isfile() and name in libraries and name not in seen, f"unexpected library {name}")
                seen.add(name)
                item = libraries[name]
                require(member.size == item["size_bytes"] and digest(archive.extractfile(member)) == item["sha256"],
                        f"portable library bytes mismatch for {name}")
    require(inventory and seen == libraries.keys(), "incomplete portable payload")
    require(inventory["package_version"] == baseline["app_version"], "wrong portable version")
    require(all(inventory[k] == pin[k] for k in ("platform", "arch")), "wrong portable platform")
    require(len(inventory["native_libraries"]) == len(seen), "wrong portable library count")
    for row in inventory["native_libraries"]:
        name = row["filename"]
        require(name in seen, f"unexpected portable inventory row {name}")
        seen.remove(name)
        for field in ("soname", "size_bytes", "sha256"):
            require(row[field] == libraries[name][field], f"wrong {field} for {name}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--sources", type=Path, required=True)
    parser.add_argument("--portable", type=Path, help="Also verify the original release archives and portable bytes")
    parser.add_argument("--pin", type=Path, default=Path(__file__).resolve().parents[2] / "linux/LINUX-NATIVE-INVENTORY.pin.json")
    args = parser.parse_args()
    pin = json.loads(args.pin.read_bytes())
    verify_sources(pin, args.sources)
    if args.portable:
        verify_baseline(pin, args.sources, args.portable)
    print(f"Checked {len(pin['native_libraries'])} Linux libraries and {len(pin['source_archives'])} source archives")


if __name__ == "__main__":
    main()
