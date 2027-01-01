import hashlib
import io
import json
from pathlib import Path
import sys
import tarfile
import tempfile
import unittest
import zipfile

SCRIPT_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(SCRIPT_DIR))

import provision_pinned_linux_libmpv as provisioner  # noqa: E402
import restamp_linux_lgpl_sources as restamper  # noqa: E402


def _sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class LinuxLgplScriptsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)

        self.mpv_bytes = b"\x7fELF\x00Configuration: -Dgpl=false -Dlibmpv=true\nList of enabled features: ffmpeg gl\n"
        self.avcodec_bytes = b"\x7fELF\x00ffmpeg-lgpl-7.1.1\x00"
        self.recipe_bytes = b"#!/usr/bin/env bash\necho ok\n"
        self.src_archive_bytes = b"mpv source tarball bytes"

        self.pin = {
            "platform": "linux",
            "arch": "x86_64",
            "build_recipe": {
                "filename": "build_linux_lgpl_mpv.sh",
                "sha256": _sha256(self.recipe_bytes),
            },
            "lgpl_configuration": {
                "mpv": {"version": "0.41.0", "license": "LGPL-2.1-or-later"},
                "ffmpeg": {"version": "7.1.1", "license": "LGPL-3.0-or-later"},
            },
            "source_archives": [
                {
                    "filename": "archives/mpv.tar.gz",
                    "size_bytes": len(self.src_archive_bytes),
                    "sha256": _sha256(self.src_archive_bytes),
                }
            ],
            "native_libraries": [
                {
                    "filename": "libmpv.so.2",
                    "soname": "libmpv.so.2",
                    "size_bytes": len(self.mpv_bytes),
                    "sha256": _sha256(self.mpv_bytes),
                    "source_filename": "libmpv.so.2.5.0",
                    "component": "mpv",
                    "version": "0.41.0",
                    "license": "LGPL-2.1-or-later",
                },
                {
                    "filename": "libavcodec.so.61",
                    "soname": "libavcodec.so.61",
                    "size_bytes": len(self.avcodec_bytes),
                    "sha256": _sha256(self.avcodec_bytes),
                    "source_filename": "libavcodec.so.61.19.101",
                    "component": "ffmpeg",
                    "version": "7.1.1",
                    "license": "LGPL-3.0-or-later",
                },
            ],
        }

        self.portable_tar = self.root / "DialbirdDesktop-3.6.4-linux-x86_64-portable.tar.gz"
        with tarfile.open(self.portable_tar, "w:gz") as tf:
            for name, payload in (
                ("libmpv.so.2", self.mpv_bytes),
                ("libavcodec.so.61", self.avcodec_bytes),
            ):
                info = tarfile.TarInfo(provisioner.PORTABLE_RESOURCE_PREFIX + name)
                info.size = len(payload)
                tf.addfile(info, io.BytesIO(payload))

        self.sources_zip = self.root / "DialbirdDesktop-3.6.4-linux-x86_64-lgpl-sources.zip"
        manifest = {
            "app_version": "3.6.4",
            "platform": "linux-x86_64",
            "build_recipe": "build_linux_lgpl_mpv.sh",
            "lgpl_configuration": self.pin["lgpl_configuration"],
            "source_archives": self.pin["source_archives"],
            "bundled_shared_libraries": [
                {"filename": "libmpv.so.2.5.0", "size_bytes": len(self.mpv_bytes), "sha256": _sha256(self.mpv_bytes)},
                {"filename": "libavcodec.so.61.19.101", "size_bytes": len(self.avcodec_bytes), "sha256": _sha256(self.avcodec_bytes)},
            ],
            "instructions": {
                "path": "BUILD-INSTRUCTIONS.txt",
                "sha256": _sha256(b"Dialbird Desktop 3.6.4 Linux rebuild\n"),
            },
        }
        with zipfile.ZipFile(self.sources_zip, "w") as zf:
            zf.writestr("MANIFEST.json", json.dumps(manifest))
            zf.writestr("build_linux_lgpl_mpv.sh", self.recipe_bytes)
            zf.writestr("archives/mpv.tar.gz", self.src_archive_bytes)
            zf.writestr("BUILD-INSTRUCTIONS.txt", "Dialbird Desktop 3.6.4 Linux rebuild\n")

        self.pin["baseline"] = {
            "app_version": "3.6.4",
            "artifacts": [
                {"url": "https://example.invalid/DialbirdDesktop-3.6.4-linux-x86_64-lgpl-sources.zip", "sha256": _sha256(self.sources_zip.read_bytes())},
                {"url": "https://example.invalid/DialbirdDesktop-3.6.4-linux-x86_64-portable.tar.gz", "sha256": _sha256(self.portable_tar.read_bytes())},
            ],
        }
        self.pin_path = self.root / "LINUX-NATIVE-INVENTORY.pin.json"
        self.pin_path.write_text(json.dumps(self.pin, indent=2), encoding="utf-8")

    def test_provision_from_portable_extracts_verifies_and_is_idempotent(self):
        out_dir = self.root / "mpv-lgpl"
        stale = out_dir / "libstale.so.9"
        out_dir.mkdir(parents=True)
        stale.write_bytes(b"stale")

        rc = provisioner.main(["--pin", str(self.pin_path), "--output-dir", str(out_dir), "--from-portable", str(self.portable_tar)])
        self.assertEqual(rc, 0)
        self.assertFalse(stale.exists())
        self.assertEqual((out_dir / "libmpv.so.2").read_bytes(), self.mpv_bytes)
        self.assertEqual((out_dir / "libavcodec.so.61").read_bytes(), self.avcodec_bytes)

        # Idempotent --verify-only passes when already cached.
        self.assertEqual(provisioner.main(["--pin", str(self.pin_path), "--output-dir", str(out_dir), "--verify-only"]), 0)

        # H-3: unexpected extra *.so* in output_dir must invalidate cache and be cleaned on reprovision.
        rogue = out_dir / "librogue_gpl.so.1"
        rogue.write_bytes(b"\x7fELFrogue")
        self.assertFalse(provisioner.is_output_dir_verified(self.pin, out_dir, provisioner.load_forbidden_markers()))
        self.assertEqual(provisioner.main(["--pin", str(self.pin_path), "--output-dir", str(out_dir), "--verify-only"]), 1)
        rc = provisioner.main(["--pin", str(self.pin_path), "--output-dir", str(out_dir), "--from-portable", str(self.portable_tar)])
        self.assertEqual(rc, 0)
        self.assertFalse(rogue.exists())
        self.assertEqual(next(self.root.glob(".dialbird-previous-*/libraries/libstale.so.9")).read_bytes(), b"stale")

    def test_custom_output_preserves_unrelated_files_and_directories(self):
        dest = self.root / "custom"
        child = dest / "unrelated"
        child.mkdir(parents=True)
        for sentinel in (dest / "notes.txt", child / "keep.txt", dest / "libother.so.1"):
            sentinel.write_bytes(b"preserve")
        args = ["--pin", str(self.pin_path), "--output-dir", str(dest), "--from-portable", str(self.portable_tar)]
        self.assertEqual(provisioner.main(args), provisioner.EXIT_VERIFICATION_ERROR)
        for sentinel in (dest / "notes.txt", child / "keep.txt", dest / "libother.so.1"):
            self.assertEqual(sentinel.read_bytes(), b"preserve")
        self.assertFalse((dest / "libmpv.so.2").exists())

    def test_linked_output_is_never_treated_as_a_cache(self):
        dest = self.root / "target"
        linked = self.root / "linked"
        provisioner.provision_from_portable(self.pin, self.portable_tar, dest)
        try:
            linked.symlink_to(dest, target_is_directory=True)
        except OSError as exc:
            if sys.platform != "win32" or not hasattr(Path, "is_junction"):
                self.skipTest(f"Cannot create test symlink: {exc}")
            # Unprivileged Windows builders can create directory junctions.
            import _winapi
            _winapi.CreateJunction(str(dest), str(linked))
        self.assertFalse(provisioner.is_output_dir_verified(self.pin, linked, ()))
        with self.assertRaisesRegex(ValueError, "linked output"):
            provisioner.provision_from_portable(self.pin, self.portable_tar, linked)
        self.assertEqual((dest / "libmpv.so.2").read_bytes(), self.mpv_bytes)

    def test_provision_rejects_gpl_tainted_libmpv_and_hash_mismatch(self):
        bad_mpv = self.mpv_bytes.replace(b"-Dgpl=false", b"-Dgpl=true ")
        with self.assertRaisesRegex(ValueError, "forbidden GPL/nonfree marker"):
            provisioner.verify_library_bytes(
                bad_mpv,
                "libmpv.so.2",
                len(bad_mpv),
                _sha256(bad_mpv),
                provisioner.load_forbidden_markers(),
            )

        # M-5: second 'List of enabled features:' containing 'gpl' must be rejected even after a clean first match.
        second_gpl_mpv = self.mpv_bytes + b"List of enabled features: ffmpeg gpl\n"
        with self.assertRaisesRegex(ValueError, "forbidden mpv 'gpl' feature token"):
            provisioner.verify_library_bytes(
                second_gpl_mpv,
                "libmpv.so.2",
                len(second_gpl_mpv),
                _sha256(second_gpl_mpv),
                provisioner.load_forbidden_markers(),
            )

        out_dir = self.root / "out-bad"
        with self.assertRaisesRegex(ValueError, "Portable tarball SHA-256 mismatch"):
            provisioner.provision_from_portable(self.pin, self.portable_tar, out_dir, expected_archive_sha="0" * 64)

    def test_working_tree_linux_build_recipe_hardening_and_baseline_pin(self):
        # H-2: build_recipe.sha256 stays pinned to the reviewed v3.6.4 baseline lgpl-sources.zip archive,
        # while working-tree build_linux_lgpl_mpv.sh enforces HTTPS-only curl, all 7 upstream tarball
        # SHA-256 checksums from LINUX-NATIVE-INVENTORY.pin.json, and an immutable libplacebo commit SHA.
        repo_pin = json.loads(provisioner.DEFAULT_PIN_PATH.read_text(encoding="utf-8"))
        self.assertEqual(
            repo_pin["build_recipe"]["sha256"],
            "9bb5c21dfa0bd0b4b82772a543f860026ff478858150089bd3a387a9195365cb",
        )
        recipe_text = (SCRIPT_DIR / "build_linux_lgpl_mpv.sh").read_text(encoding="utf-8")
        self.assertIn("--proto '=https' --proto-redir '=https'", recipe_text)
        self.assertNotIn("git clone --depth 1 --branch", recipe_text)
        self.assertIn('LIBPLACEBO_COMMIT="9c4b6bbd7a1e223ffdd61affc4e5d463d42d4345"', recipe_text)
        for archive in repo_pin["source_archives"]:
            if "libplacebo" in archive["filename"]:
                continue
            self.assertIn(
                archive["sha256"],
                recipe_text,
                f"Missing pinned SHA-256 for {archive['filename']} in build_linux_lgpl_mpv.sh",
            )

    def test_new_recipe_needs_a_separately_reviewed_inventory(self):
        current_recipe = (SCRIPT_DIR / "build_linux_lgpl_mpv.sh").read_bytes()
        fresh = self.root / "new-build.zip"
        destination = self.root / "new-release.zip"
        with zipfile.ZipFile(self.sources_zip) as zin, zipfile.ZipFile(fresh, "w") as zout:
            for name in zin.namelist():
                zout.writestr(name, current_recipe if name == "build_linux_lgpl_mpv.sh" else zin.read(name))
        with self.assertRaisesRegex(ValueError, "build recipe hash mismatch"):
            restamper.restamp_linux_sources(fresh, destination, "3.9.0", pin_path=self.pin_path)
        self.assertFalse(destination.exists())
        reviewed = self.root / "new-reviewed-pin.json"
        self.pin["build_recipe"]["sha256"] = _sha256(current_recipe)
        reviewed.write_text(json.dumps(self.pin), encoding="utf-8")
        restamper.restamp_linux_sources(fresh, destination, "3.9.0", pin_path=reviewed)
        with zipfile.ZipFile(destination) as archive:
            self.assertEqual(archive.read("build_linux_lgpl_mpv.sh"), current_recipe)

    def test_restamp_linux_sources_updates_version_and_passes_verify_sources(self):
        dst_zip = self.root / "DialbirdDesktop-3.9.0-linux-x86_64-lgpl-sources.zip"
        restamper.restamp_linux_sources(self.sources_zip, dst_zip, "3.9.0", pin_path=self.pin_path)
        with zipfile.ZipFile(dst_zip, "r") as zf:
            manifest = json.loads(zf.read("MANIFEST.json").decode("utf-8"))
            self.assertEqual(manifest["app_version"], "3.9.0")
            instructions = zf.read("BUILD-INSTRUCTIONS.txt").decode("utf-8")
            self.assertIn("Dialbird Desktop 3.9.0", instructions)
            self.assertEqual(manifest["instructions"]["sha256"], _sha256(instructions.encode("utf-8")))

        restamper.restamp_linux_sources(dst_zip, dst_zip, "3.9.1", pin_path=self.pin_path)
        with zipfile.ZipFile(dst_zip) as archive:
            self.assertEqual("3.9.1", json.loads(archive.read("MANIFEST.json"))["app_version"])

        with self.assertRaisesRegex(ValueError, "Expected semantic version"):
            restamper.restamp_linux_sources(self.sources_zip, dst_zip, "v3.9.0", pin_path=self.pin_path)


if __name__ == "__main__":
    unittest.main()
