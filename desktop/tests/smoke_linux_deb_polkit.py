"""Authentic installed Polkit/PAM challenge in disposable GitHub-hosted Linux.

No policy overrides, no real user password, no VPN lease or external traffic.
Use systemd/PAM for an actual active session, plus an otherwise identical
service outside that session, reflecting both supported launch contexts.
"""
import contextlib
import grp
import json
import os
from pathlib import Path
import pwd
import secrets
import select
import shutil
import subprocess
import sys
import tempfile
import time

AGENT = "/usr/libexec/ozero/ozero-auth-agent"
READY = "OZERO_POLKIT_TEST_ACTIVE_SESSION_READY"


def run(command, timeout=20, **kwargs):
    return subprocess.run(command, check=True, timeout=timeout, **kwargs)


def fields(command):
    result = run(command, capture_output=True, text=True)
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)


def require_active_session():
    session = os.environ.get("XDG_SESSION_ID")
    if not session:
        raise RuntimeError("PAM did not create an actual logind session")
    status = fields(["loginctl", "show-session", session, "-p", "Active", "-p", "Remote", "-p", "User"])
    if status != {"Active": "yes", "Remote": "no", "User": str(os.getuid())}:
        raise RuntimeError("Synthetic PAM session is not an active local session")


def wait_prompt(process):
    deadline = time.monotonic() + 20
    while time.monotonic() < deadline:
        if process.poll() is not None:
            return None
        if select.select([process.stdout], [], [], 0)[0]:
            if os.read(process.stdout.fileno(), 4096):
                raise RuntimeError("Unexpected helper output before the explicit password prompt")
            process.wait(timeout=3)
            return None
        result = subprocess.run(
            ["xdotool", "search", "--onlyvisible", "--pid", str(process.pid), "--name", "^Ozero$"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, timeout=2,
        )
        windows = result.stdout.split()
        if result.returncode == 0 and len(windows) == 1 and windows[0].isdecimal():
            return windows[0]
        time.sleep(.15)
    raise RuntimeError("The actual authentication prompt did not become visible")


def read_protocol(process):
    data = b""
    deadline = time.monotonic() + 20
    while data.count(b"\n") < 2:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([process.stdout], [], [], remaining)[0]:
            raise RuntimeError("Authorized helper did not become ready")
        chunk = os.read(process.stdout.fileno(), 4096)
        if not chunk:
            raise RuntimeError("Authorized helper exited before readiness")
        data += chunk
        if len(data) > 4096:
            raise RuntimeError("Unexpected authentication protocol output")
    expected = [{"event": event, "version": 1, "uid": os.getuid()} for event in ("authorized", "ready")]
    if [json.loads(line) for line in data.splitlines()] != expected:
        raise RuntimeError("The real helper did not confirm the exact synthetic caller identity")


def check_prompt(password_file, service):
    with subprocess.Popen([AGENT], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, start_new_session=True) as process:
        try:
            window = wait_prompt(process)
            if window is None:
                # A service may be outside every active login session. Policy
                # must continue to deny it rather than silently relaxing access.
                if service and process.returncode == 127 and not process.stdout.read():
                    print("OZERO_POLKIT_SERVICE_CONTEXT_DENIED_BY_POLICY", flush=True)
                    return
                raise RuntimeError(f"Authentication exited before a prompt (status {process.returncode})")
            run(["xdotool", "windowfocus", "--sync", window])
            if service:
                run(["xdotool", "key", "Escape"])
                if process.wait(timeout=15) != 126 or process.stdout.read():
                    raise RuntimeError("Cancelled service challenge unexpectedly authorized the helper")
                print("OZERO_POLKIT_SERVICE_CONTEXT_CANCELLED_NO_AUTHORIZATION", flush=True)
            else:
                # Ephemeral fixture password, not in argv, environment or logs.
                run(["xdotool", "type", "--clearmodifiers", "--file", "-"],
                    input=Path(password_file).read_bytes())
                run(["xdotool", "key", "Return"])
                read_protocol(process)
                process.stdin.close()
                if process.wait(timeout=15) != 0 or process.stdout.read():
                    raise RuntimeError("Authorized helper did not close its empty session cleanly")
                print("OZERO_POLKIT_ACTIVE_SESSION_AUTHENTICATED_REAL_PAM_OK", flush=True)
        finally:
            if not process.stdin.closed:
                with contextlib.suppress(BrokenPipeError):
                    process.stdin.close()
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)


def worker(path, service):
    if service:
        if os.environ.get("XDG_SESSION_ID") or "/session-" in Path("/proc/self/cgroup").read_text():
            raise RuntimeError("The service launch unexpectedly inherited a login session")
    else:
        require_active_session()
        print(READY, flush=True)
        if sys.stdin.readline() != "go\n":
            raise RuntimeError("Synthetic login was not released")
    # Xvfb owns an isolated display. Only the one packaged agent is opened.
    subprocess.run(["xvfb-run", "-a", sys.executable, __file__, "--probe", path,
                    "service" if service else "session"], check=True, timeout=65)


def retire_login(login, unit):
    if login.poll() is not None:
        return
    # The systemd unit, not the systemd-run client, owns the session.
    try:
        subprocess.run(["systemctl", "stop", unit], check=False, timeout=12)
    finally:
        if login.poll() is None:
            login.terminate()
            try:
                login.wait(timeout=3)
            except subprocess.TimeoutExpired:
                login.kill()
                login.wait(timeout=3)


def synthetic_account(user, home):
    # Consult only the exact local fixture row, never any unrelated account data.
    rows = [line.split(":") for line in Path("/etc/passwd").read_text().splitlines()
            if line.split(":", 1)[0] == user]
    if not rows:
        return None
    if len(rows) != 1 or len(rows[0]) != 7 or rows[0][5] != str(home):
        raise RuntimeError("Synthetic account has an unexpected identity")
    account = pwd.getpwnam(user)
    if (account.pw_dir != str(home) or account.pw_uid <= 0 or str(account.pw_uid) != rows[0][2]
            or str(account.pw_gid) != rows[0][3] or account.pw_gid != grp.getgrnam("nogroup").gr_gid):
        raise RuntimeError("Synthetic account identity did not match the fixture")
    return account


def cleanup_account(user, service_unit, login_unit, home):
    failures = []
    if synthetic_account(user, home) is None:
        return
    for command in (
        ["systemctl", "stop", service_unit, login_unit],
        ["loginctl", "terminate-user", user],
        ["userdel", "--remove", user],
    ):
        try:
            # Completed collect units and terminated sessions may be absent.
            result = subprocess.run(command, timeout=15, check=False, capture_output=True)
            if command[0] == "userdel" and result.returncode != 0:
                failures.append("userdel")
        except (OSError, subprocess.TimeoutExpired):
            failures.append(command[0])
    if failures:
        raise RuntimeError("Synthetic authentication fixture cleanup failed: " + ", ".join(failures))


def installed_fixture():
    if os.geteuid() != 0 or os.environ.get("GITHUB_ACTIONS") != "true" or Path("/proc/1/comm").read_text().strip() != "systemd":
        raise RuntimeError("This fixture may only run on a disposable GitHub systemd runner")
    state = Path("/run/ozero-vpn")
    if state.exists() and any(entry.name not in {"lock", "broker-admission.lock"} for entry in state.iterdir()):
        raise RuntimeError("Refusing authentication smoke while VPN state exists")
    suffix = secrets.token_hex(5)
    user = "ozeroauth" + suffix
    login_unit = "ozero-auth-login-" + suffix + ".service"
    service_unit = "ozero-auth-service-" + suffix + ".service"
    with tempfile.TemporaryDirectory(prefix="ozero-polkit-ci-") as directory:
        root = Path(directory)
        root.chmod(0o755)
        script = root / "smoke.py"
        shutil.copyfile(__file__, script)
        script.chmod(0o644)
        home = root / "home"
        home.mkdir(mode=0o700)
        if synthetic_account(user, home) is not None:
            raise RuntimeError("Unexpected preexisting synthetic account name")
        try:
            # Avoid copying /etc/skel, login database initialization and
            # creating a new group; none are needed for this one login.
            run(["useradd", "--no-log-init", "--no-create-home", "--no-user-group",
                 "--home-dir", str(home), "--gid", str(grp.getgrnam("nogroup").gr_gid),
                 "--shell", "/bin/sh", "--groups", "sudo", user],
                timeout=60, stdin=subprocess.DEVNULL)
            account = synthetic_account(user, home)
            if account is None:
                raise RuntimeError("Account creation did not create the exact synthetic row")
            os.chown(home, account.pw_uid, account.pw_gid)
            print("OZERO_POLKIT_FIXTURE_ACCOUNT_READY", flush=True)
            password = secrets.token_urlsafe(24)
            run(["chpasswd"], input=f"{user}:{password}\n", text=True, timeout=45)
            print("OZERO_POLKIT_FIXTURE_PASSWORD_SET", flush=True)
            password_file = root / "password"
            fd = os.open(password_file, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
            with os.fdopen(fd, "w") as output:
                output.write(password)
                os.fchown(output.fileno(), account.pw_uid, account.pw_gid)
            del password
            command = ["systemd-run", "--quiet", "--collect", "--wait", "--pipe", "--uid", user]
            login_log = root / "session.log"
            with login_log.open("wb") as output, subprocess.Popen(
                [*command, "--unit", login_unit, "--property=PAMName=login",
                 "--setenv=XDG_SESSION_TYPE=x11", "--setenv=XDG_SESSION_CLASS=user",
                 sys.executable, str(script), "--worker", str(password_file), "session"],
                stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT,
            ) as login:
                try:
                    deadline = time.monotonic() + 20
                    while READY not in login_log.read_text(errors="replace"):
                        if login.poll() is not None or time.monotonic() >= deadline:
                            raise RuntimeError("The synthetic actual login did not become active")
                        time.sleep(.1)
                    print(READY, flush=True)
                    # Same UID and an active real PAM login, but separate service
                    # cgroup and no XDG_SESSION_ID, matching the reported context.
                    service = subprocess.run(
                        [*command, "--unit", service_unit,
                         sys.executable, str(script), "--worker", str(password_file), "service"],
                        check=True, timeout=70, capture_output=True, text=True,
                    )
                    markers = {"OZERO_POLKIT_SERVICE_CONTEXT_DENIED_BY_POLICY",
                               "OZERO_POLKIT_SERVICE_CONTEXT_CANCELLED_NO_AUTHORIZATION"}
                    observed = markers.intersection(service.stdout.splitlines())
                    if len(observed) != 1:
                        raise RuntimeError("Service context authorization outcome was not observed")
                    print(observed.pop(), flush=True)
                    login.stdin.write(b"go\n")
                    login.stdin.flush()
                    if login.wait(timeout=70) != 0:
                        raise RuntimeError("Real PAM authorization failed in the active session")
                    if "OZERO_POLKIT_ACTIVE_SESSION_AUTHENTICATED_REAL_PAM_OK" not in login_log.read_text():
                        raise RuntimeError("Missing actual authorization and empty broker cleanup evidence")
                    print("OZERO_POLKIT_ACTIVE_SESSION_AUTHENTICATED_REAL_PAM_OK", flush=True)
                finally:
                    retire_login(login, login_unit)
        finally:
            cleanup_account(user, service_unit, login_unit, home)


if __name__ == "__main__":
    if len(sys.argv) == 4 and sys.argv[1] in {"--worker", "--probe"}:
        function = worker if sys.argv[1] == "--worker" else check_prompt
        function(sys.argv[2], sys.argv[3] == "service")
    elif len(sys.argv) == 1:
        installed_fixture()
    else:
        raise SystemExit(2)
