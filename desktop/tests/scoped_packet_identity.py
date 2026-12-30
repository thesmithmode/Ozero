"""Exact cgroup/socket ownership readback for disposable startup packet-gate tests."""
import os
from pathlib import Path
import re
import subprocess
import uuid


def checked_scope_rhs(value, scope_path, scope_inode, scope_root=Path("/sys/fs/cgroup")):
    expected = str(scope_inode)
    if (type(value) is int and value == scope_inode) or value == expected:
        return expected
    if value == scope_path:
        path = scope_root / scope_path
        if path.is_symlink() or path.stat().st_ino != scope_inode:
            raise RuntimeError("The displayed cgroup path no longer identifies the exact scope")
        return expected
    raise RuntimeError("Unexpected cgroup selector identity in the disposable gate")


def canonical_scope_snapshot(entries, text, scope_path, scope_inode, scope_root=Path("/sys/fs/cgroup"), *,
                             expected_selectors=2):
    if expected_selectors not in {1, 2}:
        raise RuntimeError("Unsupported scoped gate selector count")
    # nft 1.0.2 represents this kernel uint64 as a live relative cgroup
    # path, then a decimal JSON string after the cgroup disappears. Its JSON
    # socket expression also omits ancestor level, so compare a full text
    # snapshot as well and retain that exact level. Never drop a rule/handle.
    selectors = 0
    for entry in entries:
        rule = entry.get("rule", {})
        for expression in rule.get("expr", []):
            match = expression.get("match", {})
            left = match.get("left")
            socket_selector = left.get("socket", {}) if isinstance(left, dict) else {}
            if socket_selector.get("key") != "cgroupv2":
                continue
            canonical = socket_selector in ({"key": "cgroupv2"}, {"key": "cgroupv2", "level": 2})
            if rule.get("chain") != "output" or match.get("op") != "==" or not canonical:
                raise RuntimeError("Unexpected cgroup predicate in the disposable gate")
            match["right"] = checked_scope_rhs(match.get("right"), scope_path, scope_inode, scope_root)
            selectors += 1
    if selectors != expected_selectors:
        raise RuntimeError("Expected the exact immutable socket-cgroup selector count")

    token = re.compile(r'(?<!\S)(socket cgroupv2 level 2(?: ==)? )("[^"\n]*"|[0-9]+)(?=\s|$)')

    def normalize_selector(match):
        token_value = match.group(2)
        if token_value.startswith('"'):
            # A quoted decimal is a PATH, not the raw kernel numeric ID.
            # JSON 1.0.2 loses this distinction, so the text check must keep it.
            if token_value != f'"{scope_path}"':
                raise RuntimeError("Unexpected cgroup path in the textual gate")
            checked_scope_rhs(scope_path, scope_path, scope_inode, scope_root)
        elif token_value != str(scope_inode):
            raise RuntimeError("Unexpected numeric cgroup ID in the textual gate")
        return match.group(1) + str(scope_inode)

    normalized, count = token.subn(normalize_selector, text)
    if count != expected_selectors:
        raise RuntimeError("Expected the same exact socket-cgroup level in every rule")
    return entries, normalized


def require_owned_scope(receipt, process_pid, unit, expected_network_inode=None):
    pid_text, cgroup = receipt.split("\t", 1)
    pid = int(pid_text)
    expected = "/system.slice/" + unit
    if pid <= 1 or pid != process_pid or cgroup != expected:
        raise RuntimeError("systemd did not assign the exact disposable scope")
    if expected_network_inode is None:
        expected_network_inode = os.stat("/proc/self/ns/net").st_ino
    if os.stat(f"/proc/{pid}/ns/net").st_ino != expected_network_inode:
        raise RuntimeError("Scoped native worker is not in the disposable network namespace")
    proc_scope = next(line[3:] for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines()
                      if line.startswith("0::"))
    if proc_scope != expected:
        raise RuntimeError("Scoped worker identity changed before native startup")
    directory = Path("/sys/fs/cgroup") / expected.lstrip("/")
    require_exclusive_root_cgroup(directory, pid)
    metadata = scope_metadata(unit)
    if metadata.get("ControlGroup") != expected or not uuid.UUID(metadata["InvocationID"]).int:
        raise RuntimeError("systemd has not confirmed the exact disposable scope")
    return pid, expected.lstrip("/"), metadata["InvocationID"], directory.stat().st_ino


def require_exclusive_root_cgroup(directory, pid):
    for path in (directory, directory / "cgroup.procs"):
        if path.is_symlink() or path.stat().st_uid != 0 or path.stat().st_mode & 0o022:
            raise RuntimeError("The scoped worker cgroup is not exclusively root-owned")
    members = {int(value) for value in (directory / "cgroup.procs").read_text().splitlines()}
    if members != {pid}:
        raise RuntimeError("Unexpected member in the disposable bootstrap scope")


def scope_metadata(unit):
    result = subprocess.run(["/usr/bin/systemctl", "show", "--property=ControlGroup", "--property=InvocationID", unit],
                            capture_output=True, text=True, check=True, timeout=8)
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
