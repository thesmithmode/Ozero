#!/usr/bin/python3
"""Installed FPTN classifier lab, native pinned upstream peer and no external network."""
import argparse
import base64
from contextlib import ExitStack
import functools
import hashlib
import ipaddress
import json
import os
from pathlib import Path
import pwd
import queue
import runpy
import secrets
import select
import signal
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from types import SimpleNamespace

policy = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_policy.py"))))
native_path = Path(__file__).parent / "native/fptn/real_peer_smoke.py"
native = SimpleNamespace(**runpy.run_path(str(native_path)))
lab, require, RUN = policy.lab, policy.require, policy.RUN
PEER, CLIENT, DESTINATION = "192.0.2.130", "192.0.2.129", "203.0.113.10"
PORT, HTTP_PORT, SNI = 4430, 18080, "example.test"


def serve_http(listener):
    client, source = listener.accept()
    with client, client.makefile("rb") as stream:
        client.settimeout(10)
        require(stream.readline(256) == b"GET /ozero-vpn-smoke HTTP/1.1\r\n",
                "Unexpected isolated FPTN marker request")
        for _ in range(32):
            if stream.readline(2048) == b"\r\n":
                break
        else:
            raise RuntimeError("Malformed isolated FPTN marker headers")
        address = str(ipaddress.IPv4Address(source[0]))
        body = b"fptn-physical" if address == CLIENT else b"fptn-tunnel"
        client.sendall(b"HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Length: %d\r\n\r\n%s"
                       % (len(body), body))
        print(body.decode("ascii") + ":" + address, flush=True)


def serve_markers():
    require(os.geteuid() != 0, "The isolated FPTN marker peer must be unprivileged")
    with ExitStack() as stack:
        listener = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
        listener.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        listener.bind((DESTINATION, HTTP_PORT))
        listener.listen(8)
        dns = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_DGRAM))
        dns.bind((policy.DNS, 53))
        print("ready", flush=True)
        while True:
            readable, _, _ = select.select([listener, dns], [], [], 300)
            require(readable, "Isolated FPTN marker peer timed out")
            for ready in readable:
                if ready == listener:
                    serve_http(listener)
                else:
                    packet, source = dns.recvfrom(2048)
                    resolved = set()
                    reply = policy.policy_dns_answer(packet, resolved)
                    dns.sendto(reply, source)
                    if DESTINATION in resolved:
                        print("dns:" + str(ipaddress.IPv4Address(source[0])), flush=True)


def start_markers(stack, namespace, user):
    process = subprocess.Popen(
        [*lab.netns(namespace), "/usr/sbin/runuser", "-u", user.pw_name, "--", *RUN, "-c",
         'import runpy,sys; runpy.run_path(sys.argv[1])["serve_markers"]()', str(Path(__file__).resolve())],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
    )
    stack.callback(process.stdout.close)
    stack.callback(lab.stop_process, process)
    require(select.select([process.stdout], [], [], 10)[0] and process.stdout.readline() == "ready\n",
            "Isolated FPTN marker peer did not start")
    return process


def create_peer(stack, namespace, root, server, passwd, user):
    key, cert, users = root / "server.key", root / "server.crt", root / "users.list"
    native.command(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                    "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=" + SNI])
    username, password = "testuser", secrets.token_hex(24)
    subprocess.run([passwd, "--add-user", username, "--userfile", str(users)],
                   input=(password + "\n" + password + "\n").encode(), stdout=subprocess.DEVNULL,
                   stderr=subprocess.DEVNULL, check=True, timeout=20)
    require(users.is_file() and users.stat().st_size > 0, "Synthetic FPTN user was not created")
    fingerprint = hashlib.md5(ssl.PEM_cert_to_DER_cert(cert.read_text()), usedforsecurity=False).hexdigest()
    token = {
        "version": 1, "username": username, "password": password,
        "servers": [{"name": "isolated", "host": PEER, "port": PORT, "md5_fingerprint": fingerprint}],
    }
    token_path = policy.LAB / "fptn-token"
    token_path.write_text("fptn:" + base64.b64encode(json.dumps(token).encode()).decode("ascii"))
    os.chown(token_path, 0, user.pw_gid)
    token_path.chmod(0o640)
    shims = root / "shims"
    shims.mkdir()
    for name in ("systemctl", "sysctl"):
        shim = shims / name
        shim.write_text("#!/bin/sh\nexit 0\n")
        shim.chmod(0o755)
    # Same service/sysctl isolation as the existing real-peer native host test.
    peer = native.spawn(native.inside(
        namespace, "unshare", "--mount", "--propagation", "private", "--",
        *RUN, str(native_path), "--isolated-server", shims, server,
        "--server-key=" + str(key), "--server-crt=" + str(cert),
        "--out-network-interface=lab1", "--server-port=" + str(PORT),
        "--tun-interface-name=fptn0", "--userfile=" + str(users), "--data-dir=" + str(root),
        "--enable-detect-probing=false", "--enable-domain-blacklist-filter=false",
        "--enable-ads-filter=false", "--enable-torrent-filter=false",
        "--enable-spam-filter=false", "--use-remote-server-auth=false",
    ))
    stack.callback(native.reap, peer)
    native.wait_listener(namespace, peer, PORT)
    return peer


def exact_native_child(namespace, uid, launcher):
    """Admit exactly one child of the installed launcher in the synthetic namespace."""
    candidates = []
    for field in lab.command("/usr/sbin/ip", "netns", "pids", namespace).split():
        pid = int(field)
        try:
            executable = Path(os.readlink(f"/proc/{pid}/exe"))
            if executable.name != "fptn-desktop-host" or not executable.parent.name.startswith("ozero-fptn-"):
                continue
            status = dict(line.split(":", 1) for line in Path(f"/proc/{pid}/status").read_text().splitlines()
                          if ":" in line)
            if int(status["Uid"].split()[0]) != uid:
                continue
            parent = int(status["PPid"])
            if Path(os.readlink(f"/proc/{parent}/exe")).resolve() != Path(launcher).resolve():
                continue
            if os.stat(f"/proc/{pid}/ns/net").st_ino != os.stat(f"/proc/{parent}/ns/net").st_ino:
                continue
            candidates.append(pid)
        except FileNotFoundError:
            continue
    require(len(candidates) == 1, "Expected exactly one owned synthetic FPTN native child")
    return candidates[0]


def verify_unprivileged_native_tun(namespace, user, launcher, cycle):
    pid = exact_native_child(namespace, user.pw_uid, launcher)
    status = dict(line.split(":", 1) for line in Path(f"/proc/{pid}/status").read_text().splitlines()
                  if ":" in line)
    require(list(map(int, status["Uid"].split())) == [user.pw_uid] * 4 and
            int(status["CapEff"].strip(), 16) == 0 and int(status["CapPrm"].strip(), 16) == 0,
            "FPTN runner did not remain unprivileged")
    descriptors = []
    for path in Path(f"/proc/{pid}/fd").iterdir():
        try:
            if os.readlink(path) == "/dev/net/tun":
                descriptors.append(path.name)
        except FileNotFoundError:
            continue
    require(len(descriptors) == 1, "FPTN runner did not own exactly one actual TUN descriptor")
    fdinfo = Path(f"/proc/{pid}/fdinfo/{descriptors[0]}").read_text().splitlines()
    require(any(line.startswith("iff:") and line.split(":", 1)[1].strip() == "ozero-fptn" for line in fdinfo),
            "FPTN runner did not attach its precreated named TUN")
    links = json.loads(native.ip(namespace, "-j", "address", "show", "dev", "ozero-fptn").stdout)
    require(len(links) == 1 and links[0]["ifname"] == "ozero-fptn" and links[0]["mtu"] == 1420
            and "UP" in links[0]["flags"], "FPTN root-configured TUN state is incomplete")
    addresses = {(str(ipaddress.ip_address(row["local"])), row["prefixlen"])
                 for row in links[0]["addr_info"] if row["scope"] == "global"}
    require(addresses == {("10.0.0.1", 32), ("fd00::1", 126)},
            "FPTN root-configured TUN addresses changed")
    states = []
    for path in lab.deb.STATE_DIRECTORY.glob("*.json"):
        value = json.loads(path.read_text())
        if value.get("mode") == "fptn-tun":
            states.append(value)
    require(len(states) == 1 and states[0]["phase"] == "active" and states[0]["uid"] == user.pw_uid
            and states[0]["interfaceName"] == "ozero-fptn" and states[0]["linkIndex"] == links[0]["ifindex"],
            "FPTN native TUN did not match its root-owned active helper lease")
    require(exact_native_child(namespace, user.pw_uid, launcher) == pid,
            "FPTN native runner changed during TUN proof")
    receipt = policy.LAB / f"fptn-tun-proof-{cycle}"
    temporary = receipt.with_suffix(".tmp")
    with temporary.open("x") as stream:
        stream.write("verified\n")
    temporary.chmod(0o644)
    os.link(temporary, receipt, follow_symlinks=False)
    temporary.unlink()
    print("OZERO_INSTALLED_FPTN_NATIVE_UNPRIVILEGED_TUN_OK", flush=True)


def kill_exact_child(namespace, uid, launcher):
    pid = exact_native_child(namespace, uid, launcher)
    fd = os.pidfd_open(pid)
    try:
        require(exact_native_child(namespace, uid, launcher) == pid, "FPTN child ownership changed")
        signal.pidfd_send_signal(fd, signal.SIGKILL)
    finally:
        os.close(fd)
    print("OZERO_FPTN_LAB_EXACT_CHILD_SIGKILL", flush=True)


def run_installed(client, launcher, user, runtime_environment):
    process = subprocess.Popen(
        [*lab.netns(client), "/usr/sbin/runuser", "-u", user.pw_name, "--", "/usr/bin/env",
         "HOME=" + user.pw_dir, *runtime_environment, "OZERO_INSTALLED_POLICY_LAB=1", "OZERO_INSTALLED_POLICY_FPTN=1",
         "/usr/bin/xvfb-run", "-a", launcher, "--linux-installed-vpn-smoke"],
        stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
    )
    lines = queue.Queue()
    def collect():
        for line in process.stdout:
            lines.put(line.rstrip("\n"))
        lines.put(None)
    threading.Thread(target=collect, daemon=True).start()
    deadline = time.monotonic() + 420
    observed = []
    killed = False
    proofs = 0
    try:
        while time.monotonic() < deadline:
            line = lines.get(timeout=max(0.1, deadline - time.monotonic()))
            if line is None:
                break
            if line.startswith("OZERO_"):
                print(line, flush=True)
                observed.append(line)
            if line.startswith("OZERO_INSTALLED_FPTN_EGRESS_V4="):
                proofs += 1
                require(proofs <= 2, "Unexpected extra installed FPTN TUN proof")
                verify_unprivileged_native_tun(client, user, launcher, proofs)
            if line == "OZERO_INSTALLED_FPTN_KILL_READY":
                require(not killed, "Duplicate FPTN native loss stage")
                kill_exact_child(client, user.pw_uid, launcher)
                killed = True
        require(process.wait(timeout=max(1, deadline - time.monotonic())) == 0,
                "Installed FPTN policy app failed")
    finally:
        lab.stop_process(process)
        process.stdout.close()
    for marker, count in {
        "OZERO_INSTALLED_FPTN_AUTH_FAILURE_CLEANUP_OK": 1,
        "OZERO_INSTALLED_FPTN_AUTO_FALLBACK_READY": 1,
        "OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_OK": 2,
        "OZERO_INSTALLED_FPTN_POLICY_STOP_OK": 2,
        "OZERO_INSTALLED_FPTN_FAILURE_GUARD_OK": 1,
        "OZERO_INSTALLED_FPTN_POLICY_TRAFFIC_CLEANUP_OK": 1,
        "OZERO_INSTALLED_LINUX_POLICY_TUN_OK": 1,
    }.items():
        require(observed.count(marker) == count, "Missing installed FPTN proof: " + marker)
    require(killed and proofs == 2, "Installed FPTN native ownership or interruption proof is incomplete")
    addresses = [str(ipaddress.IPv4Address(line.split("=", 1)[1])) for line in observed
                 if line.startswith("OZERO_INSTALLED_FPTN_EGRESS_V4=")]
    require(len(addresses) == 2 and CLIENT not in addresses, "Missing independent FPTN TUN addresses")
    return addresses


def exercise(uid, launcher, server, passwd):
    user = pwd.getpwuid(uid)
    client, peer = lab.create_pair()
    # 192.0.2.1 through .3 are reserved native Bridge return addresses. Keep
    # both synthetic endpoints outside that pool instead of weakening the helper.
    for namespace, device, old, new in ((client, "lab0", "192.0.2.1", CLIENT),
                                        (peer, "lab1", "192.0.2.2", PEER)):
        lab.deb.run_ip(namespace, "address", "del", old + "/30", "dev", device)
        lab.deb.run_ip(namespace, "address", "add", new + "/30", "dev", device)
    policy.LAB.mkdir()
    (policy.LAB / "client-netns").write_text(lab.command(*lab.netns(client), "/usr/bin/readlink", "/proc/self/ns/net"))
    runtime_environment = policy.isolated_native_workspace_environment(user)
    calls, state = policy.install_private_resolver()
    lab.deb.run_ip(client, "route", "add", "default", "via", PEER, "dev", "lab0")
    for address in (DESTINATION, policy.DNS):
        lab.deb.run_ip(peer, "address", "add", address + "/32", "dev", "lo")
    native.command(native.inside(peer, "sysctl", "-w", "net.ipv4.ip_forward=1",
                                 "net.ipv4.conf.all.rp_filter=0", "net.ipv4.conf.default.rp_filter=0",
                                 "net.ipv4.ip_unprivileged_port_start=0"))
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-peer-") as directory, ExitStack() as stack:
        upstream = create_peer(stack, peer, Path(directory), server, passwd, user)
        markers = start_markers(stack, peer, user)
        policy.wait_ipv6_ready(client)
        baseline = lab.deb.network_policy_state(client)
        addresses = run_installed(client, launcher, user, runtime_environment)
        require(upstream.poll() is None and markers.poll() is None, "Controlled FPTN peer exited early")
        lab.stop_process(markers)
        actual = markers.stdout.read().splitlines()
        physical = "fptn-physical:" + CLIENT
        expected_http = ([physical, physical] + ["fptn-tunnel:" + addresses[0]] * 2 +
                         [physical, physical] + ["fptn-tunnel:" + addresses[1]] * 2 + [physical])
        require([line for line in actual if not line.startswith("dns:")] == expected_http,
                "FPTN marker source/order did not distinguish tunnel from physical egress")
        dns_sources = [line.split(":", 1)[1] for line in actual if line.startswith("dns:")]
        require(len(dns_sources) >= 2 and set(dns_sources) == set(addresses),
                "The actual DNS resolver was not reached through the FPTN TUN on both connections")
        policy.verify_cleanup(client, calls, state, cycles=2)
        policy.verify_native_workspaces_retired()
        lab.deb.assert_interface_absent(client, "ozero-fptn")
        require(lab.deb.network_policy_state(client) == baseline, "Client routing was not restored")
        upstream.terminate()
        require(upstream.wait(timeout=25) == 0, "Independent FPTN peer did not stop cleanly")
        require(native.ip(peer, "link", "show", "dev", "fptn0", check=False).returncode != 0,
                "Independent FPTN peer interface survived cleanup")
    print("OZERO_INSTALLED_FPTN_POLICY_LAB_OK", flush=True)


def isolated(uid, launcher, server, passwd, descriptors):
    policy.isolated(uid, launcher, descriptors, scenario=functools.partial(exercise, server=server, passwd=passwd))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--launcher", required=True)
    parser.add_argument("--server", required=True)
    parser.add_argument("--passwd", required=True)
    args = parser.parse_args()
    require(os.geteuid() == 0 and args.owner_uid > 0, "Requires root with an unprivileged caller")
    launcher = Path(args.launcher).resolve(strict=True)
    server = Path(args.server).resolve(strict=True)
    passwd = Path(args.passwd).resolve(strict=True)
    require(launcher.name == "Ozero" and server.name == "fptn-server" and passwd.name == "fptn-passwd",
            "Expected the installed application and pinned upstream executables")
    with ExitStack() as stack:
        descriptors = []
        for kind in lab.NS_TYPES:
            fd = os.open("/proc/self/ns/" + kind, os.O_RDONLY)
            stack.callback(os.close, fd)
            descriptors.append(fd)
        subprocess.run(
            ["/usr/bin/unshare", "--mount", "--net", "--pid", "--fork", "--kill-child", "--mount-proc",
             "--propagation", "private", "--", *RUN, "-c",
             'import runpy,sys; runpy.run_path(sys.argv[1])["isolated"]('
             'int(sys.argv[2]),sys.argv[3],sys.argv[4],sys.argv[5],list(map(int,sys.argv[6:])))',
             str(Path(__file__).resolve()), str(args.owner_uid), str(launcher), str(server), str(passwd),
             *map(str, descriptors)],
            check=True, pass_fds=descriptors, timeout=540,
            env={"PATH": "/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL": "C.UTF-8", "HOME": "/"},
        )


if __name__ == "__main__":
    main()
