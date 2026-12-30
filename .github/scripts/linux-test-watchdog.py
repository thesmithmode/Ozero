"""Capture filtered stacks for test workers before the JUnit timeout."""

import importlib.util
import os
from pathlib import Path
import re
import subprocess
import sys
import time


spec = importlib.util.spec_from_file_location('diagnostics', Path(__file__).with_name('linux-test-diagnostics.py'))
diagnostics = importlib.util.module_from_spec(spec)
spec.loader.exec_module(diagnostics)
WORKER = re.compile(r'^(\d+) (?:[\w.]+\.)?GradleWorkerMain\b.*\bGradle Test Executor\b')
PROGRESS = re.compile(r'(STARTING|SUITE|RUNNING|FINISHED) class=[A-Za-z0-9_$.]+ '
                      r'method_id=([a-f0-9]{12}|unknown) sequence=([0-9]+) attempt=([1-9][0-9]*)')


def progress_status(value):
    return value if PROGRESS.fullmatch(value) else 'no test event recorded'


def select_workers(listing, descendants):
    return [match[1] for line in listing.splitlines()
            if (match := WORKER.match(line)) and match[1] in descendants]


def descendants(root):
    parents = {}
    for path in Path('/proc').iterdir():
        if not path.name.isdigit():
            continue
        try:
            parents[path.name] = (path / 'stat').read_text().rsplit(') ', 1)[1].split()[1]
        except (OSError, IndexError):
            continue
    found = {str(root)}
    while True:
        added = {pid for pid, parent in parents.items() if parent in found} - found
        if not added:
            return found - {str(root)}
        found.update(added)


def jcmd(*args):
    return subprocess.run([str(Path(os.environ['JAVA_HOME']) / 'bin' / 'jcmd'), *args],
                          stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                          errors='replace', timeout=10, check=True).stdout


def capture(root):
    try:
        workers = select_workers(jcmd('-l'), descendants(root))
        reports = [diagnostics.safe_thread_dump(jcmd(pid, 'Thread.print')) for pid in workers]
        return '\n'.join(reports) if reports else 'Thread dump unavailable\n'
    except (OSError, KeyError, subprocess.SubprocessError):
        return 'Thread dump unavailable\n'


def capture_stalled_test(root, directory, label, captured):
    progress = directory / f'{label}.progress'
    try:
        value = progress.read_text().strip()
        match = PROGRESS.fullmatch(value)
        if match and match[1] == 'RUNNING' and match[2] != 'unknown':
            key = (label, match[4], match[3])
            count, last_capture = captured.get(key, (0, None))
            now = time.monotonic()
            if (count < 3 and time.time() - progress.stat().st_mtime >= 85
                    and (last_capture is None or now - last_capture >= 10)):
                report = capture(root)
                captured[key] = (count + 1, time.monotonic())
                if progress.read_text().strip() == value:
                    (directory / f'{label}-threads-{match[4]}-{match[3]}-{count + 1}.txt').write_text(report)
    except OSError:
        return


def watch(root, directory):
    captured = {}
    while True:
        for label in ('desktop', 'shared-routing'):
            capture_stalled_test(root, directory, label, captured)
        time.sleep(2)


if __name__ == '__main__':
    watch(int(sys.argv[1]), Path(os.environ['OZERO_LINUX_TEST_PROGRESS_DIR']))
