#!/usr/bin/env python3
"""Actual TCP/UDP and wrong-interface isolation through a scoped WARP relay.

The full lab is in a disposable network namespace. Public-looking addresses
exist only on two synthetic peers, never on the Internet.
"""

import os
from pathlib import Path
import socket
import subprocess
import sys
import tempfile
import threading
import time
import uuid
from unittest import mock

from smoke_tgwss_warp_routes import helper, run

DESTINATIONS = ((socket.AF_INET, "93.184.216.34"), (socket.AF_INET6, "2606:4700:4700::1111"))
PORT = 18444
INTERFACES = (
    ("ozero-warp-lab", "ozwp-lab", "10.252.1.1", "10.252.1.2", "fd42:252:1::1", "fd42:252:1::2", "warp"),
    ("ozero-plain-lab", "ozpp-lab", "10.252.2.1", "10.252.2.2", "fd42:252:2::1", "fd42:252:2::2", "plain"),
)
PEER_CODE = """
import socket,sys,threading
marker = sys.argv[1].encode()
port = int(sys.argv[2])
def tcp(listener):
    def connection(c):
        with c:
            data = bytearray()
            while True:
                chunk = c.recv(4096)
                if not chunk: break
                data.extend(chunk)
            c.sendall(marker+b':'+data)
    while True:
        c,_=listener.accept()
        threading.Thread(target=connection,args=(c,),daemon=True).start()
def udp(sock):
    while True:
        data,addr=sock.recvfrom(4096)
        sock.sendto(marker+b':'+data,addr)
for family,host in ((socket.AF_INET,sys.argv[3]),(socket.AF_INET6,sys.argv[4])):
    listener=socket.socket(family,socket.SOCK_STREAM)
    listener.setsockopt(socket.SOL_SOCKET,socket.SO_REUSEADDR,1)
    listener.bind((host,port))
    listener.listen()
    threading.Thread(target=tcp,args=(listener,),daemon=True).start()
    datagrams=socket.socket(family,socket.SOCK_DGRAM)
    datagrams.bind((host,port))
    threading.Thread(target=udp,args=(datagrams,),daemon=True).start()
threading.Event().wait()
"""


def create_peer(namespace, spec):
    host, peer, host4, peer4, host6, peer6, marker = spec
    run(["netns", "add", namespace])
    run(["link", "add", host, "type", "veth", "peer", "name", peer])
    run(["link", "set", peer, "netns", namespace])
    run(["address", "add", host4 + "/24", "dev", host])
    run(["-6", "address", "add", host6 + "/64", "dev", host, "nodad"])
    run(["link", "set", host, "up"])
    run(["-n", namespace, "address", "add", peer4 + "/24", "dev", peer])
    run(["-n", namespace, "-6", "address", "add", peer6 + "/64", "dev", peer, "nodad"])
    run(["-n", namespace, "address", "add", DESTINATIONS[0][1] + "/32", "dev", peer])
    run(["-n", namespace, "-6", "address", "add", DESTINATIONS[1][1] + "/128", "dev", peer, "nodad"])
    run(["-n", namespace, "link", "set", peer, "up"])
    run(["-n", namespace, "link", "set", "lo", "up"])
    return subprocess.Popen(
        ["ip", "netns", "exec", namespace, sys.executable, "-c", PEER_CODE, marker, str(PORT),
         DESTINATIONS[0][1], DESTINATIONS[1][1]],
        stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
    )


def tcp_roundtrip(connection, payload):
    connection.settimeout(4)
    connection.sendall(payload)
    connection.shutdown(socket.SHUT_WR)
    response = bytearray()
    while True:
        chunk = connection.recv(4096)
        if not chunk:
            return bytes(response)
        response.extend(chunk)


def read_exact(connection, size):
    return helper.read_socks_exact(connection, size)


def authenticate(session, token):
    connection = socket.create_connection(("127.0.0.1", session.port), timeout=4)
    try:
        connection.sendall(b"\x05\x01\x02")
        if read_exact(connection, 2) != b"\x05\x02":
            raise RuntimeError("WARP relay did not request authentication")
        username = b"ozero-tgwss"
        connection.sendall(b"\x01" + bytes((len(username),)) + username + bytes((len(token),)) + token)
        if read_exact(connection, 2) != b"\x01\x00":
            raise RuntimeError("WARP relay refused its own credential")
        return connection
    except BaseException:
        connection.close()
        raise


def request(connection, command, family, host, port):
    address_type = 1 if family == socket.AF_INET else 4
    connection.sendall(bytes((5, command, 0, address_type)) +
                       socket.inet_pton(family, host) + port.to_bytes(2, "big"))
    header = read_exact(connection, 4)
    size = 4 if header[3] == 1 else 16 if header[3] == 4 else None
    if size is None:
        raise RuntimeError(f"Invalid relay response: {header!r}")
    bind = read_exact(connection, size + 2)
    return header[1], bind


def relay_tcp(session, family, host):
    with authenticate(session, session.token.encode("ascii")) as connection:
        code, _ = request(connection, 1, family, host, PORT)
        if code != 0:
            return None
        return tcp_roundtrip(connection, b"tcp")


def relay_udp(session, family, host):
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as client:
        client.bind(("127.0.0.1", 0))
        client.settimeout(4)
        with authenticate(session, bytes(session.token_bytes)) as control:
            code, bind = request(control, 3, socket.AF_INET, "127.0.0.1", client.getsockname()[1])
            if code != 0 or bind[:4] != b"\x7f\x00\x00\x01":
                raise RuntimeError("WARP UDP relay returned an invalid loopback association")
            port = int.from_bytes(bind[-2:], "big")
            frame = helper.encode_warp_udp_frame(family, host, PORT, b"udp")
            client.sendto(frame, ("127.0.0.1", port))
            try:
                response, remote = client.recvfrom(4096)
            except socket.timeout:
                return None
            if remote != ("127.0.0.1", port):
                raise RuntimeError("An unrelated source replied to the UDP association")
            decoded = helper.decode_warp_udp_frame(response)
            if decoded is None or decoded[:3] != (family, host, PORT):
                raise RuntimeError("WARP UDP returned the wrong remote endpoint")
            return decoded[3]


def verify_plain_peer():
    for family, host in DESTINATIONS:
        with socket.socket(family, socket.SOCK_STREAM) as connection:
            connection.settimeout(4)
            connection.connect((host, PORT))
            if tcp_roundtrip(connection, b"tcp") != b"plain:tcp":
                raise RuntimeError("The decoy ordinary route is not observable")


def inside():
    run(["link", "set", "lo", "up"])
    names = []
    peers = []
    stop = threading.Event()
    session = None
    state = None
    try:
        for item in INTERFACES:
            name = "ozero-tgwss-peer-" + item[-1] + "-" + uuid.uuid4().hex[:6]
            names.append(name)
            peers.append(create_peer(name, item))
        for family, destination in DESTINATIONS:
            run(["-4" if family == socket.AF_INET else "-6", "route", "add",
                 destination + ("/32" if family == socket.AF_INET else "/128"), "dev", INTERFACES[1][0]])
        deadline = time.monotonic() + 8
        while True:
            try:
                verify_plain_peer()
                break
            except OSError:
                if time.monotonic() >= deadline or any(peer.poll() is not None for peer in peers):
                    raise
                time.sleep(0.1)
        warp_if = INTERFACES[0][0]
        group = str(uuid.uuid4())
        parent = {
            "uuid": str(uuid.uuid4()), "interfaceName": warp_if,
            "uid": 1000, "mode": "warp", "phase": "active", "policyGroupId": group,
            "egressFamilies": [4, 6], "linkIndex": socket.if_nametoindex(warp_if),
            "plan": {"egressOnly": True, "addresses": [INTERFACES[0][2] + "/24", INTERFACES[0][4] + "/64"]},
        }
        # A second native parent exists in the same isolated group. It is never
        # used by the scoped WARP relay or the physical decoy.
        native_device = "ozero-fptn"
        run(["link", "add", native_device, "type", "dummy"])
        run(["link", "set", native_device, "up"])
        native = {
            "uuid": str(uuid.uuid4()), "interfaceName": native_device,
            "uid": 1000, "mode": "fptn-tun", "phase": "active", "policyGroupId": group,
        }
        with tempfile.TemporaryDirectory(prefix="ozero-scoped-warp-") as directory, \
                mock.patch.object(helper, "STATE_DIRECTORY", directory), \
                mock.patch.object(helper, "find_active_warp_egress_lease", return_value=parent), \
                mock.patch.object(helper, "active_interface", side_effect=lambda name: name == warp_if and socket.if_nametoindex(name) > 0):
            # This is a synthetic veth egress, not a real WARP account. Unit
            # tests and the actual WARP package smoke cover TUN lease admission.
            lease_id = str(uuid.uuid4())
            state = helper.start_tgwss_underlay_routes(lease_id, 1000, parent["uuid"], warp_if, True, True)
            try:
                run(["tuntap", "add", "dev", "ozero-sbox", "mode", "tun"])
                run(["link", "set", "ozero-sbox", "up"])
                # The runner host resolver is outside this private network namespace.
                # Route/rule admission is real; unrelated host DBus DNS observation is
                # isolated here just as in the existing RPDB namespace smoke.
                actual_read = helper.read_state
                actual_files = helper.lease_files
                parents = {item["uuid"]: item for item in (parent, native)}
                # Only the native parent journal fixtures are synthetic. The
                # child relay journal, link identity and kernel routes are real.
                with mock.patch.object(helper, "read_state", side_effect=lambda key: parents.get(key) or actual_read(key)), \
                        mock.patch.object(helper, "lease_files", side_effect=lambda: list(parents) + actual_files()), \
                        mock.patch.object(helper, "conflicting_resolved_dns_tunnel", return_value=None):
                    parent_ids = list(parents)
                    if helper.validate_singbox_parent_group(parent_ids, 1000) != parent_ids:
                        raise RuntimeError("Grouped WARP relay admission did not retain both native parents")
                    owned = helper.find_owned_full_warp_relay({"mode": "singbox-tun", "parentUuids": parent_ids}, 1000)
                    if owned is None or owned["uuid"] != lease_id:
                        raise RuntimeError("Group policy route guard did not identify its exact WARP relay")
                    helper.validate_route_network_state("ozero-sbox", owned_warp_relay=owned)
                print("OZERO_GROUPED_WARP_RELAY_KERNEL_GUARD_OK")
                scope = helper.WarpRelayScope(warp_if, state["linkIndex"], True, True)
                session = helper.TgwssRelaySession(helper.TGWSS_FWMARK, scope)
                session.monitor(lambda code: None, stop)
                for family, host in DESTINATIONS:
                    if relay_tcp(session, family, host) != b"warp:tcp":
                        raise RuntimeError(f"TCP for {host} did not traverse the actual WARP-bound interface")
                    if relay_udp(session, family, host) != b"warp:udp":
                        raise RuntimeError(f"UDP for {host} did not traverse the actual WARP-bound interface")
                # Both address-family guards are removed unexpectedly. The
                # physical decoy remains reachable; scoped sockets must never use it.
                for family, _ in DESTINATIONS:
                    run(["-4" if family == socket.AF_INET else "-6", "rule", "del",
                         "priority", str(helper.TGWSS_MARK_PRIORITY)])
                for family, host in DESTINATIONS:
                    if relay_tcp(session, family, host) == b"plain:tcp":
                        raise RuntimeError("A marked WARP TCP socket leaked onto the physical interface")
                    if relay_udp(session, family, host) == b"plain:udp":
                        raise RuntimeError("A marked WARP UDP socket leaked onto the physical interface")
                verify_plain_peer()
            finally:
                stop.set()
                if session is not None:
                    session.close()
                helper.rollback_tgwss_underlay_routes(state)
                for family in ("-4", "-6"):
                    if helper.query_ip_json([family, "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)],
                                            allow_missing=True):
                        raise RuntimeError("A full WARP relay route remained after cleanup")
                if os.path.exists(helper.state_path(lease_id)):
                    raise RuntimeError("A full WARP relay lease remained after cleanup")
        print("OZERO_SCOPED_WARP_FULL_TCP_UDP_IPV4_IPV6_NO_PHYSICAL_LEAK_OK")
    finally:
        stop.set()
        for peer in peers:
            peer.terminate()
            try:
                peer.wait(5)
            except subprocess.TimeoutExpired:
                peer.kill()
                peer.wait()
        for name in names:
            subprocess.run(["ip", "netns", "del", name], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


def main():
    if len(sys.argv) == 2 and sys.argv[1] == "--inside":
        inside()
        return
    if os.geteuid() != 0:
        raise SystemExit("The full WARP traffic smoke requires an isolated root CI runner")
    namespace = "ozero-tgwss-full-" + uuid.uuid4().hex[:8]
    run(["netns", "add", namespace])
    try:
        subprocess.run(["ip", "netns", "exec", namespace, sys.executable, str(Path(__file__).resolve()), "--inside"],
                       check=True)
    finally:
        run(["netns", "del", namespace])


if __name__ == "__main__":
    main()
