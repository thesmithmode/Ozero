"""Compare declarations in the Git index or a CI commit with their previous sizes."""
import argparse
from collections import defaultdict
import json
import os
from pathlib import Path
import subprocess

from policy import EXTENSIONS, ROOTS
from python_metrics import measure as python_metrics


LIMITS = dict(class_lines=600, methods=30, function_lines=80, complexity=15, nesting=4)


def by_metric(records):
    groups = defaultdict(list)
    for name, line, metrics in records:
        for metric, value in metrics.items():
            groups[name, metric].append((value, line))
    return groups


def regressions(before, after):
    previous = by_metric(before)
    for key, items in by_metric(after).items():
        name, metric = key
        limit = LIMITS[metric]
        # Match overloads by descending size per metric, independent of source order.
        old = sorted(previous[key], reverse=True)
        for index, (value, line) in enumerate(sorted(items, reverse=True)):
            prior = old[index][0] if index < len(old) else 0
            if value > max(limit, prior):
                yield name, line, metric, prior, value, limit


def git(*args):
    return subprocess.check_output(['git', *args])


def event_base(event):
    if 'pull_request' in event:
        return event['pull_request']['base']['sha']
    if event['before'] != '0' * 40:
        return event['before']
    default = 'refs/remotes/origin/' + event['repository']['default_branch']
    return git('merge-base', 'HEAD', default).decode().strip()


def ci_bases(event):
    if 'pull_request' not in event and event.get('ref', '').startswith('refs/heads/pc/'):
        branch_base = git('merge-base', 'HEAD', 'refs/remotes/origin/PC').decode().strip()
        if event['before'] == '0' * 40:
            return [branch_base]
        bases = [event_base(event)]
        if branch_base not in bases:
            bases.append(branch_base)
        return bases
    return [event_base(event)]


def changes(base, staged):
    target = ['--cached', base] if staged else [base, 'HEAD']
    output = git('diff', '--raw', '--no-abbrev', '-z', '--find-renames',
                 '--diff-filter=AMRT', *target, '--')
    entries = iter(output.split(b'\0')[:-1])
    for header in entries:
        old_mode, mode, old, new, status = header.split()
        origin = os.fsdecode(next(entries))
        path = os.fsdecode(next(entries)) if status.startswith(b'R') else origin
        if mode.startswith(b'100') and included(path):
            previous = old if old_mode.startswith(b':100') and included(origin) else None
            yield origin, path, previous, new


def included(path):
    return (not ROOTS or path.startswith(ROOTS)) and Path(path).suffix.lower() in EXTENSIONS


def metrics(path, blob):
    if not blob:
        return ()
    data = git('cat-file', 'blob', blob)
    if path.lower().endswith('.py'):
        return python_metrics(path, data)
    from trees import measure
    return measure(path, data)


def compare(base, staged=False):
    for origin, path, old, new in changes(base, staged):
        for result in regressions(metrics(origin, old), metrics(path, new)):
            yield path, *result


def escape(text):
    return text.replace('%', '%25').replace('\r', '%0D').replace('\n', '%0A')


def report(rows, enforce):
    failed = False
    for path, name, line, metric, old, new, limit in rows:
        failed = True
        message = f'{name}: {metric} {old} -> {new} (limit {limit})'
        if enforce:
            file = escape(path).replace(':', '%3A').replace(',', '%2C')
            print(f'::error file={file},line={line}::{escape(message)}')
        else:
            print(f'WARNING {path}:{line}: {message}')
    return int(enforce and failed)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument('--ci', action='store_true')
    mode.add_argument('--staged', action='store_true')
    mode.add_argument('--base', help='report committed changes relative to this Git ref')
    args = parser.parse_args()
    bases = [args.base or 'HEAD']
    if args.ci:
        event = json.loads(Path(os.environ['GITHUB_EVENT_PATH']).read_bytes())
        bases = ci_bases(event)
    failed = 0
    for base in bases:
        if not args.staged:
            print(f'Structure: {base} -> HEAD')
        failed |= report(compare(base, args.staged), args.ci)
    return failed


if __name__ == '__main__':
    raise SystemExit(main())
