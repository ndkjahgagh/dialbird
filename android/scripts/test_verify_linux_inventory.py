import hashlib
import io
import json
from pathlib import Path
import tarfile
import tempfile
import unittest
import zipfile

from verify_linux_inventory import verify_baseline, verify_sources


def sha(data):
    return hashlib.sha256(data).hexdigest()


class LinuxInventoryTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.sources = Path(workspace.name) / "sources.zip"
        self.portable = Path(workspace.name) / "portable.tar.gz"
        component = {"version": "1", "license": "LGPL-2.1-or-later"}
        name = "libmpv.so.2"
        row = {"filename": name, "soname": name, "size_bytes": 3, "sha256": sha(b"lib")}
        self.pin = {
            "platform": "linux", "arch": "x86_64",
            "lgpl_configuration": {"mpv": component},
            "source_archives": [{"filename": "archives/mpv.tar.gz", "size_bytes": 3, "sha256": sha(b"src")}],
            "build_recipe": {"filename": "build.sh", "sha256": sha(b"recipe")},
            "native_libraries": [{**row, **component, "component": "mpv", "source_filename": name + ".1"}],
        }
        self.manifest = {
            "platform": "linux-x86_64",
            "lgpl_configuration": self.pin["lgpl_configuration"],
            "build_recipe": "build.sh",
            "source_archives": self.pin["source_archives"],
            "bundled_shared_libraries": [{"filename": name + ".1", "size_bytes": 3, "sha256": row["sha256"]}],
        }
        self.make_sources()
        inventory = {"platform": "linux", "arch": "x86_64", "package_version": "1", "native_libraries": [row]}
        with tarfile.open(self.portable, "w:gz") as portable:
            for filename, data in [(name, b"lib"), ("licenses/LINUX-NATIVE-INVENTORY.json", json.dumps(inventory).encode())]:
                entry = tarfile.TarInfo("DialbirdDesktop/lib/app/resources/" + filename)
                entry.size = len(data)
                portable.addfile(entry, io.BytesIO(data))
        self.pin["baseline"] = {"app_version": "1", "artifacts": [
            {"url": "https://example.org/a-lgpl-sources.zip", "sha256": sha(self.sources.read_bytes())},
            {"url": "https://example.org/a-portable.tar.gz", "sha256": sha(self.portable.read_bytes())},
        ]}

    def make_sources(self, source=b"src"):
        with zipfile.ZipFile(self.sources, "w") as archive:
            archive.writestr("MANIFEST.json", json.dumps(self.manifest))
            archive.writestr("build.sh", b"recipe")
            archive.writestr("archives/mpv.tar.gz", source)

    def test_matching_baseline_and_restamped_offer(self):
        verify_sources(self.pin, self.sources)
        verify_baseline(self.pin, self.sources, self.portable)
        self.manifest["app_version"] = "2"
        self.make_sources()
        verify_sources(self.pin, self.sources)
        with self.assertRaisesRegex(ValueError, "baseline hash"):
            verify_baseline(self.pin, self.sources, self.portable)

    def test_modified_source_bytes(self):
        self.make_sources(b"bad")
        with self.assertRaisesRegex(ValueError, "source bytes mismatch"):
            verify_sources(self.pin, self.sources)

    def test_wrong_library_hash(self):
        self.pin["native_libraries"][0]["sha256"] = sha(b"bad")
        with self.assertRaisesRegex(ValueError, "bundled shared libraries"):
            verify_sources(self.pin, self.sources)
        with self.assertRaisesRegex(ValueError, "portable library bytes"):
            verify_baseline(self.pin, self.sources, self.portable)

    def test_license_mismatch(self):
        self.pin["native_libraries"][0]["license"] = "GPL-3.0-only"
        with self.assertRaisesRegex(ValueError, "license"):
            verify_sources(self.pin, self.sources)


if __name__ == "__main__":
    unittest.main()
