"""Private resolved and system bus for the installed-client network namespace."""

from contextlib import contextmanager, ExitStack
import os
from pathlib import Path
import pwd
import select
import shlex
import shutil
import subprocess
import time


IP = "/usr/sbin/ip"
RUNTIME = "/run/systemd/resolve"
RESOLVECTL = "/usr/bin/resolvectl"

DAEMON_MOUNT = (
    'mount -n --bind "$1" /run/systemd/resolve; '
    'if [ -d /run/systemd/netif ]; then '
    'mount -n --bind "$4" /run/systemd/netif; '
    'mount -n -o remount,bind,ro /run/systemd/netif; fi; '
    'exec /usr/bin/env -i PATH=/usr/sbin:/usr/bin DBUS_SYSTEM_BUS_ADDRESS="$2" "$3"'
)
CLIENT_MOUNT = (
    'mount -n --bind /usr/bin/resolvectl "$3"; '
    'mount -n --bind "$2" /usr/bin/resolvectl; '
    'mount -n --bind "$1/stub-resolv.conf" /etc/resolv.conf; '
    'shift 3; exec "$@"'
)


def mount_command(script, *arguments):
    return ["/usr/bin/unshare", "--mount", "--propagation", "private", "--",
            "/bin/sh", "-eu", "-c", script, "ozero-private-resolver", *map(str, arguments)]


def stop_process(process):
    if process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


class PrivateResolver:
    def __init__(self, directory, address, process):
        self.directory = directory
        self.address = address
        self.process = process
        self.pid = process.pid
        self.baseline = self.snapshot()

    def snapshot(self):
        runtime = self.directory / "runtime"
        stub = (runtime / "stub-resolv.conf").read_bytes()
        state = runtime / "netif"
        return stub, {str(path.relative_to(state)): path.read_bytes()
                      for path in state.rglob("*") if path.is_file()}

    def verify_state(self):
        if self.snapshot() != self.baseline:
            raise RuntimeError("Private resolver state was not restored")

    def launcher_command(self, command):
        # Preserve the host system bus for pkexec. Only resolvectl uses the private bus.
        return command[:6] + mount_command(
            CLIENT_MOUNT, self.directory / "runtime", self.directory / "resolvectl-wrapper",
            self.directory / "real-resolvectl", *command[6:],
        )


@contextmanager
def isolated_resolver(namespace, root):
    daemon = next((str(path) for path in (
        Path("/usr/lib/systemd/systemd-resolved"), Path("/lib/systemd/systemd-resolved"),
    ) if os.access(path, os.X_OK)), None)
    if not daemon or not shutil.which("dbus-daemon") or not shutil.which("gdbus"):
        raise RuntimeError("Private resolver dependencies unavailable")
    account = pwd.getpwnam("systemd-resolve")
    directory = root / "resolver"
    directory.mkdir(mode=0o755)
    runtime = directory / "runtime"
    runtime.mkdir(mode=0o755)
    os.chown(runtime, account.pw_uid, account.pw_gid)
    # resolved reads networkd link state by ifindex, which is not unique across netns.
    networkd = directory / "networkd"
    networkd.mkdir(mode=0o755)
    (networkd / "links").mkdir(mode=0o755)
    (networkd / "leases").mkdir(mode=0o755)
    socket = directory / "bus"
    address = "unix:path=" + str(socket)
    config = directory / "bus.conf"
    # The private bus accepts only root and the resolver service account.
    config.write_text(
        '<?xml version="1.0"?>\n'
        '<!DOCTYPE busconfig PUBLIC "-//freedesktop//DTD D-Bus Bus Configuration 1.0//EN" '
        '"http://www.freedesktop.org/standards/dbus/1.0/busconfig.dtd">\n'
        '<busconfig><type>system</type><listen>' + address + '</listen><auth>EXTERNAL</auth>'
        '<policy context="default"><deny user="*"/><allow user="root"/>'
        '<allow user="systemd-resolve"/><allow own="*"/><allow send_destination="*"/>'
        '<allow receive_sender="*"/></policy></busconfig>\n', encoding="utf-8",
    )
    (directory / "real-resolvectl").touch(mode=0o755)
    wrapper = directory / "resolvectl-wrapper"
    wrapper.write_text(
        "#!/bin/sh\nexport DBUS_SYSTEM_BUS_ADDRESS=" + shlex.quote(address) + "\nexec "
        + shlex.quote(str(directory / "real-resolvectl")) + ' "$@"\n', encoding="utf-8",
    )
    wrapper.chmod(0o755)
    with ExitStack() as stack:
        log = stack.enter_context((directory / "resolver.log").open("wb"))
        bus = subprocess.Popen(
            ["dbus-daemon", "--nofork", "--config-file=" + str(config), "--print-address=1"],
            stdout=subprocess.PIPE, stderr=log,
        )
        stack.callback(stop_process, bus)
        stack.callback(bus.stdout.close)
        readable, _, _ = select.select([bus.stdout], [], [], 10)
        if not readable or not bus.stdout.readline().decode().startswith(address):
            raise RuntimeError("Private resolver bus did not start")
        command = [IP, "netns", "exec", namespace,
                   *mount_command(DAEMON_MOUNT, runtime, address, daemon, networkd)]
        process = subprocess.Popen(command, stdout=subprocess.DEVNULL, stderr=log)
        stack.callback(stop_process, process)
        ready = subprocess.run(
            ["gdbus", "wait", "--address", address, "--timeout", "15", "org.freedesktop.resolve1"],
            stdout=subprocess.DEVNULL, stderr=log, timeout=20, check=False,
        )
        # The bus name can be acquired just before resolved writes the stub file.
        deadline = time.monotonic() + 5
        while ready.returncode == 0 and process.poll() is None and not (runtime / "stub-resolv.conf").is_file():
            if time.monotonic() >= deadline:
                break
            time.sleep(0.05)
        if ready.returncode != 0 or process.poll() is not None or not (runtime / "stub-resolv.conf").is_file():
            raise RuntimeError("Private resolver did not start")
        resolver = PrivateResolver(directory, address, process)
        try:
            yield resolver
        finally:
            stop_process(process)
            resolver.verify_state()
