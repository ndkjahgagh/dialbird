"""Catalog checks runnable without Xcode. Xcode compilation and device checks remain separate."""
import json
from pathlib import Path
import struct
import unittest


APPLE = Path(__file__).resolve().parents[1]
CATALOG = APPLE / "Dialbird/Resources/Assets.xcassets"
TV = CATALOG / "TVAppIcon.brandassets"


class AppleArtworkTest(unittest.TestCase):
    def check_png(self, path, width, height, color_type):
        with path.open("rb") as source:
            self.assertEqual(source.read(8), b"\x89PNG\r\n\x1a\n", path)
            self.assertEqual(source.read(8), b"\0\0\0\rIHDR", path)
            w, h, depth, actual = struct.unpack(">IIBB", source.read(10))
        self.assertEqual((w, h, depth, actual), (width, height, 8, color_type), path)

    def check_set(self, folder, width, height, scales, color_type):
        records = json.loads((folder / "Contents.json").read_text(encoding="utf-8-sig"))["images"]
        self.assertCountEqual([item["scale"] for item in records], [f"{s}x" for s in scales])
        for item in records:
            scale = int(item["scale"][:-1])
            self.check_png(folder / item["filename"], scale * width, scale * height, color_type)

    def test_tv_background_is_rgb_and_shelf_has_two_native_scales(self):
        self.check_set(TV / "App Icon.imagestack/Back.imagestacklayer/Content.imageset", 400, 240, (1, 2), 2)
        self.check_set(TV / "App Store.imagestack/Back.imagestacklayer/Content.imageset", 1280, 768, (1,), 2)
        self.check_set(TV / "Top Shelf Image.imageset", 1920, 720, (1, 2), 2)
        self.check_set(TV / "Top Shelf Wide.imageset", 2320, 720, (1, 2), 2)

    def test_ios_icon_appearances_and_in_app_mark(self):
        self.check_set(CATALOG / "DialbirdMark.imageset", 256, 256, (1, 2, 3), 6)
        icons = CATALOG / "AppIcon.appiconset"
        records = json.loads((icons / "Contents.json").read_text(encoding="utf-8-sig"))["images"]
        expected = {"any": 2, "dark": 6, "tinted": 0}
        for item in records:
            self.assertEqual(item["platform"], "ios")
            self.assertEqual(item["size"], "1024x1024")
            mode = next((a["value"] for a in item.get("appearances", []) if a["appearance"] == "luminosity"), "any")
            self.check_png(icons / item["filename"], 1024, 1024, expected.pop(mode))
        self.assertFalse(expected)

    def test_top_shelf_fallback_is_packaged_by_the_extension(self):
        target = (APPLE / "project.yml").read_text().split("\n  DialbirdTopShelf:\n", 1)[1].split("\n  DialbirdTests:", 1)[0]
        for scale in (1, 2):
            resource = f"DialbirdTopShelf/Resources/ShelfMark-{scale}x.png"
            self.assertIn(f"- path: {resource}", target)
            self.check_png(APPLE / resource, 400 * scale, 400 * scale, 2)
