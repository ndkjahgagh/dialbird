import importlib.util
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


SCRIPT = Path(__file__).with_name("publish-armv7-generation.py")
spec = importlib.util.spec_from_file_location("publish_armv7_generation", SCRIPT)
publisher = importlib.util.module_from_spec(spec)
spec.loader.exec_module(publisher)


@unittest.skipUnless(sys.platform.startswith("linux"), "Requires Linux directory exchange")
class Armv7PublicationTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        self.root = Path(scratch.name)
        self.source = self.root / "source"
        self.source.mkdir()
        self.destination = self.root / "jniLibs" / "armeabi-v7a"
        self.names = ["libass.so", "libplayer.so"]
        for library in self.names:
            (self.source / library).write_text("verified " + library)

    def test_existing_set_and_unmanaged_library_are_published_together(self):
        self.destination.mkdir(parents=True)
        for name in self.names + ["libffmpegJNI.so"]:
            (self.destination / name).write_text("existing " + name)
        subprocess.run([sys.executable, SCRIPT, "check", self.destination], check=True)
        subprocess.run([sys.executable, SCRIPT, "publish", self.source, self.destination, *self.names], check=True)
        for name in self.names:
            self.assertEqual((self.destination / name).read_text(), "verified " + name)
        self.assertEqual((self.destination / "libffmpegJNI.so").read_text(), "existing libffmpegJNI.so")

    def test_failed_exchange_leaves_previous_generation_in_place(self):
        self.destination.mkdir(parents=True)
        for name in self.names:
            (self.destination / name).write_text("existing " + name)
        with patch.object(publisher, "rename_directory", side_effect=OSError("exchange failed")):
            with self.assertRaisesRegex(OSError, "exchange failed"):
                publisher.publish_generation(self.source, self.destination, self.names)
        for name in self.names:
            self.assertEqual((self.destination / name).read_text(), "existing " + name)
        self.assertEqual(list(self.destination.parent.iterdir()), [self.destination])

    def test_first_generation_installs_the_complete_directory(self):
        publisher.publish_generation(self.source, self.destination, self.names)
        self.assertEqual({entry.name for entry in self.destination.iterdir()}, set(self.names))
        for name in self.names:
            self.assertEqual((self.destination / name).read_text(), "verified " + name)

    def test_incomplete_generation_never_publishes(self):
        (self.source / self.names[-1]).unlink()
        with self.assertRaisesRegex(ValueError, "must exist"):
            publisher.publish_generation(self.source, self.destination, self.names)
        self.assertFalse(self.destination.exists())

    def test_unsupported_destination_is_reported_without_touching_previous_files(self):
        self.destination.mkdir(parents=True)
        marker = self.destination / "libass.so"
        marker.write_text("existing")
        with patch.object(publisher, "rename_directory", side_effect=OSError("exchange unavailable")):
            with self.assertRaisesRegex(OSError, "native Linux filesystem"):
                publisher.check_directory_exchange(self.destination)
        self.assertEqual(marker.read_text(), "existing")
        self.assertEqual(list(self.destination.parent.iterdir()), [self.destination])


if __name__ == "__main__":
    unittest.main()
