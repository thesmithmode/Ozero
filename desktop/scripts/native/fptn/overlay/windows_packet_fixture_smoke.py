"""Exercise the Windows host device with a child PID-checked loopback channel.

This build-only fixture uses the same device header as the host. It does not
start a provider session or establish Internet connectivity.
"""
import ctypes
from ctypes import wintypes
import os
from pathlib import Path
import secrets
import socket
import struct
import subprocess
import sys
import time


class TcpRow(ctypes.Structure):
    _fields_ = [(name, wintypes.DWORD) for name in (
        "state", "local_address", "local_port", "remote_address", "remote_port", "pid"
    )]


def owns_connection(peer, child_pid):
    api = ctypes.WinDLL("iphlpapi").GetExtendedTcpTable
    api.argtypes = (ctypes.c_void_p, ctypes.POINTER(wintypes.ULONG), wintypes.BOOL,
                    wintypes.ULONG, ctypes.c_int, wintypes.ULONG)
    api.restype = wintypes.ULONG
    for _ in range(3):
        size = wintypes.ULONG()
        if api(None, ctypes.byref(size), False, 2, 4, 0) != 122 or size.value > 8 * 1024 * 1024:
            return False
        table = ctypes.create_string_buffer(size.value)
        status = api(table, ctypes.byref(size), False, 2, 4, 0)
        if status == 122:
            continue
        if status != 0 or size.value < 4:
            return False
        count = ctypes.c_uint32.from_buffer(table).value
        if count > (size.value - 4) // ctypes.sizeof(TcpRow):
            return False
        rows = [TcpRow.from_buffer_copy(table, 4 + i * ctypes.sizeof(TcpRow)) for i in range(count)]
        def match(local, remote, owner):
            return sum(row.state == 5 and row.local_address == 0x0100007f and
                       row.remote_address == 0x0100007f and
                       socket.ntohs(row.local_port & 0xffff) == local and
                       socket.ntohs(row.remote_port & 0xffff) == remote and row.pid == owner
                       for row in rows) == 1
        return match(peer.getsockname()[1], peer.getpeername()[1], os.getpid()) and \
            match(peer.getpeername()[1], peer.getsockname()[1], child_pid)
    return False


def read_exact(stream, size):
    result = bytearray()
    while len(result) < size:
        part = stream.recv(size - len(result))
        if not part:
            raise RuntimeError("packet fixture closed unexpectedly")
        result.extend(part)
    return bytes(result)


def exercise(binary, valid):
    secret = secrets.token_bytes(32)
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        listener.settimeout(10)
        child = subprocess.Popen([str(binary)], stdin=subprocess.PIPE,
                                 stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        try:
            child.stdin.write(f"{listener.getsockname()[1]} {secret.hex()}\n".encode("ascii"))
            child.stdin.flush()
            with listener.accept()[0] as peer:
                peer.settimeout(10)
                deadline = time.monotonic() + 3
                while not owns_connection(peer, child.pid):
                    if time.monotonic() >= deadline or child.poll() is not None:
                        raise RuntimeError("packet fixture PID ownership was not confirmed")
                    time.sleep(0.025)
                peer.sendall(secret if valid else bytes(32))
                if valid:
                    packet = bytearray(20)
                    packet[0], packet[3], packet[19] = 0x45, 20, 0x17
                    frame = struct.pack("!I", len(packet)) + packet
                    # Fragmenting the header and body verifies stream reassembly.
                    for part in (frame[:2], frame[2:9], frame[9:]):
                        peer.sendall(part)
                    if struct.unpack("!I", read_exact(peer, 4))[0] != 20:
                        raise RuntimeError("packet fixture returned an invalid frame")
                    expected = bytearray(packet)
                    expected[19] = 0x29
                    if read_exact(peer, 20) != expected:
                        raise RuntimeError("packet fixture returned an invalid packet")
            result = child.wait(timeout=10)
            if result != (0 if valid else 2):
                raise RuntimeError("packet fixture returned an unexpected status")
        finally:
            if child.poll() is None:
                child.kill()
                child.wait(timeout=10)
            child.stdin.close()


def main():
    if sys.platform != "win32" or len(sys.argv) != 2:
        raise RuntimeError("Windows packet fixture requires a binary path")
    binary = Path(sys.argv[1]).resolve(strict=True)
    exercise(binary, False)
    exercise(binary, True)
    print("Windows FPTN packet adapter: verified")


if __name__ == "__main__":
    main()
