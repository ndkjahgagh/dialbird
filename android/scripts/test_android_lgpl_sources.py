"""Offline exercise of the exact source-archive offer embedded in staged packages."""
import hashlib
import io
from pathlib import Path
import re
import sys
import tempfile
import unittest
from unittest.mock import patch
from zipfile import ZipFile

import android_lgpl_sources as sources


def tree(repo, revision, submodules=None):
    data = io.BytesIO()
    with ZipFile(data, "w") as zip_file:
        zip_file.comment = revision.encode("ascii")
        zip_file.writestr("source.c", "/* synthetic source */")
    return data.getvalue()


class AndroidLgplSourcesTest(unittest.TestCase):
    def test_offer_in_apk_and_bundle_must_match_archive(self):
        version = re.search(r"^dialbirdVersionName=(\S+)$",
                            (sources.ANDROID / "gradle.properties").read_text(encoding="utf-8"), re.MULTILINE)[1]
        with tempfile.TemporaryDirectory() as temp, patch.object(sources, "source_bytes", tree):
            stage = Path(temp)
            assets = stage / "assets"
            companion = stage / sources.INVENTORY["companion_source_archive_pattern"].format(version=version)
            with patch.object(sys, "argv", ["sources", "--build", str(assets), str(companion)]):
                sources.main()
            offer = (assets / "licenses" / sources.OFFER).read_bytes()
            with ZipFile(companion) as source:
                # Independent of SCRIPTS so a shared omission by build and offer fails.
                for path in ("scripts/publish-armv7-generation.py", "scripts/armv7-dovi.Cargo.lock",
                             "scripts/rebuild-armv7-runtime.sh", "scripts/build-media3-ffmpeg-lgpl.ps1",
                             "scripts/patches/apply_ffmpeg_jni_swr_reinit.py", "scripts/gpl-prohibited-markers.json",
                             "scripts/release_media.py", "scripts/release_common.py",
                             "app/src/main/assets/licenses/ANDROID-NATIVE-INVENTORY.json"):
                    self.assertEqual(source.read(path), (sources.ANDROID / path).read_bytes())
                with ZipFile(io.BytesIO(source.read("sources/libplacebo.zip"))) as placebo:
                    self.assertIn("3rdparty/glad/source.c", placebo.namelist())
                    self.assertIn("3rdparty/fast_float/source.c", placebo.namelist())
            self.assertIn(companion.name.encode(), offer)
            self.assertIn(hashlib.sha256(companion.read_bytes()).hexdigest().encode(), offer)
            apk, aab = stage / "app.apk", stage / "app.aab"
            with ZipFile(apk, "w") as archive:
                archive.writestr("assets/licenses/" + sources.OFFER, offer)
            with ZipFile(aab, "w") as archive:
                archive.writestr("base/assets/licenses/" + sources.OFFER, offer)
            with patch.object(sys, "argv", ["sources", str(companion), str(apk), str(aab)]):
                sources.main()
                with ZipFile(aab, "w") as archive:
                    archive.writestr("base/assets/licenses/" + sources.OFFER, offer[:-10])
                with self.assertRaisesRegex(ValueError, "incorrect corresponding source"):
                    sources.main()


if __name__ == "__main__":
    unittest.main()
