#!/usr/bin/env python3
import fcntl
import errno
import importlib.machinery
import importlib.util
import os
from pathlib import Path
import select
import socket
import struct
import subprocess
import sys
import tempfile
import uuid
from unittest import mock

HELPER_PATH = Path(__file__).resolve().parents[1] / "linux" / "ozero-net-helper"
loader = importlib.machinery.SourceFileLoader("ozero_net_helper_tgwss_routes", str(HELPER_PATH))
spec = importlib.util.spec_from_loader(loader.name, loader)
helper = importlib.util.module_from_spec(spec)
loader.exec_module(helper)
HELPER_QUERY_IP_JSON = helper.query_ip_json
IP_PATH = "/usr/sbin/ip"
WARP_INTERFACE = "ozero-warp0"
POLICY_INTERFACE = "ozero-policy0"
TUNSETIFF = 0x400454CA
IFF_TUN = 0x0001
IFF_NO_PI = 0x1000


def diagnostic_query_ip_json(arguments, allow_missing=False):
    completed = []
    original_subprocess_run = helper.subprocess.run

    def capture_ip_result(command, *args, **kwargs):
        result = original_subprocess_run(command, *args, **kwargs)
        if command and command[0] == IP_PATH and command[1:2] == ["-j"]:
            completed.append((command, result))
        return result

    try:
        with mock.patch.object(helper.subprocess, "run", side_effect=capture_ip_result):
            return HELPER_QUERY_IP_JSON(arguments, allow_missing=allow_missing)
    except helper.HelperError as failure:
        if completed:
            command, result = completed[-1]
            stdout = result.stdout or b""
            stderr = result.stderr or b""
            raise RuntimeError(
                f"ip command {command!r} failed while querying JSON "
                f"(exit={result.returncode}; stdout_bytes={len(stdout)}; "
                f"stdout_prefix={stdout[:128]!r}; stderr_bytes={len(stderr)}; "
                f"stderr_prefix={stderr[:128]!r})"
            ) from failure
        raise RuntimeError(f"ip JSON query {arguments!r} failed: {failure}") from failure


def run(arguments):
    subprocess.run([IP_PATH, *arguments], check=True, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE)


def disable_interface_ipv6(name):
    setting = Path("/proc/sys/net/ipv6/conf") / name / "disable_ipv6"
    setting.write_text("1\n", encoding="ascii")


def attach_tun(name):
    descriptor = os.open("/dev/net/tun", os.O_RDWR | os.O_CLOEXEC)
    request = struct.pack("16sH22x", name.encode("ascii"), IFF_TUN | IFF_NO_PI)
    fcntl.ioctl(descriptor, TUNSETIFF, request)
    os.set_blocking(descriptor, False)
    return descriptor


def receive_ipv4_packet(descriptor, expected_destination, timeout=2):
    readable, _, _ = select.select([descriptor], [], [], timeout)
    if not readable:
        return False
    packet = os.read(descriptor, 65_535)
    if len(packet) < 20 or packet[0] >> 4 != 4:
        raise RuntimeError(
            "The selected TUN received an invalid IPv4 packet "
            f"(expected destination {expected_destination}, length {len(packet)}, "
            f"prefix {packet[:16].hex()})"
        )
    if socket.inet_ntoa(packet[16:20]) != expected_destination:
        raise RuntimeError("The selected TUN received an unexpected destination")
    return True


def connect_marked(mark, destination):
    connection = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    connection.setsockopt(socket.SOL_SOCKET, helper.SO_MARK, mark)
    connection.setblocking(False)
    try:
        result = connection.connect_ex((destination, 443))
        return connection, result
    except BaseException:
        connection.close()
        raise


def inside_namespace():
    if os.geteuid() != 0:
        raise RuntimeError("This route smoke must run as root in its temporary namespace")
    run(["link", "set", "lo", "up"])
    run(["tuntap", "add", "dev", WARP_INTERFACE, "mode", "tun"])
    disable_interface_ipv6(WARP_INTERFACE)
    run(["link", "set", "dev", WARP_INTERFACE, "up"])
    run(["address", "add", "198.18.0.1/32", "dev", WARP_INTERFACE])
    run(["tuntap", "add", "dev", POLICY_INTERFACE, "mode", "tun"])
    disable_interface_ipv6(POLICY_INTERFACE)
    run(["link", "set", "dev", POLICY_INTERFACE, "up"])
    run(["address", "add", "198.19.0.1/32", "dev", POLICY_INTERFACE])
    run(["route", "add", "default", "dev", POLICY_INTERFACE, "table", str(helper.ROUTE_TABLE)])
    run(["rule", "add", "fwmark", "77/0xffffffff", "lookup", str(helper.ROUTE_TABLE), "priority", str(helper.TUNNEL_PRIORITY)])
    warp_tun = attach_tun(WARP_INTERFACE)
    policy_tun = attach_tun(POLICY_INTERFACE)
    parent_id = str(uuid.uuid4())
    lease_id = str(uuid.uuid4())
    original_state_directory = helper.STATE_DIRECTORY
    original_run_ip = helper.run_ip

    def diagnostic_run_ip(arguments, allow_missing=False):
        try:
            return original_run_ip(arguments, allow_missing=allow_missing)
        except helper.HelperError as failure:
            raise RuntimeError(f"ip command {arguments!r} failed: {failure}") from failure

    try:
        with tempfile.TemporaryDirectory(prefix="ozero-relay-route-") as state_directory:
            os.chmod(state_directory, 0o700)
            helper.STATE_DIRECTORY = state_directory
            helper.run_ip = diagnostic_run_ip
            helper.query_ip_json = diagnostic_query_ip_json
            parent = {"uuid": parent_id, "interfaceName": WARP_INTERFACE, "egressFamilies": [4],
                      "linkIndex": socket.if_nametoindex(WARP_INTERFACE)}
            with mock.patch.object(helper, "find_active_warp_egress_lease", return_value=parent):
                state = helper.start_warp_relay_routes(lease_id, 1000, parent_id, WARP_INTERFACE)
            warp_socket, warp_result = connect_marked(helper.TGWSS_FWMARK, "8.8.8.8")
            try:
                if warp_result not in (0, errno.EINPROGRESS):
                    raise RuntimeError("A mark-439 connection failed before reaching WARP TUN")
                if not receive_ipv4_packet(warp_tun, "8.8.8.8"):
                    raise RuntimeError("A mark-439 packet did not use the WARP TUN")
                if receive_ipv4_packet(policy_tun, "8.8.8.8", timeout=0.1):
                    raise RuntimeError("A mark-439 packet leaked into the policy TUN")
            finally:
                warp_socket.close()

            dns_socket, dns_result = connect_marked(helper.TGWSS_FWMARK, "1.1.1.1")
            try:
                if dns_result not in (0, errno.EINPROGRESS):
                    raise RuntimeError("The pinned DNS mark-439 connection failed")
                if not receive_ipv4_packet(warp_tun, "1.1.1.1"):
                    raise RuntimeError("The pinned DNS packet did not use the WARP TUN")
                if receive_ipv4_packet(policy_tun, "1.1.1.1", timeout=0.1):
                    raise RuntimeError("The pinned DNS packet leaked into the policy TUN")
            finally:
                dns_socket.close()

            other_socket, other_result = connect_marked(helper.WARP_RELAY_FWMARK, "9.9.9.9")
            try:
                if other_result not in (0, errno.EINPROGRESS):
                    raise RuntimeError("The second WARP destination did not enter the tunnel")
                if not receive_ipv4_packet(warp_tun, "9.9.9.9"):
                    raise RuntimeError("The second WARP destination missed the tunnel")
                if receive_ipv4_packet(policy_tun, "9.9.9.9", timeout=0.1):
                    raise RuntimeError("The second WARP destination leaked into policy TUN")
            finally:
                other_socket.close()

            policy_socket, policy_result = connect_marked(77, "1.1.1.1")
            try:
                if policy_result not in (0, errno.EINPROGRESS):
                    raise RuntimeError("The control flow did not enter the policy TUN")
                if not receive_ipv4_packet(policy_tun, "1.1.1.1"):
                    raise RuntimeError("The control flow did not use the policy TUN")
                if receive_ipv4_packet(warp_tun, "1.1.1.1", timeout=0.1):
                    raise RuntimeError("The control flow leaked into the WARP target TUN")
            finally:
                policy_socket.close()

            helper.rollback_tgwss_underlay_routes(state)
            if helper.query_ip_json(
                ["-4", "route", "show", "table", str(helper.TGWSS_ROUTE_TABLE)],
                allow_missing=True,
            ):
                raise RuntimeError("The WARP relay route table was not empty after lease shutdown")
            if os.path.exists(helper.state_path(lease_id)):
                raise RuntimeError("The WARP relay route lease state remained after shutdown")
            rules = helper.query_ip_json(["-4", "rule", "show"])
            if any(rule.get("fwmark") in {"0x1b7", "439"} or rule.get("priority") == helper.TGWSS_MARK_PRIORITY for rule in rules):
                raise RuntimeError("The WARP relay mark rule remained after lease shutdown")
    finally:
        helper.run_ip = original_run_ip
        helper.STATE_DIRECTORY = original_state_directory
        os.close(warp_tun)
        os.close(policy_tun)
    print("WARP relay route smoke passed: mark 439 used the WARP TUN, policy mark stayed isolated, and shutdown left no route state")


def main():
    if len(sys.argv) == 2 and sys.argv[1] == "--inside":
        inside_namespace()
        return
    namespace = "ozero-relay-" + uuid.uuid4().hex[:12]
    try:
        subprocess.run([IP_PATH, "netns", "add", namespace], check=True)
        result = subprocess.run(
            [IP_PATH, "netns", "exec", namespace, sys.executable, str(Path(__file__).resolve()), "--inside"],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
        if result.returncode != 0:
            output = (result.stdout or "")[-8000:]
            raise RuntimeError(
                f"The isolated WARP relay route smoke failed with exit {result.returncode}:\n{output}"
            )
        print(result.stdout or "", end="", flush=True)
    finally:
        subprocess.run([IP_PATH, "netns", "del", namespace], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.SubprocessError, helper.HelperError) as failure:
        detail = "TGWSS WARP route smoke failed: " + type(failure).__name__ + ": " + str(failure)
        annotation = detail.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A")
        print(f"::error title=TGWSS WARP route smoke::{annotation[:2048]}")
        print(detail, file=sys.stderr)
        sys.exit(1)
