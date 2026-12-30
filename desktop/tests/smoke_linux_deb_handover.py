#!/usr/bin/python3
"""Installed DEB handover in private PID, mount and network namespaces.

The competitor is a local sing-box TUN fixture. Its desktop URI handler and
process name model Karing's integration boundary; no Karing client is installed.
"""
import argparse
from collections import Counter
from contextlib import ExitStack, contextmanager
import json
import os
from pathlib import Path
import pwd
import re
import runpy
import select
import shutil
import signal
import socket
import subprocess
import sys
import time
from types import SimpleNamespace
import zipfile

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
lab = policy.lab
require = lab.require
ROOT = Path("/run/ozero-handover")
RUN = ("/usr/bin/python3", "-I", "-B")
LAUNCHER = "/opt/ozero/bin/Ozero"
STAGES = ("competitor-active", "handover", "traffic-dns-split", "stop-restore",
          "rollback", "takeover", "final-cleanup")
PHASES = ("isolation", "scripts", "topology", "bundle", "handler", "resolver-setup",
          "addresses", "peer", "supervisor", "resolver", "competitor-start", "competitor-preflight",
          "application", "cleanup", "teardown")
ERROR_CODES = ("os", "process", "archive", "missing", "invalid", "runtime", "unexpected")
APP_ERRORS = ("guard", "runtime", "bundle", "baseline", "start", "traffic", "restore", "rollback", "takeover",
              "traffic-routes", "traffic-ipv6", "traffic-dns", "traffic-proxy", "traffic-split", "traffic-policy",
              "takeover-start", "takeover-traffic", "takeover-dispatch", "takeover-owner", "takeover-monitor",
              "takeover-stop", "takeover-stopped", "takeover-confirm", "takeover-restore",
              "final-dispatch", "final-owner", "final-uplink", "final-ipv6", "final-policy", "scenario-cleanup")
APP_DETAILS = ("start-dispatch-failed", "start-disconnect-timeout", "start-route-unverified",
               "start-cleanup-unconfirmed", "start-engine-failed", "start-before-engine",
               "start-engine-exception", "start-handover-exception")
HELPER_CODES = ("ROUTE_CONFLICT", "ROUTING_POLICY_UNVERIFIED", "RESOLVER_ACCESS_DENIED", "RESOLVER_UNAVAILABLE",
                "TUN_UNAVAILABLE", "TOOL_UNSUPPORTED", "WORKER_START_FAILED", "STATE_UNAVAILABLE",
                "SYSTEM_DIRECTORY_UNAVAILABLE", "SYSTEM_COMPONENT_UNTRUSTED", "SYSTEM_COMPONENT_UNAVAILABLE",
                "ROUTES_UNAVAILABLE", "ROUTE_TABLE_IN_USE", "DNS_REDIRECT_FAILED", "HELPER_FAILED",
                "START_CANCELLED", "DEPENDENCY_MISSING", "DNS_SETUP_FAILED", "ENGINE_START_FAILED",
                "DNS_REVERSE_MAPPING_INVALID")
CLEANUP_CODES = ("fixture-idle", "dns-journal", "dns-state", "tun", "foreign-tun", "reserved-policy",
                 "policy-baseline", "routes-v4", "routes-v6", "routes-v4-missing", "routes-v4-extra",
                 "routes-v6-missing", "routes-v6-extra", "leases", "resolver-alive", "resolver-forwarded",
                 "teardown-disconnect", "teardown-resolver", "teardown-handler",
                 "teardown-supervisor", "teardown-peer")


def report_diagnostics(output):
    # Forward only known identifiers across both process boundaries.
    allowed = {
        "OZERO_HANDOVER_ERROR": (PHASES, ERROR_CODES),
        "OZERO_HANDOVER_APP_ERROR": (APP_ERRORS,),
        "OZERO_HANDOVER_DETAIL": (APP_DETAILS,),
        "OZERO_HANDOVER_CODE": (HELPER_CODES,),
        "OZERO_HANDOVER_CLEANUP": (CLEANUP_CODES,),
    }
    for line in output.splitlines():
        fields = line.split()
        if not fields or fields[0] not in allowed:
            continue
        categories = allowed[fields[0]]
        if len(fields) == len(categories) + 1 and all(
            field in category for field, category in zip(fields[1:], categories)
        ):
            print(" ".join(fields), flush=True)


def report_stages(output):
    observed = [line.removeprefix("OZERO_HANDOVER_STAGE ") for line in output.splitlines()
                if line.startswith("OZERO_HANDOVER_STAGE ")]
    require(observed == list(STAGES[:len(observed)]), "Invalid private lab stage sequence")
    for stage in observed:
        print("OZERO_HANDOVER_STAGE " + stage, flush=True)
    return observed


@contextmanager
def phase(name):
    # Only fixed identifiers leave the private process. Exceptions may contain paths or IPs.
    require(name in PHASES, "Unknown phase")
    try:
        yield
    except Exception as error:
        if isinstance(error, subprocess.SubprocessError):
            code = "process"
        elif isinstance(error, zipfile.BadZipFile):
            code = "archive"
        elif isinstance(error, FileNotFoundError) or isinstance(error, KeyError):
            code = "missing"
        elif isinstance(error, OSError):
            code = "os"
        elif isinstance(error, (ValueError, TypeError)):
            code = "invalid"
        elif isinstance(error, RuntimeError):
            code = "runtime"
        else:
            code = "unexpected"
        print(f"OZERO_HANDOVER_ERROR {name} {code}", flush=True)
        raise


def extract_fixture():
    jars = Path("/opt/ozero/lib/app").glob("*.jar")
    matches = []
    resource = "native/singbox/linux-x86_64/sing-box"
    for jar in jars:
        with zipfile.ZipFile(jar) as archive:
            if resource in archive.namelist():
                matches.append(jar)
    require(len(matches) == 1, "Bundled sing-box resource is unavailable or ambiguous")
    executable = ROOT / "runtime/karingService"
    executable.parent.mkdir()
    with zipfile.ZipFile(matches[0]) as archive, archive.open(resource) as source, executable.open("wb") as target:
        shutil.copyfileobj(source, target)
        with archive.open("native/singbox/linux-x86_64/libcronet.so") as library, \
                (executable.parent / "libcronet.so").open("wb") as output:
            shutil.copyfileobj(library, output)
    executable.chmod(0o755)
    return executable


def install_handler():
    data = ROOT / "data/applications"
    config = ROOT / "config"
    handler = ROOT / "runtime/karing"
    for directory in (data, config, handler.parent, ROOT / "home", ROOT / "session"):
        directory.mkdir(parents=True, exist_ok=True)
    for directory in (data.parent, data, config, handler.parent):
        directory.chmod(0o755)
    (data / "karing.desktop").write_text(
        f"[Desktop Entry]\nType=Application\nName=Karing lab fixture\nExec={handler} %u\n"
        "NoDisplay=true\nMimeType=x-scheme-handler/karing;\n", encoding="ascii")
    (config / "mimeapps.list").write_text(
        "[Default Applications]\nx-scheme-handler/karing=karing.desktop;\n", encoding="ascii")
    (data / "karing.desktop").chmod(0o644)
    (config / "mimeapps.list").chmod(0o644)
    subprocess.run(["/usr/bin/cc", "-std=c11", "-Wall", "-Wextra", "-Werror", "-O2",
                    str(Path(__file__).with_name("smoke_linux_handover_karing.c")), "-o", str(handler)],
                   check=True, timeout=30, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    handler.chmod(0o755)
    return handler


@contextmanager
def fixture_stack():
    with ExitStack() as stack:
        try:
            yield stack
        finally:
            with phase("teardown"):
                stack.close()


def close_process(process):
    try:
        if process.poll() is None:
            try:
                process.terminate()
            except ProcessLookupError:
                pass
            try:
                process.wait(timeout=20)
            except subprocess.TimeoutExpired:
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
                process.wait(timeout=10)
                raise
    finally:
        process.stdout.close()


def start(stack, arguments, name):
    process = subprocess.Popen(arguments, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                               stderr=subprocess.DEVNULL, text=True)
    stack.callback(cleanup_check, "teardown-" + name, lambda: close_process(process))
    require(select.select([process.stdout], [], [], 15)[0] and process.stdout.readline() == "ready\n",
            "Local fixture did not become ready")
    return process


def control(command):
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(20)
        client.connect(str(ROOT / "control.sock"))
        client.sendall(command.encode("ascii") + b"\n")
        with client.makefile("rb") as response:
            require(response.readline(32) == b"ok\n", "Fixture control failed")


def wait_fixture_idle():
    # URI delivery is asynchronous. Wait for the fixture's own disconnect to finish.
    deadline = time.monotonic() + 10
    while True:
        try:
            control("idle")
            return
        except RuntimeError:
            if time.monotonic() >= deadline:
                raise
            time.sleep(0.1)


def cleanup_check(code, check):
    require(code in CLEANUP_CODES, "Unknown cleanup check")
    try:
        check()
    except Exception:
        print("OZERO_HANDOVER_CLEANUP " + code, flush=True)
        raise


def route_snapshot(routes):
    # Netlink dump ordering is not stable. Preserve duplicate entries and all fields.
    require(isinstance(routes, list) and all(isinstance(route, dict) for route in routes),
            "Invalid route snapshot")
    return Counter(json.dumps(route, sort_keys=True, separators=(",", ":")) for route in routes)


def require_routes_restored(family, baseline, current):
    require(family in ("v4", "v6"), "Unknown route family")
    before, after = route_snapshot(baseline), route_snapshot(current)
    missing, extra = before - after, after - before
    if missing:
        print("OZERO_HANDOVER_CLEANUP routes-" + family + "-missing", flush=True)
    if extra:
        print("OZERO_HANDOVER_CLEANUP routes-" + family + "-extra", flush=True)
    require(not missing and not extra, "Routes were not restored")


def configure_handover_network(client, peer, uid, gid):
    with phase("resolver-setup"):
        policy.LAB.mkdir()
        namespace = lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net")
        (policy.LAB / "client-netns").write_text(namespace)
        calls, state = policy.install_private_resolver()
    for path in (ROOT / "home", ROOT / "session"):
        os.chown(path, uid, gid)
        path.chmod(0o700)
    with phase("addresses"):
        for address in ("203.0.113.7", "203.0.113.8"):
            lab.deb.run_ip(peer, "address", "add", address + "/32", "dev", "lo")
        # A normal underlay default leaves tunnel policy routing in control.
        lab.deb.run_ip(client, "route", "add", "default", "via", "192.0.2.2", "dev", "lab0")
        for namespace, device, address in ((client, "lab0", "2001:db8:1::1/64"),
                                           (peer, "lab1", "2001:db8:1::2/64"),
                                           (peer, "lo", "2001:db8:2::7/128")):
            lab.deb.run_ip(namespace, "-6", "address", "add", address, "dev", device, "nodad")
        lab.deb.run_ip(client, "-6", "route", "add", "default", "via", "2001:db8:1::2", "dev", "lab0")
        # Distinguish the fixture's tunnel egress from Ozero's direct split traffic.
        lab.deb.run_ip(client, "address", "add", "192.0.2.10/32", "dev", "lab0")
        lab.deb.run_ip(peer, "route", "add", "192.0.2.10/32", "dev", "lab1")
    return calls, state


def start_handover_fixture(stack, client, peer, uid, gid, executable, handler):
    script = str(Path(__file__).with_name("smoke_linux_handover_fixture.py").resolve())
    with phase("peer"):
        start(stack, [*lab.netns(peer), *RUN, script, "peer", str(uid)], "peer")
    with phase("supervisor"):
        start(stack, [*lab.netns(client), *RUN, script, "supervisor", str(executable)], "supervisor")
        ui = start(stack, [*lab.netns(client), "/usr/bin/setpriv", "--reuid", str(uid),
                           "--regid", str(gid), "--clear-groups", str(handler)], "handler")
        require(Path(f"/proc/{ui.pid}/exe").resolve() == handler.resolve(), "Unexpected fixture executable")
        require(Path(f"/proc/{ui.pid}").stat().st_uid == uid, "Unexpected fixture owner")
    with phase("resolver"):
        return start(stack, [*lab.netns(client), *RUN, script, "resolver", str(uid)], "resolver")


def start_competitor(stack, client, uid):
    with phase("competitor-start"):
        control("connect")
    stack.callback(cleanup_check, "teardown-disconnect", lambda: control("disconnect"))
    with phase("competitor-preflight"):
        verified = lab.command(
            *lab.netns(client), *RUN, "-c",
            'import json,runpy,sys; print(json.dumps(runpy.run_path(sys.argv[1])'
            '["karing_preflight_route"](int(sys.argv[2]))))',
            lab.deb.HELPER, str(uid),
        )
        link = json.loads(lab.deb.run_ip(client, "-j", "link", "show", "dev", "foreign0"))[0]
        require(json.loads(verified) == {"interface": "foreign0", "interfaceIndex": link["ifindex"],
                                         "owner": "karing"},
                "Fixture is not the verified tunnel owner")


def signal_handover_application(process, signum):
    try:
        os.killpg(process.pid, signum)
    except ProcessLookupError:
        pass


def run_handover_application(client, user):
    environment = {
        "PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8",
        "HOME": str(ROOT / "home"), "XDG_DATA_HOME": str(ROOT / "data"),
        "XDG_CONFIG_HOME": str(ROOT / "config"), "XDG_RUNTIME_DIR": str(ROOT / "session"),
        "OZERO_INSTALLED_POLICY_LAB": "1",
    }
    with phase("application"):
        process = subprocess.Popen(
            [*lab.netns(client), "/usr/sbin/runuser", "-u", user, "--",
             "/usr/bin/env", "-i", *[f"{key}={value}" for key, value in environment.items()],
             "/usr/bin/xvfb-run", "-a", LAUNCHER, "--linux-installed-vpn-handover-smoke"],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, start_new_session=True,
        )
        timed_out = False
        try:
            output, _ = process.communicate(timeout=360)
        except subprocess.TimeoutExpired:
            timed_out = True
            signal_handover_application(process, signal.SIGTERM)
            try:
                output, _ = process.communicate(timeout=70)
            except subprocess.TimeoutExpired:
                signal_handover_application(process, signal.SIGKILL)
                output, _ = process.communicate(timeout=10)
    return process, output, timed_out


def verify_handover_cleanup(client, user, calls, state, baseline, routes, resolver):
    failures = []

    def record_cleanup(code, check):
        try:
            cleanup_check(code, check)
        except Exception:
            failures.append(code)

    def check_journal():
        expected = [["dns", policy.TUN, policy.DNS], ["domain", policy.TUN, "~."],
                    ["default-route", policy.TUN, "yes"], ["revert", policy.TUN]]
        operations = [op for op in lab.deb.read_dns_calls(calls) if len(op) >= 2 and op[1] == policy.TUN]
        require(operations == expected * 2, "DNS journal did not match")

    def check_routes(family, baseline_routes):
        current = json.loads(lab.deb.run_ip(client, "-j", family, "route", "show", "table", "all"))
        require_routes_restored("v4" if family == "-4" else "v6", baseline_routes, current)

    def check_restored_dns():
        answer = lab.command(
            *lab.netns(client), "/usr/sbin/runuser", "-u", user, "--", *RUN, "-c",
            'import socket; print(socket.getaddrinfo("restore.ozero.test", 0, '
            'socket.AF_INET, socket.SOCK_STREAM)[0][4][0])',
        )
        require(answer == "192.0.2.2", "System DNS did not recover")

    record_cleanup("fixture-idle", wait_fixture_idle)
    record_cleanup("dns-journal", check_journal)
    record_cleanup("dns-state", lambda: require(not state.exists(), "DNS state survived"))
    record_cleanup("tun", lambda: lab.deb.assert_interface_absent(client, policy.TUN))
    record_cleanup("foreign-tun", lambda: lab.deb.assert_interface_absent(client, "foreign0"))
    record_cleanup("reserved-policy", lambda: lab.deb.assert_network_state(client, clean=True))
    record_cleanup("policy-baseline", lambda: require(
        lab.deb.network_policy_state(client) == baseline, "Routing policy was not restored"))
    for family, baseline_routes in routes.items():
        record_cleanup("routes-v4" if family == "-4" else "routes-v6",
                       lambda: check_routes(family, baseline_routes))
    record_cleanup("leases", lambda: require(not list(lab.deb.STATE_DIRECTORY.glob("*.json")),
                                            "A helper lease survived"))
    record_cleanup("resolver-alive", lambda: require(resolver.poll() is None, "Resolver stopped"))
    record_cleanup("resolver-forwarded", check_restored_dns)
    require(not failures, "Cleanup verification failed")


def exercise(uid):
    user = pwd.getpwuid(uid)
    with phase("topology"):
        client, peer = lab.create_pair()
        ROOT.mkdir(mode=0o755)
        ROOT.chmod(0o755)
    with phase("bundle"):
        executable = extract_fixture()
    with phase("handler"):
        handler = install_handler()
    calls, state = configure_handover_network(client, peer, uid, user.pw_gid)
    with fixture_stack() as stack:
        resolver = start_handover_fixture(stack, client, peer, uid, user.pw_gid, executable, handler)
        policy.wait_ipv6_ready(client)
        policy.wait_ipv6_ready(peer)
        baseline = lab.deb.network_policy_state(client)
        routes = {
            family: json.loads(lab.deb.run_ip(client, "-j", family, "route", "show", "table", "all"))
            for family in ("-4", "-6")
        }
        start_competitor(stack, client, uid)
        process, output, timed_out = run_handover_application(client, user.pw_name)
        lines = output.splitlines()
        report_diagnostics(output)
        if timed_out or (process.returncode != 0 and not any(line.startswith("OZERO_HANDOVER_APP_ERROR ") for line in lines)):
            print("OZERO_HANDOVER_ERROR application process", flush=True)
        observed = report_stages(output)
        with phase("cleanup"):
            verify_handover_cleanup(client, user.pw_name, calls, state, baseline, routes, resolver)
        with phase("application"):
            require(not timed_out and process.returncode == 0 and observed == list(STAGES[:-1]),
                    "Installed handover smoke failed")
    print("OZERO_HANDOVER_STAGE final-cleanup", flush=True)


def stage_handover_scripts(destination):
    destination.mkdir()
    for name in ("smoke_linux_deb_handover.py", "smoke_linux_handover_fixture.py", "smoke_linux_handover_karing.c",
                 "smoke_linux_deb_policy.py", "smoke_linux_deb_warp.py",
                 "smoke_linux_deb_helper_cleanup.py", "installed_linux_coverage.py"):
        shutil.copyfile(Path(__file__).with_name(name), destination / name)


def isolated(uid, descriptors):
    with phase("isolation"):
        require(os.getpid() == 1 and len(descriptors) == len(lab.NS_TYPES), "Missing private PID namespace")
        for kind, fd in zip(lab.NS_TYPES, descriptors):
            require(os.fstat(fd).st_ino != os.stat("/proc/self/ns/" + kind).st_ino, "Missing private " + kind)
            os.close(fd)
        lab.reset_child_signals()
        require(socket_names() == {"lo"}, "Unexpected external network interface")
        for line in Path("/proc/self/mountinfo").read_text().splitlines():
            tags = line.split(" - ", 1)[0].split()[6:]
            require(not any(tag.startswith("shared:") for tag in tags), "Mount propagation is not private")
        # The installed helper requires a root-owned, non-writable /run.
        lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=0755,nosuid,nodev", "tmpfs", "/run")
    with phase("scripts"):
        scripts = Path("/run/ozero-handover-scripts")
        stage_handover_scripts(scripts)
        lab.command("/usr/bin/mount", "-n", "-t", "tmpfs", "-o", "mode=1777,nosuid,nodev", "tmpfs", "/tmp")
    runpy.run_path(str(scripts / Path(__file__).name))["exercise"](uid)


def socket_names():
    import socket
    return {name for _, name in socket.if_nameindex()}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--deb", type=Path, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and os.environ.get("SUDO_UID", "").isdigit()
            and int(os.environ["SUDO_UID"]) > 0, "Requires sudo from an unprivileged user")
    require(args.deb.is_file() and re.fullmatch(r"[0-9a-f]{40}", args.sha), "Invalid package or SHA")
    args.output_dir.mkdir(parents=True, exist_ok=True)
    status = "failed"
    observed = []
    try:
        with ExitStack() as stack:
            descriptors = []
            for kind in lab.NS_TYPES:
                fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
                stack.callback(os.close, fd)
                descriptors.append(fd)
            process = subprocess.Popen(
                ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--mount-proc",
                 "--propagation", "private", "--", *RUN, "-c",
                 'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"](int(sys.argv[2]),list(map(int,sys.argv[3:])))',
                 str(Path(__file__).resolve()), os.environ["SUDO_UID"], *map(str, descriptors)],
                pass_fds=descriptors, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/"},
            )
            output, _ = process.communicate()
            report_diagnostics(output)
            if process.returncode != 0:
                print("OZERO_HANDOVER_ERROR isolation process", flush=True)
            observed = report_stages(output)
            status = "passed" if process.returncode == 0 and observed == list(STAGES) else "failed"
    except (OSError, RuntimeError, subprocess.SubprocessError):
        pass
    finally:
        report = {"schemaVersion": 1, "sha": args.sha, "scenario": "vpn-handover",
                  "competitor": "fixture", "status": status,
                  "stages": [{"name": stage, "status": "passed" if stage in observed else "failed"}
                             for stage in STAGES]}
        (args.output_dir / "handover.json").write_text(json.dumps(report) + "\n", encoding="utf-8")
    print("OZERO_HANDOVER_PASSED" if status == "passed" else "OZERO_HANDOVER_FAILED")
    if status != "passed":
        sys.exit(1)


if __name__ == "__main__":
    main()
