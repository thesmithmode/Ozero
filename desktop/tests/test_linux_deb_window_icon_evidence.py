"""Pure validation of the installed-window icon evidence; no display is opened."""
from pathlib import Path
from types import SimpleNamespace
import hashlib
import runpy
import sys
import unittest
from unittest.mock import patch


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


def grey_reflection(size):
    return [0xffaaaaaa if pixel == 0xffffffff and index // size >= size * 68 // 100 else pixel
            for index, pixel in enumerate(artwork(size))]


class InstalledWindowIconEvidenceTest(unittest.TestCase):
    def test_artwork_fingerprint_covers_every_argb_pixel(self):
        pixels = artwork(24)
        expected = hashlib.sha256(b''.join(pixel.to_bytes(4, 'big') for pixel in pixels)).hexdigest()
        frames = [(24, 24, pixels)]
        self.assertEqual([f'OZERO_ICON_SHA256 width=24 height=24 sha256={expected}'],
                         icon['ozero_icon_hash_lines'](frames))
        altered = pixels.copy()
        altered[-1] ^= 1
        self.assertNotEqual(icon['ozero_icon_hash_lines'](frames),
                            icon['ozero_icon_hash_lines']([(24, 24, altered)]))
        self.assertEqual([], icon['ozero_icon_hash_lines'](None))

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

    def test_grey_reflection_and_damaged_reference_are_not_evidence(self):
        pixels = grey_reflection(64)
        self.assertIsNone(icon["ozero_icon_metrics"](pixels, 64, 64))
        self.assertEqual([], icon["ozero_icon_matches"]([(64, 64, pixels[:-1])]))
        self.assertEqual([], icon["ozero_icon_matches"]([(64, 63, pixels)]))
        pixels[-1] ^= 1
        self.assertEqual([], icon["ozero_icon_matches"]([(64, 64, pixels)]))

    def test_exact_reference_checks_every_pixel_and_dimensions(self):
        pixels = grey_reflection(64)
        for y in range(64 // 5, 64 // 2):
            for x in (64 // 5, 64 * 2 // 5, 64 * 3 // 5, 64 * 4 // 5):
                pixels[y * 64 + x + 1] = 0xffffffff
        digest = hashlib.sha256(b''.join(pixel.to_bytes(4, 'big') for pixel in pixels)).hexdigest()
        references = icon["ozero_icon_matches"].__globals__["OZERO_ICON_SHA256"]
        with patch.dict(references, {64: digest}):
            self.assertEqual(1, len(icon["ozero_icon_matches"]([(64, 64, pixels)])))
            self.assertTrue(icon["ozero_icon_diagnostic_lines"]([(64, 64, pixels)])[0].endswith("reason=ok"))
            for index in (0, len(pixels) // 2, len(pixels) - 1):
                changed = pixels.copy()
                changed[index] ^= 1
                self.assertEqual([], icon["ozero_icon_matches"]([(64, 64, changed)]))
            self.assertEqual([], icon["ozero_icon_matches"]([(64, 64, pixels[:-1])]))
            self.assertEqual([], icon["ozero_icon_matches"]([(64, 63, pixels)]))

    def test_reference_hash_does_not_override_other_criteria(self):
        pixels = [0xff102539] * (64 * 64)
        digest = hashlib.sha256(b''.join(pixel.to_bytes(4, 'big') for pixel in pixels)).hexdigest()
        references = icon["ozero_icon_matches"].__globals__["OZERO_ICON_SHA256"]
        with patch.dict(references, {64: digest}):
            self.assertEqual([], icon["ozero_icon_matches"]([(64, 64, pixels)]))
            self.assertTrue(icon["ozero_icon_diagnostic_lines"]([(64, 64, pixels)])[0]
                            .endswith("reason=white,left,right,lower"))

    def test_ewmh_requires_a_redirect_owner_and_matching_wm_anchor(self):
        atoms = {"_NET_SUPPORTING_WM_CHECK": 1, "_NET_WM_ICON": 2, "_NET_SUPPORTED": 3, "WM_S0": 4}
        x = SimpleNamespace(SubstructureRedirectMask=16)
        xatom = SimpleNamespace(WINDOW=1, ATOM=2)
        anchor = SimpleNamespace(get_full_property=lambda *_: SimpleNamespace(value=[10]))
        root = SimpleNamespace(
            get_attributes=lambda: SimpleNamespace(all_event_masks=16),
            get_full_property=lambda atom, _type: SimpleNamespace(value=[10] if atom == 1 else [2]),
        )
        connection = SimpleNamespace(
            screen=lambda: SimpleNamespace(root=root),
            intern_atom=lambda name: atoms[name],
            get_selection_owner=lambda _atom: SimpleNamespace(id=11),
            create_resource_object=lambda _type, _id: anchor,
        )
        with patch.dict(sys.modules, {"Xlib": SimpleNamespace(X=x, Xatom=xatom)}):
            icon["require_ewmh_icon_capability"](connection)
            root.get_attributes = lambda: SimpleNamespace(all_event_masks=0)
            with self.assertRaises(AssertionError):
                icon["require_ewmh_icon_capability"](connection)
            root.get_attributes = lambda: SimpleNamespace(all_event_masks=16)
            connection.get_selection_owner = lambda _atom: 0
            with self.assertRaises(AssertionError):
                icon["require_ewmh_icon_capability"](connection)

    def test_minimal_wm_maps_windows_and_only_applies_requested_geometry(self):
        calls = []
        window = SimpleNamespace(
            change_property=lambda *args: calls.append(("property", args)),
            map=lambda: calls.append(("map",)),
            configure=lambda **kwargs: calls.append(("configure", kwargs)),
        )
        x = SimpleNamespace(
            MapRequest=20, ConfigureRequest=23, NONE=0, CWX=1, CWY=2, CWWidth=4,
            CWHeight=8, CWBorderWidth=16, CWSibling=32, CWStackMode=64,
        )
        icon["handle_wm_event"](SimpleNamespace(type=x.MapRequest, window=window), x, 99)
        self.assertEqual([("property", (99, 99, 32, [1, 0])), ("map",)], calls)
        event = SimpleNamespace(
            type=x.ConfigureRequest, window=window, value_mask=x.CWX | x.CWHeight,
            x=12, y=20, width=400, height=700, border_width=0, sibling=0, stack_mode=0,
        )
        icon["handle_wm_event"](event, x, 99)
        self.assertEqual(("configure", {"x": 12, "height": 700}), calls[-1])
        self.assertEqual(3, len(calls))

    def test_dimension_diagnostics_never_include_pixel_values(self):
        data = record(24, artwork(24)) + record(64, artwork(64))
        frames = icon["net_wm_icon_frames"](data)
        self.assertEqual([(24, 24), (64, 64)], icon["net_wm_icon_dimensions"](frames))
        self.assertTrue(icon["check_net_wm_icon"](data))
        self.assertIsNone(icon["net_wm_icon_frames"](data + [3]))
        self.assertFalse(icon["check_net_wm_icon"](data + [3]))
        self.assertIsNone(icon["net_wm_icon_frames"]([64, 64, 0xff102539]))

    def test_artwork_diagnostic_reports_existing_criteria(self):
        frames = icon["net_wm_icon_frames"](record(24, artwork(24)))
        self.assertEqual(
            ["OZERO_MINT_EWMH_ICON_FRAME width=24 height=24 area=576 "
             "dark=529 white=47 left=16 right=16 lower=15 reason=ok"],
            icon["ozero_icon_diagnostic_lines"](frames),
        )
        self.assertEqual(1, len(icon["ozero_icon_matches"](frames)))

    def test_solid_icon_diagnostic_reports_failed_criteria(self):
        frames = icon["net_wm_icon_frames"](record(24, [0xff102539] * 576))
        self.assertEqual(
            ["OZERO_MINT_EWMH_ICON_FRAME width=24 height=24 area=576 "
             "dark=576 white=0 left=0 right=0 lower=0 reason=white,left,right,lower"],
            icon["ozero_icon_diagnostic_lines"](frames),
        )
        self.assertEqual([], icon["ozero_icon_matches"](frames))

    def test_damaged_icon_diagnostic_never_reports_partial_pixels(self):
        frames = icon["net_wm_icon_frames"](record(24, artwork(24)) + [3])
        self.assertEqual(
            ["OZERO_MINT_EWMH_ICON_FRAME reason=invalid_property"],
            icon["ozero_icon_diagnostic_lines"](frames),
        )
        self.assertEqual([], icon["ozero_icon_matches"](frames))

    def test_malformed_or_truncated_property_fails_closed(self):
        self.assertEqual([], icon["ozero_net_wm_icons"]([64, 64, 0xff102539]))
        self.assertEqual([], icon["ozero_net_wm_icons"]([0, 64]))
        self.assertEqual([], icon["ozero_net_wm_icons"](record(24, artwork(24)) + [3]))


if __name__ == "__main__":
    unittest.main()
