"""Authentic installed Polkit/PAM challenge in disposable GitHub-hosted Linux.

No policy overrides or real user password. The root fixture creates only a
loopback-only network namespace on a disposable CI runner. Verify the ordinary
menu launcher, actual PAM challenge/explicit cancellation, and the existing
installed VPN lifecycle with its real packaged authentication agent, never sudo.
"""
import contextlib
import ctypes
import grp
import json
import os
from pathlib import Path
import pwd
import re
import secrets
import select
import signal
import socket
import stat
import shutil
import subprocess
import sys
import tempfile
import time

AGENT = "/usr/libexec/ozero/ozero-auth-agent"
READY = "OZERO_POLKIT_TEST_ACTIVE_SESSION_READY"
MENU_READY = "OZERO_POLKIT_ACTUAL_SEAT_MENU_OK"
AUTH_READY = "OZERO_POLKIT_ACTIVE_SESSION_AUTHENTICATED_REAL_PAM_OK"
AUTH_CANCELLED = "OZERO_POLKIT_ACTIVE_SESSION_CANCELLED_NO_AUTHORIZATION"
LIFECYCLE_READY = "OZERO_POLKIT_ACTUAL_AGENT_CONTROLLED_VPN_LIFECYCLE_OK"
LEGACY_READY = "OZERO_POLKIT_LEGACY_INTERACTIVE_LIFECYCLE_OK"
REMEMBERED_READY = "OZERO_POLKIT_REMEMBERED_LIFECYCLE_OK"
SERVICE_MARKERS = {
    "OZERO_POLKIT_SERVICE_CONTEXT_DENIED_BY_POLICY",
    "OZERO_POLKIT_SERVICE_CONTEXT_CANCELLED_NO_AUTHORIZATION",
}
NETNS_PREFIX = "ozero-polkit-"
SAFE_MARKER = re.compile(
    r"(?:OZERO_POLKIT_[A-Z0-9_]{1,90}(?:=-?[0-9]{1,5})?"
    r"|OZERO_INSTALLED_LINUX_VPN_STAGE=[a-z0-9-]{1,80}"
    r"|OZERO_INSTALLED_VPN_CODE [A-Z0-9_]{1,80}"
    r"|OZERO_INSTALLED_VPN_STOP_KIND (?:io|timeout|cancelled|interrupted|illegal-state|other|none)"
    r"|OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK"
    r"|OZERO_ONBOARDING_TO_HOME_OK|OZERO_DESKTOP_MENU_WINDOW_OK)"
)


def stage(marker):
    if not SAFE_MARKER.fullmatch(marker):
        raise RuntimeError("Invalid fixture diagnostic marker")
    print(marker, flush=True)


def fixed_markers(raw):
    # Never forward arbitrary output from application/helper/PAM/GUI tools.
    # The package smoke emits trusted helper stack frames as file basename,
    # function and source line. Keep only fixed lifecycle function names.
    allowed_frames = {
        "validate_tun_device_access", "create_hev_lease", "find_active_hev_lease",
        "ensure_tun_interface", "start_singbox_tun", "find_active_singbox_tun_lease",
        "ensure_singbox_tun_interface", "start_routes", "start_warp_lease",
        "create_persistent_tun", "start_fptn_tun", "start_urnetwork_tun",
    }
    markers = []
    diagnostic = False
    for line in raw.splitlines():
        if SAFE_MARKER.fullmatch(line):
            markers.append(line)
            diagnostic = False
        elif line.startswith("OZERO_INSTALLED_LINUX_HELPER_DIAGNOSTIC="):
            diagnostic = True
        elif diagnostic:
            frame = re.fullmatch(r"  at ([a-z_]+)\(ozero-net-helper:([1-9][0-9]{0,4})\)", line)
            if frame is None:
                diagnostic = False
            elif frame[1] in allowed_frames:
                markers.append("OZERO_POLKIT_HELPER_FRAME_" + frame[1].upper() + "=" + frame[2])
    return markers


def log_markers(path):
    with Path(path).open("rb") as source:
        source.seek(0, os.SEEK_END)
        source.seek(max(0, source.tell() - 131072))
        return fixed_markers(source.read(131072).decode("utf-8", errors="replace"))


def relay_markers(path):
    markers = log_markers(path)
    for marker in markers:
        stage(marker)
    return set(markers)



def run(command, timeout=20, **kwargs):
    return subprocess.run(command, check=True, timeout=timeout, **kwargs)


def fields(command):
    result = run(command, capture_output=True, text=True)
    return dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)


def kernel_active_vt():
    active = Path("/sys/class/tty/tty0/active").read_text().strip()
    if not active.startswith("tty") or not active[3:].isdecimal() or not Path("/dev/" + active).is_char_device():
        raise RuntimeError("Runner does not have a usable active virtual terminal")
    vt = int(active[3:])
    if not 1 <= vt <= 63:
        raise RuntimeError("Unexpected active virtual terminal number")
    return vt


def seat_vt(seat):
    if seat.get("CanTTY") == "yes":
        return kernel_active_vt()
    if seat.get("CanTTY") == "no":
        return 0
    raise RuntimeError("Runner does not have an actual usable seat0")


def session_for_pid(pid):
    # Polkit's classification uses libsystemd's actual PID/session mapping, not
    # XDG_SESSION_ID or the 'Remote' property alone.
    systemd = ctypes.CDLL("libsystemd.so.0")
    libc = ctypes.CDLL(None)
    systemd.sd_pid_get_session.argtypes = [ctypes.c_int, ctypes.POINTER(ctypes.c_char_p)]
    libc.free.argtypes = [ctypes.c_void_p]
    libc.free.restype = None
    actual = ctypes.c_char_p()
    try:
        if systemd.sd_pid_get_session(pid, ctypes.byref(actual)) < 0:
            return None
        return actual.value.decode("ascii") if actual.value else None
    finally:
        if actual:
            libc.free(actual)


def require_active_session(pid=None):
    session = os.environ.get("XDG_SESSION_ID")
    if not session:
        raise RuntimeError("PAM did not create an actual logind session")
    seat = fields(["loginctl", "show-seat", "seat0", "-p", "ActiveSession", "-p", "CanTTY"])
    status = fields(["loginctl", "show-session", session, "-p", "Active", "-p", "Remote", "-p", "User",
                     "-p", "Seat", "-p", "VTNr"])
    if status != {"Active": "yes", "Remote": "no", "User": str(os.getuid()),
                  "Seat": "seat0", "VTNr": str(seat_vt(seat))} or seat.get("ActiveSession") != session:
        raise RuntimeError("Synthetic PAM session is not an actual active local seat")
    if session_for_pid(pid or os.getpid()) != session:
        raise RuntimeError("The worker PID does not belong to its claimed local session")



def require_private_network(namespace):
    if not re.fullmatch(r"ozero-polkit-[0-9a-f]{10}", namespace):
        raise RuntimeError("Unexpected fixture namespace name")
    actual = os.stat("/proc/self/ns/net")
    expected = os.stat("/run/netns/" + namespace)
    if (actual.st_dev, actual.st_ino) != (expected.st_dev, expected.st_ino):
        raise RuntimeError("The fixture process is not in its owned network namespace")
    interfaces = socket.if_nameindex()
    if {name for _, name in interfaces} != {"lo"}:
        raise RuntimeError("The fixture refuses non-loopback network interfaces")
    require_matching_net_sysfs(interfaces)


def require_matching_net_sysfs(interfaces, sysfs=Path("/sys/class/net")):
    # setns(CLONE_NEWNET) alone does not change the sysfs superblock. The
    # installed helper uses both netlink and /sys/class/net, so the fixture
    # must expose precisely the same network devices in both views.
    expected = {name: index for index, name in interfaces}
    try:
        actual = {entry.name: int((entry / "ifindex").read_text().strip())
                  for entry in sysfs.iterdir()}
    except (OSError, ValueError):
        raise RuntimeError("The fixture cannot inspect its network sysfs view") from None
    if actual != expected:
        raise RuntimeError("The fixture network sysfs differs from netlink")


def prepare_private_net_sysfs(namespace, mountpoint):
    # nsenter selects only the network namespace. Mount the target sysfs at a
    # unique root-owned temporary path, never over the runner's actual /sys.
    # systemd v249 NetworkNamespacePath does not remount sysfs on its own.
    run(["/usr/bin/nsenter", "--net=/run/netns/" + namespace,
         "/usr/bin/mount", "-t", "sysfs", "-o", "ro,nodev,nosuid,noexec", "sysfs", str(mountpoint)])
    entries = json.loads(run(["ip", "-n", namespace, "-j", "link", "show"],
                             capture_output=True, text=True).stdout)
    interfaces = [(entry["ifindex"], entry["ifname"]) for entry in entries]
    if {name for _, name in interfaces} != {"lo"}:
        raise RuntimeError("The fixture refuses non-loopback network interfaces")
    require_matching_net_sysfs(interfaces, mountpoint / "class/net")
    # class/net entries are relative symlinks into devices/virtual/net. Bind
    # these two directories only: leave real cgroup and tty/seat sysfs intact.
    virtual = mountpoint / "devices/virtual/net"
    if {entry.name for entry in virtual.iterdir()} != {"lo"}:
        raise RuntimeError("The fixture network sysfs differs from netlink")
    stage("OZERO_POLKIT_TARGET_SYSFS_READY")


def bind_private_net_sysfs(mountpoint):
    return ("--property=BindReadOnlyPaths=" + str(mountpoint / "class/net") + ":/sys/class/net "
            + str(mountpoint / "devices/virtual/net") + ":/sys/devices/virtual/net")



def inspect_tun_device():
    try:
        info = os.lstat("/dev/net/tun")
    except OSError as failure:
        stage("OZERO_POLKIT_TUN_STAT_ERRNO=" + str(failure.errno or 0))
        return None
    if (not stat.S_ISCHR(info.st_mode) or info.st_uid != 0
            or (os.major(info.st_rdev), os.minor(info.st_rdev)) != (10, 200)):
        stage("OZERO_POLKIT_TUN_IDENTITY_INVALID")
        return None
    stage("OZERO_POLKIT_TUN_MODE=" + str(stat.S_IMODE(info.st_mode)))
    return info


def fixture_primary_gid(info, default_gid, runner_gid):
    # Synthetic account should match the ordinary installed test's primary
    # device group only when that is necessary for this exact real TUN node.
    # Never grant group 0, mutate the character device, or add a capability.
    if info is not None and info.st_mode & 0o006 != 0o006:
        if info.st_gid > 0 and info.st_gid == runner_gid and info.st_mode & 0o060 == 0o060:
            return info.st_gid
    return default_gid


def fixture_runner_gid():
    uid = os.environ.get("SUDO_UID", "")
    if not uid.isdecimal() or int(uid) <= 0:
        return None
    try:
        return pwd.getpwuid(int(uid)).pw_gid
    except KeyError:
        return None


def report_actual_caller_tun():
    info = inspect_tun_device()
    if info is None:
        return
    mode = stat.S_IMODE(info.st_mode)
    if os.getuid() == info.st_uid:
        access = mode >> 6
    elif os.getgid() == info.st_gid:
        access = mode >> 3
    else:
        access = mode
    stage("OZERO_POLKIT_TUN_PRIMARY_ACCESS=" + str(access & 0o7))
    try:
        # An open alone does not create a TUN interface (TUNSETIFF is not
        # invoked). This records actual kernel denial rather than guessing
        # from mode bits, without mutating the namespace or device.
        fd = os.open("/dev/net/tun", os.O_RDWR | os.O_CLOEXEC | os.O_NONBLOCK | os.O_NOFOLLOW)
    except OSError as failure:
        stage("OZERO_POLKIT_TUN_CALLER_OPEN_ERRNO=" + str(failure.errno or 0))
    else:
        os.close(fd)
        stage("OZERO_POLKIT_TUN_CALLER_OPEN_OK")


def retire_process(process):
    if process.poll() is not None:
        return
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


def display_number(server):
    # Xserver(1) -displayfd writes the number and newline separately.
    number = b""
    deadline = time.monotonic() + 8
    while len(number) < 6:
        remaining = deadline - time.monotonic()
        if remaining <= 0 or not select.select([server.stdout], [], [], remaining)[0]:
            raise RuntimeError("Private X server readiness timed out")
        chunk = os.read(server.stdout.fileno(), 6 - len(number))
        if not chunk:
            break
        number += chunk
        if number.endswith(b"\n"):
            # Xorg os/connection.c tries numbers below 65536 - X_TCP_PORT.
            if re.fullmatch(rb"(?:0|[1-9][0-9]{0,4})\n", number) and int(number) < 65536 - 6000:
                return ":" + number[:-1].decode("ascii")
            break
    raise RuntimeError("Private X server did not announce a display")


def write_authority(path, display, cookie):
    path.touch(mode=0o600, exist_ok=False)
    run(["xauth", "-q", "-f", str(path), "source", "-"], timeout=3,
        input=f"add {display} MIT-MAGIC-COOKIE-1 {cookie}\n".encode("ascii"),
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    if not path.stat().st_size:
        raise RuntimeError("Private X server authority was empty")


def display_accessible(environment):
    result = subprocess.run(["xdotool", "getdisplaygeometry"], env=environment,
                            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                            stderr=subprocess.DEVNULL, timeout=3)
    if result.returncode not in (0, 1):
        raise RuntimeError("Private X server client failed")
    return result.returncode == 0


@contextlib.contextmanager
def private_display():
    # Like linux-deb-mint-session.sh, keep Xvfb alive across short xdotool
    # clients. Otherwise the last disconnect can reset X during gtk_init_check.
    # Own and reap the exact server even on a failed probe or a timeout.
    with tempfile.TemporaryDirectory(prefix="ozero-auth-x11-") as directory:
        server_auth = Path(directory) / "server"
        client_auth = Path(directory) / "client"
        cookie = secrets.token_hex(16)
        # Xorg os/auth.c loads server records by protocol and cookie. Only
        # clients need the display number, which Xvfb chooses on startup.
        write_authority(server_auth, ":0", cookie)
        with subprocess.Popen(
            ["Xvfb", "-displayfd", "1", "-screen", "0", "1280x1024x24",
             "-nolisten", "tcp", "-noreset", "-auth", str(server_auth)],
            stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        ) as server:
            try:
                display = display_number(server)
                write_authority(client_auth, display, cookie)
                environment = dict(os.environ, DISPLAY=display, XAUTHORITY=str(client_auth))
                environment.pop("WAYLAND_DISPLAY", None)
                if display_accessible(dict(environment, XAUTHORITY=os.devnull)):
                    raise RuntimeError("Private X server accepted a client without authority")
                if not display_accessible(environment) or server.poll() is not None:
                    raise RuntimeError("Private X server connection failed")
                stage("OZERO_POLKIT_PRIVATE_DISPLAY_READY")
                yield environment
                if server.poll() is not None:
                    raise RuntimeError("Private X server exited during probe")
            finally:
                retire_process(server)
                stage("OZERO_POLKIT_PRIVATE_DISPLAY_EXIT=" + str(server.returncode))


def output_windows(pid=None):
    command = ["xdotool", "search", "--onlyvisible"]
    if pid is not None:
        # xdotool combines search predicates with OR unless --all is explicit.
        command += ["--all", "--pid", str(pid)]
    command += ["--name", "^Ozero$"]
    result = subprocess.run(command, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                            text=True, timeout=2)
    windows = result.stdout.split()
    if result.returncode not in (0, 1) or any(not window.isdecimal() for window in windows):
        raise RuntimeError("Authentication window lookup failed")
    if len(windows) > 1:
        raise RuntimeError("More than one authentication window is visible")
    return windows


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
        windows = output_windows(process.pid)
        if windows:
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


def focus_window(window):
    run(["xdotool", "windowfocus", "--sync", window])
    focused = run(["xdotool", "getwindowfocus"], capture_output=True, text=True).stdout.strip()
    if focused != window:
        raise RuntimeError("The exact authentication window did not receive focus")


def read_fixture_password(stream):
    password = stream.readline(34)
    if not re.fullmatch(rb"[a-zA-Z0-9_-]{32}\n", password):
        raise RuntimeError("Invalid synthetic credential pipe")
    return password[:-1]


def respond_to_prompt(window, password):
    focus_window(window)
    # Exact synthetic fixture password, never argv, environment, screenshot or logs.
    run(["xdotool", "type", "--clearmodifiers", "--file", "-"], input=password,
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    run(["xdotool", "key", "Return"])


def check_prompt_exit(process, service):
    stage("OZERO_POLKIT_AGENT_EXIT_BEFORE_PROMPT=" + str(process.returncode))
    # A service may be outside every active login session; deny it.
    if service and process.returncode == 127 and not process.stdout.read():
        stage("OZERO_POLKIT_SERVICE_CONTEXT_DENIED_BY_POLICY")
        return
    if process.returncode == 80:
        if os.getuid() > 0x7fffffff:
            raise RuntimeError("Fixture UID exceeds the Polkit range")
        try:
            stage("OZERO_POLKIT_DISPLAY_STILL_ACCESSIBLE" if display_accessible(os.environ)
                  else "OZERO_POLKIT_DISPLAY_UNREACHABLE")
        except subprocess.TimeoutExpired:
            stage("OZERO_POLKIT_DISPLAY_UNRESPONSIVE")
        raise RuntimeError("Agent GTK initialization failed")
    raise RuntimeError("Authentication exited before a prompt")


def check_prompt(password, service, cancel=False):
    with subprocess.Popen([AGENT], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, start_new_session=True) as process:
        try:
            if not service:
                require_active_session(process.pid)
            window = wait_prompt(process)
            if window is None:
                check_prompt_exit(process, service)
                return
            stage("OZERO_POLKIT_REAL_PROMPT_VISIBLE")
            if service or cancel:
                focus_window(window)
                run(["xdotool", "key", "Escape"])
                result = process.wait(timeout=15)
                stage("OZERO_POLKIT_AGENT_CANCEL_EXIT=" + str(result))
                if result != 126 or process.stdout.read():
                    raise RuntimeError("Cancelled challenge unexpectedly authorized the helper")
                stage("OZERO_POLKIT_SERVICE_CONTEXT_CANCELLED_NO_AUTHORIZATION"
                      if service else AUTH_CANCELLED)
            else:
                respond_to_prompt(window, password)
                stage("OZERO_POLKIT_PASSWORD_SUBMITTED")
                read_protocol(process)
                stage("OZERO_POLKIT_AUTHENTICATED_BROKER_READY")
                process.stdin.close()
                result = process.wait(timeout=15)
                stage("OZERO_POLKIT_AGENT_AUTHORIZED_EXIT=" + str(result))
                if result != 0 or process.stdout.read():
                    raise RuntimeError("Authorized helper did not close its empty session cleanly")
                stage(AUTH_READY)
        finally:
            if not process.stdin.closed:
                with contextlib.suppress(BrokenPipeError):
                    process.stdin.close()
            retire_process(process)


def process_identity(pid):
    selected = {}
    with Path(f"/proc/{pid}/status").open() as status:
        for line in status:
            name, sep, value = line.partition(":")
            if sep and name in {"Name", "PPid", "Uid"}:
                selected[name] = value.strip()
    if set(selected) != {"Name", "PPid", "Uid"}:
        raise RuntimeError("Could not verify authentication process identity")
    return selected["Name"], int(selected["PPid"]), tuple(map(int, selected["Uid"].split()))


def verify_lifecycle_agent(window, launcher_process):
    pid_text = run(["xdotool", "getwindowpid", window], capture_output=True, text=True).stdout.strip()
    if not pid_text.isdecimal():
        raise RuntimeError("Authentication window lacks its process identity")
    pid = int(pid_text)
    name, parent, uids = process_identity(pid)
    # The packaged GTK agent deliberately disables dumpability. Its /proc/exe
    # may be inaccessible to the same user; use kernel name, exact live parent,
    # real UID and logind membership on this isolated fixture display.
    if (name != Path(AGENT).name[:15] or parent != launcher_process.pid
            or len(uids) != 4 or set(uids) != {os.getuid()}):
        raise RuntimeError("The visible authentication window is not the app's exact child")
    if launcher_process.poll() is not None:
        raise RuntimeError("The packaged launcher has already exited")
    require_active_session(pid)
    try:
        executable = os.readlink(f"/proc/{pid}/exe")
    except PermissionError:
        executable = None  # PR_SET_DUMPABLE=0, never alter this security boundary.
    if executable is not None and os.path.realpath(executable) != os.path.realpath(AGENT):
        raise RuntimeError("The authentication window belongs to a different executable")
    return pid


def require_lifecycle_evidence(result, submitted, markers, *, legacy=False):
    if (result != 0 or bool(submitted) != legacy
            or "OZERO_INSTALLED_LINUX_VPN_STAGE=real-polkit-agent-required" not in markers
            or "OZERO_INSTALLED_LINUX_VPN_LIFECYCLE_OK" not in markers):
        raise RuntimeError("The installed VPN did not establish and clean up through actual Polkit")


def lifecycle_failure_category(message):
    return {
        "Stored authorization unexpectedly prompted again": "STORED_AUTHORIZATION_PROMPTED",
        "Authentic Polkit VPN lifecycle did not finish": "LIFECYCLE_TIMEOUT",
        "Authentication window lookup failed": "WINDOW_LOOKUP_FAILED",
        "More than one authentication window is visible": "MULTIPLE_AUTH_WINDOWS",
        "Could not verify authentication process identity": "AGENT_IDENTITY_UNAVAILABLE",
        "Authentication window lacks its process identity": "WINDOW_PID_MISSING",
        "The packaged launcher has already exited": "LAUNCHER_EXITED",
        "The authentication window belongs to a different executable": "AGENT_EXECUTABLE_MISMATCH",
    }.get(message)


def report_polkit_package_version():
    category = "UNKNOWN"
    try:
        result = subprocess.run(["/usr/bin/dpkg-query", "-W", "-f=${Version}", "policykit-1"],
                                capture_output=True, text=True, timeout=3, check=False)
        version = result.stdout.strip()
        if result.returncode == 0 and re.fullmatch(r"[0-9][A-Za-z0-9.+:~\-]{0,127}", version):
            category = "0_105" if re.match(r"0\.105(?:[.+~\-]|$)", version) else "OTHER"
    except (OSError, subprocess.TimeoutExpired):
        pass
    stage("OZERO_POLKIT_PACKAGE_VERSION_" + category)


def polkitd_package_category(section):
    if re.search(r"(?m)^Status: \S+ \S+ (?!installed$)\S+$", section):
        return "ABSENT"
    if re.search(r"(?m)^Status: install ok installed$", section):
        version = re.search(r"(?m)^Version: ([0-9][A-Za-z0-9.+:~\-]{0,127})$", section)
        if version:
            return "0_105" if re.match(r"0\.105(?:[.+~\-]|$)", version.group(1)) else "OTHER"
    return "UNKNOWN"


def report_polkit_backend_and_rule():
    package, rule = "UNKNOWN", "UNKNOWN"
    try:
        sections = Path("/var/lib/dpkg/status").read_text(encoding="utf-8").split("\n\n")
        matches = [section for section in sections if re.search(r"(?m)^Package: polkitd$", section)]
        if not matches:
            package = "ABSENT"
        elif len(matches) == 1:
            package = polkitd_package_category(matches[0])
    except (OSError, UnicodeError):
        pass
    try:
        info = os.lstat("/usr/share/polkit-1/rules.d/49-ozero-vpn.rules")
        rule = "SAFE" if stat.S_ISREG(info.st_mode) and info.st_uid == 0 and not info.st_mode & 0o022 else "UNSAFE"
    except FileNotFoundError:
        rule = "MISSING"
    except OSError:
        pass
    stage("OZERO_POLKIT_POLKITD_PACKAGE_" + package)
    stage("OZERO_POLKIT_VENDOR_RULE_" + rule)


def report_polkit_backend_packages():
    packages = (("polkitd-pkla", "PKLA_PACKAGE"), ("libpolkit-backend-1-0", "BACKEND_LIBRARY"))
    try:
        sections = Path("/var/lib/dpkg/status").read_text(encoding="utf-8").split("\n\n")
    except (OSError, UnicodeError):
        sections = None
    for package, marker in packages:
        category = "UNKNOWN"
        if sections is not None:
            matches = [section for section in sections
                       if re.search(r"(?m)^Package: " + re.escape(package) + r"$", section)]
            if not matches:
                category = "ABSENT"
            elif len(matches) == 1:
                if re.search(r"(?m)^Status: install ok installed$", matches[0]):
                    category = "INSTALLED"
                elif re.search(r"(?m)^Status: \S+ \S+ (?!installed$)\S+$", matches[0]):
                    category = "ABSENT"
        stage("OZERO_POLKIT_" + marker + "_" + category)


def report_active_polkit_backend():
    category = "UNKNOWN"
    try:
        result = subprocess.run(
            ["/usr/bin/busctl", "--system", "get-property", "org.freedesktop.PolicyKit1",
             "/org/freedesktop/PolicyKit1/Authority", "org.freedesktop.PolicyKit1.Authority", "BackendName"],
            capture_output=True, timeout=3, check=False)
        if result.returncode == 0:
            category = {b's "local"': "LOCAL", b's "js"': "JS"}.get(result.stdout.strip(), "UNKNOWN")
    except (OSError, subprocess.TimeoutExpired):
        pass
    stage("OZERO_POLKIT_ACTIVE_BACKEND_" + category)
    return category


def expected_backend():
    expected = os.environ.get("OZERO_POLKIT_EXPECT_BACKEND")
    if expected not in {"LOCAL", "JS"}:
        raise RuntimeError("Missing expected Polkit backend")
    return expected


def require_expected_backend():
    expected = expected_backend()
    if report_active_polkit_backend() != expected:
        raise RuntimeError("Unexpected active Polkit backend")
    return expected == "LOCAL"


def report_current_grant():
    file_state, verifier_state = "UNKNOWN", "UNKNOWN"
    try:
        uid = os.getuid()
        account = pwd.getpwuid(uid)
        if uid > 0:
            try:
                info = os.lstat("/var/lib/ozero/authorizations/49-ozero-vpn-" + str(uid) + ".rules")
                file_state = ("SAFE" if stat.S_ISREG(info.st_mode) and info.st_uid == 0
                              and not info.st_mode & 0o022 and info.st_nlink == 1 else "UNSAFE")
            except FileNotFoundError:
                file_state = "MISSING"
            except OSError:
                pass
            result = subprocess.run(["/usr/libexec/ozero/ozero-auth-verify", account.pw_name],
                                    capture_output=True, timeout=5, check=False)
            verifier_state = {0: "VALID", 1: "REJECTED"}.get(result.returncode, "UNKNOWN")
    except (KeyError, OSError, subprocess.TimeoutExpired):
        pass
    stage("OZERO_POLKIT_GRANT_FILE_" + file_state)
    stage("OZERO_POLKIT_GRANT_CALLER_" + verifier_state)
    return file_state, verifier_state


def require_no_legacy_grant():
    if report_current_grant() != ("MISSING", "REJECTED"):
        raise RuntimeError("Interactive authorization unexpectedly retained a persistent grant")
    stage("OZERO_POLKIT_LEGACY_NO_PERSISTENT_GRANT")


def reject_unexpected_prompt(window, application):
    # Let the agent cancel its pkexec child before retiring the launcher.
    focus_window(window)
    run(["xdotool", "key", "Escape"])
    with contextlib.suppress(subprocess.TimeoutExpired):
        application.wait(timeout=10)
    report_polkit_package_version()
    report_polkit_backend_and_rule()
    report_polkit_backend_packages()
    report_active_polkit_backend()
    report_current_grant()
    raise RuntimeError("Stored authorization unexpectedly prompted again")


def inspect_lifecycle_window(window, application, submitted, password, *, legacy=False):
    try:
        pid = verify_lifecycle_agent(window, application)
    except (OSError, subprocess.CalledProcessError, RuntimeError):
        # Never submit input unless the window is still verified.
        if window not in output_windows():
            return False
        raise
    if pid in submitted and submitted[pid] != window:
        raise RuntimeError("The real app authentication attempt was rejected")
    if pid not in submitted:
        submitted[pid] = window
        if legacy:
            respond_to_prompt(window, password)
            stage("OZERO_POLKIT_LEGACY_LIFECYCLE_PROMPT_SUBMITTED")
        else:
            reject_unexpected_prompt(window, application)
    return True


def wait_lifecycle(application, submitted, password, *, legacy=False):
    deadline = time.monotonic() + 250
    while application.poll() is None:
        if time.monotonic() >= deadline:
            raise RuntimeError("Authentic Polkit VPN lifecycle did not finish")
        windows = output_windows()
        if windows:
            if not inspect_lifecycle_window(windows[0], application, submitted, password, legacy=legacy):
                continue
        time.sleep(.1)
    result = application.returncode
    stage("OZERO_POLKIT_LIFECYCLE_PROCESS_EXIT=" + str(result))
    return result


def run_lifecycle(launcher, password, namespace, *, legacy):
    require_private_network(namespace)
    require_active_session()
    report_actual_caller_tun()
    environment = os.environ.copy()
    for key in ("OZERO_INSTALLED_POLICY_LAB", "OZERO_INSTALLED_IPV6_BLOCK_LAB"):
        environment.pop(key, None)
    environment["OZERO_INSTALLED_REAL_POLKIT_LAB"] = "1"
    # Keep the lifecycle log local/private. Only categorical typed diagnostics
    # and stage markers leave this synthetic user's fixture.
    with tempfile.TemporaryDirectory(prefix="ozero-auth-lifecycle-") as directory:
        log = Path(directory) / "lifecycle.log"
        with log.open("wb") as output, subprocess.Popen(
            [launcher, "--linux-installed-vpn-smoke"], stdin=subprocess.DEVNULL,
            stdout=output, stderr=subprocess.STDOUT, env=environment, start_new_session=True,
        ) as application:
            submitted = {}
            try:
                result = wait_lifecycle(application, submitted, password, legacy=legacy)
            finally:
                retire_process(application)
                markers = relay_markers(log)
            require_lifecycle_evidence(result, submitted, markers, legacy=legacy)
    require_private_network(namespace)
    if legacy:
        require_no_legacy_grant()
    stage(LEGACY_READY if legacy else REMEMBERED_READY)
    stage(LIFECYCLE_READY)


def run_menu(launcher, menu_script):
    require_active_session()
    environment = os.environ.copy()
    environment["OZERO_MENU_SESSION_VERIFIER"] = __file__
    environment["SKIKO_RENDER_API"] = "SOFTWARE"
    # This is the same installed GIO menu/onboarding/paint smoke used by CI,
    # now inside the actual local graphical PAM session and private namespace.
    with tempfile.TemporaryDirectory(prefix="ozero-auth-menu-") as directory:
        environment["TMPDIR"] = directory
        result = subprocess.run(["bash", menu_script, launcher], check=False, timeout=75,
                                stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                env=environment, text=True)
        markers = fixed_markers(result.stdout)
        for marker in markers:
            stage(marker)
        stage("OZERO_POLKIT_MENU_PROCESS_EXIT=" + str(result.returncode))
        if (result.returncode != 0 or "OZERO_ONBOARDING_TO_HOME_OK" not in markers
                or "OZERO_DESKTOP_MENU_WINDOW_OK" not in markers):
            raise RuntimeError("Ordinary menu launch did not paint inside the active local session")
        deadline = time.monotonic() + 12
        while time.monotonic() < deadline:
            running = subprocess.run(["pgrep", "-u", str(os.getuid()), "-x", "Ozero"],
                                     capture_output=True, timeout=2).returncode
            if running == 1:
                break
            if running != 0:
                raise RuntimeError("Could not verify isolated menu launcher retirement")
            time.sleep(.2)
        else:
            raise RuntimeError("Ordinary menu launcher remained alive")
    stage(MENU_READY)


def probe(service, namespace, launcher):
    require_private_network(namespace)
    if service:
        check_prompt(None, service=True)
    else:
        password = read_fixture_password(sys.stdin.buffer)
        require_active_session()
        legacy = require_expected_backend()
        check_prompt(None, service=False, cancel=True)
        check_prompt(password, service=False)
        if legacy:
            require_no_legacy_grant()
        run_lifecycle(launcher, password, namespace, legacy=legacy)


def worker(service, namespace, launcher, menu_script):
    require_private_network(namespace)
    probe_input = b""
    if service:
        if os.environ.get("XDG_SESSION_ID") or session_for_pid(os.getpid()) is not None:
            raise RuntimeError("The service launch unexpectedly inherited a login session")
    else:
        require_active_session()
        stage(READY)
        if sys.stdin.buffer.readline(4) != b"go\n":
            raise RuntimeError("Synthetic login was not released")
        probe_input = read_fixture_password(sys.stdin.buffer) + b"\n"
        run_menu(launcher, menu_script)
    # Separate private Xvfb: exact active seat for real PAM and the installed app.
    with private_display() as environment:
        result = subprocess.run([sys.executable, "-I", "-B", __file__, "--probe",
                                 "service" if service else "session", namespace, launcher],
                                input=probe_input, env=environment, check=False, timeout=65 if service else 330)
    stage("OZERO_POLKIT_PROBE_EXIT=" + str(result.returncode))
    if result.returncode != 0:
        raise RuntimeError("Authentic packaged authentication probe failed")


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


def synthetic_account(user, home, expected_gid):
    # Consult only the exact local fixture row, never any unrelated account data.
    rows = [line.split(":") for line in Path("/etc/passwd").read_text().splitlines()
            if line.split(":", 1)[0] == user]
    if not rows:
        return None
    if len(rows) != 1 or len(rows[0]) != 7 or rows[0][5] != str(home):
        raise RuntimeError("Synthetic account has an unexpected identity")
    account = pwd.getpwnam(user)
    if (account.pw_dir != str(home) or account.pw_uid <= 0 or str(account.pw_uid) != rows[0][2]
            or str(account.pw_gid) != rows[0][3] or account.pw_gid != expected_gid):
        raise RuntimeError("Synthetic account identity did not match the fixture")
    return account


class FixtureAccountCleanupError(RuntimeError):
    """Fixed cleanup stages, not raw account names, argv or command output."""


def report_polkit_grant_access(user):
    category = "UNKNOWN"
    try:
        account = pwd.getpwnam("polkitd")
        if account.pw_uid > 0:
            result = subprocess.run(
                ["/usr/sbin/runuser", "-u", "polkitd", "--", "/usr/libexec/ozero/ozero-auth-verify", user],
                capture_output=True, timeout=5, check=False)
            category = "READABLE" if result.returncode == 0 else "UNREADABLE"
    except (KeyError, OSError, subprocess.TimeoutExpired):
        pass
    stage("OZERO_POLKIT_GRANT_POLKITD_" + category)


def revoke_fixture_authorization(user, home, expected_gid, account):
    current = synthetic_account(user, home, expected_gid)
    if current is None or current.pw_uid != account.pw_uid:
        raise FixtureAccountCleanupError("ACCOUNT_IDENTITY_CHANGED")
    name = "49-ozero-vpn-" + str(account.pw_uid) + ".rules"
    # The maintenance command also removes a legacy record. Never touch one
    # that could predate this fixture's freshly created account.
    if os.path.lexists("/etc/polkit-1/rules.d/" + name):
        raise FixtureAccountCleanupError("LEGACY_GRANT_PRESENT")
    grant = "/var/lib/ozero/authorizations/" + name
    if not os.path.lexists(grant):
        return
    verifier = ["/usr/libexec/ozero/ozero-auth-verify", user]
    try:
        verified = subprocess.run(verifier, timeout=15, check=False, capture_output=True)
        if verified.returncode != 0:
            raise FixtureAccountCleanupError("GRANT_IDENTITY_MISMATCH")
        report_polkit_grant_access(user)
        result = subprocess.run(["/usr/libexec/ozero/ozero-net-helper", "revoke-authorization",
                                 str(account.pw_uid)], timeout=15, check=False, capture_output=True)
        if result.returncode != 0 or os.path.lexists(grant):
            raise FixtureAccountCleanupError("GRANT_REVOCATION_FAILED")
        revoked = subprocess.run(verifier, timeout=15, check=False, capture_output=True)
        if revoked.returncode != 1:
            raise FixtureAccountCleanupError("GRANT_REVOCATION_UNCONFIRMED")
        stage("OZERO_POLKIT_REVOKED_GRANT_REJECTED")
    except subprocess.TimeoutExpired:
        raise FixtureAccountCleanupError("GRANT_REVOCATION_TIMEOUT") from None
    except OSError:
        raise FixtureAccountCleanupError("GRANT_REVOCATION_EXEC_FAILED") from None


def retire_fixture_account(user, home, expected_gid, account):
    deadline = time.monotonic() + 20
    while True:
        examined = synthetic_account(user, home, expected_gid)
        if examined is None or examined.pw_uid != account.pw_uid:
            raise FixtureAccountCleanupError("ACCOUNT_IDENTITY_CHANGED")
        try:
            result = subprocess.run(["userdel", "--remove", user], timeout=15, check=False, capture_output=True)
        except subprocess.TimeoutExpired:
            raise FixtureAccountCleanupError("USERDEL_TIMEOUT") from None
        except OSError:
            raise FixtureAccountCleanupError("USERDEL_EXEC_FAILED") from None
        stage("OZERO_POLKIT_USERDEL_EXIT=" + str(result.returncode))
        remaining = synthetic_account(user, home, expected_gid)
        if result.returncode == 0:
            if remaining is not None:
                raise FixtureAccountCleanupError("USERDEL_ROW_RETAINED")
            return
        # shadow-utils userdel exit 8 means the exact user is still in use.
        # logind termination requests can return before the user manager or
        # its final process has exited. Never force deletion or ignore failure.
        if result.returncode != 8 or remaining is None or remaining.pw_uid != account.pw_uid:
            raise FixtureAccountCleanupError("USERDEL_FAILED")
        if time.monotonic() >= deadline:
            report_busy_account_processes(account.pw_uid)
            raise FixtureAccountCleanupError("USERDEL_BUSY")
        stage("OZERO_POLKIT_USERDEL_BUSY_RETRY")
        time.sleep(.25)


def terminate_fixture_namespace_processes(user, home, expected_gid, account, namespace, namespace_path):
    if (not re.fullmatch(r"ozero-polkit-[0-9a-f]{10}", namespace)
            or user != "ozeroauth" + namespace.removeprefix("ozero-polkit-")
            or namespace_path != "/run/netns/" + namespace):
        raise FixtureAccountCleanupError("NAMESPACE_IDENTITY_CHANGED")
    namespace_stat = os.stat(namespace_path)
    result = run(["ip", "netns", "pids", namespace], capture_output=True, text=True)
    for pid in result.stdout.split():
        if not pid.isdecimal() or int(pid) <= 1:
            raise FixtureAccountCleanupError("NAMESPACE_PID_INVALID")
        try:
            fd = os.pidfd_open(int(pid))
        except ProcessLookupError:
            continue
        try:
            current = synthetic_account(user, home, expected_gid)
            if current is None or current.pw_uid != account.pw_uid:
                raise FixtureAccountCleanupError("ACCOUNT_IDENTITY_CHANGED")
            process_ns = os.stat(f"/proc/{pid}/ns/net")
            _, _, uids = process_identity(int(pid))
            if ((process_ns.st_dev, process_ns.st_ino) == (namespace_stat.st_dev, namespace_stat.st_ino)
                    and uids == (account.pw_uid,) * 4):
                signal.pidfd_send_signal(fd, signal.SIGKILL)
        except (ProcessLookupError, FileNotFoundError):
            pass
        finally:
            os.close(fd)


def cleanup_account(user, service_unit, login_unit, home, expected_gid, namespace=None, namespace_path=None,
                    fixture_uid=None):
    failures = []
    account = synthetic_account(user, home, expected_gid)
    if account is None:
        return
    for name, command in (
        ("UNIT_STOP", ["systemctl", "stop", service_unit, login_unit]),
        ("LOGIN_TERMINATE", ["loginctl", "terminate-user", user]),
    ):
        try:
            # Completed collect units and terminated sessions may be absent.
            result = subprocess.run(command, timeout=15, check=False, capture_output=True)
            stage("OZERO_POLKIT_" + name + "_EXIT=" + str(result.returncode))
        except subprocess.TimeoutExpired:
            failures.append(name + "_TIMEOUT")
        except OSError:
            failures.append(name + "_EXEC_FAILED")
    try:
        revoke_fixture_authorization(user, home, expected_gid, account)
    except FixtureAccountCleanupError as failure:
        failures.append(str(failure))
    if namespace and fixture_uid == account.pw_uid:
        try:
            terminate_fixture_namespace_processes(user, home, expected_gid, account, namespace, namespace_path)
        except (FixtureAccountCleanupError, OSError, subprocess.SubprocessError, RuntimeError):
            failures.append("NAMESPACE_PROCESS_CLEANUP_FAILED")
    try:
        retire_fixture_account(user, home, expected_gid, account)
    except FixtureAccountCleanupError as failure:
        failures.append(str(failure))
    if failures:
        # Each entry is a fixed local stage identifier; all cleanup attempts
        # above were made even if an earlier unit-retirement call failed.
        for failure in failures:
            stage("OZERO_POLKIT_ACCOUNT_CLEANUP_" + failure)
        raise FixtureAccountCleanupError("ACCOUNT_CLEANUP_FAILED")
    stage("OZERO_POLKIT_FIXTURE_ACCOUNT_RETIRED")


def retained_process_category(name):
    # Emit only fixed roles, never arbitrary process names or command lines.
    return {
        "Xvfb": "XVFB", "xdotool": "XDOTOOL", "Ozero": "LAUNCHER", "java": "JAVA",
        Path(AGENT).name[:15]: "AGENT", "pkexec": "PKEXEC", "dbus-daemon": "DBUS",
        "python3": "PYTHON", "systemd": "SYSTEMD", "(sd-pam)": "PAM",
        "sh": "SHELL", "bash": "SHELL", "sleep": "SLEEP", "runuser": "RUNUSER",
    }.get(name, "OTHER")


def report_busy_account_processes(uid):
    try:
        for entry in Path("/proc").iterdir():
            if not entry.name.isdecimal():
                continue
            try:
                name, _, uids = process_identity(int(entry.name))
            except (OSError, ValueError, RuntimeError):
                continue
            if uids and uids[0] == uid:
                stage("OZERO_POLKIT_ACCOUNT_PROCESS_" + retained_process_category(name))
    except OSError:
        stage("OZERO_POLKIT_ACCOUNT_PROCESS_UNAVAILABLE")


def report_retained_process_state(pid):
    category = "UNKNOWN"
    try:
        status = Path(f"/proc/{pid}/status").read_text(encoding="ascii", errors="replace")
        match = re.search(r"^State:[ \t]*(\S+)", status, re.MULTILINE)
        if match:
            category = {"R": "RUNNING", "S": "SLEEPING", "D": "SLEEPING",
                        "Z": "ZOMBIE", "T": "STOPPED", "t": "STOPPED"}.get(match.group(1), "OTHER")
    except OSError:
        pass
    stage("OZERO_POLKIT_RETAINED_STATE_" + category)


def report_retained_process_origin(pid, service_unit, login_unit):
    cgroup = "UNKNOWN"
    try:
        groups = [line.partition(":")[2].partition(":")[2].split("/")
                  for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines() if line.count(":") >= 2]
        if groups:
            cgroup = "OTHER"
            if any(service_unit in components for components in groups):
                cgroup = "SERVICE"
            elif any(login_unit in components for components in groups):
                cgroup = "LOGIN"
    except OSError:
        pass
    stage("OZERO_POLKIT_RETAINED_CGROUP_" + cgroup)
    parent = "UNKNOWN"
    try:
        _, ppid, _ = process_identity(int(pid))
        name, _, _ = process_identity(ppid)
        parent = retained_process_category(name)
    except (OSError, ValueError, RuntimeError):
        pass
    stage("OZERO_POLKIT_RETAINED_PARENT_" + parent)


def report_retained_executable_and_uid(pid):
    executable = "UNKNOWN"
    try:
        name = Path(os.readlink(f"/proc/{pid}/exe")).name
        executable = {
            "systemd": "SYSTEMD", "dbus-daemon": "DBUS", "dbus-broker": "DBUS_BROKER",
            "polkitd": "POLKITD", "ozero-net-helper": "HELPER", "sing-box": "SING_BOX",
            "Xvfb": "XVFB", "java": "JAVA", "python3": "PYTHON",
        }.get(name, "OTHER")
    except OSError:
        pass
    stage("OZERO_POLKIT_RETAINED_EXE_" + executable)
    uid = "UNKNOWN"
    try:
        _, _, uids = process_identity(int(pid))
        if uids:
            uid = "ROOT" if uids[0] == 0 else "NONROOT"
    except (OSError, ValueError, RuntimeError):
        pass
    stage("OZERO_POLKIT_RETAINED_UID_" + uid)


def retained_user_parent(ppid, uids):
    try:
        if ppid == 1:
            return "PID1"
        if ppid > 1:
            name, _, parent_uids = process_identity(ppid)
            return "USER_SYSTEMD" if name == "systemd" and uids and parent_uids and uids[0] == parent_uids[0] else "OTHER"
    except (OSError, ValueError, RuntimeError):
        pass
    return "UNKNOWN"


def report_retained_user_context(pid):
    cgroup, executable = "UNKNOWN", "UNKNOWN"
    try:
        _, ppid, uids = process_identity(int(pid))
    except (OSError, ValueError, RuntimeError):
        ppid, uids = 0, ()
    parent = retained_user_parent(ppid, uids)
    try:
        if uids:
            groups = [line.partition(":")[2].partition(":")[2].split("/")
                      for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines() if line.count(":") >= 2]
            if groups:
                cgroup = "USER_MANAGER" if any(f"user@{uids[0]}.service" in parts for parts in groups) else "OTHER"
    except (OSError, ValueError, RuntimeError):
        pass
    try:
        executable = {
            "dconf-service": "DCONF", "at-spi-bus-launcher": "AT_SPI_BUS",
            "at-spi2-registryd": "AT_SPI_REGISTRY", "gnome-keyring-daemon": "KEYRING",
            "gvfsd": "GVFS", "gvfsd-fuse": "GVFS_FUSE", "xdg-desktop-portal": "PORTAL",
            "pipewire": "PIPEWIRE", "wireplumber": "WIREPLUMBER", "dbus-daemon": "DBUS",
            "dbus-broker": "DBUS_BROKER", "systemd": "SYSTEMD",
        }.get(Path(os.readlink(f"/proc/{pid}/exe")).name, "OTHER")
    except OSError:
        pass
    stage("OZERO_POLKIT_RETAINED_USER_CGROUP_" + cgroup)
    stage("OZERO_POLKIT_RETAINED_USER_PARENT_" + parent)
    stage("OZERO_POLKIT_RETAINED_USER_EXE_" + executable)


def retained_resource_unit(groups):
    if not groups:
        return "UNKNOWN"
    for parts in groups:
        scope = "USER" if "user.slice" in parts else "SYSTEM" if "system.slice" in parts else None
        kind = next(("SERVICE" if part.endswith(".service") else "SCOPE"
                     for part in reversed(parts) if part.endswith((".service", ".scope"))), None)
        if scope and kind:
            return scope + "_" + kind
    return "OTHER"


def report_retained_resource_location(pid):
    location, unit = "UNKNOWN", "UNKNOWN"
    try:
        path = os.readlink(f"/proc/{pid}/exe")
        if path.startswith(("/usr/bin/", "/usr/sbin/", "/bin/", "/sbin/")):
            location = "SYSTEM_BIN"
        elif path.startswith(("/usr/lib/", "/usr/libexec/", "/lib/")):
            location = "SYSTEM_LIB"
        else:
            location = "OTHER"
    except OSError:
        pass
    try:
        groups = [line.partition(":")[2].partition(":")[2].split("/")
                  for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines() if line.count(":") >= 2]
        unit = retained_resource_unit(groups)
    except OSError:
        pass
    stage("OZERO_POLKIT_RETAINED_LOCATION_" + location)
    stage("OZERO_POLKIT_RETAINED_UNIT_" + unit)


def retained_fixture_slice(groups, fixture_uid):
    if not groups:
        return "UNKNOWN"
    target = ("user.slice", f"user-{fixture_uid}.slice")
    return "MATCH" if any(target in zip(parts, parts[1:]) for parts in groups) else "OTHER"


def report_retained_fixture_identity(pid, fixture_uid):
    uid_result, slice_result = "UNKNOWN", "UNKNOWN"
    if fixture_uid is not None:
        try:
            _, _, uids = process_identity(int(pid))
            if uids:
                uid_result = "MATCH" if uids[0] == fixture_uid else "OTHER"
        except (OSError, ValueError, RuntimeError):
            pass
        try:
            groups = [line.partition(":")[2].partition(":")[2].split("/")
                      for line in Path(f"/proc/{pid}/cgroup").read_text().splitlines() if line.count(":") >= 2]
            slice_result = retained_fixture_slice(groups, fixture_uid)
        except OSError:
            pass
    stage("OZERO_POLKIT_RETAINED_FIXTURE_UID_" + uid_result)
    stage("OZERO_POLKIT_RETAINED_FIXTURE_SLICE_" + slice_result)


def report_retained_processes(pids, service_unit, login_unit, fixture_uid):
    # No command lines, arbitrary process names, user names or PIDs in CI.
    for pid in pids.split():
        if not pid.isdecimal():
            continue
        try:
            name = Path(f"/proc/{pid}/comm").read_bytes().rstrip(b"\n").decode("ascii", "replace")
        except OSError:
            continue
        stage("OZERO_POLKIT_RETAINED_" + retained_process_category(name))
        report_retained_process_state(pid)
        report_retained_process_origin(pid, service_unit, login_unit)
        report_retained_executable_and_uid(pid)
        report_retained_user_context(pid)
        report_retained_resource_location(pid)
        report_retained_fixture_identity(pid, fixture_uid)


def retire_fixture_namespace(namespace, namespace_path, state, service_unit, login_unit, fixture_uid):
    # Even ip-netns-add can fail after creating the new path.
    if Path(namespace_path).exists():
        try:
            result = run(["ip", "netns", "pids", namespace], capture_output=True, text=True)
            if result.stdout.strip():
                report_retained_processes(result.stdout, service_unit, login_unit, fixture_uid)
                raise RuntimeError("Owned fixture namespace retained processes after account retirement")
        finally:
            run(["ip", "netns", "del", namespace])
    if state.exists() and any(entry.name not in {"lock", "broker-admission.lock"} for entry in state.iterdir()):
        raise RuntimeError("Authentic Polkit VPN fixture left helper journal state")
    stage("OZERO_POLKIT_PRIVATE_NAMESPACE_RETIRED")


def run_fixture_login(user, namespace, namespace_path, target_sysfs, root, vt, script, menu, launcher,
                      login_unit, service_unit):
    password = secrets.token_urlsafe(24)
    run(["chpasswd"], input=f"{user}:{password}\n", text=True, timeout=45,
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    print("OZERO_POLKIT_FIXTURE_PASSWORD_SET", flush=True)
    command = ["systemd-run", "--quiet", "--collect", "--wait", "--pipe", "--uid", user,
               "--property=NetworkNamespacePath=" + namespace_path,
               bind_private_net_sysfs(target_sysfs)]
    login_log = root / "session.log"
    with os.fdopen(os.open(login_log, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), "wb") as output, subprocess.Popen(
        [*command, "--unit", login_unit, "--property=PAMName=login",
         "--setenv=XDG_SESSION_TYPE=x11", "--setenv=XDG_SESSION_CLASS=user",
         "--setenv=XDG_SEAT=seat0", f"--setenv=XDG_VTNR={vt}",
         "--setenv=OZERO_POLKIT_EXPECT_BACKEND=" + expected_backend(),
         sys.executable, "-I", "-B", str(script), "--worker", "session",
         namespace, launcher, str(menu)],
        stdin=subprocess.PIPE, stdout=output, stderr=subprocess.STDOUT,
    ) as login:
        try:
            deadline = time.monotonic() + 20
            while READY not in log_markers(login_log):
                if login.poll() is not None or time.monotonic() >= deadline:
                    raise RuntimeError("The synthetic actual login did not become active")
                time.sleep(.1)
            print(READY, flush=True)
            # Same UID and an active real PAM login, but separate service
            # cgroup and no XDG_SESSION_ID, matching the reported context.
            service = subprocess.run(
                [*command, "--unit", service_unit,
                 sys.executable, "-I", "-B", str(script), "--worker", "service",
                 namespace, launcher, str(menu)],
                stdin=subprocess.DEVNULL, check=False, timeout=100, capture_output=True, text=True,
            )
            for marker in fixed_markers(service.stdout):
                stage(marker)
            observed = SERVICE_MARKERS.intersection(service.stdout.splitlines())
            if service.returncode != 0 or len(observed) != 1:
                raise RuntimeError("Service context authorization outcome was not observed")
            # Only the active login receives the synthetic credential,
            # through systemd-run --pipe. Never create a password file.
            login.stdin.write(b"go\n" + password.encode("ascii") + b"\n")
            login.stdin.close()
            del password
            result = login.wait(timeout=450)
            mode_ready = LEGACY_READY if expected_backend() == "LOCAL" else REMEMBERED_READY
            if result != 0 or not {MENU_READY, AUTH_CANCELLED, AUTH_READY, LIFECYCLE_READY, mode_ready} <= set(log_markers(login_log)):
                raise RuntimeError("Missing actual seat/menu/authentication/VPN acceptance evidence")
        finally:
            try:
                retire_login(login, login_unit)
            finally:
                relay_markers(login_log)


def cleanup_installed_fixture(user, service_unit, login_unit, home, expected_gid, target_sysfs,
                              namespace, namespace_path, state, fixture_uid):
    try:
        cleanup_account(user, service_unit, login_unit, home, expected_gid, namespace, namespace_path, fixture_uid)
    finally:
        try:
            # Retire only our temporary mount, after the units with
            # the private bind views have been retired.
            if target_sysfs.is_mount():
                run(["/usr/bin/umount", str(target_sysfs)])
                stage("OZERO_POLKIT_TARGET_SYSFS_RETIRED")
        finally:
            retire_fixture_namespace(namespace, namespace_path, state, service_unit, login_unit, fixture_uid)


def prepare_installed_fixture(launcher, menu_script):
    if os.geteuid() != 0 or os.environ.get("GITHUB_ACTIONS") != "true" or Path("/proc/1/comm").read_text().strip() != "systemd":
        raise RuntimeError("This fixture may only run on a disposable GitHub systemd runner")
    launcher = str(Path(launcher).resolve(strict=True))
    menu_script = Path(menu_script).resolve(strict=True)
    if not launcher.endswith("/bin/Ozero") or not os.access(launcher, os.X_OK):
        raise RuntimeError("Expected the installed Ozero package launcher")
    if not menu_script.is_file():
        raise RuntimeError("Expected the existing installed desktop menu smoke")
    state = Path("/run/ozero-vpn")
    if state.exists() and any(entry.name not in {"lock", "broker-admission.lock"} for entry in state.iterdir()):
        raise RuntimeError("Refusing authentication smoke while VPN state exists")
    seat = fields(["loginctl", "show-seat", "seat0", "-p", "ActiveSession", "-p", "CanTTY"])
    if seat.get("ActiveSession"):
        raise RuntimeError("Refusing to take over an existing active seat login")
    vt = seat_vt(seat)
    stage("OZERO_POLKIT_FIXTURE_REAL_SEAT_AVAILABLE")
    default_gid = grp.getgrnam("nogroup").gr_gid
    expected_gid = fixture_primary_gid(inspect_tun_device(), default_gid, fixture_runner_gid())
    stage("OZERO_POLKIT_FIXTURE_TUN_PRIMARY_GROUP_MATCH" if expected_gid != default_gid
          else "OZERO_POLKIT_FIXTURE_DEFAULT_PRIMARY_GROUP")
    return launcher, menu_script, state, vt, expected_gid


def installed_fixture(launcher, menu_script):
    expected_backend()
    launcher, menu_script, state, vt, expected_gid = prepare_installed_fixture(launcher, menu_script)
    suffix = secrets.token_hex(5)
    namespace = NETNS_PREFIX + suffix
    namespace_path = "/run/netns/" + namespace
    if Path(namespace_path).exists():
        raise RuntimeError("Refusing to reuse a network namespace")
    user = "ozeroauth" + suffix
    login_unit = "ozero-auth-login-" + suffix + ".service"
    service_unit = "ozero-auth-service-" + suffix + ".service"
    with tempfile.TemporaryDirectory(prefix="ozero-polkit-ci-") as directory:
        root = Path(directory)
        root.chmod(0o755)
        script = root / "smoke.py"
        shutil.copyfile(__file__, script)
        script.chmod(0o644)
        menu = root / "menu.sh"
        shutil.copyfile(menu_script, menu)
        menu.chmod(0o644)
        home = root / "home"
        home.mkdir(mode=0o700)
        target_sysfs = root / "net-sysfs"
        target_sysfs.mkdir(mode=0o755)
        if synthetic_account(user, home, expected_gid) is not None:
            raise RuntimeError("Unexpected preexisting synthetic account name")
        fixture_uid = None
        try:
            run(["ip", "netns", "add", namespace])
            run(["ip", "-n", namespace, "link", "set", "lo", "up"])
            stage("OZERO_POLKIT_PRIVATE_NAMESPACE_READY")
            prepare_private_net_sysfs(namespace, target_sysfs)
            # Avoid copying /etc/skel, login database initialization and
            # creating a new group; none are needed for this one login.
            run(["useradd", "--no-log-init", "--no-create-home", "--no-user-group",
                 "--home-dir", str(home), "--gid", str(expected_gid),
                 "--shell", "/bin/sh", "--groups", "sudo", user],
                timeout=60, stdin=subprocess.DEVNULL)
            account = synthetic_account(user, home, expected_gid)
            if account is None:
                raise RuntimeError("Account creation did not create the exact synthetic row")
            fixture_uid = account.pw_uid
            os.chown(home, account.pw_uid, account.pw_gid)
            print("OZERO_POLKIT_FIXTURE_ACCOUNT_READY", flush=True)
            run_fixture_login(user, namespace, namespace_path, target_sysfs, root, vt, script, menu, launcher,
                              login_unit, service_unit)
        finally:
            cleanup_installed_fixture(user, service_unit, login_unit, home, expected_gid, target_sysfs,
                                      namespace, namespace_path, state, fixture_uid)


def main(args):
    if len(args) == 2 and args[0] == "--verify-session-pid":
        require_active_session(int(args[1]))
    elif len(args) == 5 and args[0] == "--worker" and args[1] in {"service", "session"}:
        worker(args[1] == "service", args[2], args[3], args[4])
    elif len(args) == 4 and args[0] == "--probe" and args[1] in {"service", "session"}:
        probe(args[1] == "service", args[2], args[3])
    elif len(args) == 2:
        installed_fixture(*args)
    else:
        raise SystemExit(2)


if __name__ == "__main__":
    # Preserve a small fixed failure category, not the potentially sensitive
    # text/output/argv of an arbitrary subprocess exception.
    try:
        main(sys.argv[1:])
    except Exception as failure:
        stage("OZERO_POLKIT_FIXTURE_FAILED")
        if isinstance(failure, subprocess.TimeoutExpired):
            stage("OZERO_POLKIT_FIXTURE_TIMEOUT")
        elif isinstance(failure, subprocess.CalledProcessError):
            stage("OZERO_POLKIT_SUBPROCESS_EXIT=" + str(failure.returncode))
        elif isinstance(failure, FixtureAccountCleanupError):
            stage("OZERO_POLKIT_ERROR_ACCOUNT_CLEANUP_FAILED")
        elif isinstance(failure, RuntimeError):
            known_failures = {
                "Synthetic PAM session is not an actual active local seat": "SEAT_MISMATCH",
                "The worker PID does not belong to its claimed local session": "PID_SESSION_MISMATCH",
                "Refusing to take over an existing active seat login": "SEAT_OCCUPIED",
                "Runner does not have an actual usable seat0": "SEAT_UNAVAILABLE",
                "The synthetic actual login did not become active": "SESSION_START_FAILED",
                "Private X server readiness timed out": "DISPLAY_READY_TIMEOUT",
                "Private X server did not announce a display": "DISPLAY_NOT_ANNOUNCED",
                "Private X server authority was empty": "DISPLAY_AUTHORITY_EMPTY",
                "Private X server client failed": "DISPLAY_CLIENT_FAILED",
                "Private X server accepted a client without authority": "DISPLAY_UNPROTECTED",
                "Private X server connection failed": "DISPLAY_CONNECT_FAILED",
                "Private X server exited during probe": "DISPLAY_EXITED",
                "Invalid synthetic credential pipe": "FIXTURE_INPUT_FAILED",
                "Fixture UID exceeds the Polkit range": "UID_OUT_OF_RANGE",
                "Agent GTK initialization failed": "GTK_INIT_FAILED",
                "Authentic packaged authentication probe failed": "PROBE_FAILED",
                "Authentication exited before a prompt": "PROMPT_NOT_OPENED",
                "The actual authentication prompt did not become visible": "PROMPT_TIMEOUT",
                "The exact authentication window did not receive focus": "PROMPT_FOCUS_FAILED",
                "Cancelled challenge unexpectedly authorized the helper": "CANCEL_FAILED",
                "Authorized helper did not become ready": "BROKER_READY_TIMEOUT",
                "Authorized helper exited before readiness": "BROKER_EXIT_BEFORE_READY",
                "The real helper did not confirm the exact synthetic caller identity": "BROKER_IDENTITY_FAILED",
                "The visible authentication window is not the app's exact child": "WINDOW_OWNER_MISMATCH",
                "The real app authentication attempt was rejected": "LIFECYCLE_PASSWORD_REJECTED",
                "The installed VPN did not establish and clean up through actual Polkit": "LIFECYCLE_EVIDENCE_MISSING",
                "Ordinary menu launch did not paint inside the active local session": "MENU_LAUNCH_FAILED",
                "Ordinary menu launcher remained alive": "MENU_RETIREMENT_FAILED",
                "Missing actual seat/menu/authentication/VPN acceptance evidence": "ACCEPTANCE_INCOMPLETE",
                "Missing expected Polkit backend": "EXPECTED_BACKEND_MISSING",
                "Unexpected active Polkit backend": "BACKEND_MISMATCH",
                "Interactive authorization unexpectedly retained a persistent grant": "LEGACY_GRANT_RETAINED",
                "Owned fixture namespace retained processes after account retirement": "NAMESPACE_PROCESSES_RETAINED",
                "Authentic Polkit VPN fixture left helper journal state": "HELPER_JOURNAL_RETAINED",
                "The fixture process is not in its owned network namespace": "NAMESPACE_IDENTITY_MISMATCH",
                "The fixture refuses non-loopback network interfaces": "UNEXPECTED_NETWORK_INTERFACE",
                "The fixture cannot inspect its network sysfs view": "SYSFS_INSPECTION_FAILED",
                "The fixture network sysfs differs from netlink": "SYSFS_NETLINK_MISMATCH",
            }
            category = lifecycle_failure_category(str(failure)) or known_failures.get(str(failure), "OTHER")
            stage("OZERO_POLKIT_ERROR_" + category)
        raise SystemExit(1) from None
