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
                            'Opera Proxy', 'WARP (MASQUE)', 'gfVPN')))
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
    first_line: int = 0


class _EvidenceLog:
    def __init__(self, run_filter):
        self.run_filter = run_filter
        self.attempts = {}
        self.unscoped_blocks = {}
        self.scoped_blocks = {}

    def _entry_for(self, run, attempt, line_number):
        return self.attempts.setdefault((run, int(attempt)), Attempt(first_line=line_number))

    def add(self, line, line_number):
        prefix = PREFIX.fullmatch(line)
        if prefix is None:
            if re.search(r'(?:^|\] )proof(?:\s|$)', line) or '] connect phase=' in line:
                raise EvidenceError('malformed')
            return
        level, component, message = prefix.groups()
        if message == 'proof' or message.startswith('proof '):
            self._add_proof(level, component, message, line_number)
        elif message.startswith('connect_blocked '):
            self._add_block(level, component, message, line_number)
        elif message.startswith('connect phase=') and not message.startswith('connect phase=SELECTION '):
            self._add_phase(level, component, message, line_number)

    def _add_proof(self, level, component, message, line_number):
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
        if self.run_filter is not None and run != self.run_filter:
            return
        entry = self._entry_for(run, attempt, line_number)
        entry.components.add(component)
        index = int(step)
        if index in entry.events:
            entry.invalid = True
        else:
            entry.events[index] = (engine, policy, path, subject, status)

    def _add_block(self, level, component, message, line_number):
        engine_match = re.match(r'connect_blocked reason=[a-z_]+ engine=([A-Z]+)(?=;| |$)', message)
        if not engine_match:
            return
        engine = engine_match.group(1)
        if engine not in ENGINES:
            return
        if component != LABELS[engine] or level not in {'WARN', 'ERROR'}:
            self.unscoped_blocks[engine] = line_number
            return
        block = re.match(
            r'connect_blocked reason=[a-z_]+ engine=[A-Z]+(?: run=([0-9a-f]{12}))?(?:;|$)', message,
        )
        run = block.group(1) if block else None
        if run is None:
            self.unscoped_blocks[engine] = line_number
        else:
            self.scoped_blocks[(engine, run)] = line_number

    def _add_phase(self, level, component, message, line_number):
        if LEGACY_PHASE.fullmatch(message):
            return
        match = PHASE.fullmatch(message)
        if not match:
            raise EvidenceError('malformed')
        phase, outcome, attempt, run, _elapsed = match.groups()
        if ((outcome in {'failed', 'rejected'} and level not in {'WARN', 'ERROR'})
                or (outcome not in {'failed', 'rejected'} and level != 'INFO')):
            raise EvidenceError('malformed')
        if self.run_filter is not None and run != self.run_filter:
            return
        entry = self._entry_for(run, attempt, line_number)
        entry.components.add(component)
        if phase == 'PREPARING' and outcome == 'begin':
            entry.began = True
        if outcome in {'completed', 'failed', 'cancelled', 'rejected', 'cancel_requested'}:
            entry.outcomes.append((phase, outcome))

    def latest_scoped_block(self, engine):
        return max((number for (name, run), number in self.scoped_blocks.items()
                    if name == engine and (self.run_filter is None or run == self.run_filter)), default=0)


def _attempts_by_engine(attempts):
    candidates = {engine: [] for engine in ENGINES}
    for identity, entry in attempts.items():
        event_engines = {event[0] for event in entry.events.values()}.intersection(ENGINES)
        component_engines = {engine for engine, label in LABELS.items() if label in entry.components}
        for engine in event_engines | component_engines:
            candidates[engine].append((identity, entry))
    return candidates


def _latest_attempt(entries):
    # Compare the first retained event of each attempt across processes.
    # Within one process the monotone attempt number is authoritative even if writes race.
    run_latest = {}
    for (run, _attempt), entry in entries:
        run_latest[run] = max(run_latest.get(run, 0), entry.first_line)
    latest_run = max(run_latest, key=run_latest.get)
    return max((item for item in entries if item[0][0] == latest_run), key=lambda item: item[0][1])


def _policy_failure(engine, events):
    if any(policy == 'none' for _, policy, _, _, _ in events):
        confirmed_karing = any(subject == 'karing' and status == 'confirmed'
                               for _, _, _, subject, status in events)
        return 'неизвестен владелец policy' if confirmed_karing else 'Karing не подтверждён'
    if any(path != 'single' or policy != POLICIES[engine]
           for _, policy, path, _, _ in events):
        return 'цепочка или другой владелец'
    return None


def _completion_failure(entry, observed):
    if any(len(values) > 1 for values in observed.values()):
        return 'противоречивые записи'
    handover = observed['karing']
    internet = observed['https']
    restore = observed['restore']
    if restore and restore[0][1] in {'confirmed', 'failed'}:
        return 'откат или ошибка восстановления'
    if not handover or handover[0][1] != 'confirmed':
        return 'Karing не подтверждён'
    if not internet or internet[0][1] != 'confirmed' or handover[0][0] >= internet[0][0]:
        return 'HTTPS не подтверждён после Karing'
    if (not entry.began or entry.outcomes != [('VERIFYING', 'completed')]
            or len(restore) != 1 or restore[0][1] != 'finish_skipped'
            or restore[0][0] <= internet[0][0]):
        return 'попытка не завершена или итог противоречив'
    return None


def _attempt_result(engine, identity, entry):
    event_engines = {event[0] for event in entry.events.values()}
    if event_engines and event_engines != {engine}:
        return None, 'противоречивые записи'
    if entry.invalid or entry.components != {LABELS[engine]}:
        return None, 'противоречивые записи'
    steps = sorted(entry.events)
    if steps and steps != list(range(1, len(steps) + 1)):
        return None, 'неполные или противоречивые записи'
    events = [entry.events[step] for step in steps]
    detail = _policy_failure(engine, events)
    if detail is not None:
        return None, detail
    observed = {subject: [(index, status) for index, (_, _, _, s, status)
                          in enumerate(events, start=1) if s == subject]
                for subject in STATUSES}
    detail = _completion_failure(entry, observed)
    return (None, detail) if detail is not None else (identity, 'подтверждено')


def _engine_result(engine, entries, log):
    unscoped = log.unscoped_blocks.get(engine, 0)
    scoped = log.latest_scoped_block(engine)
    if not entries:
        if unscoped:
            return None, 'зарегистрирован отказ без идентификатора запуска'
        if scoped:
            return None, 'отклонено до проверки'
        return None, 'нет попытки'
    identity, entry = _latest_attempt(entries)
    if unscoped > entry.first_line and unscoped >= scoped:
        return None, 'позже зарегистрирован отказ без идентификатора запуска'
    if scoped > entry.first_line:
        return None, 'позже отклонено до проверки'
    return _attempt_result(engine, identity, entry)


def summarize(lines, run_filter=None):
    log = _EvidenceLog(run_filter)
    for line_number, line in enumerate(lines, start=1):
        log.add(line, line_number)
    candidates = _attempts_by_engine(log.attempts)
    return {engine: _engine_result(engine, entries, log) for engine, entries in candidates.items()}


def evaluate(lines, run_filter=None):
    return {engine for engine, (identity, _) in summarize(lines, run_filter).items() if identity is not None}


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
    parser.add_argument('--run', help='only consider this 12-character lowercase hexadecimal run ID')
    args = parser.parse_args(argv)
    if args.run is not None and not re.fullmatch(r'[0-9a-f]{12}', args.run):
        print('Некорректный идентификатор запуска.')
        return 2
    try:
        results = summarize(read_logs(args.file or default_log()), args.run)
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
