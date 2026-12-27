import json
import struct
import tempfile
import unittest
import zlib
from pathlib import Path

from scripts.coverage.screen_pairs import HERE, check_screens, check_shard_reports, shard_for, validate_manifest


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
    def test_singbox_enabled_chain_requires_both_route_screenshots(self):
        self.assert_route_pairs(720, {
            'singbox-screen-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
            'singbox-chain-enabled-360.png': 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest',
        })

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
