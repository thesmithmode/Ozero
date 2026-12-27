"""Check known paired screenshots in the full Android run or one Windows shard."""
import argparse
import fnmatch
import hashlib
import json
from pathlib import Path
import struct
import zlib
import xml.etree.ElementTree as ET


HERE = Path(__file__).resolve().parent

# Reviewed production route pairs and the class that creates each desktop image.
EXPECTED_PAIRS = (
    ('home-idle-360x640.png', 360, 640, 'ru.ozero.desktop.DesktopHomeScreenStateMatrixTest'),
    ('home-idle-360x720.png', 360, 720, 'ru.ozero.desktop.DesktopHomeScreenStateMatrixTest'),
    ('home-connected-360x720.png', 360, 720, 'ru.ozero.desktop.DesktopHomeScreenStateMatrixTest'),
    ('home-failed-360x720.png', 360, 720, 'ru.ozero.desktop.DesktopHomeScreenStateMatrixTest'),
    ('settings-production-360.png', 360, 640, 'ru.ozero.desktop.SettingsProductionScreenshotTest'),
    ('language-system-360.png', 360, 640, 'ru.ozero.desktop.settings.LanguageComparisonScreenshotTest'),
    ('language-russian-360.png', 360, 640, 'ru.ozero.desktop.settings.LanguageComparisonScreenshotTest'),
    ('about-production-360.png', 360, 640, 'ru.ozero.desktop.settings.AboutProductionScreenshotTest'),
    ('auto-mode-production-360.png', 360, 640, 'ru.ozero.desktop.AutoModeProductionScreenshotTest'),
    ('backup-360x640.png', 360, 640, 'ru.ozero.desktop.BackupProductionScreenshotTest'),
    ('onboarding-language-360x640.png', 360, 640, 'ru.ozero.desktop.OnboardingProductionScreenshotTest'),
    ('onboarding-backup-360x640.png', 360, 640, 'ru.ozero.desktop.OnboardingProductionScreenshotTest'),
    ('byedpi-production-360.png', 360, 640, 'ru.ozero.desktop.ByeDpiProductionScreenshotTest'),
    ('byedpi-strategy-idle-360.png', 360, 640, 'ru.ozero.desktop.StrategyIdlePairScreenshotTest'),
    ('byedpi-strategy-result-360.png', 360, 640, 'ru.ozero.desktop.StrategyResultPairScreenshotTest'),
    ('opera-production-360.png', 360, 640, 'ru.ozero.desktop.settings.OperaProductionScreenshotTest'),
    ('gfvpn-production-360.png', 360, 640, 'ru.ozero.desktop.settings.EngineSettingsSharedScreenshotTest'),
    ('fptn-production-360.png', 360, 640, 'ru.ozero.desktop.settings.EngineSettingsSharedScreenshotTest'),
    ('urnetwork-loading-360.png', 360, 720, 'ru.ozero.desktop.settings.UrnetworkSettingsScreen360Test'),
    ('urnetwork-offline-360.png', 360, 720, 'ru.ozero.desktop.settings.UrnetworkSettingsScreen360Test'),
    ('urnetwork-ready-360.png', 360, 720, 'ru.ozero.desktop.settings.UrnetworkSettingsScreen360Test'),
    ('warp-production-360.png', 360, 640, 'ru.ozero.desktop.settings.WarpMasqueSettingsScreenshotTest'),
    ('masque-preview-production-360.png', 360, 640, 'ru.ozero.desktop.settings.WarpMasqueSettingsScreenshotTest'),
    ('warp-masque-settings-360.png', 360, 720, 'ru.ozero.desktop.settings.WarpMasqueSettingsScreenshotTest'),
    ('singbox-screen-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-chain-enabled-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('servers-empty-360.png', 360, 640, 'ru.ozero.desktop.settings.ServersComparisonScreenshotTest'),
    ('servers-selected-360.png', 360, 640, 'ru.ozero.desktop.settings.ServersComparisonScreenshotTest'),
    ('logs-shared-360.png', 360, 500, 'ru.ozero.desktop.LogComparisonScreenshotTest'),
    ('traffic-route-empty-360.png', 360, 800, 'ru.ozero.desktop.TrafficRouteComparisonScreenshotTest'),
    ('traffic-route-history-all-360.png', 360, 800, 'ru.ozero.desktop.TrafficHistoryPairScreenshotTest'),
)


def shard_for(owner):
    groups = json.loads((HERE / "windows_shards.json").read_text(encoding="utf-8"))
    overrides = json.loads((HERE / "windows_shard_overrides.json").read_text(encoding="utf-8"))
    for shard, pattern in groups.items():
        if pattern and fnmatch.fnmatchcase(owner, pattern):
            return shard
    if owner in overrides:
        return overrides[owner]
    remainder = [shard for shard, pattern in groups.items() if not pattern]
    return remainder[hashlib.sha256(owner.replace(".", "/").encode("utf-8")).digest()[0] % len(remainder)]


def validate_manifest(pairs, shard=None):
    groups = json.loads((HERE / "windows_shards.json").read_text(encoding="utf-8"))
    errors = []
    if shard is not None and shard not in groups:
        errors.append(f"unknown Windows shard: {shard}")
    try:
        actual = [(p["file"], p["width"], p["height"], p["desktop_class"]) for p in pairs]
        if len(actual) != len(set(actual)) or set(actual) != set(EXPECTED_PAIRS):
            errors.append("screen pair manifest differs from reviewed routes")
    except (KeyError, TypeError):
        errors.append("invalid screen pair manifest")
    return errors


def check_shard_reports(root, pairs, shard):
    errors = []
    owners = {p["desktop_class"] for p in pairs if shard_for(p["desktop_class"]) == shard}
    for owner in sorted(owners):
        report = root / f"TEST-{owner}.xml"
        try:
            suite = ET.parse(report).getroot()
            cases = [case for case in suite.iter("testcase")
                     if case.get("classname") == owner and case.find("skipped") is None]
            if not cases:
                raise ValueError("assigned class has no executed tests")
        except (OSError, ET.ParseError, ValueError) as error:
            errors.append(f"{report}: {error}")
    return errors


def check_screens(root, pairs, platform, shard=None):
    errors = []
    for pair in pairs:
        if platform == "desktop" and shard is not None and shard_for(pair["desktop_class"]) != shard:
            continue
        path = root / pair["file"]
        try:
            with path.open("rb") as image:
                header = image.read(33)
            if (len(header) != 33 or header[:16] != b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" or
                    zlib.crc32(header[12:29]) != struct.unpack(">I", header[29:33])[0]):
                raise ValueError("invalid PNG header")
            size = struct.unpack(">II", header[16:24])
            if size != (pair["width"], pair["height"]):
                raise ValueError(f"incorrect dimensions {size}")
        except (OSError, ValueError) as error:
            errors.append(f"{path}: {error}")
    return errors


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("platform", choices=("android", "desktop"))
    parser.add_argument("directory", type=Path)
    parser.add_argument("--shard")
    parser.add_argument("--junit-dir", type=Path)
    args = parser.parse_args()
    groups = json.loads((HERE / "windows_shards.json").read_text(encoding="utf-8"))
    if args.shard is not None and (args.platform != "desktop" or args.shard not in groups):
        parser.error("invalid Windows shard")
    if args.shard is not None and args.junit_dir is None:
        parser.error("Windows shard requires its JUnit reports")
    pairs = json.loads((HERE / "screen_pairs.json").read_text(encoding="utf-8"))
    errors = validate_manifest(pairs, args.shard)
    errors += check_screens(args.directory, pairs, args.platform, args.shard)
    if args.shard is not None:
        errors += check_shard_reports(args.junit_dir, pairs, args.shard)
    if errors:
        raise SystemExit("\n".join(errors))


if __name__ == "__main__":
    main()
