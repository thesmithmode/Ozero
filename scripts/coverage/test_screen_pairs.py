import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from scripts.coverage.screen_pairs import check_screens, shard_for


def png(width, height):
    chunk = struct.pack(">4sIIBBBBB", b"IHDR", width, height, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + struct.pack(">I", 13) + chunk + struct.pack(">I", zlib.crc32(chunk))


class ScreenPairTest(unittest.TestCase):
    def test_missing_and_incorrect_dimensions_fail_on_each_platform(self):
        pairs = [{"file": "home.png", "width": 360, "height": 640,
                  "desktop_class": "ru.ozero.desktop.HomeTest"}]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for platform in ("android", "desktop"):
                with self.subTest(platform=platform):
                    self.assertTrue(check_screens(root, pairs, platform))
                    (root / "home.png").write_bytes(png(640, 360))
                    self.assertTrue(check_screens(root, pairs, platform))
                    (root / "home.png").write_bytes(png(360, 640))
                    self.assertEqual([], check_screens(root, pairs, platform))
                    (root / "home.png").unlink()

    def test_invalid_png_fails_and_other_shards_do_not_require_it(self):
        pairs = [{"file": "home.png", "width": 360, "height": 640,
                  "desktop_class": "ru.ozero.desktop.HomeTest"}]
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / "home.png").write_bytes(b"not a PNG")
            self.assertTrue(check_screens(root, pairs, "android"))
            self.assertEqual([], check_screens(root, pairs, "desktop", "desktop-app"))
            self.assertTrue(check_screens(root, pairs, "desktop", shard_for(pairs[0]["desktop_class"])))
            damaged = bytearray(png(360, 640))
            damaged[-1] ^= 1
            (root / "home.png").write_bytes(damaged)
            self.assertTrue(check_screens(root, pairs, "android"))
