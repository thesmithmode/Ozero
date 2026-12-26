"""Pure validation of the installed-window icon evidence; no display is opened."""
from pathlib import Path
import runpy
import unittest


SCRIPT = Path(__file__).resolve().parents[2] / ".github/scripts/linux-deb-launch-entry.py"
icon = runpy.run_path(str(SCRIPT))


def artwork(size):
    blue = 0xff102539
    white = 0xffffffff
    pixels = [blue] * (size * size)
    # Four separate upper figures and the white reflection band, at every size.
    for y in range(size // 5, size // 2):
        for x in (size // 5, size * 2 // 5, size * 3 // 5, size * 4 // 5):
            pixels[y * size + x] = white
    for y in range(size * 3 // 4, size * 4 // 5):
        for x in range(size // 5, size * 4 // 5):
            pixels[y * size + x] = white
    return pixels


def record(size, pixels):
    return [size, size, *pixels]


class InstalledWindowIconEvidenceTest(unittest.TestCase):
    def test_multiple_sizes_require_expected_colors_and_silhouette(self):
        matches = icon["ozero_net_wm_icons"](record(24, artwork(24)) + record(64, artwork(64)))
        self.assertEqual([24, 64], [entry[0] for entry in matches])
        self.assertTrue(all(entry[1] > entry[2] > 0 for entry in matches))

    def test_kotlin_color_or_missing_reflection_is_not_ozero_evidence(self):
        wrong = [0xff7f52ff if pixel == 0xff102539 else pixel for pixel in artwork(64)]
        no_reflection = artwork(64)
        for y in range(64 * 68 // 100, 64 * 90 // 100):
            no_reflection[y * 64:(y + 1) * 64] = [0xff102539] * 64
        self.assertIsNone(icon["ozero_icon_metrics"](wrong, 64, 64))
        self.assertIsNone(icon["ozero_icon_metrics"](no_reflection, 64, 64))

    def test_malformed_or_truncated_property_fails_closed(self):
        self.assertEqual([], icon["ozero_net_wm_icons"]([64, 64, 0xff102539]))
        self.assertEqual([], icon["ozero_net_wm_icons"]([0, 64]))
        self.assertEqual([], icon["ozero_net_wm_icons"](record(24, artwork(24)) + [3]))


if __name__ == "__main__":
    unittest.main()
