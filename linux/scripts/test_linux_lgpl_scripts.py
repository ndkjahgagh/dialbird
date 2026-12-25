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

        out_dir = self.root / "out-bad"
        with self.assertRaisesRegex(ValueError, "Portable tarball SHA-256 mismatch"):
            provisioner.provision_from_portable(self.pin, self.portable_tar, out_dir, expected_archive_sha="0" * 64)

    def test_restamp_linux_sources_updates_version_and_passes_verify_sources(self):
        dst_zip = self.root / "DialbirdDesktop-3.9.0-linux-x86_64-lgpl-sources.zip"
        restamper.restamp_linux_sources(self.sources_zip, dst_zip, "3.9.0", pin_path=self.pin_path)
        with zipfile.ZipFile(dst_zip, "r") as zf:
            manifest = json.loads(zf.read("MANIFEST.json").decode("utf-8"))
            self.assertEqual(manifest["app_version"], "3.9.0")
            instructions = zf.read("BUILD-INSTRUCTIONS.txt").decode("utf-8")
            self.assertIn("Dialbird Desktop 3.9.0", instructions)
            self.assertEqual(manifest["instructions"]["sha256"], _sha256(instructions.encode("utf-8")))

        with self.assertRaisesRegex(ValueError, "Expected semantic version"):
            restamper.restamp_linux_sources(self.sources_zip, dst_zip, "v3.9.0", pin_path=self.pin_path)


if __name__ == "__main__":
    unittest.main()
