import json
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from scripts.coverage.screen_pairs import HERE, check_screens, check_shard_reports, shard_for, validate_manifest


def png(width, height, pixels=None, colour=6):
    def chunk(kind, data):
        return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    header = struct.pack(">IIBBBBB", width, height, 8, colour, 0, 0, 0)
    if pixels is None:
        pixels = (b"\0" + b"\0" * (width * (3 if colour == 2 else 4))) * height
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) + chunk(b"IDAT", zlib.compress(pixels)) + chunk(b"IEND", b"")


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

    def test_header_only_and_truncated_image_fail(self):
        pairs = [{"file": "home.png", "width": 360, "height": 640,
                  "desktop_class": "ru.ozero.desktop.HomeTest"}]
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "home.png"
            complete = png(360, 640)
            for incomplete in (complete[:33], complete[:-12], complete[:-1], png(360, 640, b"\0")):
                path.write_bytes(incomplete)
                self.assertTrue(check_screens(path.parent, pairs, "android"))
                self.assertTrue(check_screens(path.parent, pairs, "desktop"))

    def test_rgb_and_rgba_captures_are_accepted_but_invalid_scanlines_fail(self):
        pairs = [{"file": "home.png", "width": 2, "height": 1,
                  "desktop_class": "ru.ozero.desktop.HomeTest"}]
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / "home.png"
            for colour in (2, 6):
                path.write_bytes(png(2, 1, colour=colour))
                self.assertEqual([], check_screens(path.parent, pairs, "android"))
                self.assertEqual([], check_screens(path.parent, pairs, "desktop"))
            path.write_bytes(png(2, 1, b"\x05" + b"\0" * 8))
            self.assertTrue(check_screens(path.parent, pairs, "android"))

    def test_manifest_rejects_missing_duplicate_or_changed_pair(self):
        from scripts.coverage.screen_pairs import EXPECTED_PAIRS, validate_manifest

        pairs = [dict(file=name, width=width, height=height, desktop_class=owner)
                 for name, width, height, owner in EXPECTED_PAIRS]
        self.assertEqual([], validate_manifest(pairs))
        self.assertTrue(validate_manifest(pairs[1:]))
        self.assertTrue(validate_manifest(pairs + [pairs[0]]))
        changed = [dict(pair) for pair in pairs]
        changed[0]['desktop_class'] = 'ru.ozero.desktop.OtherTest'
        self.assertTrue(validate_manifest(changed))
        changed = [dict(pair) for pair in pairs]
        changed[0]['height'] += 1
        self.assertTrue(validate_manifest(changed))

    def test_wrong_shard_is_not_silently_accepted(self):
        from scripts.coverage.screen_pairs import validate_manifest

        self.assertTrue(validate_manifest([], 'not-a-windows-shard'))

    def test_production_pairs_include_group_selection_and_filtered_route_events(self):
        pairs = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
        self.assertEqual([], validate_manifest(pairs))
        for name, height, owner in (
            ("singbox-group-auto-360.png", 720, "settings.SingboxSelectionComparisonScreenshotTest"),
            ("logs-route-360.png", 500, "LogComparisonScreenshotTest"),
        ):
            self.assertIn(dict(file=name, width=360, height=height, desktop_class="ru.ozero.desktop." + owner), pairs)
            self.assertTrue(validate_manifest([pair for pair in pairs if pair["file"] != name]))

    def test_servers_pairs_cannot_be_removed_or_reassigned(self):
        from scripts.coverage.screen_pairs import EXPECTED_PAIRS, validate_manifest

        pairs = [dict(file=name, width=width, height=height, desktop_class=owner)
                 for name, width, height, owner in EXPECTED_PAIRS]
        for name in ('servers-empty-360.png', 'servers-selected-360.png'):
            pair = next(pair for pair in pairs if pair['file'] == name)
            self.assertEqual('ru.ozero.desktop.settings.ServersComparisonScreenshotTest', pair['desktop_class'])
            self.assertEqual((360, 640), (pair['width'], pair['height']))
            self.assertTrue(validate_manifest([item for item in pairs if item is not pair]))
            changed = [dict(item, desktop_class='ru.ozero.desktop.OtherTest') if item is pair else item
                       for item in pairs]
            self.assertTrue(validate_manifest(changed))

    def test_windows_shard_requires_the_assigned_class_to_have_run(self):
        from scripts.coverage.screen_pairs import check_shard_reports

        owner = 'ru.ozero.desktop.OnboardingProductionScreenshotTest'
        pairs = [{'file': 'onboarding-language-360x640.png', 'width': 360,
                  'height': 640, 'desktop_class': owner}]
        shard = shard_for(owner)
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            self.assertTrue(check_shard_reports(root, pairs, shard))
            report = root / ('TEST-' + owner + '.xml')
            report.write_text('<testsuite><testcase classname="wrong" name="x"/></testsuite>')
            self.assertTrue(check_shard_reports(root, pairs, shard))
            report.write_text(f'<testsuite><testcase classname="{owner}" name="x"><skipped/></testcase></testsuite>')
            self.assertTrue(check_shard_reports(root, pairs, shard))
            report.write_text(f'<testsuite><testcase classname="{owner}" name="x"/></testsuite>')
            self.assertEqual([], check_shard_reports(root, pairs, shard))


class ProductionScreenPairsTest(unittest.TestCase):
    def test_additional_routing_and_engine_views_require_both_platforms(self):
        self.assert_route_pairs(700, {
            'routing-360.png': 'ru.ozero.desktop.settings.DesktopRoutingNarrowLayoutTest',
        })
        self.assert_route_pairs(208, {
            'singbox-confirm-dialog-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
        })
        self.assert_route_pairs(200, {
            'singbox-subscription-fields-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
        })
        self.assert_route_pairs(720, {
            'singbox-chain-360.png': 'ru.ozero.desktop.settings.SingboxConnectedChoicesComposeTest',
            'singbox-connected-chain-after-360.png': 'ru.ozero.desktop.settings.SingboxConnectedChoicesComposeTest',
            'fptn-servers-shared-360.png': 'ru.ozero.desktop.settings.FptnProductionComparisonScreenshotTest',
            'fptn-production-south-360.png': 'ru.ozero.desktop.settings.FptnProductionComparisonScreenshotTest',
        })

    def test_singbox_enabled_chain_requires_both_route_screenshots(self):
        self.assert_route_pairs(720, {
            'singbox-screen-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
            'singbox-chain-enabled-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
        })

    def test_singbox_policy_states_require_paired_production_captures(self):
        owner = 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'
        self.assert_route_pairs(720, {'singbox-missing-chain-360.png': owner})
        pairs = json.loads((HERE / 'screen_pairs.json').read_text(encoding='utf-8'))
        for state in ('pinned-menu', 'missing-pin-menu', 'country-excluded-dialog'):
            name = f'singbox-windows/{state}.png'
            pair = dict(file=name, width=None, height=None, desktop_class=owner)
            self.assertIn(pair, pairs)
            self.assertTrue(validate_manifest([p for p in pairs if p != pair]))
            self.assertTrue(validate_manifest(pairs + [pair]))
            self.assertTrue(validate_manifest([dict(p, width=360) if p == pair else p for p in pairs]))
            with self.subTest(state=state), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                directory = root / 'singbox-windows'
                directory.mkdir()
                path = directory / f'{state}-211x137.png'
                malformed = directory / f'{state}-other-211x137.png'
                malformed.write_bytes(png(211, 137))
                self.assertTrue(check_screens(root, [pair], 'android'))
                malformed.unlink()
                for platform, shard in (('android', None), ('desktop', None), ('desktop', shard_for(owner))):
                    self.assertTrue(check_screens(root, [pair], platform, shard))
                    path.write_bytes(png(210, 137))
                    self.assertTrue(check_screens(root, [pair], platform, shard))
                    path.write_bytes(png(211, 137))
                    self.assertEqual([], check_screens(root, [pair], platform, shard))
                    duplicate = directory / f'{state}-210x137.png'
                    duplicate.write_bytes(png(210, 137))
                    self.assertTrue(check_screens(root, [pair], platform, shard))
                    duplicate.unlink()
                    path.unlink()

    def test_singbox_import_states_require_production_pairs(self):
        owner = 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'
        self.assert_route_pairs(720, {
            'singbox-empty-360.png': owner,
            'singbox-failed-group-360.png': owner,
        })
        pairs = json.loads((HERE / 'screen_pairs.json').read_text(encoding='utf-8'))
        for state in ('import-menu', 'subscription-dialog', 'subscription-empty-dialog', 'manual-links-dialog'):
            pair = dict(file=f'singbox-windows/{state}.png', width=None, height=None, desktop_class=owner)
            self.assertIn(pair, pairs)
            self.assertTrue(validate_manifest([p for p in pairs if p != pair]))
            self.assertTrue(validate_manifest(pairs + [pair]))
            self.assertTrue(validate_manifest([dict(p, width=360) if p == pair else p for p in pairs]))
            with self.subTest(state=state), tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                directory = root / 'singbox-windows'
                directory.mkdir()
                path = directory / f'{state}-211x137.png'
                for platform, shard in (('android', None), ('desktop', shard_for(owner))):
                    self.assertTrue(check_screens(root, [pair], platform, shard))
                    path.write_bytes(png(211, 137))
                    self.assertEqual([], check_screens(root, [pair], platform, shard))
                    path.unlink()

    def test_russian_settings_warp_and_masque_keep_the_english_masque_pair(self):
        warp_owner = 'ru.ozero.desktop.settings.WarpMasqueSettingsScreenshotTest'
        self.assert_route_pairs(640, {
            'settings-production-360.png': 'ru.ozero.desktop.SettingsProductionScreenshotTest',
            'warp-production-360.png': warp_owner,
            'masque-preview-production-360.png': warp_owner,
        })
        self.assert_route_pairs(720, {'warp-masque-settings-360.png': warp_owner})

    def test_about_auto_mode_and_backup_require_both_images_and_the_windows_owner(self):
        self.assert_route_pairs(640, {
            'about-production-360.png': 'ru.ozero.desktop.settings.AboutProductionScreenshotTest',
            'auto-mode-production-360.png': 'ru.ozero.desktop.AutoModeProductionScreenshotTest',
            'backup-360x640.png': 'ru.ozero.desktop.BackupProductionScreenshotTest',
        })

    def test_bye_dpi_strategy_pair_requires_both_images_and_the_windows_owner(self):
        self.assert_route_pairs(640, {
            'byedpi-strategy-idle-360.png': 'ru.ozero.desktop.StrategyIdlePairScreenshotTest',
        })

    def test_bye_dpi_strategy_result_pair_requires_both_images_and_the_windows_owner(self):
        self.assert_route_pairs(640, {
            'byedpi-strategy-result-360.png': 'ru.ozero.desktop.StrategyResultPairScreenshotTest',
        })

    def test_traffic_pairs_are_required_and_bound_to_the_executed_desktop_route(self):
        self.assert_route_pairs(800, {
            'traffic-route-empty-360.png': 'ru.ozero.desktop.TrafficRouteComparisonScreenshotTest',
            'traffic-route-history-all-360.png': 'ru.ozero.desktop.TrafficHistoryPairScreenshotTest',
        })

    def assert_route_pairs(self, height, owners):
        pairs = json.loads((HERE / 'screen_pairs.json').read_text(encoding='utf-8'))
        self.assertEqual([], validate_manifest(pairs))
        for name, owner in owners.items():
            pair = next(pair for pair in pairs if pair['file'] == name)
            self.assertEqual((360, height, owner), (pair['width'], pair['height'], pair['desktop_class']))
            self.assertTrue(validate_manifest([item for item in pairs if item is not pair]))
            self.assertTrue(validate_manifest([
                dict(item, desktop_class='ru.ozero.desktop.OtherTest') if item is pair else item
                for item in pairs
            ]))
            self.assertTrue(validate_manifest([
                dict(item, width=361) if item is pair else item for item in pairs
            ]))
            with tempfile.TemporaryDirectory() as temp:
                root = Path(temp)
                self.assertTrue(check_screens(root, [pair], 'android'))
                self.assertTrue(check_screens(root, [pair], 'desktop', shard_for(owner)))
                self.assertTrue(check_shard_reports(root, [pair], shard_for(owner)))
                report = root / ('TEST-' + owner + '.xml')
                report.write_text(f'<testsuite><testcase classname="{owner}"><skipped/></testcase></testsuite>')
                self.assertTrue(check_shard_reports(root, [pair], shard_for(owner)))
                self.assertEqual([], check_screens(root, [pair], 'desktop', 'desktop-app'))
                (root / name).write_bytes(png(360, height))
                report.write_text(f'<testsuite><testcase classname="{owner}"/></testsuite>')
                self.assertEqual([], check_screens(root, [pair], 'android'))
                self.assertEqual([], check_screens(root, [pair], 'desktop', shard_for(owner)))
                self.assertEqual([], check_shard_reports(root, [pair], shard_for(owner)))
