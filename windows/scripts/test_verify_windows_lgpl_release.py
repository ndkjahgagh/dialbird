import copy
import hashlib
import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
from unittest.mock import patch
import warnings
from zipfile import ZipFile

from verify_windows_lgpl_release import (
    DEFAULT_INVENTORY_PATH,
    DEFAULT_NOTICES_PATH,
    EXPECTED_RELEASE_CHANNEL_URL,
    FORBIDDEN_GPL_LICENSE_NAME,
    FORBIDDEN_GPL_MARKERS,
    INVENTORY_NAME,
    NOTICES_NAME,
    OFFER_NAME,
    REQUIRED_BASE_NOTICES,
    main,
    verify_dll_bytes,
    verify_inventory,
    verify_local,
    verify_materials,
    verify_package_paths,
    verify_msix,
)


SOURCE_URL = (
    "https://github.com/ndkjahgagh/dialbird/releases/download/"
    "v3.4.0/DialbirdDesktop-3.4.0-windows-x86_64-lgpl-sources.zip"
)


class WindowsLgplReleaseTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    def test_preflight_preserves_source_bytes_for_output_aliases(self):
        source = self.root / "release-source.zip"
        source.write_bytes(b"only copy of LGPL sources")
        digest = hashlib.sha256(source.read_bytes()).digest()
        alias = self.root / "linked.msix"
        alias.hardlink_to(source)
        for output in (source, self.root / "RELEASE-SOURCE.ZIP", self.root / "docs" / ".." / source.name, alias):
            with self.subTest(output=output), self.assertRaisesRegex(ValueError, "distinct paths"):
                verify_package_paths([source], [output])
            self.assertEqual(digest, hashlib.sha256(source.read_bytes()).digest())
        archive = self.root / "app.zip"
        with self.assertRaisesRegex(ValueError, "distinct paths"):
            verify_package_paths([source], [archive, self.root / "APP.ZIP"])
        self.assertEqual(main(["--package-input", str(source), "--package-output", str(archive)]), 0)

    def test_preflight_preserves_inputs_and_old_outputs_during_staging(self):
        layout = self.root / "msix-layout"
        source = layout / "licenses" / "source.zip"
        source.parent.mkdir(parents=True)
        source.write_bytes(b"only copy")
        outside = self.root / "msix-layout-backup" / "release.msix"
        for inputs, outputs in (([source], [outside]), ([], [source])):
            with self.assertRaisesRegex(ValueError, "overlaps staging"):
                verify_package_paths(inputs, outputs, [self.root / "MSIX-LAYOUT"])
        self.assertEqual(main(["--package-staging", str(layout), "--package-output", str(outside)]), 0)
        self.assertEqual(source.read_bytes(), b"only copy")

    def make_fixture(self, extra_dll_bytes=b"", omit_marker=None):
        components = {
            "libmpv": {
                "version": "0.42.0-239-g6a9819831",
                "revision": "6a98198312",
                "license": "LGPL-2.1+",
                "upstream": "https://github.com/mpv-player/mpv",
                "binary_marker": "0.42.0-239-g6a9819831",
            },
            "ffmpeg": {
                "version": "N-129473-g979c397ce",
                "revision": "979c397ce",
                "license": "LGPL-3.0+",
                "upstream": "https://github.com/FFmpeg/FFmpeg",
                "binary_marker": "N-129473-g979c397ce",
            },
            "libplacebo": {
                "version": "7.403.0",
                "revision": "v7.387.0-208-g40a885d-dirty",
                "license": "LGPL-2.1+",
                "upstream": "https://code.videolan.org/videolan/libplacebo",
                "binary_marker": "v7.387.0-208-g40a885d-dirty",
                "notes": "Includes mpv-winbuild build-time patches producing -dirty",
            },
            "libbluray": {
                "version": "1.5.2",
                "revision": "1.5.2",
                "license": "LGPL-2.1+",
                "upstream": "https://code.videolan.org/videolan/libbluray",
                "binary_marker": "1.5.2",
            },
            "libudfread": {
                "version": "1.2.0",
                "revision": "1.2.0",
                "license": "LGPL-2.1+",
                "upstream": "https://code.videolan.org/videolan/libudfread",
                "binary_marker": "1.2.0",
            },
            "fribidi": {
                "version": "1.0.18",
                "revision": "1.0.18",
                "license": "LGPL-2.1+",
                "upstream": "https://github.com/fribidi/fribidi",
                "binary_marker": "1.0.18",
            },
            "lame": {
                "version": "3.100",
                "revision": "shinchiro/lame (2026-12-03)",
                "license": "LGPL-2.0+",
                "upstream": "https://gitlab.com/shinchiro/lame",
                "binary_marker": "libmp3lame MP3 (MPEG audio layer 3)",
            },
            "libssh": {
                "version": "0.12.0-dev",
                "revision": "libssh/libssh-mirror (2026-12-03)",
                "license": "LGPL-2.1+",
                "upstream": "https://gitlab.com/libssh/libssh-mirror",
                "binary_marker": "libssh contributors. Distributed under the LGPL",
            },
            "libsoxr": {
                "version": "0.1.3",
                "revision": "shinchiro/soxr (2026-12-03)",
                "license": "LGPL-2.1+",
                "upstream": "https://gitlab.com/shinchiro/soxr",
                "binary_marker": "soxr_create: %s",
            },
            "libiconv": {
                "version": "1.19.1",
                "revision": "1.19.1",
                "license": "LGPL-2.1+",
                "upstream": "https://ftp.gnu.org/pub/gnu/libiconv/",
                "binary_marker": "libiconv_t)-1",
            },
        }

        mpv_cfg = "Configuration: -Ddefault_library=shared -Dgpl=false -Dcplayer=false -Dlibmpv=true"
        dll_chunks = [
            b"MZ\x90\x00PE-LGPL-DLL\x00",
            mpv_cfg.encode("utf-8") + b"\n\x00",
            b"List of enabled features: ffmpeg libass libbluray libplacebo zlib iconv\n\x00",
        ]
        for comp_name, comp in components.items():
            if comp_name == omit_marker:
                continue
            dll_chunks.append(comp["binary_marker"].encode("utf-8") + b"\x00")
        if extra_dll_bytes:
            dll_chunks.append(extra_dll_bytes)
        dll_bytes = b"".join(dll_chunks)
        dll_sha = hashlib.sha256(dll_bytes).hexdigest()

        inventory = {
            "release_channel_url": EXPECTED_RELEASE_CHANNEL_URL,
            "companion_source_archive_pattern": "DialbirdDesktop-{version}-windows-x86_64-lgpl-sources.zip",
            "binary_artifact": {
                "filename": "libmpv-2.dll",
                "size_bytes": len(dll_bytes),
                "sha256": dll_sha,
                "linking": "dynamic-dll",
                "build_origin": "zhongfly/mpv-winbuild",
                "build_tag": "2026-12-03-6a98198312",
                "upstream_archive": "mpv-dev-lgpl-x86_64-20261203-git-6a98198312.7z",
                "configure_mode": "-Dgpl=false",
                "mpv_configuration": mpv_cfg,
            },
            "notices": list(REQUIRED_BASE_NOTICES),
            "lgpl_components": components,
            "source_components": [
                "mpv-winbuild-recipe",
                "zhongfly-mpv-winbuild-lgpl",
                "libmpv",
                "ffmpeg",
                "libplacebo",
                "libplacebo-build-scripts",
                "glad",
                "fast_float",
                "libbluray",
                "libudfread",
                "fribidi",
                "lame",
                "libssh",
                "libsoxr",
                "libiconv",
            ],
        }

        licenses_dir = self.root / "licenses"
        licenses_dir.mkdir(parents=True, exist_ok=True)
        for name in REQUIRED_BASE_NOTICES:
            if name != NOTICES_NAME:
                (licenses_dir / name).write_text(f"License text for {name}\n", encoding="utf-8")

        notices_lines = [
            "Dialbird Desktop third-party notices",
            f"Build tag: {inventory['binary_artifact']['build_tag']} (-Dgpl=false)",
            f"Inventory: {INVENTORY_NAME}",
            f"Releases: {EXPECTED_RELEASE_CHANNEL_URL}",
            "Bundled permissive: libass, zlib-ng",
        ]
        for comp_name, comp in components.items():
            notices_lines.append(f"- {comp_name} {comp['version']} ({comp['revision']})")
        notices_text = "\n".join(notices_lines) + "\n"

        notices_path = licenses_dir / NOTICES_NAME
        notices_path.write_text(notices_text, encoding="utf-8")
        inventory_path = licenses_dir / INVENTORY_NAME
        inventory_path.write_text(json.dumps(inventory, indent=2), encoding="utf-8")

        dll_path = self.root / "libmpv-2.dll"
        dll_path.write_bytes(dll_bytes)
        return inventory, inventory_path, notices_path, dll_path

    @staticmethod
    def _make_tar_gz(files: dict[str, bytes]) -> bytes:
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode="w:gz") as tf:
            for name, content in files.items():
                info = tarfile.TarInfo(name=name)
                info.size = len(content)
                tf.addfile(info, io.BytesIO(content))
        return buf.getvalue()

    def make_materials_zip(
        self,
        inventory,
        omit_source=None,
        bad_file_digest=False,
        override_path=None,
        manifest_overrides=None,
        dict_component_entries=False,
        instructions_text=None,
        overlay_files=None,
    ):
        overlay_tar = self._make_tar_gz(
            overlay_files
            if overlay_files is not None
            else {
                "compile-lgpl-libmpv.patch": b"--- a/packages/ffmpeg.cmake\n-        --enable-gpl\n+        -Dgpl=false\n",
                "build.sh": b"#!/bin/bash\nninja -C build64 mpv\n",
            }
        )
        payloads = {
            "BUILD-INSTRUCTIONS.txt": (
                instructions_text.encode("utf-8")
                if instructions_text is not None
                else b"zhongfly/mpv-winbuild compile-lgpl-libmpv.patch (-Dgpl=false) + ninja -C build64 mpv\n"
            ),
            "sources/mpv-winbuild-recipe.tar.gz": b"mpv-winbuild recipe snapshot",
            "sources/zhongfly-mpv-winbuild-lgpl.tar.gz": overlay_tar,
            "sources/libmpv.tar.gz": b"mpv source archive",
            "sources/ffmpeg.tar.xz": b"ffmpeg source archive",
            "sources/libplacebo.tar.gz": b"libplacebo source archive",
            "sources/libplacebo-build-scripts.tar.gz": b"libplacebo build scripts for 40a885d",
            "sources/glad.tar.gz": b"glad source archive",
            "sources/fast_float.tar.gz": b"fast_float source archive",
            "sources/libbluray.tar.bz2": b"libbluray 1.5.2 source archive",
            "sources/libudfread.tar.bz2": b"libudfread 1.2.0 source archive",
            "sources/fribidi.tar.xz": b"fribidi 1.0.18 source archive",
            "sources/lame.tar.gz": b"lame 3.100 source archive",
            "sources/libssh.tar.gz": b"libssh source archive",
            "sources/libsoxr.tar.gz": b"libsoxr source archive",
            "sources/libiconv.tar.gz": b"libiconv 1.19.1 source archive",
        }
        source_map = {}
        for comp_key in inventory["source_components"]:
            if comp_key == omit_source:
                continue
            matching = [p for p in payloads if p.startswith(f"sources/{comp_key}.")]
            member_path = matching[0]
            source_map[comp_key] = {
                "path": member_path,
                "sha256": hashlib.sha256(payloads[member_path]).hexdigest(),
            }

        if dict_component_entries:
            lgpl_manifest = {
                name: {"version": comp["version"], "revision": comp["revision"], "license": comp["license"]}
                for name, comp in inventory["lgpl_components"].items()
            }
        else:
            lgpl_manifest = {
                name: comp["revision"] for name, comp in inventory["lgpl_components"].items()
            }

        manifest = {
            "app_version": "3.4.0",
            "binary_sha256": inventory["binary_artifact"]["sha256"],
            "build_tag": inventory["binary_artifact"]["build_tag"],
            "mpv_configuration": inventory["binary_artifact"].get("mpv_configuration"),
            "lgpl_components": lgpl_manifest,
            "instructions": {
                "path": "BUILD-INSTRUCTIONS.txt",
                "sha256": hashlib.sha256(payloads["BUILD-INSTRUCTIONS.txt"]).hexdigest(),
            },
            "sources": source_map,
        }
        if bad_file_digest and "ffmpeg" in manifest["sources"]:
            manifest["sources"]["ffmpeg"]["sha256"] = "0" * 64
        if override_path is not None and "libmpv" in manifest["sources"]:
            manifest["sources"]["libmpv"]["path"] = override_path
        if manifest_overrides:
            manifest.update(manifest_overrides)

        zip_path = self.root / "DialbirdDesktop-3.4.0-windows-x86_64-lgpl-sources.zip"
        with ZipFile(zip_path, "w") as archive:
            archive.writestr("MANIFEST.json", json.dumps(manifest, indent=2))
            for member, content in payloads.items():
                archive.writestr(member, content)
        return zip_path, hashlib.sha256(zip_path.read_bytes()).hexdigest()

    def make_msix(self, licenses_dir, dll_path, extra_members=None):
        msix_path = self.root / "DialbirdDesktop.msix"
        with ZipFile(msix_path, "w") as archive:
            archive.writestr("AppxManifest.xml", "<Package />")
            archive.write(dll_path, "libmpv-2.dll")
            for lic_file in sorted(licenses_dir.iterdir()):
                if lic_file.is_file():
                    archive.write(lic_file, f"licenses/{lic_file.name}")
            for member, data in (extra_members or {}).items():
                archive.writestr(member, data)
        return msix_path

    def test_repository_inventory_and_notices_pass_preflight(self):
        inventory = verify_local(
            inventory_path=DEFAULT_INVENTORY_PATH,
            notices_path=DEFAULT_NOTICES_PATH,
            allow_missing_dll=True,
        )
        self.assertEqual(inventory["release_channel_url"], EXPECTED_RELEASE_CHANNEL_URL)
        for expected_comp in ("lame", "libssh", "libsoxr", "libiconv", "openal-soft"):
            self.assertIn(expected_comp, inventory["lgpl_components"])
        for expected_src in ("libplacebo-build-scripts", "zhongfly-mpv-winbuild-lgpl", "mpv-winbuild-recipe", "glad", "fast_float", "lame", "libssh", "libsoxr", "libiconv"):
            self.assertIn(expected_src, inventory["source_components"])

    def test_valid_preflight_fixture_and_missing_dll_gate(self):
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        verified = verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)
        self.assertEqual(verified, inventory)

        missing_default = self.root / "nonexistent" / "libmpv-2.dll"
        with self.assertRaisesRegex(ValueError, "Missing Windows LGPL DLL"):
            verify_local(
                inventory_path=inventory_path,
                notices_path=notices_path,
                allow_missing_dll=False,
                default_dll_path=missing_default,
            )
        verify_local(
            inventory_path=inventory_path,
            notices_path=notices_path,
            allow_missing_dll=True,
            default_dll_path=missing_default,
        )

        forbidden_gpl = notices_path.parent / FORBIDDEN_GPL_LICENSE_NAME
        forbidden_gpl.write_text("GNU GENERAL PUBLIC LICENSE Version 3\n", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Forbidden GPL-3.0.txt"):
            verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

    def test_todo_c13_and_release_blocker_rejected_in_notices_and_msix(self):
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        good_notices = notices_path.read_text(encoding="utf-8")

        for bad_snippet in (
            "TODO(C13, release blocker): publish corresponding source\n",
            "todo: add written offer\n",
            "Pending release blocker review\n",
        ):
            notices_path.write_text(good_notices + bad_snippet, encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "TODO or release blocker"):
                verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

        notices_path.write_text(good_notices.replace(INVENTORY_NAME, "OTHER.json"), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, INVENTORY_NAME):
            verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

        notices_path.write_text(good_notices.replace("1.0.18", "1.0.0"), encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "missing version '1.0.18'"):
            verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

        notices_path.write_text(good_notices, encoding="utf-8")
        with warnings.catch_warnings():
            warnings.simplefilter("ignore", UserWarning)
            msix_with_duplicate = self.make_msix(
                notices_path.parent,
                dll_path,
                extra_members={"licenses/THIRD-PARTY-NOTICES.txt": good_notices + "TODO(C13): unfinished\n"},
            )
        with self.assertRaisesRegex(ValueError, "ZIP contains duplicate file names"):
            verify_msix(msix_with_duplicate, inventory)

        notices_path.write_text(good_notices + "TODO(C13, release blocker): bad packaged notice\n", encoding="utf-8")
        msix_bad_notice = self.make_msix(notices_path.parent, dll_path)
        notices_path.write_text(good_notices, encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "TODO or release blocker"):
            verify_msix(msix_bad_notice, inventory)

    def test_dll_hash_size_and_binary_marker_mismatch_rejected(self):
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        original = dll_path.read_bytes()

        dll_path.write_bytes(original + b"\x00")
        with self.assertRaisesRegex(ValueError, "DLL size mismatch"):
            verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

        flipped = bytearray(original)
        flipped[0] ^= 0xFF
        dll_path.write_bytes(bytes(flipped))
        with self.assertRaisesRegex(ValueError, "DLL SHA-256 mismatch"):
            verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)

        missing_marker_inv, missing_inv_path, missing_notices_path, missing_dll_path = self.make_fixture(
            omit_marker="libplacebo"
        )
        with self.assertRaisesRegex(ValueError, "missing expected binary_marker.*libplacebo"):
            verify_dll_bytes(missing_dll_path.read_bytes(), missing_marker_inv)
        with self.assertRaisesRegex(ValueError, "missing expected binary_marker.*libplacebo"):
            verify_local(
                inventory_path=missing_inv_path,
                notices_path=missing_notices_path,
                dll_path=missing_dll_path,
            )

    def test_gpl_markers_rejected_in_dll_and_msix(self):
        for forbidden in FORBIDDEN_GPL_MARKERS:
            inventory, inventory_path, notices_path, dll_path = self.make_fixture(
                extra_dll_bytes=b"\x00" + forbidden.upper() + b"\x00"
            )
            with self.assertRaisesRegex(ValueError, "forbidden GPL/nonfree marker"):
                verify_local(inventory_path=inventory_path, notices_path=notices_path, dll_path=dll_path)
            msix_path = self.make_msix(notices_path.parent, dll_path)
            with self.assertRaisesRegex(ValueError, "forbidden GPL/nonfree marker"):
                verify_msix(msix_path, inventory)

    def test_valid_companion_materials_zip_and_msix_verification(self):
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        zip_path, zip_sha = self.make_materials_zip(inventory, dict_component_entries=True)
        offer_path = notices_path.parent / OFFER_NAME

        offer = verify_materials(
            materials_path=zip_path,
            inventory=inventory,
            expected_sha=zip_sha.upper(),
            source_url=SOURCE_URL,
            app_version="3.4.0.0",
            write_offer_path=offer_path,
        )
        expected_offer = f"Windows LGPL corresponding source materials\n\n{SOURCE_URL}\nSHA-256 {zip_sha}\n"
        self.assertEqual(offer, expected_offer)
        self.assertEqual(offer_path.read_text(encoding="utf-8"), expected_offer)

        msix_path = self.make_msix(notices_path.parent, dll_path)
        rc = main(
            [
                "--verify-local",
                "--verify-materials",
                str(zip_path),
                "--inventory",
                str(inventory_path),
                "--notices",
                str(notices_path),
                "--dll",
                str(dll_path),
                "--expected-sha256",
                zip_sha,
                "--source-url",
                SOURCE_URL,
                "--app-version",
                "3.4.0",
                "--msix",
                str(msix_path),
                "--require-msix-offer",
            ]
        )
        self.assertEqual(rc, 0)

        offer_path.unlink()
        msix_without_offer = self.make_msix(notices_path.parent, dll_path)
        with self.assertRaisesRegex(ValueError, f"missing required licenses/{OFFER_NAME}"):
            verify_materials(
                materials_path=zip_path,
                inventory=inventory,
                expected_sha=zip_sha,
                source_url=SOURCE_URL,
                msix_path=msix_without_offer,
                require_msix_offer=True,
            )

        tampered_dll = self.root / "tampered-libmpv-2.dll"
        tampered_bytes = bytearray(dll_path.read_bytes())
        tampered_bytes[-1] ^= 0x01
        tampered_dll.write_bytes(bytes(tampered_bytes))
        offer_path.write_text(expected_offer, encoding="utf-8")
        msix_tampered_dll = self.make_msix(notices_path.parent, tampered_dll)
        with self.assertRaisesRegex(ValueError, "DLL SHA-256 mismatch"):
            verify_materials(
                materials_path=zip_path,
                inventory=inventory,
                expected_sha=zip_sha,
                source_url=SOURCE_URL,
                msix_path=msix_tampered_dll,
                require_msix_offer=True,
            )

    def test_missing_libplacebo_patches_and_manifest_mismatches_rejected(self):
        inventory, _, _, _ = self.make_fixture()

        bad_inv = copy.deepcopy(inventory)
        bad_inv["source_components"].remove("libplacebo-build-scripts")
        with self.assertRaisesRegex(ValueError, "libplacebo-build-scripts"):
            verify_inventory(bad_inv)

        zip_no_patches, sha_no_patches = self.make_materials_zip(inventory, omit_source="libplacebo-build-scripts")
        with self.assertRaisesRegex(ValueError, "sources differ from inventory source_components"):
            verify_materials(zip_no_patches, inventory, sha_no_patches, SOURCE_URL)

        zip_bad_rev, sha_bad_rev = self.make_materials_zip(
            inventory,
            manifest_overrides={
                "lgpl_components": {
                    **{k: v["revision"] for k, v in inventory["lgpl_components"].items()},
                    "ffmpeg": "deadbeef",
                }
            },
        )
        with self.assertRaisesRegex(ValueError, "revision mismatch for ffmpeg"):
            verify_materials(zip_bad_rev, inventory, sha_bad_rev, SOURCE_URL)

        zip_bad_bin, sha_bad_bin = self.make_materials_zip(
            inventory,
            manifest_overrides={"binary_sha256": "a" * 64},
        )
        with self.assertRaisesRegex(ValueError, "binary_sha256 does not match"):
            verify_materials(zip_bad_bin, inventory, sha_bad_bin, SOURCE_URL)

        for unsafe_path in ("../evil.tar.gz", "/abs/libmpv.tar.gz", "C:/libmpv.tar.gz", "MANIFEST.json"):
            zip_unsafe, sha_unsafe = self.make_materials_zip(inventory, override_path=unsafe_path)
            with self.assertRaisesRegex(ValueError, "Invalid materials path"):
                verify_materials(zip_unsafe, inventory, sha_unsafe, SOURCE_URL)

    def test_bad_url_checksum_and_version_rejected(self):
        inventory, _, _, _ = self.make_fixture()
        zip_path, zip_sha = self.make_materials_zip(inventory)

        for bad_url in (
            "http://github.com/ndkjahgagh/dialbird/releases/download/v3.4.0/DialbirdDesktop-3.4.0-windows-x86_64-lgpl-sources.zip",
            "https://user:secret@github.com/ndkjahgagh/dialbird/releases/download/v3.4.0/sources.zip",
            f"{SOURCE_URL}?token=abc",
            f"{SOURCE_URL}#section",
            f"{SOURCE_URL} ",
        ):
            with self.assertRaisesRegex(ValueError, "HTTPS|Whitespace"):
                verify_materials(zip_path, inventory, zip_sha, bad_url)

        with self.assertRaisesRegex(ValueError, "ZIP SHA-256 mismatch"):
            verify_materials(zip_path, inventory, "0" * 64, SOURCE_URL)

        with self.assertRaisesRegex(ValueError, "64-character hexadecimal SHA-256"):
            verify_materials(zip_path, inventory, "not-a-sha256", SOURCE_URL)

        with self.assertRaisesRegex(ValueError, "Materials URL filename"):
            verify_materials(zip_path, inventory, zip_sha, SOURCE_URL, app_version="9.9.9")

        bad_inner_zip, bad_inner_sha = self.make_materials_zip(inventory, bad_file_digest=True)
        with self.assertRaisesRegex(ValueError, "Materials file SHA-256 mismatch"):
            verify_materials(bad_inner_zip, inventory, bad_inner_sha, SOURCE_URL)

    def test_require_msix_offer_requires_msix_and_forwards_in_verify_local(self):
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        msix_without_offer = self.make_msix(notices_path.parent, dll_path)

        with self.assertRaises(SystemExit) as ctx:
            main(["--verify-local", "--require-msix-offer"])
        self.assertNotEqual(ctx.exception.code, 0)

        with self.assertRaises(SystemExit) as ctx:
            main(
                [
                    "--verify-local",
                    "--inventory",
                    str(inventory_path),
                    "--notices",
                    str(notices_path),
                    "--dll",
                    str(dll_path),
                    "--msix",
                    str(msix_without_offer),
                    "--require-msix-offer",
                ]
            )
        self.assertEqual(ctx.exception.code, 1)

        (notices_path.parent / OFFER_NAME).write_text("source offer\n", encoding="utf-8")
        msix_with_offer = self.make_msix(notices_path.parent, dll_path)
        rc = main(
            [
                "--verify-local",
                "--inventory",
                str(inventory_path),
                "--notices",
                str(notices_path),
                "--dll",
                str(dll_path),
                "--msix",
                str(msix_with_offer),
                "--require-msix-offer",
            ]
        )
        self.assertEqual(rc, 0)

    def test_portable_zip_verifies_inventory_dll_and_only_allows_known_companions(self):
        inventory, _, notices, dll = self.make_fixture()
        package = self.root / "portable.zip"
        with ZipFile(package, "w") as archive:
            archive.write(dll, "DialbirdDesktop/libmpv-2.dll")
            for item in notices.parent.iterdir():
                if item.is_file():
                    archive.write(item, "DialbirdDesktop/licenses/" + item.name)
        verify_msix(package, inventory)
        with ZipFile(package, "a") as archive:
            archive.writestr("DialbirdDesktop/innocent.dll", b"unknown code")
        with self.assertRaisesRegex(ValueError, "unlisted DLL"):
            verify_msix(package, inventory)

    def test_openal_dll_marker_needs_inventory(self):
        inventory, _, _, dll = self.make_fixture(extra_dll_bytes=b"ALSOFT_LOGLEVEL")
        with self.assertRaisesRegex(ValueError, "openal-soft"):
            verify_dll_bytes(dll.read_bytes(), inventory)

    def test_verify_msix_scans_all_dlls_including_runtime_and_validates_runtime_layout(self):
        inventory, _, notices_path, dll_path = self.make_fixture()

        # Clean OpenJDK JRE DLL under runtime/bin/ passes without being listed in companion_dlls.
        msix_clean_runtime_dll = self.make_msix(
            notices_path.parent,
            dll_path,
            extra_members={"runtime/bin/awt.dll": b"MZ\x90\x00clean-openjdk-jre-dll"},
        )
        verify_msix(msix_clean_runtime_dll, inventory)

        # M-5: GPL marker inside runtime/bin/*.dll must be rejected (no blind runtime/ skip).
        msix_gpl_runtime_dll = self.make_msix(
            notices_path.parent,
            dll_path,
            extra_members={"runtime/bin/awt.dll": b"MZ\x90\x00--enable-gpl marker inside runtime"},
        )
        with self.assertRaisesRegex(ValueError, r"runtime/bin/awt\.dll: forbidden GPL/nonfree marker"):
            verify_msix(msix_gpl_runtime_dll, inventory)

        # M-5: unexpected DLL outside runtime/bin/ or media DLL smuggled into runtime/bin/ must be rejected.
        msix_rogue_runtime_path = self.make_msix(
            notices_path.parent,
            dll_path,
            extra_members={"runtime/evil.dll": b"MZ\x90\x00clean"},
        )
        with self.assertRaisesRegex(ValueError, "unexpected DLL outside runtime/bin/"):
            verify_msix(msix_rogue_runtime_path, inventory)

        msix_media_in_runtime = self.make_msix(
            notices_path.parent,
            dll_path,
            extra_members={"runtime/bin/libx264-164.dll": b"MZ\x90\x00clean"},
        )
        with self.assertRaisesRegex(ValueError, "unexpected media/prohibited DLL inside runtime/"):
            verify_msix(msix_media_in_runtime, inventory)

        msix_bad_companion = self.make_msix(
            notices_path.parent,
            dll_path,
            extra_members={"app/companion-extra.DLL": b"PE\x00LIBX264\x00"},
        )
        with self.assertRaisesRegex(ValueError, r"app/companion-extra\.DLL: forbidden GPL/nonfree marker"):
            verify_msix(msix_bad_companion, inventory)

    def test_verify_materials_requires_manifest_app_version_and_normalizes_four_part_msix_version(self):
        inventory, _, _, _ = self.make_fixture()

        zip_path, zip_sha = self.make_materials_zip(inventory)
        offer = verify_materials(
            materials_path=zip_path,
            inventory=inventory,
            expected_sha=zip_sha,
            source_url=SOURCE_URL,
            app_version="3.4.0.2",
        )
        self.assertIn(SOURCE_URL, offer)

        with self.assertRaisesRegex(ValueError, "Materials URL filename"):
            verify_materials(
                materials_path=zip_path,
                inventory=inventory,
                expected_sha=zip_sha,
                source_url=SOURCE_URL,
                app_version="3.4.1.2",
            )

        zip_missing_ver, sha_missing_ver = self.make_materials_zip(
            inventory,
            manifest_overrides={"app_version": None},
        )
        with self.assertRaisesRegex(ValueError, "MANIFEST.json app_version"):
            verify_materials(
                materials_path=zip_missing_ver,
                inventory=inventory,
                expected_sha=sha_missing_ver,
                source_url=SOURCE_URL,
                app_version="3.4.0.0",
            )

        # Explicitly omit the app_version key from MANIFEST.json and verify it fails when app_version is provided.
        zip_omitted_ver = self.root / "DialbirdDesktop-3.4.0-omitted-ver.zip"
        with ZipFile(zip_path, "r") as src_zip, ZipFile(zip_omitted_ver, "w") as dst_zip:
            for item in src_zip.infolist():
                if item.filename == "MANIFEST.json":
                    manifest_data = json.loads(src_zip.read(item.filename).decode("utf-8"))
                    manifest_data.pop("app_version", None)
                    dst_zip.writestr("MANIFEST.json", json.dumps(manifest_data, indent=2))
                else:
                    dst_zip.writestr(item.filename, src_zip.read(item.filename))
        sha_omitted_ver = hashlib.sha256(zip_omitted_ver.read_bytes()).hexdigest()
        with self.assertRaisesRegex(ValueError, "MANIFEST.json app_version"):
            verify_materials(
                materials_path=zip_omitted_ver,
                inventory=inventory,
                expected_sha=sha_omitted_ver,
                source_url=SOURCE_URL,
                app_version="3.4.0",
            )

    def test_verify_media_checks_both_portable_zip_and_msix_and_supports_expected_offer_file(self):
        with self.assertRaises(SystemExit):
            main(["--verify-media", "--verify-local"])
        inventory, inventory_path, notices_path, dll_path = self.make_fixture()
        for pkg_name, dll_member in (
            ("portable.zip", "DialbirdDesktop/libmpv-2.dll"),
            ("DialbirdDesktop.msix", "libmpv-2.dll"),
        ):
            with self.subTest(package=pkg_name):
                pkg = self.root / pkg_name
                with ZipFile(pkg, "w") as output:
                    output.writestr(dll_member, b"fixture")
                args = ["--verify-local", "--msix", str(pkg), "--inventory", str(inventory_path),
                        "--notices", str(notices_path), "--dll", str(dll_path), "--verify-media"]
                with patch("verify_windows_lgpl_release.verify_msix") as verify_package, \
                        patch("verify_windows_lgpl_release.verify_local", wraps=verify_local) as local:
                    # The synthetic fixture differs from the real pinned repository inventory.
                    local.side_effect = lambda **kw: inventory if kw == {"skip_dll": True} else verify_local(**kw)
                    with self.assertRaises(SystemExit):
                        main(args)  # media scan must reject the missing resources
                    verify_package.assert_called_once()
                    self.assertTrue(verify_package.call_args.kwargs.get("media_already_verified"))

        offer_path = notices_path.parent / OFFER_NAME
        offer_path.write_text("Windows LGPL corresponding source materials\n\nhttps://example.invalid/a.zip\nSHA-256 " + "a" * 64 + "\n", encoding="utf-8")
        msix_path = self.make_msix(notices_path.parent, dll_path)
        self.assertEqual(
            main([
                "--verify-local",
                "--skip-local-dll",
                "--inventory", str(inventory_path),
                "--notices", str(notices_path),
                "--msix", str(msix_path),
                "--expected-offer-file", str(offer_path),
                "--require-msix-offer",
            ]),
            0,
        )
        wrong_offer = self.root / "wrong-offer.txt"
        wrong_offer.write_text("mismatch\n", encoding="utf-8")
        with self.assertRaises(SystemExit) as ctx:
            main([
                "--verify-local",
                "--skip-local-dll",
                "--inventory", str(inventory_path),
                "--notices", str(notices_path),
                "--msix", str(msix_path),
                "--expected-offer-file", str(wrong_offer),
                "--require-msix-offer",
            ])
        self.assertEqual(ctx.exception.code, 1)

    def test_restamp_windows_lgpl_sources_updates_version_notices_and_posix_paths(self):
        from restamp_windows_lgpl_sources import restamp_archive

        inventory, _, notices_path, _ = self.make_fixture()
        base_zip, _ = self.make_materials_zip(inventory)
        # Augment fixture with notices entry (matching real release archives) to verify restamping.
        src_zip = self.root / "DialbirdDesktop-3.4.0-windows-x86_64-lgpl-sources-with-notices.zip"
        with ZipFile(base_zip, "r") as zin, ZipFile(src_zip, "w") as zout:
            for item in zin.infolist():
                zout.writestr(item.filename, zin.read(item.filename))
            zout.writestr("licenses/THIRD-PARTY-NOTICES.txt", notices_path.read_bytes())

        updated_notices = notices_path.read_text(encoding="utf-8") + "\n# Restamped notice check\n"
        notices_path.write_text(updated_notices, encoding="utf-8", newline="\n")

        dst_zip = self.root / "DialbirdDesktop-3.5.7-windows-x86_64-lgpl-sources.zip"
        component = json.loads(DEFAULT_INVENTORY_PATH.read_text(encoding="utf-8"))["lgpl_components"]["openal-soft"]
        inventory["lgpl_components"]["openal-soft"] = component
        inventory["source_components"].append("openal-soft")
        (notices_path.parent / DEFAULT_INVENTORY_PATH.name).write_text(json.dumps(inventory), encoding="utf-8")
        source = io.BytesIO()
        with ZipFile(source, "w") as archive:
            archive.comment = component["revision"].encode("ascii")
            for name in ("alc/alc.cpp", "CMakeLists.txt", "COPYING"):
                archive.writestr(name, "fixture")
        with patch("restamp_windows_lgpl_sources.openal_git_archive", return_value=source.getvalue()) as fetch:
            restamp_archive(src_zip, dst_zip, notices_path, "3.5.7")
        fetch.assert_called_once_with(component["revision"])
        dst_sha = hashlib.sha256(dst_zip.read_bytes()).hexdigest()

        with ZipFile(dst_zip, "r") as zf:
            names = zf.namelist()
            self.assertTrue(all("\\" not in n for n in names), f"Backslash found in ZIP entries: {names}")
            manifest = json.loads(zf.read("MANIFEST.json").decode("utf-8"))
            self.assertEqual(manifest["app_version"], "3.5.7")
            self.assertEqual(zf.read("licenses/THIRD-PARTY-NOTICES.txt").decode("utf-8"), updated_notices)
            inst_path = manifest["instructions"]["path"]
            instructions = zf.read(inst_path).decode("utf-8")
            self.assertEqual(manifest["instructions"]["sha256"], hashlib.sha256(instructions.encode("utf-8")).hexdigest())
            # L-5: appended openal-soft archive must use ZIP_DEFLATED and preserve archive date_time.
            openal_member = manifest["sources"]["openal-soft"]["path"]
            openal_info = zf.getinfo(openal_member)
            self.assertEqual(openal_info.compress_type, 8)
            self.assertEqual(openal_info.date_time, zf.getinfo("MANIFEST.json").date_time)

        new_url = "https://github.com/ndkjahgagh/dialbird/releases/download/v3.5.7/DialbirdDesktop-3.5.7-windows-x86_64-lgpl-sources.zip"
        offer = verify_materials(
            materials_path=dst_zip,
            inventory=inventory,
            expected_sha=dst_sha,
            source_url=new_url,
            app_version="3.5.7.0",
        )
        self.assertIn(new_url, offer)

        with self.assertRaisesRegex(ValueError, "Expected semantic version"):
            restamp_archive(src_zip, dst_zip, notices_path, "v3.5.7;bad")

    def test_dll_with_unlisted_lame_libssh_libsoxr_or_libiconv_rejected(self):
        # C02: verifier MUST reject an inventory missing LAME, libssh, libsoxr, or libiconv when present in the DLL.
        for missing_comp in ("lame", "libssh", "libsoxr", "libiconv"):
            inventory, _, _, dll_path = self.make_fixture()
            incomplete = copy.deepcopy(inventory)
            del incomplete["lgpl_components"][missing_comp]
            incomplete["source_components"].remove(missing_comp)
            with self.assertRaisesRegex(ValueError, f"detected LGPL library '{missing_comp}'"):
                verify_dll_bytes(dll_path.read_bytes(), incomplete)

    def test_dll_missing_permissive_notice_and_gpl_feature_token_rejected(self):
        # C02: external permissive library present in DLL must appear in THIRD-PARTY-NOTICES.txt.
        inventory, _, notices_path, dll_path = self.make_fixture(extra_dll_bytes=b"\x00libdav1d\x00OpenSSL 4.2.0-dev\x00")
        with self.assertRaisesRegex(ValueError, "requires 'dav1d'"):
            verify_dll_bytes(dll_path.read_bytes(), inventory, notices_text=notices_path.read_text(encoding="utf-8"))

        # L223: standalone 'gpl' token in 'List of enabled features:' is rejected.
        gpl_feat_inv, _, _, gpl_feat_dll = self.make_fixture()
        tainted = gpl_feat_dll.read_bytes().replace(
            b"List of enabled features: ffmpeg libass",
            b"List of enabled features: ffmpeg gpl   ",
        )
        gpl_feat_inv["binary_artifact"]["size_bytes"] = len(tainted)
        gpl_feat_inv["binary_artifact"]["sha256"] = hashlib.sha256(tainted).hexdigest()
        with self.assertRaisesRegex(ValueError, "forbidden mpv 'gpl' feature token"):
            verify_dll_bytes(tainted, gpl_feat_inv)

        # L223 + M-5: standalone 'gpl' token in a SECOND 'List of enabled features:' is also rejected.
        second_gpl_inv, _, _, second_gpl_dll = self.make_fixture(
            extra_dll_bytes=b"\x00List of enabled features: ffmpeg gpl\n\x00"
        )
        with self.assertRaisesRegex(ValueError, "forbidden mpv 'gpl' feature token"):
            verify_dll_bytes(second_gpl_dll.read_bytes(), second_gpl_inv)

        # L223: missing positive '-Dgpl=false' configuration string is rejected.
        no_cfg_inv, _, _, no_cfg_dll = self.make_fixture()
        stripped = no_cfg_dll.read_bytes().replace(b"-Dgpl=false", b"-Dfoo=false")
        no_cfg_inv["binary_artifact"]["size_bytes"] = len(stripped)
        no_cfg_inv["binary_artifact"]["sha256"] = hashlib.sha256(stripped).hexdigest()
        no_cfg_inv["binary_artifact"].pop("mpv_configuration", None)
        with self.assertRaisesRegex(ValueError, "missing positive LGPL evidence"):
            verify_dll_bytes(stripped, no_cfg_inv)

    def test_materials_rejects_gpl_only_recipe_and_nonexistent_ninja_mpv_lgpl(self):
        # H48: reject stock GPL recipe without -Dgpl=false.
        inventory, _, _, _ = self.make_fixture()
        gpl_only_zip, gpl_only_sha = self.make_materials_zip(
            inventory,
            overlay_files={"packages/ffmpeg.cmake": b"ExternalProject_Add(ffmpeg\n    --enable-gpl\n)\n"},
        )
        with self.assertRaisesRegex(ValueError, "does not configure '-Dgpl=false'"):
            verify_materials(
                materials_path=gpl_only_zip,
                inventory=inventory,
                expected_sha=gpl_only_sha,
                source_url=SOURCE_URL,
                app_version="3.4.0",
            )

        # H48: reject instructions telling users to run nonexistent 'ninja mpv-lgpl'.
        bad_inst_zip, bad_inst_sha = self.make_materials_zip(
            inventory,
            instructions_text="Run ninja mpv-lgpl to rebuild.\n",
        )
        with self.assertRaisesRegex(ValueError, "ninja mpv-lgpl"):
            verify_materials(
                materials_path=bad_inst_zip,
                inventory=inventory,
                expected_sha=bad_inst_sha,
                source_url=SOURCE_URL,
                app_version="3.4.0",
            )

        # H48: reject mismatched mpv_configuration in MANIFEST.json.
        bad_cfg_zip, bad_cfg_sha = self.make_materials_zip(
            inventory,
            manifest_overrides={"mpv_configuration": "Configuration: -Dgpl=false -Dwrong=true"},
        )
        with self.assertRaisesRegex(ValueError, "mpv_configuration"):
            verify_materials(
                materials_path=bad_cfg_zip,
                inventory=inventory,
                expected_sha=bad_cfg_sha,
                source_url=SOURCE_URL,
                app_version="3.4.0",
            )

        # M-5: corrupt (non-tar) overlay archive raises ValueError instead of uncaught tarfile.TarError.
        clean_zip, _ = self.make_materials_zip(inventory)
        corrupt_zip = self.root / "DialbirdDesktop-3.4.0-corrupt-overlay.zip"
        with ZipFile(clean_zip, "r") as zin, ZipFile(corrupt_zip, "w") as zout:
            manifest = json.loads(zin.read("MANIFEST.json").decode("utf-8"))
            bad_overlay = b"not a valid tar archive at all"
            overlay_path = manifest["sources"]["zhongfly-mpv-winbuild-lgpl"]["path"]
            manifest["sources"]["zhongfly-mpv-winbuild-lgpl"]["sha256"] = hashlib.sha256(bad_overlay).hexdigest()
            for item in zin.infolist():
                if item.filename == "MANIFEST.json":
                    zout.writestr(item.filename, json.dumps(manifest, indent=2))
                elif item.filename == overlay_path:
                    zout.writestr(item.filename, bad_overlay)
                else:
                    zout.writestr(item.filename, zin.read(item.filename))
        corrupt_sha = hashlib.sha256(corrupt_zip.read_bytes()).hexdigest()
        with self.assertRaisesRegex(ValueError, "invalid or unreadable LGPL build recipe archive"):
            verify_materials(
                materials_path=corrupt_zip,
                inventory=inventory,
                expected_sha=corrupt_sha,
                source_url=SOURCE_URL,
                app_version="3.4.0",
            )

    def test_verify_msix_and_portable_zip_reject_foreign_os_source_offers_and_inventories(self):
        inventory, _, notices_path, dll_path = self.make_fixture()
        for foreign_name in (
            "LINUX-NATIVE-SOURCE-OFFER.txt",
            "MACOS-NATIVE-SOURCE-OFFER.txt",
            "ANDROID-NATIVE-SOURCE-OFFER.txt",
            "LINUX-NATIVE-INVENTORY.json",
            "MACOS-NATIVE-INVENTORY.json",
        ):
            msix_bad = self.make_msix(
                notices_path.parent,
                dll_path,
                extra_members={f"licenses/{foreign_name}": b"foreign platform notice"},
            )
            with self.assertRaisesRegex(ValueError, "forbidden foreign-OS source offer/inventory"):
                verify_msix(msix_bad, inventory)

            portable_bad = self.root / f"DialbirdDesktop-portable-{foreign_name}.zip"
            with ZipFile(portable_bad, "w") as archive:
                archive.write(dll_path, "DialbirdDesktop/libmpv-2.dll")
                for lic_file in sorted(notices_path.parent.iterdir()):
                    if lic_file.is_file():
                        archive.write(lic_file, f"DialbirdDesktop/licenses/{lic_file.name}")
                archive.writestr(f"DialbirdDesktop/licenses/{foreign_name}", b"foreign platform notice")
            with self.assertRaisesRegex(ValueError, "forbidden foreign-OS source offer/inventory"):
                verify_msix(portable_bad, inventory)

        # Also verify canonical GPL marker JSON matches FORBIDDEN_GPL_MARKERS.
        canonical = json.loads(
            (Path(__file__).resolve().parents[2] / "android/scripts/gpl-prohibited-markers.json").read_text(encoding="utf-8")
        )
        self.assertEqual(
            [m.decode("ascii") for m in FORBIDDEN_GPL_MARKERS],
            canonical["forbidden_gpl_markers"],
        )


if __name__ == "__main__":
    unittest.main()
