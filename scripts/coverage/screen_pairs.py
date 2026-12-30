"""Check known paired screenshots in the full Android run or one Windows shard."""
import argparse
import fnmatch
import hashlib
import json
from pathlib import Path
import re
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
    ('singbox-confirm-dialog-360.png', 360, 208, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-screen-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-scrolled-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-empty-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-failed-group-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-windows/import-menu.png', None, None, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-windows/subscription-dialog.png', None, None, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-windows/subscription-empty-dialog.png', None, None, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-windows/manual-links-dialog.png', None, None, 'ru.ozero.desktop.settings.SingboxImportComparisonScreenshotTest'),
    ('singbox-windows/pinned-menu.png', None, None, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-windows/missing-pin-menu.png', None, None, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-windows/country-excluded-dialog.png', None, None, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-missing-chain-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-chain-enabled-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-group-auto-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('servers-empty-360.png', 360, 640, 'ru.ozero.desktop.settings.ServersComparisonScreenshotTest'),
    ('servers-selected-360.png', 360, 640, 'ru.ozero.desktop.settings.ServersComparisonScreenshotTest'),
    ('logs-shared-360.png', 360, 500, 'ru.ozero.desktop.LogComparisonScreenshotTest'),
    ('logs-route-360.png', 360, 500, 'ru.ozero.desktop.LogComparisonScreenshotTest'),
    ('traffic-route-empty-360.png', 360, 800, 'ru.ozero.desktop.TrafficRouteComparisonScreenshotTest'),
    ('traffic-route-history-all-360.png', 360, 800, 'ru.ozero.desktop.TrafficHistoryPairScreenshotTest'),
    ('routing-360.png', 360, 700, 'ru.ozero.desktop.settings.DesktopRoutingNarrowLayoutTest'),
    ('fptn-servers-shared-360.png', 360, 720, 'ru.ozero.desktop.settings.FptnProductionComparisonScreenshotTest'),
    ('fptn-production-south-360.png', 360, 720, 'ru.ozero.desktop.settings.FptnProductionComparisonScreenshotTest'),
    ('singbox-subscription-fields-360.png', 360, 200, 'ru.ozero.desktop.settings.SingboxSelectionComparisonScreenshotTest'),
    ('singbox-chain-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxConnectedChoicesComposeTest'),
    ('singbox-connected-chain-after-360.png', 360, 720, 'ru.ozero.desktop.settings.SingboxConnectedChoicesComposeTest'),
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


def png_chunk(data, offset):
    if offset + 12 > len(data):
        raise ValueError("truncated PNG chunk")
    length = struct.unpack_from(">I", data, offset)[0]
    end = offset + 12 + length
    if end > len(data):
        raise ValueError("truncated PNG chunk")
    kind = data[offset + 4:offset + 8]
    payload = data[offset + 8:offset + 8 + length]
    crc = struct.unpack_from(">I", data, offset + 8 + length)[0]
    if zlib.crc32(kind + payload) != crc:
        raise ValueError("invalid PNG chunk checksum")
    return kind, payload, length, end


def png_header(kind, payload, length, expected_size):
    if kind != b"IHDR" or length != 13:
        raise ValueError("invalid PNG header")
    size = struct.unpack(">II", payload[:8])
    if size != expected_size:
        raise ValueError(f"incorrect dimensions {size}")
    depth, colour, compression, filtering, interlace = payload[8:]
    channels = {0: 1, 2: 3, 3: 1, 4: 2, 6: 4}.get(colour)
    valid_depths = {0: (1, 2, 4, 8, 16), 2: (8, 16), 3: (1, 2, 4, 8), 4: (8, 16), 6: (8, 16)}
    if channels is None or depth not in valid_depths[colour] or compression or filtering or interlace not in (0, 1):
        raise ValueError("invalid PNG format")
    passes = ((0, 0, 1, 1),) if not interlace else (
        (0, 0, 8, 8), (4, 0, 8, 8), (0, 4, 4, 8), (2, 0, 4, 4),
        (0, 2, 2, 4), (1, 0, 2, 2), (0, 1, 1, 2),
    )
    scanlines = []
    for x, y, dx, dy in passes:
        width = max(0, (size[0] - x + dx - 1) // dx)
        height = max(0, (size[1] - y + dy - 1) // dy)
        if width and height:
            scanlines.extend([1 + (width * channels * depth + 7) // 8] * height)
    return size, scanlines


def verify_png_pixels(compressed, scanlines):
    try:
        decoder = zlib.decompressobj()
        expected_bytes = sum(scanlines)
        pixels = decoder.decompress(compressed, expected_bytes + 1)
        if len(pixels) != expected_bytes or not decoder.eof or decoder.unused_data or decoder.unconsumed_tail:
            raise ValueError("invalid PNG image data")
        pos = 0
        for line_length in scanlines:
            if pixels[pos] > 4:
                raise ValueError("invalid PNG filter")
            pos += line_length
    except zlib.error as error:
        raise ValueError("invalid PNG image data") from error


def png_size(path, expected_size):
    data = path.read_bytes()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise ValueError("invalid PNG signature")
    offset = 8
    size = None
    scanlines = []
    compressed = bytearray()
    ended = False
    while offset < len(data):
        kind, payload, length, end = png_chunk(data, offset)
        if offset == 8:
            size, scanlines = png_header(kind, payload, length, expected_size)
        elif kind == b"IDAT":
            compressed.extend(payload)
        elif kind == b"IEND":
            if length or end != len(data):
                raise ValueError("invalid PNG end")
            ended = True
            break
        offset = end
    if not ended or not compressed or size is None:
        raise ValueError("incomplete PNG image")
    verify_png_pixels(compressed, scanlines)
    return size


def checked_capture(root, pair):
    path = root / pair["file"]
    size = pair["width"], pair["height"]
    if size == (None, None):
        # A popup has its own bounds inside the 360 x 720 logical viewport.
        matches = list(path.parent.glob(f"{path.stem}-*.png"))
        if len(matches) != 1:
            raise ValueError(f"expected one native capture, found {len(matches)}")
        dimensions = re.fullmatch(re.escape(path.stem) + r"-([1-9][0-9]*)x([1-9][0-9]*)\.png", matches[0].name)
        path = matches[0]
        if not dimensions:
            raise ValueError(f"invalid capture name: {path.name}")
        size = tuple(map(int, dimensions.groups()))
    png_size(path, size)
    return path


def check_screens(root, pairs, platform, shard=None):
    errors = []
    for pair in pairs:
        if platform == "desktop" and shard is not None and shard_for(pair["desktop_class"]) != shard:
            continue
        path = root / pair["file"]
        try:
            checked_capture(root, pair)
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
