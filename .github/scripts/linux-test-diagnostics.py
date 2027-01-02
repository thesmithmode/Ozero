"""Emit bounded, allowlisted Linux test failure diagnostics from a private stdin event."""

import json
from pathlib import Path
import re
import sys


ROOT = Path(__file__).resolve().parents[2]
ICON_CLASS = 'ru.ozero.desktop.DesktopWindowIconEvidenceTest'
EXCEPTIONS = {
    'java.lang.AssertionError', 'java.lang.IllegalArgumentException',
    'java.lang.IllegalStateException', 'java.lang.NullPointerException',
    'java.util.concurrent.TimeoutException', 'org.opentest4j.AssertionFailedError',
    'org.junit.jupiter.api.extension.ParameterResolutionException',
}
IDENTIFIER = re.compile(r'ru\.ozero(?:\.[A-Za-z_][A-Za-z0-9_$]*)+')
METRICS = re.compile(
    r'OZERO_MINT_EWMH_ICON_FRAME width=(\d{1,3}) height=(\d{1,3}) area=(\d{1,5}) '
    r'dark=(\d{1,5}) white=(\d{1,5}) left=(\d{1,5}) right=(\d{1,5}) lower=(\d{1,5}) '
    r'reason=(?:ok|(?:dimensions|dark|white|left|right|lower)(?:,(?:dimensions|dark|white|left|right|lower))*)'
    r'(?: ==> expected: <true> but was: <false>)?'
)
LOWER_LEVELS = re.compile(
    r'OZERO_ICON_LOWER width=(\d{1,3}) height=(\d{1,3}) levels='
    r'(\d{1,5}),(\d{1,5}),(\d{1,5}),(\d{1,5}),(\d{1,5})'
    r'(?: ==> expected: <true> but was: <false>)?'
)
ICON_HASH = re.compile(
    r'OZERO_ICON_SHA256 width=(\d{1,3}) height=(\d{1,3}) sha256=([0-9a-f]{64})'
    r'(?: ==> expected: <true> but was: <false>)?'
)
THREAD_STATE = re.compile(r'^\s*java\.lang\.Thread\.State: (NEW|RUNNABLE|BLOCKED|WAITING|TIMED_WAITING|TERMINATED)(?:\s.*)?$')
THREAD_FRAME = re.compile(
    r'^\s*at ((?:ru\.ozero|java|javax|kotlin|kotlinx|androidx|org\.jetbrains\.skia)'
    r'(?:\.[A-Za-z_$][A-Za-z0-9_$]*)+)\(([A-Za-z_$][A-Za-z0-9_.$-]*(?::[0-9]+)?|Native Method|Unknown Source)\)$'
)
TEST_LOCATION_METHOD = re.compile(
    r'ru\.ozero\.desktop\.MainIsolatedPolicyTest\.'
    r'(?:Auto_waits_for_Linux_route_evidence_and_never_starts_a_second_metadata_request'
    r'(?:\$lambda\$[0-9]{1,6})*|finishLinuxAutoProbe)'
)
TEST_LOCATION_SOURCE = re.compile(r'MainIsolatedPolicyTest\.kt:([1-9][0-9]{0,5}|1000000)')
BACKTICK_METHOD = 'Auto waits for Linux route evidence and never starts a second metadata request'
BACKTICK_FRAME = re.compile(
    r'^\s*at ru\.ozero\.desktop\.MainIsolatedPolicyTest\.' + re.escape(BACKTICK_METHOD) +
    r'(?:\$lambda\$[0-9]{1,6})*\(MainIsolatedPolicyTest\.kt:([1-9][0-9]{0,5}|1000000)\)$'
)


def safe_thread_dump(raw):
    lines = []
    for line in raw.splitlines()[:20000]:
        if match := THREAD_STATE.fullmatch(line):
            lines.append(f'Thread state: {match[1]}')
        elif match := BACKTICK_FRAME.fullmatch(line):
            lines.append(f'    at ru.ozero.desktop.MainIsolatedPolicyTest.{BACKTICK_METHOD.replace(" ", "_")}:{match[1]}')
        elif match := THREAD_FRAME.fullmatch(line):
            source = TEST_LOCATION_SOURCE.fullmatch(match[2]) if TEST_LOCATION_METHOD.fullmatch(match[1]) else None
            location = f':{source[1]}' if source else ''
            lines.append(f'    at {match[1]}{location}')
    return '\n'.join(lines) + ('\n' if lines else '')


def project_frames(event, project_files):
    frames = []
    for frame in event.get('frames', [])[:100]:
        if not isinstance(frame, dict):
            continue
        name, file, line = frame.get('class'), frame.get('file'), frame.get('line')
        if (isinstance(name, str) and IDENTIFIER.fullmatch(name) and isinstance(file, str)
                and file in project_files and type(line) is int and 0 < line <= 1_000_000):
            frames.append(f'{file}:{line}')
            if len(frames) == 4:
                break
    return ','.join(frames) or 'none'


def lower_level_diagnostic(line):
    match = LOWER_LEVELS.fullmatch(line)
    if not match:
        return None
    width, height, *levels = map(int, match.groups())
    if (width not in (16, 24, 32, 48, 64, 96, 128) or height != width
            or any(value > width * height for value in levels)
            or any(a < b for a, b in zip(levels, levels[1:]))):
        return None
    return f'LINUX_ICON_LOWER width={width} height={height} levels={",".join(map(str, levels))}'


def icon_metrics(owner, event):
    output = []
    if owner != ICON_CLASS or not isinstance(event.get('message'), str):
        return output
    for line in event['message'].splitlines()[:30]:
        fingerprint = ICON_HASH.fullmatch(line)
        if fingerprint:
            width, height = map(int, fingerprint.group(1, 2))
            if width in (16, 24, 32, 48, 64, 96, 128) and height == width:
                output.append(f'LINUX_ICON_SHA256 width={width} height={height} sha256={fingerprint[3]}')
            continue
        lower = lower_level_diagnostic(line)
        if lower:
            output.append(lower)
            continue
        match = METRICS.fullmatch(line)
        if not match:
            continue
        width, height, area, dark, white, left, right, lower = map(int, match.groups())
        if width not in (16, 24, 32, 48, 64, 96, 128) or height != width or area != width * height:
            continue
        if any(value > area for value in (dark, white, left, right, lower)):
            continue
        output.append(f'LINUX_ICON_METRICS width={width} height={height} area={area} dark={dark} '
                      f'white={white} left={left} right={right} lower={lower}')
    return output


def handover_counts(owner, event):
    if owner != 'ru.ozero.desktop.MainIsolatedHandoverPolicyTest' or not isinstance(event.get('message'), str):
        return []
    pattern = (r'OZERO_HANDOVER_COUNTS group=(request|karing) false=([0-9]{1,2}) '
               r'true=([0-9]{1,2}) other=([0-9]{1,2})(?: ==> expected: <[^\n]*> but was: <[^\n]*>)?')
    output = []
    for line in event['message'].splitlines()[:30]:
        match = re.fullmatch(pattern, line)
        if match:
            group, false_count, true_count, other_count = match.groups()
            output.append(f'LINUX_HANDOVER_COUNTS group={group} false={int(false_count)} '
                          f'true={int(true_count)} other={int(other_count)}')
    return output


def format_failure(event, project_files):
    owner = event.get('class')
    owner = owner if isinstance(owner, str) and len(owner) <= 240 and IDENTIFIER.fullmatch(owner) else 'unknown'
    method = event.get('method_id')
    method = method if isinstance(method, str) and re.fullmatch(r'[0-9a-f]{12}', method) else 'unknown'
    exception = event.get('exception')
    exception = exception if isinstance(exception, str) and exception in EXCEPTIONS else 'unknown'
    duration = event.get('duration_ms')
    duration = str(duration) if type(duration) is int and 0 <= duration <= 86_400_000 else 'unknown'
    frames = project_frames(event, project_files)
    output = [f'LINUX_TEST_FAILURE class={owner} method_id={method} exception={exception} '
              f'duration_ms={duration} frames={frames}']
    if owner == 'ru.ozero.desktop.engines.singbox.BundledSingboxModernSessionsTest':
        message = event.get('message')
        if isinstance(message, str) and re.fullmatch(
                r'OZERO_ROUTE_TIMEOUT stage=(EMPTY|INBOUND|OUTBOUND|CLOSED|FINISHED|ERROR)', message):
            output.append(message)
    return '\n'.join(output + icon_metrics(owner, event) + handover_counts(owner, event))


def main():
    files = set()
    for directory in ('desktop/src', 'shared-ui/src', 'shared-routing-ui/src',
                      'shared-warp-settings/src', 'singbox-fmt/src', 'singbox-config/src',
                      'singbox-subscription/src'):
        files.update(path.name for path in (ROOT / directory).rglob('*.kt')
                     if re.fullmatch(r'[A-Za-z_][A-Za-z0-9_]*\.kt', path.name))
    print(format_failure(json.load(sys.stdin), files), flush=True)


if __name__ == '__main__':
    main()
