import hashlib
import json
from pathlib import Path
import plistlib
import subprocess
import tempfile
import unittest
from zipfile import ZipFile

from verify_native_release import (
    EXPECTED_APPLE_LOCALES,
    INVENTORY_NAME,
    OFFER_NAME,
    REQUIRED_APPLE_LICENSES,
    macho_identity,
    run_apple_tool,
    verify_core_framework,
    verify_ipa,
    verify_link_map,
    verify_materials,
    verify_mpv_artifacts,
    verify_package_pins,
    verify_static,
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

    def core_framework(self, debug):
        path = self.root / ("debug" if debug else "release") / "DialbirdCore.xcframework"
        libraries = []
        for platform in ("ios", "tvos"):
            identifier = f"{platform}-arm64" + ("-simulator" if debug else "")
            lib = {"LibraryIdentifier": identifier, "LibraryPath": "DialbirdCore.framework",
                   "SupportedArchitectures": ["arm64"], "SupportedPlatform": platform}
            if debug:
                lib["SupportedPlatformVariant"] = "simulator"
            libraries.append(lib)
            fw = path / identifier / "DialbirdCore.framework"
            (fw / "Headers").mkdir(parents=True, exist_ok=True)
            classes = "DialbirdAppleContainer" + (" AppleRuntimeGcHelper" if debug else "")
            (fw / "Headers/DialbirdCore.h").write_text(classes, encoding="utf-8")
            (fw / "DialbirdCore").write_bytes(classes.encode())
        (path / "Info.plist").write_bytes(plistlib.dumps({"AvailableLibraries": libraries}))
        return path

    def test_core_framework_requires_helper_only_in_debug_for_both_platforms(self):
        def symbols(tool, flags, binary):
            self.assertEqual((tool, flags), ("nm", "-gU"))
            return binary.read_text(encoding="utf-8")

        for debug in (True, False):
            configuration = "debug" if debug else "release"
            path = self.core_framework(debug)
            verify_core_framework(path, configuration, symbols)
            for platform in ("ios", "tvos"):
                identifier = f"{platform}-arm64" + ("-simulator" if debug else "")
                wrong = "DialbirdAppleContainer" + ("" if debug else " AppleRuntimeGcHelper")
                for filename in ("Headers/DialbirdCore.h", "DialbirdCore"):
                    with self.subTest(configuration=configuration, platform=platform, filename=filename):
                        file = path / identifier / "DialbirdCore.framework" / filename
                        original = file.read_bytes()
                        file.write_bytes(wrong.encode())
                        with self.assertRaisesRegex(ValueError, "AppleRuntimeGcHelper"):
                            verify_core_framework(path, configuration, symbols)
                        file.write_bytes(original)
                with self.assertRaisesRegex(ValueError, "AppleRuntimeGcHelper.*exports"):
                    verify_core_framework(path, configuration, lambda *args: wrong)

    def test_core_framework_rejects_missing_slice_wrong_variant_or_empty_exports(self):
        path = self.core_framework(False)
        with self.assertRaisesRegex(ValueError, "Missing DialbirdAppleContainer.*exports"):
            verify_core_framework(path, "release", lambda *args: "")
        with self.assertRaisesRegex(ValueError, "Unexpected release slice"):
            verify_core_framework(self.core_framework(True), "release", lambda *args: "")
        plist = path / "Info.plist"
        info = plistlib.loads(plist.read_bytes())
        info["AvailableLibraries"].pop()
        plist.write_bytes(plistlib.dumps(info))
        with self.assertRaisesRegex(ValueError, "one iOS and one tvOS"):
            verify_core_framework(path, "release", lambda *args: "")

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
            members[relative] = b"DialbirdAppleContainer" if relative.endswith("/DialbirdCore") else relative.encode()
            binary.write_bytes(members[relative])
        members["Info.plist"] = plistlib.dumps({"DTPlatformName": "iphoneos", "CFBundleExecutable": "Dialbird"})
        ipa = self.root / "Dialbird.ipa"

        def verify():
            with ZipFile(ipa, "w") as bundle:
                for name, data in members.items():
                    bundle.writestr(f"Payload/Dialbird.app/{name}", data)
            verify_ipa(ipa, "ios", app, resources, INVENTORY, identity=lambda path, *_: path.read_bytes())

        verify()
        core = "Frameworks/DialbirdCore.framework/DialbirdCore"
        members[core] += b" AppleRuntimeGcHelper"
        with self.assertRaisesRegex(ValueError, "AppleRuntimeGcHelper"):
            verify()
        members[core] = (app / core).read_bytes()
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

    def test_run_apple_tool_falls_back_to_xcrun_for_otool_and_nm(self):
        calls = []

        def fake_which(name):
            return {"otool": "/usr/bin/otool", "xcrun": "/usr/bin/xcrun"}.get(name)

        def failing_direct_runner(cmd, text=True):
            calls.append(cmd)
            if cmd[0] == "/usr/bin/otool":
                raise subprocess.CalledProcessError(1, cmd)
            return "/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\n"

        out = run_apple_tool("otool", "-L", Path("/tmp/Dialbird"), runner=failing_direct_runner, which=fake_which, developer_dir="")
        self.assertIn("libSystem.B.dylib", out)
        self.assertEqual(calls, [
            ["/usr/bin/otool", "-L", Path("/tmp/Dialbird")],
            ["/usr/bin/xcrun", "otool", "-L", Path("/tmp/Dialbird")],
        ])

        nm_calls = []

        def nm_runner(cmd, text=True):
            nm_calls.append(cmd)
            return "0000000000000000 T _mpv_create\n"

        # nm not on PATH -> falls straight through to xcrun nm
        nm_out = run_apple_tool("nm", "-gU", Path("/tmp/Dialbird"), runner=nm_runner, which=fake_which, developer_dir="")
        self.assertIn("_mpv_create", nm_out)
        self.assertEqual(nm_calls, [["/usr/bin/xcrun", "nm", "-gU", Path("/tmp/Dialbird")]])

        # DEVELOPER_DIR set -> prefers xcrun first, then falls back to direct tool inside DEVELOPER_DIR
        dev_root = self.root / "Xcode.app/Contents/Developer"
        dev_otool = dev_root / "Toolchains/XcodeDefault.xctoolchain/usr/bin/otool"
        dev_otool.parent.mkdir(parents=True)
        dev_otool.write_text("#!/bin/sh\n", encoding="utf-8")
        dev_calls = []

        def dev_runner(cmd, text=True):
            dev_calls.append(cmd)
            if cmd[0].endswith("xcrun"):
                raise FileNotFoundError("xcrun unavailable")
            return "/System/Library/Frameworks/Foundation.framework/Foundation (compatibility version 300.0.0)\n"

        dev_out = run_apple_tool("otool", "-L", Path("/tmp/Dialbird"), runner=dev_runner, which=fake_which, developer_dir=str(dev_root))
        self.assertIn("Foundation.framework", dev_out)
        self.assertEqual(dev_calls, [
            ["/usr/bin/xcrun", "otool", "-L", Path("/tmp/Dialbird")],
            [str(dev_otool), "-L", Path("/tmp/Dialbird")],
        ])

        # Verify macho_identity routes through tool_runner cleanly
        uuids, deps = macho_identity(
            Path("/tmp/Dialbird"),
            members={"Payload/Dialbird.app/Frameworks/DialbirdCore.framework/DialbirdCore"},
            bundle="Payload/Dialbird.app",
            tool_runner=lambda tool, *args: (
                "UUID: 11111111-2222-3333-4444-555555555555 (arm64) /tmp/Dialbird\n"
                if tool == "dwarfdump"
                else "\t/usr/lib/libSystem.B.dylib (compatibility version 1.0.0)\n"
                     "\t@rpath/DialbirdCore.framework/DialbirdCore (compatibility version 1.0.0)\n"
            ),
        )
        self.assertEqual(uuids, [("11111111-2222-3333-4444-555555555555", "arm64")])
        self.assertEqual(deps, ["/usr/lib/libSystem.B.dylib", "@rpath/DialbirdCore.framework/DialbirdCore"])

    def _make_static_apple_fixture(self):
        apple_root = self.root / "apple_fixture"
        res_dir = apple_root / "Dialbird/Resources"
        lic_dir = res_dir / "Licenses"
        src_dir = apple_root / "Dialbird/Sources"
        topshelf_src_dir = apple_root / "DialbirdTopShelf/Sources"
        topshelf_res_dir = apple_root / "DialbirdTopShelf/Resources"
        lic_dir.mkdir(parents=True)
        src_dir.mkdir(parents=True)
        topshelf_src_dir.mkdir(parents=True)
        topshelf_res_dir.mkdir(parents=True)

        nav_entry = {
            "localizations": {
                loc: {"stringUnit": {"state": "translated", "value": f"Guide-{loc}"}}
                for loc in sorted(EXPECTED_APPLE_LOCALES)
            }
        }
        fav_entry = {
            "localizations": {
                loc: {"stringUnit": {"state": "translated", "value": f"Favorites-{loc}"}}
                for loc in sorted(EXPECTED_APPLE_LOCALES)
            }
        }
        xcstrings = {
            "sourceLanguage": "en",
            "strings": {
                "nav_tv_guide": nav_entry,
                "nav_favorites": fav_entry,
            },
            "version": "1.0",
        }
        topshelf_xcstrings = {
            "sourceLanguage": "en",
            "strings": {
                "nav_favorites": fav_entry,
            },
            "version": "1.0",
        }
        (res_dir / "Localizable.xcstrings").write_text(json.dumps(xcstrings), encoding="utf-8")
        (topshelf_res_dir / "TopShelf.xcstrings").write_text(json.dumps(topshelf_xcstrings), encoding="utf-8")
        (src_dir / "Sample.swift").write_text('let x = loc("nav_tv_guide")\n', encoding="utf-8")
        (topshelf_src_dir / "TopShelfSample.swift").write_text('let y = Self.localized("nav_favorites")\n', encoding="utf-8")
        for plist_name in ("Info-iOS.plist", "Info-tvOS.plist"):
            (apple_root / "Dialbird" / plist_name).write_bytes(
                plistlib.dumps({"NSAppTransportSecurity": {"NSAllowsArbitraryLoads": True}})
            )
        inv = {
            "packages": {"mpvkit": "1.1.0-n9.0.2"},
            "notices": ["THIRD-PARTY-NOTICES.txt"],
            "source_components": ["mpvkit", "libudfread"],
            "source_provenance": {
                "mpvkit": {"repository": "https://example.org/mpvkit", "references": ["1.1.0"]},
                "libudfread": {"repository": "https://example.org/libudfread", "references": ["libbluray-1.4.0-subproject"]},
            },
            "archive_evidence": {
                "libudfread": "Resolved from libbluray subproject.",
            },
        }
        (lic_dir / INVENTORY_NAME).write_text(json.dumps(inv), encoding="utf-8")
        for lic in REQUIRED_APPLE_LICENSES:
            (lic_dir / lic).write_text("license text\n", encoding="utf-8")
        (apple_root / "project.yml").write_text(
            'packages:\n'
            '  MPVKit:\n'
            '    exactVersion: "1.1.0-n9.0.2"\n'
            'targets:\n'
            '  DialbirdTopShelf:\n'
            '    sources:\n'
            '      - path: DialbirdTopShelf/Sources\n'
            '      - path: DialbirdTopShelf/Resources/TopShelf.xcstrings\n'
            '      - path: DialbirdTopShelf/Resources/PrivacyInfo.xcprivacy\n',
            encoding="utf-8",
        )
        # H46: Minimal valid PrivacyInfo.xcprivacy manifests for app, TopShelf, and DialbirdCore.
        full_privacy = plistlib.dumps({
            "NSPrivacyTracking": False,
            "NSPrivacyTrackingDomains": [],
            "NSPrivacyCollectedDataTypes": [],
            "NSPrivacyAccessedAPITypes": [
                {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPITypeReasons": ["CA92.1"]},
                {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategorySystemBootTime", "NSPrivacyAccessedAPITypeReasons": ["35F9.1"]},
                {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryDiskSpace", "NSPrivacyAccessedAPITypeReasons": ["E174.1"]},
            ],
        })
        topshelf_privacy = plistlib.dumps({
            "NSPrivacyTracking": False,
            "NSPrivacyTrackingDomains": [],
            "NSPrivacyCollectedDataTypes": [],
            "NSPrivacyAccessedAPITypes": [
                {"NSPrivacyAccessedAPIType": "NSPrivacyAccessedAPICategoryUserDefaults", "NSPrivacyAccessedAPITypeReasons": ["CA92.1"]},
            ],
        })
        (apple_root / "Dialbird/Resources/PrivacyInfo.xcprivacy").write_bytes(full_privacy)
        (apple_root / "DialbirdTopShelf/Resources/PrivacyInfo.xcprivacy").write_bytes(topshelf_privacy)
        core_privacy_dir = apple_root / "DialbirdCore"
        core_privacy_dir.mkdir(parents=True, exist_ok=True)
        (core_privacy_dir / "PrivacyInfo.xcprivacy").write_bytes(full_privacy)
        return apple_root

    def test_verify_static_checks_repo_and_rejects_regressions(self):
        repo_apple = Path(__file__).resolve().parents[1]
        summary = verify_static(repo_apple)
        self.assertGreater(summary["xcstrings_keys"], 100)
        self.assertEqual(summary["topshelf_keys"], 4)
        self.assertEqual(summary["locales"], len(EXPECTED_APPLE_LOCALES))

        # Verify actual repo inventory populates non-empty references for libudfread and rust-stdlib.
        repo_inv = json.loads((repo_apple / "Dialbird/Resources/Licenses" / INVENTORY_NAME).read_text(encoding="utf-8"))
        self.assertTrue(repo_inv["source_provenance"]["libudfread"]["references"])
        self.assertTrue(repo_inv["source_provenance"]["rust-stdlib"]["references"])

        fixture = self._make_static_apple_fixture()
        self.assertEqual(verify_static(fixture)["swift_keys"], 2)

        # Reject conflicting ATS keys (NSAllowsArbitraryLoads=true + NSAllowsLocalNetworking=true)
        (fixture / "Dialbird/Info-iOS.plist").write_bytes(
            plistlib.dumps({
                "NSAppTransportSecurity": {
                    "NSAllowsArbitraryLoads": True,
                    "NSAllowsLocalNetworking": True,
                }
            })
        )
        with self.assertRaisesRegex(ValueError, "must not be combined"):
            verify_static(fixture)

        # Narrowed ATS with NSAllowsLocalNetworking=true (without NSAllowsArbitraryLoads=true) is valid
        (fixture / "Dialbird/Info-iOS.plist").write_bytes(
            plistlib.dumps({
                "NSAppTransportSecurity": {
                    "NSAllowsLocalNetworking": True,
                    "NSAllowsArbitraryLoadsForMedia": True,
                }
            })
        )
        verify_static(fixture)

        # H46: Reject missing PrivacyInfo.xcprivacy manifest
        app_privacy = fixture / "Dialbird/Resources/PrivacyInfo.xcprivacy"
        saved_privacy = app_privacy.read_bytes()
        app_privacy.unlink()
        try:
            with self.assertRaisesRegex(ValueError, "Missing required Apple privacy manifest"):
                verify_static(fixture)
        finally:
            app_privacy.write_bytes(saved_privacy)

        for path in (app_privacy, fixture / "DialbirdCore/PrivacyInfo.xcprivacy"):
            original = path.read_bytes()
            try:
                path.write_bytes(original.replace(b"E174.1", b"invalid"))
                with self.assertRaisesRegex(ValueError, "missing DiskSpace reason"):
                    verify_static(fixture)
            finally:
                path.write_bytes(original)

        # Reject missing Swift localization key
        (fixture / "Dialbird/Sources/Sample.swift").write_text('let x = loc("missing_key_xyz")\n', encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Missing Apple localization keys"):
            verify_static(fixture)
        (fixture / "Dialbird/Sources/Sample.swift").write_text('let x = loc("nav_tv_guide")\n', encoding="utf-8")

        # Reject catalog keys that neither Swift nor the shared Kotlin names; enum names count in any case.
        catalog_path = fixture / "Dialbird/Resources/Localizable.xcstrings"
        original_catalog = catalog_path.read_text(encoding="utf-8")
        catalog = json.loads(original_catalog)
        catalog["strings"]["sync_finished"] = catalog["strings"]["nav_tv_guide"]
        catalog_path.write_text(json.dumps(catalog), encoding="utf-8")
        verify_static(fixture)
        shared_dir = fixture.parent / "android/core-vm/src/commonMain/kotlin"
        shared_dir.mkdir(parents=True)
        (shared_dir / "Keys.kt").write_text("enum class Keys { OTHER_KEY }\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "no Apple Swift or shared Kotlin source names.*sync_finished"):
            verify_static(fixture)
        # DC-4: Room @Entity table names / SQL strings in core-data commonMain must NOT keep dead keys alive.
        data_dir = fixture.parent / "android/core-data/src/commonMain/kotlin"
        data_dir.mkdir(parents=True)
        (data_dir / "Entities.kt").write_text(
            '@Entity(tableName = "sync_finished")\ndata class SyncFinishedEntity(val id: String)\n',
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "no Apple Swift or shared Kotlin source names.*sync_finished"):
            verify_static(fixture)
        # Quoted keys in appleMain bridges DO count as live references.
        apple_bridge_dir = fixture.parent / "android/core-vm/src/appleMain/kotlin"
        apple_bridge_dir.mkdir(parents=True)
        (apple_bridge_dir / "Bridge.kt").write_text('val key = "sync_finished"\n', encoding="utf-8")
        verify_static(fixture)
        (apple_bridge_dir / "Bridge.kt").unlink()
        (shared_dir / "Keys.kt").write_text("enum class Keys { SYNC_FINISHED }\n", encoding="utf-8")
        verify_static(fixture)
        catalog_path.write_text(original_catalog, encoding="utf-8")

        # Reject TopShelf Swift key absent from TopShelf.xcstrings
        (fixture / "DialbirdTopShelf/Sources/TopShelfSample.swift").write_text(
            'let y = Self.localized("nav_tv_guide")\n',
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "Missing TopShelf localization keys"):
            verify_static(fixture)
        (fixture / "DialbirdTopShelf/Sources/TopShelfSample.swift").write_text(
            'let y = Self.localized("nav_favorites")\n',
            encoding="utf-8",
        )

        # Reject DialbirdTopShelf embedding full Localizable.xcstrings
        proj_path = fixture / "project.yml"
        orig_proj = proj_path.read_text(encoding="utf-8")
        proj_path.write_text(
            orig_proj.replace("DialbirdTopShelf/Resources/TopShelf.xcstrings", "Dialbird/Resources/Localizable.xcstrings"),
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "not full Localizable.xcstrings"):
            verify_static(fixture)
        proj_path.write_text(orig_proj, encoding="utf-8")

        # Reject GPL-3.0.txt
        gpl = fixture / "Dialbird/Resources/Licenses/GPL-3.0.txt"
        gpl.write_text("gpl\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "GPL-3.0.txt"):
            verify_static(fixture)
        gpl.unlink()

        # Reject empty source_provenance references unless explicitly listed in reference_exemptions
        inv_path = fixture / "Dialbird/Resources/Licenses" / INVENTORY_NAME
        inv = json.loads(inv_path.read_text(encoding="utf-8"))
        inv["source_provenance"]["libudfread"]["references"] = []
        inv_path.write_text(json.dumps(inv), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "empty references without explicit reference_exemptions"):
            verify_static(fixture)

        # Explicit reference_exemptions allows empty references intentionally
        inv["reference_exemptions"] = {"libudfread": "Documented fixture exemption"}
        inv_path.write_text(json.dumps(inv), encoding="utf-8")
        verify_static(fixture)

    def test_verify_static_accepts_str_path_and_checks_plural_loc_keys(self):
        # APL-L-13 / APL-I-2: verify_static must accept a plain str path (not only Path)
        # and inspect pluralLoc("...") calls in Swift sources.
        repo_apple = Path(__file__).resolve().parents[1]
        repo_summary = verify_static(str(repo_apple))
        self.assertGreater(repo_summary["xcstrings_keys"], 100)
        self.assertEqual(repo_summary["topshelf_keys"], 4)

        fixture = self._make_static_apple_fixture()
        sample_swift = fixture / "Dialbird/Sources/Sample.swift"
        sample_swift.write_text(
            'let x = loc("nav_tv_guide")\nlet p = pluralLoc("nav_favorites", count: 2)\n',
            encoding="utf-8",
        )
        fixture_summary = verify_static(str(fixture))
        self.assertEqual(fixture_summary["swift_keys"], 2)

        sample_swift.write_text(
            'let x = loc("nav_tv_guide")\nlet p = pluralLoc("missing_plural_key_xyz", count: 2)\n',
            encoding="utf-8",
        )
        with self.assertRaisesRegex(ValueError, "Missing Apple localization keys.*missing_plural_key_xyz"):
            verify_static(str(fixture))


if __name__ == "__main__":
    unittest.main()
