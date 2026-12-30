#!/usr/bin/env python3
"""Exercise the installed Debian helper's route and DNS lease cleanup in a netns."""

import argparse
import base64
import errno
import json
import os
from pathlib import Path
import runpy
import socket
import select
import signal
import subprocess
import sys
import tempfile
import time
import uuid
from contextlib import ExitStack


IP = "/usr/sbin/ip"
HELPER = "/usr/libexec/ozero/ozero-net-helper"
STATE_DIRECTORY = Path("/run/ozero-vpn")
ROUTE_TABLE = 20280
FOREIGN_ROUTE_TABLE = 2022
ROUTE_PREFIX = "198.18.0.0/15"
BROKER_CLEANUP_TIMEOUT_SECONDS = 120
BROKER_REQUEST_TIMEOUT_SECONDS = 60
IPC_BARRIER_TIMEOUT_SECONDS = 15
MISSING_ROUTE_TABLE_STDERR = {
    "-4": b"Error: ipv4: FIB table does not exist.\nDump terminated\n",
    "-6": b"Error: ipv6: FIB table does not exist.\nDump terminated\n",
}
MISSING_ROUTE_TABLE_STDOUT = {b"", b"[", b"[]\n"}


class BrokerProcess:
    def __init__(self, process, diagnostic_path=None):
        self.process = process
        self.buffer = bytearray()
        self.diagnostic_path = diagnostic_path

    def diagnostic_for(self, request_id):
        # The installed helper writes redacted diagnostic frames to stderr,
        # separately from the protocol replies. Keep only the exact request.
        if self.diagnostic_path is not None:
            with self.diagnostic_path.open("rb") as stream:
                stream.seek(max(0, os.fstat(stream.fileno()).st_size - 65536))
                for line in reversed(stream.readlines()):
                    try:
                        frame = json.loads(line)
                    except (json.JSONDecodeError, UnicodeDecodeError):
                        continue
                    if (
                        isinstance(frame, dict) and frame.get("event") == "diagnostic"
                        and frame.get("requestId") == request_id
                    ):
                        return str(frame.get("message", "unavailable"))[:512]
        return "No correlated diagnostic"

    def read_frame(self, timeout=15):
        deadline = time.monotonic() + timeout
        while True:
            newline = self.buffer.find(b"\n")
            if newline >= 0:
                line = bytes(self.buffer[:newline])
                del self.buffer[:newline + 1]
                return json.loads(line.decode("ascii"))
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise RuntimeError("Installed helper did not return a broker frame")
            readable, _, _ = select.select([self.process.stdout], [], [], remaining)
            if not readable:
                continue
            chunk = os.read(self.process.stdout.fileno(), 4096)
            if not chunk:
                raise RuntimeError("Installed helper closed its broker output")
            self.buffer.extend(chunk)

    def request(self, operation, lease_id, payload, timeout=BROKER_REQUEST_TIMEOUT_SECONDS):
        request_id = self.send_request(operation, lease_id, payload)
        return self.response_for(request_id, timeout)

    def send_request(self, operation, lease_id, payload):
        request_id = str(uuid.uuid4())
        frame = {
            "requestId": request_id,
            "operation": operation,
            "leaseId": lease_id,
            "payload": payload,
        }
        self.process.stdin.write((json.dumps(frame, separators=(",", ":")) + "\n").encode("ascii"))
        self.process.stdin.flush()
        return request_id

    def response_for(self, request_id, timeout=20):
        deadline = time.monotonic() + timeout
        while True:
            response = self.read_frame(max(0.1, deadline - time.monotonic()))
            if response.get("requestId") == request_id:
                return response


def run_ip(namespace, *arguments):
    result = subprocess.run(
        [IP, "netns", "exec", namespace, IP, *arguments],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
        timeout=10,
    )
    if result.returncode != 0:
        raise RuntimeError("Isolated ip command failed: " + " ".join(arguments))
    return result.stdout.strip()


def route_table_routes(namespace, family, table):
    command = [IP, "netns", "exec", namespace, IP, "-j", family, "route", "show", "table", str(table)]
    result = subprocess.run(
        command,
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=10,
    )
    if result.returncode == 0:
        try:
            routes = json.loads(result.stdout or b"[]")
        except (json.JSONDecodeError, UnicodeDecodeError):
            raise RuntimeError("Isolated route-table query returned invalid JSON") from None
        if not isinstance(routes, list):
            raise RuntimeError("Isolated route-table query returned invalid JSON")
        return routes
    if (
        result.returncode == 2
        and result.stderr == MISSING_ROUTE_TABLE_STDERR.get(family)
        and result.stdout in MISSING_ROUTE_TABLE_STDOUT
    ):
        return []
    raise RuntimeError("Isolated route-table query failed")


def assert_network_state(namespace, *, clean):
    routes = []
    for family in ("-4", "-6"):
        routes.extend(route_table_routes(namespace, family, ROUTE_TABLE))
        rules = json.loads(run_ip(namespace, "-j", family, "rule", "show"))
        reserved = [
            rule for rule in rules
            if rule.get("priority", rule.get("pref")) in {10000, 10001, 19000}
        ]
        if clean and reserved:
            raise RuntimeError("Installed helper left reserved routing rules after lease cleanup")
        if not clean and not reserved:
            raise RuntimeError("Installed helper did not install its routing policy rules")
    if clean and routes:
        raise RuntimeError("Installed helper left route entries after lease cleanup")
    if not clean and not routes:
        raise RuntimeError("Installed helper did not install tunnel route entries")


def assert_classifier_auxiliary_clean(namespace):
    for family in ("-4", "-6"):
        rules = json.loads(run_ip(namespace, "-j", "-N", family, "rule", "show"))
        if any(
            str(rule.get("table", rule.get("lookup"))) == "20282" or rule.get("oif") == "ozero-sbox"
            for rule in rules
        ):
            raise RuntimeError("Installed helper left a classifier IPv6 output-interface rule: " + json.dumps(rules))
        if route_table_routes(namespace, family, 20282):
            raise RuntimeError("Installed helper left the classifier auxiliary route table")


def wait_classifier_auxiliary_owned(namespace, tun_id):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        state = json.loads((STATE_DIRECTORY / (tun_id + ".json")).read_text(encoding="utf-8"))
        rules = json.loads(run_ip(namespace, "-j", "-N", "-6", "rule", "show"))
        selected = [rule for rule in rules if str(rule.get("table", rule.get("lookup"))) == "20282"]
        routes = route_table_routes(namespace, "-6", 20282)
        if state.get("classifierAuxiliary", {}).get("table") == 20282 and len(selected) == 1 and len(routes) == 1:
            if (selected[0].get("oif") == "ozero-sbox" and routes[0].get("dev") == "ozero-sbox"
                    and routes[0].get("gateway") == "fd89::2" and routes[0].get("dst") in ("default", "::/0")):
                print("OZERO_INSTALLED_CLASSIFIER_AUXILIARY_IPV6_OWNER_OK", flush=True)
                return
        time.sleep(0.1)
    raise RuntimeError("Installed classifier auxiliary ownership did not match: " + json.dumps({
        "rules": selected, "routes": routes,
    }))


def network_policy_state(namespace):
    return {
        family: {
            "rules": json.loads(run_ip(namespace, "-j", family, "rule", "show")),
            "foreignRoutes": route_table_routes(namespace, family, FOREIGN_ROUTE_TABLE),
            "ozeroRoutes": route_table_routes(namespace, family, ROUTE_TABLE),
        }
        for family in ("-4", "-6")
    }


def assert_policy_restored(namespace, baseline):
    if network_policy_state(namespace) != baseline:
        raise RuntimeError("Installed helper did not restore the isolated routing policy")


def verify_route_conflict_is_non_destructive(namespace, broker):
    priorities = []
    foreign_tun = "ozero-foreign"
    run_ip(namespace, "tuntap", "add", "dev", foreign_tun, "mode", "tun")
    try:
        run_ip(namespace, "link", "set", "dev", foreign_tun, "up")
        for priority in range(9000, 9011):
            run_ip(namespace, "-4", "rule", "add", "priority", str(priority), "table", str(FOREIGN_ROUTE_TABLE))
            priorities.append(priority)
        for device, expected_code, expected_params in (
            ("lo", "ROUTING_POLICY_UNVERIFIED", {"family": 4, "priority": 9000}),
            (foreign_tun, "ROUTE_CONFLICT", {"interface": foreign_tun}),
        ):
            route = ("198.51.100.0/24", "dev", device, "table", str(FOREIGN_ROUTE_TABLE))
            run_ip(namespace, "-4", "route", "add", *route)
            try:
                before = network_policy_state(namespace)
                conflict_id = str(uuid.uuid4())
                result = start_lease(broker, conflict_id, route_plan())
                if (
                    result.get("ok") is not False or result.get("error_code") != expected_code
                    or result.get("error_params") != expected_params
                ):
                    raise RuntimeError(f"Expected {expected_code}, got {result.get('error_code')}")
                if network_policy_state(namespace) != before:
                    raise RuntimeError("Installed helper changed a Karing-like route or rule during conflict handling")
                assert_state_absent(conflict_id)
            finally:
                run_ip(namespace, "-4", "route", "del", *route)
    finally:
        for priority in reversed(priorities):
            run_ip(namespace, "-4", "rule", "del", "priority", str(priority), "table", str(FOREIGN_ROUTE_TABLE))
        run_ip(namespace, "link", "del", "dev", foreign_tun)


def verify_installed_ipv4_only_warp_validation():
    helper = runpy.run_path(HELPER, run_name="ozero_installed_warp_validation")
    profile = "\n".join((
        "[Interface]",
        "PrivateKey = " + base64.b64encode(bytes([1]) * 32).decode("ascii"),
        "Address = 10.64.0.2/32",
        "DNS = 1.1.1.1",
        "MTU = 1280",
        "",
        "[Peer]",
        "PublicKey = AQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQEBAQE=",
        "AllowedIPs = 0.0.0.0/0",
        "Endpoint = 198.51.100.8:2408",
    ))
    request = {
        "version": 1,
        "mode": "warp",
        "runtimeCommit": helper["AWG_GO_COMMIT"],
        "interfaceName": "ozero123456789",
        "addresses": ["10.64.0.2/32"],
        "mtu": 1280,
        "fwmark": helper["FWMARK"],
        "tunnelRoutes": [],
        "bypassRoutes": ["198.51.100.8/32"],
        "dnsServers": ["1.1.1.1"],
        "profile": profile,
        "egressOnly": True,
    }
    validated = helper["validate_warp_request"](request)
    if not validated["egressOnly"] or validated["plan"]["addresses"] != ["10.64.0.2/32"]:
        raise RuntimeError("Installed helper did not validate the generated IPv4-only WARP profile")
    if validated["plan"]["tunnelRoutes"]:
        raise RuntimeError("Installed helper assigned system routes to an egress-only WARP lease")


def assert_state_absent(*lease_ids):
    for lease_id in lease_ids:
        if (STATE_DIRECTORY / (lease_id + ".json")).exists():
            raise RuntimeError("Installed helper left a lease state file after cleanup")


def assert_interface_absent(namespace, interface_name):
    check_missing = (
        "import errno, os, sys\n"
        "try:\n"
        "    os.stat('/sys/class/net/' + sys.argv[1])\n"
        "except OSError as failure:\n"
        "    sys.exit(0 if failure.errno == errno.ENOENT else 2)\n"
        "sys.exit(1)\n"
    )
    result = subprocess.run(
        [IP, "netns", "exec", namespace, sys.executable, "-c", check_missing, interface_name],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        timeout=10,
    )
    if result.returncode == 0:
        return
    if result.returncode == 1:
        raise RuntimeError("Installed helper left its test TUN after broker EOF")
    raise RuntimeError("Could not verify test TUN absence in the network namespace")


def close_broker(broker, release):
    release.touch(exist_ok=True)
    process = broker.process
    if not process.stdin.closed:
        process.stdin.close()
    if process.poll() is None:
        try:
            process.wait(timeout=BROKER_CLEANUP_TIMEOUT_SECONDS)
        except subprocess.TimeoutExpired as failure:
            process.kill()
            process.wait(timeout=5)
            raise RuntimeError("Installed helper did not finish lease cleanup after broker EOF") from failure
    if process.returncode != 0:
        raise RuntimeError("Installed helper reported incomplete cleanup after broker EOF")


def register_broker_cleanup(cleanup_stack, broker, release):
    cleanup_stack.callback(close_broker, broker, release)


def cancel_pending_start(broker, lease_id, payload, release):
    try:
        stop_request_id = broker.send_request("stop", lease_id, None)
        barrier_request_id = broker.send_request("start", lease_id, payload)
        barrier_response = broker.response_for(barrier_request_id, timeout=IPC_BARRIER_TIMEOUT_SECONDS)
        if barrier_response.get("ok") is not False:
            raise RuntimeError("Helper did not reject the duplicate pending lease request")
        return stop_request_id
    finally:
        release.touch(exist_ok=True)


def wait_for_file(path, timeout=10):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if path.exists():
            return
        time.sleep(0.01)
    raise RuntimeError("Installed helper did not reach the controlled DNS operation")


def read_dns_calls(path):
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()]


def route_plan():
    return {
        "version": 1,
        "mode": "routes",
        "interfaceName": "ozero-fptn",
        "addresses": [],
        "mtu": 1500,
        "fwmark": 438,
        "tunnelRoutes": [ROUTE_PREFIX],
        "bypassRoutes": [],
        "externalTunnel": True,
        "dnsServers": ["192.0.2.53"],
    }


def resolver_layer(directory, target):
    layer = directory / "resolver-etc"
    layer.mkdir()
    (layer / "resolv.conf").symlink_to(target)
    return layer


def resolvectl_shim_prelude(calls, block, entered, release, fail_domain, dns_state, expire_removed_links):
    return (
        "#!/usr/bin/python3\n"
        "import json, os, socket, sys, time\n"
        "from pathlib import Path\n"
        f"calls = Path({str(calls)!r})\n"
        f"block = Path({str(block)!r})\n"
        f"entered = Path({str(entered)!r})\n"
        f"release = Path({str(release)!r})\n"
        f"fail_domain = Path({str(fail_domain)!r})\n"
        f"dns_state = Path({str(dns_state)!r})\n"
        "metadata = dns_state.with_suffix('.metadata')\n"
        f"expire_removed_links = {expire_removed_links!r}\n"
        "operation = sys.argv[1:]\n"
        "with calls.with_suffix('.raw.jsonl').open('a', encoding='utf-8') as stream:\n"
        "    stream.write(json.dumps(operation) + '\\n')\n"
        "# resolved drops per-link DNS when the kernel removes the link.\n"
        "if expire_removed_links and dns_state.exists() and metadata.exists():\n"
        "    saved = json.loads(dns_state.read_text())\n"
        "    saved_index = json.loads(metadata.read_text()).get('index')\n"
        "    if saved and isinstance(saved_index, int):\n"
        "        try:\n"
        "            saved_name = socket.if_indextoname(saved_index)\n"
        "        except OSError:\n"
        "            saved_name = None\n"
        "        if saved_name != saved[0]:\n"
        "            dns_state.unlink(missing_ok=True)\n"
        "            metadata.unlink(missing_ok=True)\n"
        "# Keep the human-readable journal stable while resolving the actual link identity.\n"
        "if operation and operation[0] in ('dns', 'domain', 'default-route', 'revert'):\n"
        "    if len(operation) < 2:\n"
        "        sys.exit(1)\n"
        "    try:\n"
        "        index = int(operation[1]) if operation[1].isdigit() else socket.if_nametoindex(operation[1])\n"
        "        name = socket.if_indextoname(index)\n"
        "    except (OSError, ValueError, OverflowError):\n"
        "        sys.exit(1)\n"
        "    operation[1] = name\n"
        "with calls.open('a', encoding='utf-8') as stream:\n"
        "    stream.write(json.dumps(operation) + '\\n')\n"
        "if operation in (['--json=short', 'status'], ['status']):\n"
        "    state = json.loads(dns_state.read_text()) if dns_state.exists() else []\n"
        "    details = json.loads(metadata.read_text()) if metadata.exists() else {}\n"
        "    domains = details.get('domains', [])\n"
        "    if operation[0] == '--json=short':\n"
        "        links = []\n"
        "        if state:\n"
        "            links.append({'Name': state[0], 'Domains': domains})\n"
        "        print(json.dumps({'Interfaces': links}))\n"
        "    else:\n"
        "        print('Global\\n       Protocols: -LLMNR -mDNS')\n"
        "        if state:\n"
        "            print(f'Link {socket.if_nametoindex(state[0])} ({state[0]})')\n"
        "            print('  Current Scopes: DNS\\n       Protocols: -LLMNR -mDNS')\n"
        "            if domains:\n"
        "                print('     DNS Domains: ' + ' '.join(domains))\n"
        "    sys.exit(0)\n"
    )


def resolvectl_shim_operations():
    return (
        "if not operation or operation[0] not in ('dns', 'domain', 'default-route', 'revert'):\n"
        "    sys.exit(1)\n"
        "state = json.loads(dns_state.read_text()) if dns_state.exists() else []\n"
        "details = json.loads(metadata.read_text()) if metadata.exists() else {}\n"
        "if state and (state[0] != name or details.get('index') != index):\n"
        "    sys.exit(1)\n"
        "if len(operation) == 2 and operation[0] in ('dns', 'domain', 'default-route'):\n"
        "    values = state[1:] if operation[0] == 'dns' else details.get(\n"
        "        'domains' if operation[0] == 'domain' else 'default_route', [])\n"
        "    print(f'Link {index} ({name}): ' + ' '.join(values))\n"
        "    sys.exit(0)\n"
        "if operation[0] == 'dns':\n"
        "    details = {'index': index}\n"
        "    metadata.write_text(json.dumps(details), encoding='ascii')\n"
        "    dns_state.write_text(json.dumps(operation[1:]), encoding='ascii')\n"
        "    if block.exists():\n"
        "        entered.touch()\n"
        "        deadline = time.monotonic() + 8\n"
        "        while not release.exists() and time.monotonic() < deadline:\n"
        "            time.sleep(0.01)\n"
        "        if not release.exists():\n"
        "            sys.exit(1)\n"
        "elif operation[0] == 'domain':\n"
        "    if fail_domain.exists():\n"
        "        sys.exit(1)\n"
        "    details['domains'] = operation[2:]\n"
        "    metadata.write_text(json.dumps(details), encoding='ascii')\n"
        "elif operation[0] == 'default-route':\n"
        "    details['default_route'] = operation[2:]\n"
        "    metadata.write_text(json.dumps(details), encoding='ascii')\n"
        "elif operation[0] == 'revert':\n"
        "    dns_state.unlink(missing_ok=True)\n"
        "    metadata.unlink(missing_ok=True)\n"
    )


def write_resolvectl_shim(directory, *, expire_removed_links=False):
    resolver_layer(directory, Path("/run/systemd/resolve/stub-resolv.conf"))
    calls = directory / "resolvectl-calls.jsonl"
    block = directory / "block-dns"
    entered = directory / "dns-entered"
    release = directory / "release-dns"
    fail_domain = directory / "fail-domain"
    dns_state = directory / "simulated-dns-state.json"
    with (directory / "stub-resolv.conf").open("x", encoding="ascii") as stub:
        stub.write("nameserver 127.0.0.53\n")
    shim = directory / "resolvectl"
    shim.write_text(
        resolvectl_shim_prelude(calls, block, entered, release, fail_domain, dns_state, expire_removed_links)
        + resolvectl_shim_operations(), encoding="utf-8",
    )
    shim.chmod(0o755)
    return calls, block, entered, release, fail_domain, dns_state, shim


# Used only inside a private mount namespace. The fixture never writes through
# the host's resolv.conf or changes its resolver service.
RESOLVER_MOUNT_SCRIPT = (
    'case "$(readlink -f /etc/resolv.conf)" in '
    '/run/systemd/resolve/stub-resolv.conf|/run/systemd/resolve/resolv.conf) ;; '
    '*) mount -n -t overlay -o "ro,lowerdir=${3%/*}/resolver-etc:/etc" overlay /etc ;; esac; '
    'test -f /etc/resolv.conf; '
    'mount -n --bind "$3" /etc/resolv.conf; '
    'mount -n --bind "$1" /usr/bin/resolvectl; '
)


def start_broker(namespace, uid, shim):
    command = [
        IP,
        "netns",
        "exec",
        namespace,
        "/usr/bin/unshare",
        "--mount",
        "--propagation",
        "private",
        "--",
        "/bin/sh",
        "-eu",
        "-c",
        RESOLVER_MOUNT_SCRIPT + 'exec "$2" session',
        "ozero-helper-session",
        str(shim),
        HELPER,
        str(shim.with_name("stub-resolv.conf")),
    ]
    diagnostics = shim.with_name("broker-diagnostics.jsonl")
    with diagnostics.open("wb") as output:
        process = subprocess.Popen(
            command,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=output,
            env=dict(os.environ, PKEXEC_UID=str(uid)),
            bufsize=0,
        )
    broker = BrokerProcess(process, diagnostics)
    try:
        authorization = broker.read_frame()
        ready = broker.read_frame()
    except BaseException:
        process.kill()
        process.wait(timeout=5)
        raise
    if authorization != {"event": "authorized", "version": 1, "uid": uid}:
        process.kill()
        process.wait(timeout=5)
        raise RuntimeError("Installed package helper authorization stage is invalid")
    if ready != {"event": "ready", "version": 1, "uid": uid}:
        process.kill()
        process.wait(timeout=5)
        raise RuntimeError("Installed package helper session did not become ready")
    return broker


def start_lease(broker, lease_id, payload):
    return broker.request("start", lease_id, payload)


def stop_lease_twice(broker, lease_id):
    first = broker.request("stop", lease_id, None)
    second = broker.request("stop", lease_id, None)
    if first.get("ok") is not True or second.get("ok") is not True:
        raise RuntimeError("Installed helper did not accept repeated stop requests")


def kill_installed_classifier(namespace, pid, termination_signal=signal.SIGKILL):
    if termination_signal not in (signal.SIGKILL, signal.SIGTERM):
        raise RuntimeError("Unsupported isolated classifier termination signal")
    identity = os.pidfd_open(pid)
    try:
        if os.stat(f"/proc/{pid}/ns/net").st_ino != os.stat(f"/run/netns/{namespace}").st_ino:
            raise RuntimeError("Refusing to signal a process outside the isolated namespace")
        if os.path.realpath(f"/proc/{pid}/exe") != "/usr/libexec/ozero/sing-box":
            raise RuntimeError("Refusing to signal an unexpected process")
        signal.pidfd_send_signal(identity, termination_signal)
    finally:
        os.close(identity)


def await_classifier_exit(broker, run_id):
    deadline = time.monotonic() + 15
    while True:
        frame = broker.read_frame(max(0.1, deadline - time.monotonic()))
        if frame.get("event") == "exit" and frame.get("leaseId") == run_id:
            return
        if time.monotonic() >= deadline:
            raise RuntimeError("The installed broker did not report classifier exit")


def classifier_smoke_config(port, addresses):
    return {
        "log": {"level": "warn"},
        "inbounds": [{"type": "tun", "interface_name": "ozero-sbox", "address": addresses,
                      "mtu": 1280, "auto_route": False, "strict_route": True, "stack": "mixed"}],
        "outbounds": [{"type": "socks", "tag": "engine", "server": "127.0.0.1", "server_port": port},
                      {"type": "direct", "tag": "direct"}, {"type": "block", "tag": "block"}],
        "dns": {
            "servers": [{"type": "fakeip", "tag": "ozero-fakeip",
                         "inet4_range": "198.18.0.0/15", "inet6_range": "fc00::/18"},
                        {"type": "udp", "tag": "ozero-engine-dns", "server": "1.1.1.1",
                         "server_port": 53, "detour": "engine"}],
            "rules": [{"query_type": [65, 64], "action": "predefined", "rcode": "NOERROR"},
                      {"query_type": ["A", "AAAA"], "invert": True, "action": "route", "server": "ozero-engine-dns"},
                      {"action": "route", "server": "ozero-fakeip"}],
            "final": "ozero-engine-dns",
        },
        "route": {"find_process": True, "auto_detect_interface": True, "default_domain_resolver": "ozero-engine-dns",
                  "final": "engine", "rules": [{"action": "sniff"}, {"protocol": ["dns"], "action": "hijack-dns"},
                                              {"port": [53], "action": "hijack-dns"},
                                              {"action": "resolve", "server": "ozero-engine-dns"},
                                              {"action": "route", "outbound": "engine"}]},
    }


def start_classifier_guard(namespace, broker, tun_id, dns_state, physical, destinations, addresses, config, route_id, run_id, duplicate_live):
    for family, address in destinations:
        if f"dev {physical}" not in run_ip(namespace, family, "route", "get", address):
            raise RuntimeError("The isolated physical decoy route is not observable")
    classifier_request = {"version": 1, "mode": "singbox-run", "config": json.dumps(config)}
    response = start_lease(broker, run_id, classifier_request)
    pid = response.get("result", {}).get("pid")
    if response.get("ok") is not True or type(pid) is not int or pid <= 1:
        raise RuntimeError("Installed policy classifier did not start")
    route = dict(route_plan(), interfaceName="ozero-sbox", addresses=addresses, mtu=1280,
                 tunnelRoutes=["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                 dnsServers=["1.1.1.1"])
    if start_lease(broker, route_id, route).get("ok") is not True:
        raise RuntimeError("Installed classifier did not acquire the full routing guard")
    assert_network_state(namespace, clean=False)
    if not dns_state.exists():
        raise RuntimeError("Classifier guard did not own DNS before failure")
    state = json.loads((STATE_DIRECTORY / (tun_id + ".json")).read_text(encoding="utf-8"))
    if state.get("classifierUuid") != run_id:
        raise RuntimeError("The installed helper did not journal its exact classifier lease")
    if start_lease(broker, duplicate_live, classifier_request).get("ok") is not False:
        raise RuntimeError("A second classifier was admitted while the first was active")
    assert_state_absent(duplicate_live)
    assert_network_state(namespace, clean=False)
    wait_classifier_auxiliary_owned(namespace, tun_id)
    return pid, classifier_request


def verify_classifier_crash_guard(namespace, broker, tun_id, dns_state, destinations, run_id, duplicate_exited, classifier_request, pid):
    kill_installed_classifier(namespace, pid)
    await_classifier_exit(broker, run_id)
    # The event itself must be emitted before any protected route/DNS cleanup.
    assert_network_state(namespace, clean=False)
    if not dns_state.exists() or not (STATE_DIRECTORY / (tun_id + ".json")).exists():
        raise RuntimeError("Classifier failure removed its protected DNS or TUN lease")
    for family, address in destinations:
        routes = route_table_routes(namespace, family, ROUTE_TABLE)
        if not any(route.get("type") == "unreachable" and route.get("dst") == "default" for route in routes):
            raise RuntimeError("Classifier failure removed its unreachable default guard")
        result = subprocess.run([IP, "netns", "exec", namespace, IP, family, "route", "get", address],
                                capture_output=True, text=True, timeout=10)
        if result.returncode == 0 and "dev ozero-sbox" not in result.stdout:
            raise RuntimeError("Unexpected classifier exit permitted physical egress")
    if start_lease(broker, duplicate_exited, classifier_request).get("ok") is not False:
        raise RuntimeError("A second classifier was admitted after failure while the first still owned the guard")
    assert_state_absent(duplicate_exited)
    assert_network_state(namespace, clean=False)
    state = json.loads((STATE_DIRECTORY / (tun_id + ".json")).read_text(encoding="utf-8"))
    if state.get("classifierUuid") != run_id or not dns_state.exists():
        raise RuntimeError("Rejected classifier admission changed the existing guarded owner")
    print("OZERO_INSTALLED_CLASSIFIER_SINGLE_OWNER_OK", flush=True)
    print("OZERO_INSTALLED_CLASSIFIER_EXIT_GUARD_RETAINED", flush=True)


def restart_classifier_with_guard(namespace, broker, tun_id, dns_state, destinations, run_id, classifier_request, pid):
    # Recovery must not recreate route/device leases or accept new config.
    if broker.request("restart-singbox", run_id, classifier_request).get("ok") is not False:
        raise RuntimeError("Classifier recovery unexpectedly accepted replacement configuration")
    restart_id = broker.send_request("restart-singbox", run_id, None)
    response = broker.response_for(restart_id, BROKER_REQUEST_TIMEOUT_SECONDS)
    replacement_pid = response.get("result", {}).get("pid")
    if response.get("ok") is not True or type(replacement_pid) is not int or replacement_pid <= 1 or replacement_pid == pid:
        # All route data here comes from the disposable namespace and the
        # helper's error is redacted. Retain actionable CI evidence.
        for family, _ in destinations:
            print(f"Recovery {family} routes: {route_table_routes(namespace, family, ROUTE_TABLE)}", flush=True)
            print(f"Recovery {family} rules: {run_ip(namespace, '-j', family, 'rule', 'show')}", flush=True)
        diagnostic = broker.diagnostic_for(restart_id)
        raise RuntimeError(f"The installed classifier did not restart within its original lease: {diagnostic}")
    if os.stat(f"/proc/{replacement_pid}/ns/net").st_ino != os.stat(f"/run/netns/{namespace}").st_ino:
        raise RuntimeError("The replacement classifier is not in the isolated namespace")
    if os.path.realpath(f"/proc/{replacement_pid}/exe") != "/usr/libexec/ozero/sing-box":
        raise RuntimeError("The replacement classifier has an unexpected executable")
    state = json.loads((STATE_DIRECTORY / (tun_id + ".json")).read_text(encoding="utf-8"))
    if state.get("classifierUuid") != run_id or not dns_state.exists():
        raise RuntimeError("Classifier restart replaced its original protection")
    wait_classifier_auxiliary_owned(namespace, tun_id)
    assert_network_state(namespace, clean=False)
    for family, address in destinations:
        if "dev ozero-sbox" not in run_ip(namespace, family, "route", "get", address):
            raise RuntimeError("Recovered classifier did not retain its protected route")
    print("OZERO_INSTALLED_CLASSIFIER_RESTART_SAME_GUARD_OK", flush=True)

    return replacement_pid


def classifier_leased_addresses(namespace):
    link = json.loads(run_ip(namespace, "-j", "address", "show", "dev", "ozero-sbox"))[0]
    return {f"{address['local']}/{address['prefixlen']}" for address in link["addr_info"]}


def verify_graceful_classifier_exit(namespace, broker, dns_state, destinations, addresses, run_id, replacement_pid):
    # The pinned native runtime's graceful Close removes addresses from
    # the still-owned persistent TUN. Unlike SIGKILL, recovery must tolerate
    # those exact missing addresses, but must never relax the route guard.
    kill_installed_classifier(namespace, replacement_pid, signal.SIGTERM)
    await_classifier_exit(broker, run_id)
    assert_network_state(namespace, clean=False)
    if not dns_state.exists():
        raise RuntimeError("Graceful classifier exit released protected DNS")
    if set(addresses).issubset(classifier_leased_addresses(namespace)):
        raise RuntimeError("Graceful classifier fixture did not exercise lost leased addresses")
    for family, address in destinations:
        routes = route_table_routes(namespace, family, ROUTE_TABLE)
        if not any(route.get("type") == "unreachable" and route.get("dst") == "default" for route in routes):
            raise RuntimeError("Graceful classifier exit lost its unreachable default guard")
        result = subprocess.run([IP, "netns", "exec", namespace, IP, family, "route", "get", address],
                                capture_output=True, text=True, timeout=10)
        if result.returncode == 0 and "dev ozero-sbox" not in result.stdout:
            raise RuntimeError("Graceful classifier exit permitted physical egress")


def verify_graceful_classifier_restart(namespace, broker, tun_id, dns_state, destinations, addresses, run_id):
    request_id = broker.send_request("restart-singbox", run_id, None)
    response = broker.response_for(request_id, BROKER_REQUEST_TIMEOUT_SECONDS)
    if response.get("ok") is not True:
        raise RuntimeError("Graceful classifier restart failed: " + broker.diagnostic_for(request_id))
    wait_classifier_auxiliary_owned(namespace, tun_id)
    if not set(addresses).issubset(classifier_leased_addresses(namespace)):
        raise RuntimeError("Graceful classifier restart did not restore exact leased addresses")
    assert_network_state(namespace, clean=False)
    if not dns_state.exists():
        raise RuntimeError("Graceful classifier restart did not retain protected DNS")
    for family, address in destinations:
        if "dev ozero-sbox" not in run_ip(namespace, family, "route", "get", address):
            raise RuntimeError("Graceful classifier restart did not retain guarded routes")
    print("OZERO_INSTALLED_CLASSIFIER_GRACEFUL_EXIT_RESTART_OK", flush=True)

    return response


def quiesce_recovered_classifier(namespace, broker, run_id, response):
    # A selected target failure must be able to stop only the currently
    # owned classifier. Keep the exact original protection and never allow
    # the quiesced classifier to restart against the stale SOCKS endpoint.
    quiesce_pid = response.get("result", {}).get("pid")
    if type(quiesce_pid) is not int or quiesce_pid <= 1:
        raise RuntimeError("The recovered classifier identity is unavailable for quiescence")
    identity = os.pidfd_open(quiesce_pid)
    try:
        if os.stat(f"/proc/{quiesce_pid}/ns/net").st_ino != os.stat(f"/run/netns/{namespace}").st_ino:
            raise RuntimeError("The quiesced classifier is not in the isolated namespace")
        if os.path.realpath(f"/proc/{quiesce_pid}/exe") != "/usr/libexec/ozero/sing-box":
            raise RuntimeError("The quiesced classifier has an unexpected executable")
        halted = broker.request("quiesce-singbox", run_id, None)
        exit_code = halted.get("result", {}).get("exitCode")
        if halted.get("ok") is not True or type(exit_code) is not int:
            raise RuntimeError("Installed helper did not confirm retained classifier quiescence")
        if not select.select([identity], [], [], 5)[0]:
            raise RuntimeError("Quiescence did not stop the exact classifier process")
    finally:
        os.close(identity)
    return exit_code


def verify_quiesced_classifier_guard(namespace, broker, tun_id, dns_state, destinations, run_id, exit_code):
    repeated = broker.request("quiesce-singbox", run_id, None)
    if repeated.get("ok") is not True or repeated.get("result", {}).get("exitCode") != exit_code:
        raise RuntimeError("Repeated quiescence did not preserve the verified exit")
    if broker.request("restart-singbox", run_id, None).get("ok") is not False:
        raise RuntimeError("A classifier quiesced after target loss was permitted to restart")
    state = json.loads((STATE_DIRECTORY / (tun_id + ".json")).read_text(encoding="utf-8"))
    if state.get("classifierUuid") != run_id or not dns_state.exists():
        raise RuntimeError("Quiescence released the original classifier or DNS lease")
    assert_network_state(namespace, clean=False)
    for family, address in destinations:
        routes = route_table_routes(namespace, family, ROUTE_TABLE)
        if not any(route.get("type") == "unreachable" and route.get("dst") == "default" for route in routes):
            raise RuntimeError("Quiescence removed the unreachable default guard")
        result = subprocess.run([IP, "netns", "exec", namespace, IP, family, "route", "get", address],
                                capture_output=True, text=True, timeout=10)
        if result.returncode == 0 and "dev ozero-sbox" not in result.stdout:
            raise RuntimeError("Quiescence permitted egress through the isolated physical decoy")
    print("OZERO_INSTALLED_CLASSIFIER_TARGET_LOSS_QUIESCED_GUARD_OK", flush=True)


def verify_classifier_exit_retains_protection(namespace, broker, tun_id, port, dns_state):
    """Kill only the exact installed classifier in this disposable namespace."""
    baseline = network_policy_state(namespace)
    physical = "lab-decoy"
    route_id, run_id, duplicate_live, duplicate_exited = (str(uuid.uuid4()) for _ in range(4))
    run_ip(namespace, "link", "add", physical, "type", "dummy")
    run_ip(namespace, "address", "add", "192.0.2.10/24", "dev", physical)
    run_ip(namespace, "-6", "address", "add", "fd42:1234::10/64", "dev", physical, "nodad")
    run_ip(namespace, "link", "set", physical, "up")
    for family in ("-4", "-6"):
        run_ip(namespace, family, "route", "add", "default", "dev", physical)
    addresses = ["10.89.0.1/30", "fd89::1/126"]
    config = classifier_smoke_config(port, addresses)
    destinations = (("-4", "198.51.100.77"), ("-6", "2001:db8::77"))
    try:
        pid, classifier_request = start_classifier_guard(
            namespace, broker, tun_id, dns_state, physical, destinations, addresses, config, route_id, run_id, duplicate_live,
        )
        verify_classifier_crash_guard(
            namespace, broker, tun_id, dns_state, destinations, run_id, duplicate_exited, classifier_request, pid,
        )
        replacement_pid = restart_classifier_with_guard(
            namespace, broker, tun_id, dns_state, destinations, run_id, classifier_request, pid,
        )

        verify_graceful_classifier_exit(
            namespace, broker, dns_state, destinations, addresses, run_id, replacement_pid,
        )
        response = verify_graceful_classifier_restart(
            namespace, broker, tun_id, dns_state, destinations, addresses, run_id,
        )

        exit_code = quiesce_recovered_classifier(namespace, broker, run_id, response)
        verify_quiesced_classifier_guard(namespace, broker, tun_id, dns_state, destinations, run_id, exit_code)
    finally:
        for lease_id in (duplicate_exited, duplicate_live, run_id, route_id, tun_id):
            stop_lease_twice(broker, lease_id)
        run_ip(namespace, "link", "del", physical)
    assert_network_state(namespace, clean=True)
    assert_policy_restored(namespace, baseline)
    assert_state_absent(duplicate_live, duplicate_exited, run_id, route_id, tun_id)
    assert_classifier_auxiliary_clean(namespace)
    assert_interface_absent(namespace, "ozero-sbox")
    if dns_state.exists():
        raise RuntimeError("Explicit Stop did not restore DNS after classifier exit")
    print("OZERO_INSTALLED_CLASSIFIER_EXIT_EXPLICIT_CLEANUP_OK", flush=True)


def start_isolated_socks_marker(namespace, port=0):
    # This is a disposable listener in the smoke namespace, not an external
    # proxy or a real credential-bearing endpoint.
    program = """import socket, sys
listener = socket.socket()
listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
listener.bind(("127.0.0.1", int(sys.argv[1])))
listener.listen(8)
print("PORT=" + str(listener.getsockname()[1]), flush=True)
while True:
    client, _ = listener.accept()
    print("ACCEPT", flush=True)
    client.close()
"""
    process = subprocess.Popen(
        [IP, "netns", "exec", namespace, sys.executable, "-u", "-c", program, str(port)],
        stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0,
    )
    if not select.select([process.stdout], [], [], 5)[0]:
        process.terminate()
        process.wait(timeout=5)
        raise RuntimeError("The isolated SOCKS marker did not start")
    line = process.stdout.readline().strip()
    if not line.startswith(b"PORT="):
        process.terminate()
        process.wait(timeout=5)
        raise RuntimeError("The isolated SOCKS marker returned an invalid port")
    return process, int(line.removeprefix(b"PORT="))


def stop_isolated_socks_marker(process):
    if process is None:
        return
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=5)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=5)
    process.stdout.close()
    process.stderr.close()


def request_isolated_protected_connection(namespace, address, require_failure=False, port=443):
    # Documentation-only destination in a namespace whose physical default is
    # a dummy interface; no route to real provider or public internet.
    program = """import socket, sys
family = socket.AF_INET6 if ":" in sys.argv[1] else socket.AF_INET
with socket.socket(family) as client:
    client.settimeout(0.8 if sys.argv[2] == "1" else 2)
    try:
        client.connect((sys.argv[1], int(sys.argv[3])))
    except OSError:
        pass
    else:
        if sys.argv[2] == "1":
            raise RuntimeError("Unexpected successful connection after quiescence")
        # A TCP connect to the local TUN stack alone need not open an upstream
        # SOCKS connection: the classifier waits for sniffable application data.
        # Send the actual request and leave the socket attached during sniffing.
        try:
            crlf = chr(13) + chr(10)
            request = "GET /ozero-rebind-probe HTTP/1.0" + crlf + "Host: " + sys.argv[1] + crlf * 2
            client.sendall(request.encode("ascii"))
            client.recv(1)
        except OSError:
            pass
"""
    subprocess.run(
        [IP, "netns", "exec", namespace, sys.executable, "-c", program, address, str(int(require_failure)), str(port)],
        check=True, timeout=7,
    )


def assert_rebound_fixture_clean(namespace, dns_state, run_id, route_id, tun_id):
    assert_network_state(namespace, clean=True)
    assert_state_absent(run_id, route_id, tun_id)
    assert_classifier_auxiliary_clean(namespace)
    assert_interface_absent(namespace, "ozero-sbox")
    if dns_state.exists():
        raise RuntimeError("The rebound-port fixture left protected DNS state")


def verify_quiesced_classifier_ignores_rebound_port(namespace, broker, dns_state):
    tun_id, route_id, run_id = (str(uuid.uuid4()) for _ in range(3))
    addresses = ["10.89.0.1/30", "fd89::1/126"]
    physical = "lab-rebind"
    first = replacement = None
    run_ip(namespace, "link", "add", physical, "type", "dummy")
    run_ip(namespace, "address", "add", "192.0.2.10/24", "dev", physical)
    run_ip(namespace, "-6", "address", "add", "fd42:1234::10/64", "dev", physical, "nodad")
    run_ip(namespace, "link", "set", physical, "up")
    for family in ("-4", "-6"):
        run_ip(namespace, family, "route", "add", "default", "dev", physical)
    try:
        first, port = start_isolated_socks_marker(namespace)
        tun = {"version": 1, "mode": "singbox-tun", "interfaceName": "ozero-sbox",
               "addresses": addresses, "mtu": 1280}
        if start_lease(broker, tun_id, tun).get("ok") is not True:
            raise RuntimeError("The rebound-port fixture could not own its TUN")
        config = classifier_smoke_config(port, addresses)
        classifier = {"version": 1, "mode": "singbox-run", "config": json.dumps(config)}
        if start_lease(broker, run_id, classifier).get("ok") is not True:
            raise RuntimeError("The rebound-port fixture could not start its classifier")
        route = dict(route_plan(), interfaceName="ozero-sbox", addresses=addresses, mtu=1280,
                     tunnelRoutes=["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                     dnsServers=["1.1.1.1"])
        if start_lease(broker, route_id, route).get("ok") is not True:
            raise RuntimeError("The rebound-port fixture could not acquire its route guard")
        request_isolated_protected_connection(namespace, "198.51.100.77")
        if not select.select([first.stdout], [], [], 5)[0] or first.stdout.readline().strip() != b"ACCEPT":
            raise RuntimeError("The original selected SOCKS listener was not exercised")
        stop_isolated_socks_marker(first)
        first = None
        if broker.request("quiesce-singbox", run_id, None).get("ok") is not True:
            raise RuntimeError("The rebound-port fixture could not quiesce the classifier")
        replacement, rebound_port = start_isolated_socks_marker(namespace, port)
        if rebound_port != port:
            raise RuntimeError("The marker did not bind the original selected port")
        for address in ("198.51.100.77", "2001:db8::77"):
            request_isolated_protected_connection(namespace, address, require_failure=True)
        if select.select([replacement.stdout], [], [], 0.6)[0]:
            raise RuntimeError("Traffic reached a rebound local SOCKS endpoint after classifier quiescence")
        if replacement.poll() is not None or not dns_state.exists():
            raise RuntimeError("The replacement marker or protected DNS lease disappeared")
        assert_network_state(namespace, clean=False)
        print("OZERO_INSTALLED_QUIESCED_CLASSIFIER_REBOUND_PORT_SAFE", flush=True)
    finally:
        stop_isolated_socks_marker(first)
        stop_isolated_socks_marker(replacement)
        for lease_id in (run_id, route_id, tun_id):
            stop_lease_twice(broker, lease_id)
        run_ip(namespace, "link", "del", physical)
    assert_rebound_fixture_clean(namespace, dns_state, run_id, route_id, tun_id)


def bridge_sysctl(namespace, *arguments):
    return subprocess.run([IP, "netns", "exec", namespace, "/usr/sbin/sysctl", *arguments],
                          check=True, capture_output=True, text=True, timeout=10).stdout.strip()


def check_bridge_route_interface(namespace, ports, interface):
    for family, address in ports:
        if f"dev {interface}" not in run_ip(namespace, family, "route", "get", address):
            raise RuntimeError("Bridge return address did not select " + interface)


def wait_bridge_routes(namespace, ports, bridge):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        try:
            check_bridge_route_interface(namespace, ports, bridge)
            return
        except RuntimeError:
            time.sleep(0.1)
    raise RuntimeError("Installed native classifier did not create its exact Bridge return routes")


def check_bridge_probe_lookup(namespace, route_id, parent_id, allow_unavailable=False):
    journal = json.loads((STATE_DIRECTORY / (route_id + ".json")).read_text(encoding="utf-8"))
    link = json.loads(run_ip(namespace, "-j", "link", "show", "dev", "ozero-fptn"))[0]["ifindex"]
    expected = [{"slot": 0, "parentUuid": parent_id, "interfaceName": "ozero-fptn",
                 "linkIndex": link, "applied": 3}]
    if journal.get("bridgeProbeLookups") != expected:
        raise RuntimeError("Installed classifier did not journal the exact native IPv6 probe parent")
    lookup = run_ip(namespace, "-6", "route", "get", "2000::", "oif", "ozero-fptn")
    ordinary = subprocess.run([IP, "netns", "exec", namespace, IP, "-6", "route", "get", "2000::"],
                              capture_output=True, text=True, timeout=10)
    if (not lookup.startswith("local 2000::") or
            (ordinary.returncode == 0 and "dev ozero-sbox" not in ordinary.stdout) or
            (ordinary.returncode != 0 and not allow_unavailable)):
        raise RuntimeError("Bridge probe must be local and ordinary IPv6 must remain behind policy")
    routes = route_table_routes(namespace, "-6", 20310)
    if {route.get("type") for route in routes} != {"local", "unreachable"} or len(routes) != 2:
        raise RuntimeError("The Bridge probe table must contain only its local and unreachable host routes")
    return expected


def request_bridge_classifier(namespace, broker, run_id, ports, operation, payload):
    request_id = broker.send_request(operation, run_id, payload)
    response = broker.response_for(request_id, BROKER_REQUEST_TIMEOUT_SECONDS)
    pid = response.get("result", {}).get("pid")
    if response.get("ok") is not True or type(pid) is not int or pid <= 1:
        # This is a disposable namespace with synthetic addresses. Capture
        # both kernel rule views before finally releasing the actual leases.
        for family, _ in ports:
            for command in (["-N", family, "rule", "show"],
                            [family, "route", "show", "table", "20300"],
                            [family, "route", "show", "table", "20282"]):
                diagnostic = subprocess.run(
                    [IP, "netns", "exec", namespace, IP, "-j", *command],
                    capture_output=True, text=True, timeout=10,
                )
                print(f"BRIDGE_RESTART_DIAGNOSTIC {command!r} rc={diagnostic.returncode} "
                      f"{diagnostic.stdout[:8192]} {diagnostic.stderr[:512]}", flush=True)
        raise RuntimeError("Installed Bridge classifier failed: " + broker.diagnostic_for(request_id))
    return pid


def bridge_classifier_config(addresses):
    return {
        "log": {"level": "warn"},
        "inbounds": [{"type": "tun", "interface_name": "ozero-sbox", "address": addresses,
                      "mtu": 1280, "auto_route": False, "strict_route": True, "stack": "mixed"}],
        "outbounds": [
            {"type": "bridge", "tag": "engine", "interface": "ozero-fptn",
             "iproute2_table_index": 20300, "iproute2_rule_index": 18000},
            {"type": "direct", "tag": "direct"}, {"type": "block", "tag": "block"},
        ],
        "dns": {
            "servers": [
                {"type": "fakeip", "tag": "ozero-fakeip", "inet4_range": "198.18.0.0/15",
                 "inet6_range": "fc00::/18"},
                {"type": "udp", "tag": "ozero-policy-dns", "server": "1.1.1.1",
                 "server_port": 53, "bind_interface": "ozero-fptn"},
            ],
            "rules": [{"query_type": [65, 64], "action": "predefined", "rcode": "NOERROR"},
                      {"query_type": ["A", "AAAA"], "invert": True, "action": "route", "server": "ozero-policy-dns"},
                      {"action": "route", "server": "ozero-fakeip"}],
            "final": "ozero-policy-dns",
        },
        "route": {"find_process": True, "auto_detect_interface": True, "default_domain_resolver": "ozero-policy-dns",
                  "final": "engine", "rules": [
                      {"protocol": ["dns"], "action": "hijack-dns"},
                      {"port": [53], "action": "hijack-dns"},
                      {"action": "resolve", "server": "ozero-policy-dns"},
                      {"action": "route", "outbound": "engine", "preferred_by": ["engine"]},
                  ]},
    }


def assert_bridge_cleanup(namespace, ports, physical, keys, baseline, bridge, run_id, route_id, tun_id, parent_id, dns_state):
    check_bridge_route_interface(namespace, ports, physical)
    assert_classifier_auxiliary_clean(namespace)
    if {key: bridge_sysctl(namespace, "-n", key) for key in keys} != baseline:
        raise RuntimeError("Bridge stop did not restore the original mixed forwarding/RA settings")
    tables = subprocess.run([IP, "netns", "exec", namespace, "/usr/sbin/nft", "-j", "list", "tables"],
                            capture_output=True, check=True, text=True, timeout=10)
    if "sing-box-" + bridge in tables.stdout:
        raise RuntimeError("Bridge stop left an owned firewall table")
    for family, _ in ports:
        if any(route_table_routes(namespace, family, table) for table in (20300, 20310, 20311, 20312)):
            raise RuntimeError("Bridge stop left an auxiliary or probe route table populated")
        rules = json.loads(run_ip(namespace, "-j", family, "rule", "show"))
        if any(rule.get("priority") in (17990, 17991, 17992, 18000, 18001) for rule in rules):
            raise RuntimeError("Bridge stop left an auxiliary policy rule")
    run_ip(namespace, "link", "del", physical)
    assert_state_absent(run_id, route_id, tun_id, parent_id)
    assert_network_state(namespace, clean=True)
    if dns_state.exists():
        raise RuntimeError("Bridge stop left the simulated DNS lease")
    print("OZERO_INSTALLED_BRIDGE_HOST_STATE_RESTORED_OK", flush=True)


def verify_bridge_crash_guard(namespace, broker, tun_id, run_id, ports, bridge, route_id, parent_id, original_probe, dns_state, first):
    wait_classifier_auxiliary_owned(namespace, tun_id)
    kill_installed_classifier(namespace, first)
    await_classifier_exit(broker, run_id)
    if check_bridge_probe_lookup(namespace, route_id, parent_id, allow_unavailable=True) != original_probe:
        raise RuntimeError("Classifier exit did not retain the original Bridge probe lookup")
    assert_interface_absent(namespace, bridge)
    for family, address in ports:
        result = subprocess.run([IP, "netns", "exec", namespace, IP, family, "route", "get", address],
                                capture_output=True, text=True, timeout=10)
        if result.returncode == 0:
            raise RuntimeError("A crashed Bridge return rule no longer rejects its former host address")
    if not dns_state.exists():
        raise RuntimeError("Bridge exit removed protected DNS")
    print("OZERO_INSTALLED_BRIDGE_CRASH_RETURN_GUARD_OK", flush=True)


def verify_bridge_restart_guard(namespace, broker, tun_id, run_id, ports, bridge, route_id, parent_id, original_probe, first, state):
    second = request_bridge_classifier(namespace, broker, run_id, ports, "restart-singbox", None)
    if first == second:
        raise RuntimeError("Bridge replacement did not create a new classifier")
    wait_bridge_routes(namespace, ports, bridge)
    wait_classifier_auxiliary_owned(namespace, tun_id)
    assert_network_state(namespace, clean=False)
    replacement = json.loads((STATE_DIRECTORY / (route_id + ".json")).read_text(encoding="utf-8"))
    if check_bridge_probe_lookup(namespace, route_id, parent_id) != original_probe:
        raise RuntimeError("Classifier restart replaced its original Bridge probe lookup")
    print("OZERO_INSTALLED_BRIDGE_SAME_PROBE_RESTART_OK", flush=True)
    if replacement["bridgeHostState"] != state["bridgeHostState"]:
        raise RuntimeError("Bridge restart lost the original forwarding journal")
    print("OZERO_INSTALLED_BRIDGE_SAME_GUARD_RESTART_OK", flush=True)


def verify_installed_bridge_classifier_restart(namespace, broker, dns_state):
    """Use a real packaged Bridge classifier and synthetic leased egress TUN.
    No provider, account, or external data is needed to prove kernel ownership.
    """
    physical = "lab-decoy"
    parent_id, tun_id, route_id, run_id = (str(uuid.uuid4()) for _ in range(4))
    bridge = "ozb" + route_id.replace("-", "")[:9] + "0x0"
    ports = (("-4", "192.0.2.1"), ("-6", "2001:db8::1"))
    addresses = ["10.89.0.1/30", "fd89::1/126"]
    run_ip(namespace, "link", "add", physical, "type", "dummy")
    run_ip(namespace, "address", "add", "198.51.100.10/24", "dev", physical)
    run_ip(namespace, "-6", "address", "add", "fd42:1234::10/64", "dev", physical, "nodad")
    run_ip(namespace, "link", "set", physical, "up")
    for family, _ in ports:
        run_ip(namespace, family, "route", "add", "default", "dev", physical)

    keys = ("net.ipv4.ip_forward", "net.ipv4.conf.all.accept_redirects",
            "net.ipv4.conf.default.forwarding", f"net.ipv4.conf.{physical}.forwarding",
            "net.ipv6.conf.all.forwarding", "net.ipv6.conf.default.forwarding",
            "net.ipv6.conf.default.accept_ra", f"net.ipv6.conf.{physical}.forwarding",
            f"net.ipv6.conf.{physical}.accept_ra")
    # Force a mixed original state, entirely inside the disposable namespace.
    original = dict(zip(keys, ("0", "0", "1", "1", "0", "1", "1", "1", "1")))
    for key, value in original.items():
        bridge_sysctl(namespace, "-w", key + "=" + value)
    baseline = {key: bridge_sysctl(namespace, "-n", key) for key in keys}

    try:
        check_bridge_route_interface(namespace, ports, physical)
        if start_lease(broker, parent_id, {"version": 1, "mode": "fptn-tun", "interfaceName": "ozero-fptn"}).get("ok") is not True:
            raise RuntimeError("Could not create the leased synthetic native egress")
        run_ip(namespace, "address", "add", "10.77.0.2/30", "dev", "ozero-fptn")
        run_ip(namespace, "-6", "address", "add", "fd77::2/126", "dev", "ozero-fptn", "nodad")
        run_ip(namespace, "link", "set", "dev", "ozero-fptn", "up")
        tun = {"version": 1, "mode": "singbox-tun", "interfaceName": "ozero-sbox",
               "addresses": addresses, "mtu": 1280, "parentLeaseId": parent_id}
        if start_lease(broker, tun_id, tun).get("ok") is not True:
            raise RuntimeError("Could not create the leased Bridge policy TUN")
        route = dict(route_plan(), interfaceName="ozero-sbox", addresses=addresses, mtu=1280,
                     tunnelRoutes=["0.0.0.0/1", "128.0.0.0/1", "::/1", "8000::/1"],
                     dnsServers=["1.1.1.1"], bridgeRouteTables=[20300])
        if start_lease(broker, route_id, route).get("ok") is not True:
            raise RuntimeError("Could not acquire the Bridge route and return-address guards")
        config = bridge_classifier_config(addresses)
        request = {"version": 1, "mode": "singbox-run", "config": json.dumps(config)}
        first = request_bridge_classifier(namespace, broker, run_id, ports, "start", request)
        wait_bridge_routes(namespace, ports, bridge)
        original_probe = check_bridge_probe_lookup(namespace, route_id, parent_id)
        state = json.loads((STATE_DIRECTORY / (route_id + ".json")).read_text(encoding="utf-8"))
        if state.get("bridgeReturnGuards") is not True or "bridgeHostState" not in state:
            raise RuntimeError("Installed helper did not journal the real Bridge's host changes")
        verify_bridge_crash_guard(
            namespace, broker, tun_id, run_id, ports, bridge, route_id, parent_id, original_probe, dns_state, first,
        )
        verify_bridge_restart_guard(
            namespace, broker, tun_id, run_id, ports, bridge, route_id, parent_id, original_probe, first, state,
        )
    finally:
        for lease_id in (run_id, route_id, tun_id, parent_id):
            stop_lease_twice(broker, lease_id)
    assert_bridge_cleanup(namespace, ports, physical, keys, baseline, bridge, run_id, route_id, tun_id, parent_id, dns_state)


def verify_marked_proxy_policy_admission(namespace, broker, dns_state):
    # Run through the installed privileged broker, not a directly launched CIADPI binary.
    helper = runpy.run_path(HELPER)
    proxy_id, tun_id, rejected_id = (str(uuid.uuid4()) for _ in range(3))
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1", 0))
        port = reservation.getsockname()[1]
    proxy = {
        "version": 1, "mode": "byedpi", "runtimeVersion": helper["BYEDPI_VERSION"],
        "sourceCommit": helper["BYEDPI_SOURCE_COMMIT"], "patchSha256": helper["BYEDPI_PATCH_SHA256"],
        "socketMark": helper["FWMARK"], "listenPort": port, "arguments": [],
    }
    tun = {
        "version": 1, "mode": "singbox-tun", "interfaceName": "ozero-sbox",
        "addresses": ["10.89.0.1/30", "fd89::1/126"], "mtu": 1280,
    }
    try:
        if start_lease(broker, proxy_id, proxy).get("ok") is not True:
            raise RuntimeError("Installed marked ByeDPI process did not start")
        if start_lease(broker, rejected_id, tun).get("ok") is not False:
            raise RuntimeError("Policy TUN unexpectedly admitted an undisclosed ByeDPI process")
        assert_state_absent(rejected_id)
        if start_lease(broker, tun_id, dict(tun, byeDpiLeaseId=proxy_id)).get("ok") is not True:
            raise RuntimeError("Policy TUN did not admit its exact marked ByeDPI lease")
        state = helper["read_state"](tun_id)
        if not state or state.get("byeDpiUuid") != proxy_id:
            raise RuntimeError("The installed policy TUN did not persist the marked process identity")
        verify_classifier_exit_retains_protection(namespace, broker, tun_id, port, dns_state)
    finally:
        for lease_id in (tun_id, rejected_id, proxy_id):
            stop_lease_twice(broker, lease_id)
    assert_state_absent(tun_id, rejected_id, proxy_id)
    assert_interface_absent(namespace, "ozero-sbox")
    print("OZERO_INSTALLED_BYEDPI_POLICY_LEASE_OK", flush=True)


def verify_cancelled_route_cleanup(namespace, broker, calls, block, entered, release, dns_state):
    baseline = network_policy_state(namespace)
    cancelled_route_id = str(uuid.uuid4())
    block.touch()
    cancel_request_id = broker.send_request("start", cancelled_route_id, route_plan())
    wait_for_file(entered)
    assert_network_state(namespace, clean=False)
    if not dns_state.exists():
        raise RuntimeError("The controlled DNS operation did not apply its simulated state")
    cancel_response_id = cancel_pending_start(broker, cancelled_route_id, route_plan(), release)
    responses = {}
    while not {cancel_request_id, cancel_response_id}.issubset(responses):
        frame = broker.read_frame()
        if frame.get("requestId") in {cancel_request_id, cancel_response_id}:
            responses[frame["requestId"]] = frame
    if responses[cancel_request_id].get("ok") is not False:
        raise RuntimeError("A pending installed route start was not cancelled")
    if responses[cancel_response_id].get("ok") is not True:
        raise RuntimeError("Cancelled installed route start did not complete rollback")
    assert_network_state(namespace, clean=True)
    assert_policy_restored(namespace, baseline)
    assert_state_absent(cancelled_route_id)
    if dns_state.exists():
        raise RuntimeError("Cancelled route start left simulated DNS state after rollback")
    cancel_calls = read_dns_calls(calls)
    if ["revert", "ozero-fptn"] not in cancel_calls:
        raise RuntimeError("Cancelled route start did not revert DNS on its tunnel interface")
    block.unlink()
    entered.unlink(missing_ok=True)
    release.unlink(missing_ok=True)


def verify_failed_route_cleanup(namespace, broker, calls, fail_domain, dns_state):
    baseline = network_policy_state(namespace)
    failed_route_id = str(uuid.uuid4())
    fail_domain.touch()
    failed = start_lease(broker, failed_route_id, route_plan())
    if failed.get("ok") is not False:
        raise RuntimeError("Installed helper unexpectedly accepted the injected DNS failure")
    assert_network_state(namespace, clean=True)
    assert_policy_restored(namespace, baseline)
    assert_state_absent(failed_route_id)
    if dns_state.exists():
        raise RuntimeError("Failed route start left simulated DNS state after rollback")
    failure_calls = read_dns_calls(calls)
    if ["revert", "ozero-fptn"] not in failure_calls:
        raise RuntimeError("Failed route start did not revert DNS after partial application")
    fail_domain.unlink()


def verify_installed_helper_package():
    if not Path(HELPER).is_file() or not os.access(HELPER, os.X_OK):
        raise RuntimeError("Installed Debian network helper is unavailable")
    helper_owner = subprocess.run(["dpkg-query", "-S", HELPER], check=True, capture_output=True, text=True)
    package_name = helper_owner.stdout.partition(":")[0]
    if not package_name or helper_owner.stdout.strip() != package_name + ": " + HELPER:
        raise RuntimeError("Network helper is not provided by one installed Debian package")
    package_status = subprocess.run(
        ["dpkg-query", "-W", "-f=${Status}", package_name],
        check=True,
        capture_output=True,
        text=True,
    )
    if package_status.stdout != "install ok installed":
        raise RuntimeError("Installed Debian helper package is not in the installed state")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    arguments = parser.parse_args()
    if os.geteuid() != 0 or arguments.owner_uid <= 0:
        raise RuntimeError("Run this smoke as root with the invoking user's UID")
    verify_installed_helper_package()
    verify_installed_ipv4_only_warp_validation()

    namespace = "ozero-deb-cleanup-" + uuid.uuid4().hex[:12]
    subprocess.run([IP, "netns", "add", namespace], check=True, timeout=10)
    try:
        with ExitStack() as cleanup_stack:
            temporary = cleanup_stack.enter_context(tempfile.TemporaryDirectory(prefix="ozero-deb-cleanup-"))
            run_ip(namespace, "link", "set", "lo", "up")
            directory = Path(temporary)
            os.chmod(directory, 0o755)
            calls, block, entered, release, fail_domain, dns_state, shim = write_resolvectl_shim(directory)
            broker = start_broker(namespace, arguments.owner_uid, shim)
            register_broker_cleanup(cleanup_stack, broker, release)
            verify_marked_proxy_policy_admission(namespace, broker, dns_state)
            verify_quiesced_classifier_ignores_rebound_port(namespace, broker, dns_state)
            verify_installed_bridge_classifier_restart(namespace, broker, dns_state)
            tunnel_id = str(uuid.uuid4())
            tunnel = start_lease(
                broker,
                tunnel_id,
                {"version": 1, "mode": "fptn-tun", "interfaceName": "ozero-fptn"},
            )
            if tunnel.get("ok") is not True:
                raise RuntimeError("Installed helper did not create its isolated test TUN")
            run_ip(namespace, "link", "set", "dev", "ozero-fptn", "mtu", "1500", "up")
            verify_route_conflict_is_non_destructive(namespace, broker)

            verify_cancelled_route_cleanup(namespace, broker, calls, block, entered, release, dns_state)
            verify_failed_route_cleanup(namespace, broker, calls, fail_domain, dns_state)

            baseline = network_policy_state(namespace)
            active_route_id = str(uuid.uuid4())
            active = start_lease(broker, active_route_id, route_plan())
            if active.get("ok") is not True:
                raise RuntimeError("Installed helper could not activate the isolated route plan")
            assert_network_state(namespace, clean=False)
            if not dns_state.exists():
                raise RuntimeError("Installed helper did not apply the active route lease DNS settings")
            stop_lease_twice(broker, active_route_id)
            assert_network_state(namespace, clean=True)
            assert_policy_restored(namespace, baseline)
            assert_state_absent(active_route_id)
            if dns_state.exists():
                raise RuntimeError("Repeated stop left simulated DNS state after route cleanup")
            if ["revert", "ozero-fptn"] not in read_dns_calls(calls):
                raise RuntimeError("Repeated stop did not restore DNS for the active route lease")

            eof_route_id = str(uuid.uuid4())
            eof_active = start_lease(broker, eof_route_id, route_plan())
            if eof_active.get("ok") is not True:
                raise RuntimeError("Installed helper could not activate the EOF cleanup route plan")
            assert_network_state(namespace, clean=False)
            if not dns_state.exists():
                raise RuntimeError("Installed helper did not apply DNS before broker EOF cleanup")
            close_broker(broker, release)
            assert_network_state(namespace, clean=True)
            assert_policy_restored(namespace, baseline)
            assert_state_absent(eof_route_id, tunnel_id)
            assert_interface_absent(namespace, "ozero-fptn")
            if dns_state.exists():
                raise RuntimeError("Broker EOF cleanup left simulated DNS state behind")
            if ["revert", "ozero-fptn"] not in read_dns_calls(calls):
                raise RuntimeError("Broker EOF cleanup did not restore DNS for the active route lease")
    finally:
        subprocess.run([IP, "netns", "del", namespace], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    print("OZERO_LINUX_DEB_HELPER_CLEANUP_OK")


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print("Installed Debian helper cleanup smoke failed: " + type(failure).__name__ + ": " + str(failure))
        raise
