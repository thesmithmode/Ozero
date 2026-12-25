"""Native FPTN startup-scope feasibility, never an unrestricted user/mark exception.

Executed only in the controlled upstream-peer CI fixture. No actual provider,
system settings or persistent host firewall changes. The test proves the
pre-exec gate boundary; it does not enable the application's startup switch.
"""
from contextlib import ExitStack, contextmanager
import hashlib
import json
import os
from pathlib import Path
import runpy
import secrets
import select
import shutil
import signal
import subprocess
import tempfile
import time

TABLE = "ozero_fptn_scoped_startup"
OBSERVER = "ozero_fptn_scope_observer"
TAG = 0x40000000 | 438
PROBE = r"""
import errno, hashlib, http.client, socket, sys
host, port, expected, mark, protocol = sys.argv[1:]
port, mark = int(port), int(mark)
if expected.startswith("sha256:"):
    connection = http.client.HTTPConnection(host, port, timeout=8)
    try:
        connection.request("GET", "/")
        response = connection.getresponse()
        if response.status != 200 or hashlib.sha256(response.read()).hexdigest() != expected[7:]:
            raise RuntimeError("Wrong isolated peer response")
    finally:
        connection.close()
else:
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM if protocol == "udp" else socket.SOCK_STREAM) as client:
        client.settimeout(.6)
        if mark:
            client.setsockopt(socket.SOL_SOCKET, getattr(socket, "SO_MARK", 36), mark)
        try:
            client.connect((host, port))
            if protocol == "udp":
                client.send(b"isolated forbidden probe")
            elif expected == "blocked":
                raise RuntimeError("An ordinary socket reached a protected endpoint")
        except socket.timeout:
            if expected != "blocked":
                raise
        except OSError as failure:
            if expected != "blocked" or failure.errno not in {
                errno.EACCES, errno.EPERM, errno.ENETUNREACH, errno.EHOSTUNREACH,
                errno.ECONNREFUSED, errno.ETIMEDOUT, errno.ECONNRESET,
            }:
                raise
"""
BARRIER = r"""
import os, subprocess, sys
path = next(line[3:].strip() for line in open('/proc/self/cgroup') if line.startswith('0::'))
print(str(os.getpid()) + '\t' + path, flush=True)

def read_exact(token):
    # Never prefetch the JSON startup request that belongs to the subsequent
    # native process, even if the parent writes both messages in one pipe write.
    if b''.join(os.read(0, 1) for _ in token) != token:
        raise RuntimeError("Scoped FPTN startup was not authorized")

read_exact(b'check\n')
program, host, other_host, port = sys.argv[1:5]
# Same UID AND already-admitted socket cgroup, but wrong destination, port,
# or protocol. These synthetic probes must still be denied by the exact scope.
for address, target_port, protocol in (
    (host, str(int(port) + 1), "tcp"), (host, port, "udp"), (other_host, port, "tcp"),
):
    subprocess.run(
        [*sys.argv[5:-1], "/usr/bin/python3", "-I", "-B", "-c", program,
         address, target_port, "blocked", "0", protocol],
        check=True, timeout=5, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
    )
print("scope-negatives-complete", flush=True)
read_exact(b'go\n')
os.execve(sys.argv[5], sys.argv[5:], {
    "PATH": "/usr/sbin:/usr/bin:/sbin:/bin",
    "LD_LIBRARY_PATH": os.path.dirname(sys.argv[-1]),
    "LC_ALL": "C.UTF-8",
})
"""


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


class PrivateNetwork:
    def __init__(self, name):
        self.path = Path("/run/netns") / name
        self.inode = self.path.stat().st_ino
        require(self.inode != Path("/proc/self/ns/net").stat().st_ino, "Expected an independent test netns")

    def command(self, *args):
        require(self.path.stat().st_ino == self.inode, "The disposable network namespace changed")
        # Unlike ip netns exec, NET-only nsenter preserves the real host cgroup2
        # filesystem required by the nft userspace cgroup selector lookup.
        return ["/usr/bin/nsenter", "--net=" + str(self.path), "--", *map(str, args)]

    def nft(self, *args, data=None):
        return subprocess.run(self.command("/usr/sbin/nft", *args), input=data,
                              capture_output=True, text=True, check=True, timeout=10).stdout


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


@contextmanager
def immutable_runner(source):
    source = Path(source)
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-immutable-") as temporary:
        directory = Path(temporary)
        directory.chmod(0o755)
        for original, mode in ((source, 0o555), (source.with_name("libfptn_desktop_host.so"), 0o444)):
            require(original.is_file() and not original.is_symlink(), "Missing exact FPTN runtime artifact")
            target = directory / original.name
            shutil.copyfile(original, target)
            target.chmod(mode)
            require(target.stat().st_uid == 0 and sha256(original) == sha256(target),
                    "Root-owned FPTN runtime copy differs")
        yield directory / source.name


def probe(network, user, host, port, expected, *, mark=0, protocol="tcp"):
    argv = ["/usr/bin/python3", "-I", "-B", "-c", PROBE,
            host, str(port), expected, str(mark), protocol]
    if user is not None:
        argv = ["/usr/bin/setpriv", "--reuid", str(user.pw_uid), "--regid", str(user.pw_gid),
                "--clear-groups", "--no-new-privs", "--", *argv]
    subprocess.run(network.command(*argv), check=True, timeout=12,
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def observe_physical_peer(network, server_ip, target_ip, port, http_port):
    network.nft("-f", "-", data=f"""
create table inet {OBSERVER}
add counter inet {OBSERVER} bootstrap
add counter inet {OBSERVER} forbidden
add counter inet {OBSERVER} direct_http
add chain inet {OBSERVER} input {{ type filter hook input priority -10; policy accept; }}
add rule inet {OBSERVER} input iifname "s0" ip daddr {server_ip} tcp dport {port} counter name bootstrap
add rule inet {OBSERVER} input iifname "s0" ip daddr {server_ip} tcp dport {port+1} counter name forbidden
add rule inet {OBSERVER} input iifname "s0" ip daddr {server_ip} udp dport {port} counter name forbidden
add rule inet {OBSERVER} input iifname "s0" ip daddr {target_ip} tcp dport {port} counter name forbidden
add rule inet {OBSERVER} input iifname "s0" ip daddr {target_ip} tcp dport {http_port} counter name direct_http
""")


def observed_packets(network):
    rows = json.loads(network.nft("-j", "list", "table", "inet", OBSERVER))["nftables"]
    counts = {}
    for row in rows:
        if "counter" not in row:
            continue
        item = row["counter"]
        name, packets = item["name"], item["packets"]
        require(type(packets) is int and packets >= 0 and name not in counts, "Unexpected packet counter")
        counts[name] = packets
    require(set(counts) == {"bootstrap", "forbidden", "direct_http"}, "Missing independent physical peer counters")
    return counts


class ScopedPacketGate:
    def __init__(self, network, canonical_snapshot):
        self.network = network
        self.owner = "owner_" + secrets.token_hex(16)
        self.scope = None
        self.canonical_snapshot = canonical_snapshot
        self.expected = None
        lines = [
            f"create table inet {TABLE}",
            f"add chain inet {TABLE} {self.owner}",
            f"add chain inet {TABLE} output {{ type filter hook output priority 100; policy drop; }}",
            f"add chain inet {TABLE} forward {{ type filter hook forward priority 100; policy drop; }}",
            f"add chain inet {TABLE} final_egress {{ type filter hook postrouting priority 300; policy drop; }}",
            f'add rule inet {TABLE} output oifname "lo" accept',
            f'add rule inet {TABLE} final_egress oifname "lo" accept',
        ]
        network.nft("-f", "-", data="\n".join(lines) + "\n")
        self.expected = self.snapshot()
        require(len(self.expected[1]) == 7, "Unexpected deny-only FPTN gate shape")

    def authorize_scope(self, uid, server_ip, port, scope_path, scope_inode):
        require(self.scope is None, "Another startup scope is already authorized")
        self.verify()
        # The deny-only table predates the process scope; add only the exact
        # permitted native path in a single transaction with no guard gap.
        lines = [
            # skuid prior to socket-cgroup expression is necessary on Linux 5.15
            # for a missing local socket. Neither selector is an independent allow.
            f'add rule inet {TABLE} output meta skuid {uid} socket cgroupv2 level 2 "{scope_path}" '
            f'ip daddr {server_ip} tcp dport {port} meta mark 0 meta mark set {TAG} accept',
            f'add rule inet {TABLE} final_egress oifname "c0" ip daddr {server_ip} tcp dport {port} '
            f'meta mark {TAG} meta mark set 0 accept',
        ]
        self.network.nft("-f", "-", data="\n".join(lines) + "\n")
        self.scope = scope_path, scope_inode
        self.expected = self.snapshot()
        require(len(self.expected[1]) == 9, "Unexpected scoped FPTN gate shape")

    def snapshot(self):
        data = json.loads(self.network.nft("-j", "list", "table", "inet", TABLE))["nftables"]
        entries = [row for row in data if "metainfo" not in row]
        tables = [row["table"] for row in entries if "table" in row]
        require(len(tables) == 1 and tables[0]["name"] == TABLE and
                any(row.get("chain", {}).get("name") == self.owner for row in entries), "Gate owner changed")
        text = self.network.nft("-a", "list", "table", "inet", TABLE)
        if self.scope is None:
            return tables[0]["handle"], entries, text
        return tables[0]["handle"], *self.canonical_snapshot(entries, text, *self.scope, expected_selectors=1)

    def verify(self):
        require(self.snapshot() == self.expected, "Scoped FPTN gate changed")

    def allow_ready_tun(self, name):
        require(name == "ozero-fptn", "Unexpected scoped tunnel interface")
        self.verify()
        self.network.nft("-f", "-", data="".join(
            f'add rule inet {TABLE} {chain} oifname "{name}" accept\n'
            for chain in ("output", "final_egress")))
        self.expected = self.snapshot()
        require(len(self.expected[1]) == 11, "Unexpected scoped FPTN tunnel permissions")

    def revoke_permissions(self):
        if self.scope is None:
            return
        self.verify()
        rules = [entry["rule"] for entry in self.expected[1] if "rule" in entry]
        loopback = [{"match": {"op": "==", "left": {"meta": {"key": "oifname"}}, "right": "lo"}},
                    {"accept": None}]
        kept = [rule for rule in rules if rule["expr"] == loopback]
        require({rule["chain"] for rule in kept} == {"output", "final_egress"} and len(kept) == 2,
                "The scoped gate loopback baseline changed")
        retire = [rule for rule in rules if rule not in kept]
        require(len(retire) in {2, 4}, "Unexpected scoped permission count")
        self.network.nft("-f", "-", data="".join(
            f'delete rule inet {TABLE} {rule["chain"]} handle {rule["handle"]}\n' for rule in retire))
        self.scope = None
        self.expected = self.snapshot()
        require(len(self.expected[1]) == 7, "The scoped gate did not return to deny-only")

    def close(self):
        if self.expected is not None:
            self.verify()
            self.network.nft("delete", "table", "inet", "handle", str(self.expected[0]))
            self.expected = None


class ScopedChild:
    def __init__(self, network, runner, user, helpers, server_ip, target_ip, port):
        self.unit = "ozero-fptn-attempt-" + secrets.token_hex(16) + ".scope"
        self.helpers = helpers
        self.network_inode = network.inode
        self.process = None
        self.pidfd = None
        self.invocation = None
        self.scope = None
        check = subprocess.run(["/usr/bin/systemctl", "show", "--property=LoadState", "--value", self.unit],
                               capture_output=True, text=True, timeout=8)
        require(check.stdout.strip() == "not-found", "Expected fresh FPTN scope")
        try:
            # systemd-run and the barrier retain the exact same PID until exec.
            # A net-only namespace switch does not change the host PID or sysfs.
            self.process = subprocess.Popen(
                ["/usr/bin/systemd-run", "--scope", "--quiet", "--system", "--no-ask-password", "--collect",
                 "--unit=" + self.unit, "--slice=system.slice", "--",
                 *network.command("/usr/bin/python3", "-I", "-B", "-u", "-c", BARRIER,
                                  PROBE, server_ip, target_ip, str(port), "/usr/bin/setpriv", "--reuid", str(user.pw_uid), "--regid", str(user.pw_gid),
                                  "--clear-groups", "--no-new-privs", "--", runner)],
                stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
                start_new_session=True,
            )
            self.pidfd = os.pidfd_open(self.process.pid)
            require(select.select([self.process.stdout], [], [], 15)[0], "FPTN pre-exec scope receipt timed out")
            receipt = self.process.stdout.readline(512).decode("ascii").strip()
            _, path, self.invocation, inode = helpers["require_owned_scope"](
                receipt, self.process.pid, self.unit, expected_network_inode=network.inode)
            self.scope = path, inode
        except BaseException:
            self.close()
            raise

    def check_inside_scope_negatives(self):
        self.process.stdin.write(b"check\n")
        self.process.stdin.flush()
        require(select.select([self.process.stdout], [], [], 18)[0] and
                self.process.stdout.readline(256).strip() == b"scope-negatives-complete",
                "Same-scope wrong endpoint/protocol rejection failed")
        _, path, invocation, inode = self.helpers["require_owned_scope"](
            str(self.process.pid) + "\t/" + self.scope[0], self.process.pid, self.unit,
            expected_network_inode=self.network_inode)
        require((path, inode) == self.scope and invocation == self.invocation,
                "Scope membership changed after the negative control")

    def start(self, request):
        self.process.stdin.write(b"go\n" + json.dumps(request).encode("ascii") + b"\n")
        self.process.stdin.flush()

    def kill(self):
        signal.pidfd_send_signal(self.pidfd, signal.SIGKILL)
        require(self.process.wait(timeout=10) == -signal.SIGKILL, "Expected exact synthetic FPTN child SIGKILL")

    def close(self):
        if self.process is None:
            return
        with ExitStack() as stack:
            stack.callback(self.process.stdout.close)
            if not self.process.stdin.closed:
                stack.callback(self.process.stdin.close)
            if self.pidfd is not None:
                stack.callback(os.close, self.pidfd)
                if self.process.poll() is None:
                    try:
                        signal.pidfd_send_signal(self.pidfd, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
            if self.process.poll() is None:
                self.process.kill()
            self.process.wait(timeout=10)
            if self.invocation is not None:
                path = Path("/sys/fs/cgroup") / self.scope[0]
                if path.exists():
                    metadata = self.helpers["scope_metadata"](self.unit)
                    require(metadata["InvocationID"] == self.invocation and
                            metadata["ControlGroup"] == "/" + self.scope[0] and
                            path.stat().st_ino == self.scope[1], "FPTN scope identity changed during cleanup")
                    subprocess.run(["/usr/bin/systemctl", "stop", self.unit], check=True, timeout=10,
                                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                    require(not path.exists() or not (path / "cgroup.procs").read_text().strip(),
                            "Owned FPTN scope still has running processes")
        self.process = None


def reject_plain_bootstrap(network, user, peer, lab):
    probe(network, user, lab.SERVER_IP, lab.PORT, "blocked")
    probe(network, user, lab.SERVER_IP, lab.PORT + 1, "blocked")
    probe(network, user, lab.SERVER_IP, lab.PORT, "blocked", protocol="udp")
    probe(network, None, lab.SERVER_IP, lab.PORT, "blocked", mark=TAG)
    probe(network, user, lab.TARGET_IP, lab.HTTP_PORT, "blocked")
    require(observed_packets(peer)["forbidden"] == 0, "An unauthorized physical endpoint received packets")


def run_scoped_startup(lab, client_ns, server_ns, runner, user, username, password, fingerprint, expected):
    helpers = runpy.run_path(str(Path(__file__).resolve().parents[2] / "scoped_packet_identity.py"))
    client, peer = PrivateNetwork(client_ns), PrivateNetwork(server_ns)
    require(client.inode != peer.inode and os.geteuid() == 0 and user.pw_uid > 0,
            "Scoped FPTN test must use private namespaces and a non-root runtime")
    digest = "sha256:" + sha256(expected)
    with ExitStack() as stack:
        trusted = stack.enter_context(immutable_runner(runner))
        index = lab.prepare_owned_tun(client_ns, user)
        stack.callback(lab.retire_owned_tun, client_ns, index)
        # Deliberate physical fallback path: the test must fail without the gate.
        lab.ip(client_ns, "route", "add", lab.TARGET_IP + "/32", "via", lab.SERVER_IP, "dev", "c0", "metric", "500")
        stack.callback(lab.ip, client_ns, "route", "del", lab.TARGET_IP + "/32", "via", lab.SERVER_IP,
                       "dev", "c0", "metric", "500")
        observe_physical_peer(peer, lab.SERVER_IP, lab.TARGET_IP, lab.PORT, lab.HTTP_PORT)
        stack.callback(peer.nft, "delete", "table", "inet", OBSERVER)
        probe(client, user, lab.SERVER_IP, lab.PORT, "allowed")
        probe(client, user, lab.TARGET_IP, lab.HTTP_PORT, digest)
        gate = ScopedPacketGate(client, helpers["canonical_scope_snapshot"])
        stack.callback(gate.close)
        before = observed_packets(peer)
        require(before["bootstrap"] > 0 and before["direct_http"] > 0, "Physical positive controls not observed")
        reject_plain_bootstrap(client, user, peer, lab)
        require(observed_packets(peer) == before, "Physical peer reached before any scope allocation")
        child = ScopedChild(client, trusted, user, helpers, lab.SERVER_IP, lab.TARGET_IP, lab.PORT)
        stack.callback(child.close)
        stack.callback(gate.revoke_permissions)
        gate.verify()
        gate.authorize_scope(user.pw_uid, lab.SERVER_IP, lab.PORT, *child.scope)
        reject_plain_bootstrap(client, user, peer, lab)
        require(observed_packets(peer) == before, "Outside-scope packet reached the physical peer before startup")
        child.check_inside_scope_negatives()
        require(observed_packets(peer) == before, "Same-scope wrong endpoint or protocol reached the physical peer")
        print("OZERO_FPTN_SCOPED_EXACT_ENDPOINT_NEGATIVES_OK", flush=True)
        child.start({"version": 1, "serverHost": lab.SERVER_IP, "serverPort": lab.PORT, "sni": lab.SNI,
                     "md5Fingerprint": fingerprint, "username": username, "password": password,
                     "interfaceName": lab.TUN, "mtu": lab.TUN_MTU})
        ready = lab.event(child.process)
        require(ready.get("event") == "READY" and ready.get("interfaceName") == lab.TUN,
                "Scoped native FPTN failed its real upstream handshake")
        lab.require_unprivileged_attachment(child.process, trusted, client_ns, user)
        lab.require_configured_tun(client_ns, index)
        require(observed_packets(peer)["bootstrap"] > before["bootstrap"], "Scoped native bootstrap was not exercised")
        require(observed_packets(peer)["direct_http"] == before["direct_http"], "Physical decoy delivered during bootstrap")
        gate.allow_ready_tun(lab.TUN)
        lab.ip(client_ns, "route", "add", lab.TARGET_IP + "/32", "dev", lab.TUN, "metric", "100")
        before_rx, before_tx = lab.link_stats(client_ns)
        probe(client, user, lab.TARGET_IP, lab.HTTP_PORT, digest)
        after_rx, after_tx = lab.link_stats(client_ns)
        require(after_rx > before_rx and after_tx > before_tx and
                observed_packets(peer)["direct_http"] == before["direct_http"], "Actual FPTN traffic did not use only the TUN")
        print("OZERO_FPTN_SCOPED_BOOTSTRAP_UNPRIVILEGED_TRAFFIC_OK", flush=True)
        child.kill()
        # The deleted scope can be printed as its numeric inode. Prove exact
        # ownership and revoke both native and TUN permissions atomically,
        # while the independent default-deny gate remains.
        gate.revoke_permissions()
        gate.verify()
        lab.ip(client_ns, "route", "del", lab.TARGET_IP + "/32", "dev", lab.TUN, "metric", "100")
        route = json.loads(lab.ip(client_ns, "-j", "route", "get", lab.TARGET_IP).stdout)
        require(route[0]["dev"] == "c0", "Physical fallback was not exposed to the retained packet gate")
        # Let already in-flight synthetic peer packets settle; all further
        # probes must be blocked by the deny-only gate and independent ingress counters.
        time.sleep(.15)
        after_death = observed_packets(peer)
        reject_plain_bootstrap(client, user, peer, lab)
        require(observed_packets(peer) == after_death, "Physical packet escaped after scoped native death")
        print("OZERO_FPTN_SCOPED_SIGKILL_RETAINED_PACKET_GUARD_OK", flush=True)
        gate.close()
        probe(client, user, lab.SERVER_IP, lab.PORT, "allowed")
        probe(client, user, lab.TARGET_IP, lab.HTTP_PORT, digest)
        restored = observed_packets(peer)
        require(restored["bootstrap"] > after_death["bootstrap"] and restored["direct_http"] > after_death["direct_http"],
                "Explicit scoped guard Stop failed to restore physical traffic")
    print("OZERO_FPTN_SCOPED_STARTUP_RESTORE_OK", flush=True)
