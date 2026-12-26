#!/usr/bin/env python3
"""Summarize Ozero Linux handover and HTTPS proof without displaying log content."""

import argparse
from dataclasses import dataclass, field
import os
from pathlib import Path
import re
import stat
import sys

ENGINES = ('BYEDPI', 'WARP', 'FPTN', 'URNETWORK', 'SINGBOX', 'OPERA', 'MASQUE', 'GFVPN')
POLICIES = {engine: engine.lower() for engine in ENGINES}
LABELS = dict(zip(ENGINES, ('ByeDPI', 'WARP', 'FPTN', 'URnetwork', 'Sing-box',
                            'Opera Proxy', 'WARP 2 (MASQUE)', 'gfVPN')))
VALID_POLICIES = set(POLICIES.values()) | {'none', 'byedpi-singbox'}
STATUSES = {
    'karing': {'confirmed', 'unconfirmed'},
    'https': {'confirmed', 'not_linux', 'no_policy_tunnel', 'engine_mismatch', 'probe_failed',
              'dns_unverified', 'endpoints_unreachable', 'probe_unavailable', 'probe_skipped',
              'owner_unverified', 'not_checked'},
    'restore': {'confirmed', 'failed', 'finish_skipped', 'unconfirmed'},
}
PROOF = re.compile(
    r'proof run=([0-9a-f]{12}) attempt=([1-9][0-9]{0,18}) step=([1-9][0-9]{0,9}) '
    r'engineId=([A-Z]+) policyEngine=([a-z-]+) path=(single|chain|unknown) '
    r'subject=(karing|https|restore) status=([a-z_]+)'
)
PHASE = re.compile(
    r'connect phase=(PREPARING|ROUTES|STARTING|VERIFYING) '
    r'outcome=(begin|completed|failed|cancelled|rejected|cancel_requested) '
    r'(?:(?:code=[A-Z0-9_]+|<redacted-token>)(?: cleanup=(?:true|false))? )?'
    r'attempt=([1-9][0-9]{0,18}) run=([0-9a-f]{12}) elapsedMs=([0-9]{1,19})'
)
LEGACY_PHASE = re.compile(
    r'connect phase=(?:PREPARING|ROUTES|STARTING|VERIFYING) '
    r'outcome=(?:begin|completed|failed|cancelled|rejected|cancel_requested) '
    r'(?:(?:code=[A-Z0-9_]+|<redacted-token>)(?: cleanup=(?:true|false))? )?'
    r'attempt=[1-9][0-9]{0,18} elapsedMs=[0-9]{1,19}'
)
PREFIX = re.compile(r'^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,9})?Z '
                    r'(INFO|WARN|ERROR) \[([^\]\r\n]+)\] (.*)$')
MAX_FILE_BYTES = 2 * 1024 * 1024


class EvidenceError(Exception):
    pass


@dataclass
class Attempt:
    events: dict = field(default_factory=dict)
    components: set = field(default_factory=set)
    outcomes: list = field(default_factory=list)
    began: bool = False
    invalid: bool = False


def summarize(lines):
    attempts = {}
    for line in lines:
        prefix = PREFIX.fullmatch(line)
        if prefix is None:
            if re.search(r'(?:^|\] )proof(?:\s|$)', line) or '] connect phase=' in line:
                raise EvidenceError('malformed')
            continue
        level, component, message = prefix.groups()
        if message == 'proof' or message.startswith('proof '):
            match = PROOF.fullmatch(message)
            if not match or level != 'INFO':
                raise EvidenceError('malformed')
            run, attempt, step, engine, policy, path, subject, status = match.groups()
            if (engine not in (*ENGINES, 'OTHER') or policy not in VALID_POLICIES
                    or status not in STATUSES[subject]):
                raise EvidenceError('malformed')
            expected_path = 'unknown' if policy == 'none' else 'chain' if policy == 'byedpi-singbox' else 'single'
            if path != expected_path:
                raise EvidenceError('malformed')
            entry = attempts.setdefault((run, int(attempt)), Attempt())
            entry.components.add(component)
            index = int(step)
            if index in entry.events:
                entry.invalid = True
            else:
                entry.events[index] = (engine, policy, path, subject, status)
        elif message.startswith('connect phase=SELECTION '):
            continue
        elif message.startswith('connect phase='):
            if LEGACY_PHASE.fullmatch(message):
                continue
            match = PHASE.fullmatch(message)
            if not match:
                raise EvidenceError('malformed')
            phase, outcome, attempt, run, _elapsed = match.groups()
            if ((outcome in {'failed', 'rejected'} and level not in {'WARN', 'ERROR'})
                    or (outcome not in {'failed', 'rejected'} and level != 'INFO')):
                raise EvidenceError('malformed')
            entry = attempts.setdefault((run, int(attempt)), Attempt())
            entry.components.add(component)
            if phase == 'PREPARING' and outcome == 'begin':
                entry.began = True
            if outcome in {'completed', 'failed', 'cancelled', 'rejected', 'cancel_requested'}:
                entry.outcomes.append((phase, outcome))

    results = {engine: (None, 'нет попытки') for engine in ENGINES}
    ranks = {engine: 0 for engine in ENGINES}

    def note(engine, rank, detail, identity=None):
        if rank > ranks[engine]:
            ranks[engine] = rank
            results[engine] = (identity, detail)

    for identity, entry in attempts.items():
        event_engines = {event[0] for event in entry.events.values()}
        if len(event_engines) == 1 and next(iter(event_engines)) in ENGINES:
            engine = next(iter(event_engines))
        elif not event_engines and len(entry.components) == 1:
            engine = next((name for name, label in LABELS.items() if label in entry.components), None)
            if engine is None:
                continue
        else:
            for name in event_engines.intersection(ENGINES):
                note(name, 1, 'противоречивые записи')
            continue
        if entry.invalid or entry.components != {LABELS[engine]}:
            note(engine, 1, 'противоречивые записи')
            continue
        steps = sorted(entry.events)
        if steps and steps != list(range(1, len(steps) + 1)):
            note(engine, 1, 'неполные или противоречивые записи')
            continue
        events = [entry.events[step] for step in steps]
        if any(path != 'single' or policy != POLICIES[engine]
               for _, policy, path, _, _ in events):
            note(engine, 1, 'цепочка или другой владелец')
            continue
        observed = {subject: [(index, status) for index, (_, _, _, s, status)
                              in enumerate(events, start=1) if s == subject]
                    for subject in STATUSES}
        if any(len(values) > 1 for values in observed.values()):
            note(engine, 1, 'противоречивые записи')
            continue
        handover, internet, restore = (observed[name] for name in ('karing', 'https', 'restore'))
        if restore and restore[0][1] in {'confirmed', 'failed'}:
            note(engine, 1, 'откат или ошибка восстановления')
            continue
        if not handover or handover[0][1] != 'confirmed':
            note(engine, 1, 'Karing не подтверждён')
            continue
        if not internet or internet[0][1] != 'confirmed' or handover[0][0] >= internet[0][0]:
            note(engine, 2, 'HTTPS не подтверждён после Karing')
            continue
        if (not entry.began or entry.outcomes != [('VERIFYING', 'completed')]
                or len(restore) != 1 or restore[0][1] != 'finish_skipped'
                or restore[0][0] <= internet[0][0]):
            note(engine, 3, 'попытка не завершена или итог противоречив')
            continue
        note(engine, 4, 'подтверждено', identity)
    return results


def evaluate(lines):
    return {engine for engine, (identity, _) in summarize(lines).items() if identity is not None}


def default_log(environ=None, home=None):
    environ = os.environ if environ is None else environ
    value = environ.get('XDG_STATE_HOME', '')
    root = Path(value) if value and Path(value).is_absolute() else Path(home or Path.home()) / '.local/state'
    return root / 'ozero/logs/desktop.log'


def read_log_file(path, *, required):
    flags = os.O_RDONLY | getattr(os, 'O_NOFOLLOW', 0) | getattr(os, 'O_NONBLOCK', 0)
    try:
        descriptor = os.open(path, flags)
    except FileNotFoundError:
        if not required:
            return []
        raise EvidenceError('unavailable') from None
    except (OSError, ValueError):
        raise EvidenceError('unavailable') from None
    try:
        with os.fdopen(descriptor, 'rb') as stream:
            info = os.fstat(stream.fileno())
            if not stat.S_ISREG(info.st_mode) or info.st_size > MAX_FILE_BYTES:
                raise EvidenceError('unavailable')
            data = stream.read(MAX_FILE_BYTES + 1)
        if len(data) > MAX_FILE_BYTES or (data and not data.endswith(b'\n')):
            raise EvidenceError('unavailable')
        return data.decode('utf-8', errors='strict').splitlines()
    except (OSError, UnicodeError):
        raise EvidenceError('unavailable') from None


def read_logs(path):
    try:
        backup = path.with_name(path.name + '.1')
    except ValueError:
        raise EvidenceError('unavailable') from None
    return read_log_file(backup, required=False) + read_log_file(path, required=True)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--file', type=Path, help='desktop.log; adjacent .1 rotation is also read')
    args = parser.parse_args(argv)
    try:
        results = summarize(read_logs(args.file or default_log()))
    except EvidenceError as failure:
        print('Не удалось проверить доказательства: журнал недоступен или содержит некорректную запись.'
              if str(failure) == 'unavailable' else
              'Не удалось проверить доказательства: обнаружена некорректная запись.')
        for engine in ENGINES:
            print(f'{engine}: не подтверждено')
        return 2
    for engine in ENGINES:
        identity, detail = results[engine]
        suffix = f' run={identity[0]} attempt={identity[1]}' if identity else ''
        print(f'{engine}: {detail}{suffix}')
    return 0 if all(identity is not None for identity, _ in results.values()) else 1


if __name__ == '__main__':
    sys.exit(main())
