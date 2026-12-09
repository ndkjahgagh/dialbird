import hashlib
import json
from pathlib import Path
import plistlib
import tempfile
import unittest
from zipfile import ZipFile

from verify_native_release import (
    INVENTORY_NAME,
    OFFER_NAME,
    verify_ipa,
    verify_link_map,
    verify_materials,
    verify_mpv_artifacts,
    verify_package_pins,
)


INVENTORY = {
    "packages": {"mpvkit": "1.1.0-n9.0.2", "amsmb2": "4.0.3"},
    "package_revisions": {"mpvkit": "a" * 40, "amsmb2": "b" * 40},
    "frameworks": ["AMSMB2", "DialbirdCore"],
    "static_artifacts": ["Libmpv", "Libavcodec"],
    "source_components": ["mpvkit"],
    "notices": ["THIRD-PARTY-NOTICES.txt"],
    "distribution_reviews": ["uavs3d"],
    "build_only_packages": ["swift-atomics"],
}
SOURCE_URL = "https://downloads.example.org/dialbird/native.zip"


class AppleNativeReleaseTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def materials(self, bad_digest=False):
        contents = {
            "RELINK.txt": b"fixture instructions",
            "sources/mpvkit.tar.gz": b"fixture source",
            "relink/ios.tar.gz": b"fixture iOS objects",
            "relink/tvos.tar.gz": b"fixture tvOS objects",
            "review/uavs3d.txt": b"fixture distribution review",
        }
        entries = {name: {"path": name, "sha256": hashlib.sha256(data).hexdigest()}
                   for name, data in contents.items()}
        manifest = {
            "app_revision": "test-revision",
            "packages": INVENTORY["packages"],
            "package_revisions": INVENTORY["package_revisions"],
            "sources": {"mpvkit": entries["sources/mpvkit.tar.gz"]},
            "relink": {"ios": entries["relink/ios.tar.gz"], "tvos": entries["relink/tvos.tar.gz"]},
            "instructions": entries["RELINK.txt"],
            "distribution_reviews": {"uavs3d": entries["review/uavs3d.txt"]},
        }
        if bad_digest:
            entries["relink/tvos.tar.gz"]["sha256"] = "0" * 64
        path = self.root / "materials.zip"
        with ZipFile(path, "w") as bundle:
            bundle.writestr("MANIFEST.json", json.dumps(manifest))
            for name, data in contents.items():
                bundle.writestr(name, data)
        return path, hashlib.sha256(path.read_bytes()).hexdigest()

    def test_materials_verify_outer_zip_and_individual_payloads(self):
        path, digest = self.materials()
        offer = verify_materials(path, INVENTORY, "test-revision", digest, SOURCE_URL)
        self.assertIn(SOURCE_URL, offer)
        with self.assertRaisesRegex(ValueError, "different app revision"):
            verify_materials(path, INVENTORY, "new-revision", digest, SOURCE_URL)
        with self.assertRaisesRegex(ValueError, "ZIP SHA-256 mismatch"):
            verify_materials(path, INVENTORY, "test-revision", "0" * 64, SOURCE_URL)
        path, digest = self.materials(bad_digest=True)
        with self.assertRaisesRegex(ValueError, "file SHA-256 mismatch"):
            verify_materials(path, INVENTORY, "test-revision", digest, SOURCE_URL)

    def test_link_map_and_package_pins_fail_on_uninventoried_dependencies(self):
        resolved = self.root / "Package.resolved"
        pins = [{"identity": name,
                 "state": {"version": version, "revision": INVENTORY["package_revisions"][name]},
                 "location": f"https://github.com/{name}/{name}"}
                for name, version in INVENTORY["packages"].items()]
        pins.append({"identity": "swift-atomics", "state": {"version": "1.3.0"},
                     "location": "https://github.com/apple/swift-atomics.git"})
        resolved.write_text(json.dumps({"pins": pins}), encoding="utf-8")
        verify_package_pins(resolved, INVENTORY)
        pins[0]["state"]["version"] = "different"
        resolved.write_text(json.dumps({"pins": pins}), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Resolved SwiftPM packages"):
            verify_package_pins(resolved, INVENTORY)
        link_map = self.root / "Dialbird-LinkMap-normal-arm64.txt"
        linked = "# Object files:\n[ 1] /folder with spaces/Libmpv.framework/Libmpv(player.o)\n"
        link_map.write_text(linked + "# Sections:\n", encoding="utf-8")
        self.assertEqual(["Libmpv"], verify_link_map(link_map, INVENTORY))
        link_map.write_text(linked + "[ 2] /path/Unreviewed.a(codec.o)\n# Sections:\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Uninventoried link-map"):
            verify_link_map(link_map, INVENTORY)
        link_map.write_text(linked + "[ 2] /path/swift-atomics.build/IntegerOperations.o\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Build-only Swift package was linked"):
            verify_link_map(link_map, INVENTORY)

    def test_link_map_streams_until_sections_and_handles_non_utf8_symbols(self):
        link_map = self.root / "Dialbird-LinkMap-normal-arm64.txt"
        raw_link_map = (
            b"# Path: /tmp/Dialbird\n"
            b"# Arch: arm64\n"
            b"# Object files:\n"
            b"[  1] /folder with spaces/Libmpv.framework/Libmpv(player.o)\n"
            b"# Sections:\n"
            b"0x100004000\t0x00001000\t__TEXT\t__cstring\n"
            b"# Symbols:\n"
            b"0x100004000\t0x00000018\t[  1] literal string: \xff\xfe\xe2\x82\xc3\x28\n"
            b"[  2] /path/Unreviewed.a(ignored_after_sections.o)\n"
            + (b"0x100004020\t0x00000010\t[  1] literal: \xff\xfe\xe2\x82\n" * 1024)
        )
        link_map.write_bytes(raw_link_map)
        self.assertEqual(["Libmpv"], verify_link_map(link_map, INVENTORY))

    def test_mpv_artifact_pin_checks_the_resolved_binary_checksum(self):
        inventory = {
            "static_artifacts": ["Libmpv"],
            "binary_artifacts": {"Libmpv": {"url": "https://example.org/lib.zip", "sha256": "a" * 64}},
        }
        path = self.root / "Package.swift"
        good = '.binaryTarget(name: "Libmpv", url: "https://example.org/lib.zip", checksum: "' + "a" * 64 + '")'
        path.write_text(good, encoding="utf-8")
        verify_mpv_artifacts(path, inventory)
        path.write_text(good.replace("a" * 64, "b" * 64), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "does not match the inventory: Libmpv"):
            verify_mpv_artifacts(path, inventory)

    def test_repository_inventory_names_bundled_notices_and_corresponding_sources(self):
        repository = Path(__file__).resolve().parents[1]
        resources = repository / "Dialbird/Resources/Licenses"
        inventory = json.loads((resources / INVENTORY_NAME).read_text(encoding="utf-8"))
        self.assertTrue(inventory["source_components"])
        self.assertIn("THIRD-PARTY-NOTICES.txt", inventory["notices"])
        for filename in inventory["notices"]:
            self.assertEqual(Path(filename).name, filename)
            self.assertTrue((resources / filename).read_bytes(), filename)
        project = (repository / "project.yml").read_text(encoding="utf-8")
        for version in inventory["packages"].values():
            self.assertIn(f'exactVersion: "{version}"', project)

    def test_ipa_checks_notice_and_binary_from_the_verified_archive(self):
        resources = self.root / "licenses"
        resources.mkdir()
        members = {name: b"fixture resource" for name in [INVENTORY_NAME, OFFER_NAME, *INVENTORY["notices"]]}
        for name, data in members.items():
            (resources / name).write_bytes(data)
        app = self.root / "Dialbird.app"
        for relative in ["Dialbird", "Frameworks/DialbirdCore.framework/DialbirdCore", "Frameworks/AMSMB2.framework/AMSMB2"]:
            binary = app / relative
            binary.parent.mkdir(parents=True, exist_ok=True)
            binary.write_bytes(relative.encode())
            members[relative] = relative.encode()
        members["Info.plist"] = plistlib.dumps({"DTPlatformName": "iphoneos", "CFBundleExecutable": "Dialbird"})
        ipa = self.root / "Dialbird.ipa"

        def verify():
            with ZipFile(ipa, "w") as bundle:
                for name, data in members.items():
                    bundle.writestr(f"Payload/Dialbird.app/{name}", data)
            verify_ipa(ipa, "ios", app, resources, INVENTORY, identity=lambda path, *_: path.read_bytes())

        verify()
        members["Frameworks/Unknown.framework/Unknown"] = b"unexpected library"
        with self.assertRaisesRegex(ValueError, "embedded frameworks differ"):
            verify()
        del members["Frameworks/Unknown.framework/Unknown"]
        members["Dialbird"] = b"different executable"
        with self.assertRaisesRegex(ValueError, "executable differs"):
            verify()
        members["Dialbird"] = b"Dialbird"
        members[OFFER_NAME] = b"different source offer"
        with self.assertRaisesRegex(ValueError, "IPA notice differs"):
            verify()


if __name__ == "__main__":
    unittest.main()
