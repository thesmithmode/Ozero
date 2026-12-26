"""Host-side frame and failure cases for the Windows packet device fixture."""

import secrets
import socket
import subprocess
import sys
from pathlib import Path


def receive(peer, size):
    data = bytearray()
    while len(data) < size:
        chunk = peer.recv(size - len(data))
        if not chunk:
            raise RuntimeError("truncated packet")
        data.extend(chunk)
    return data


def exchange(binary, *, valid_secret=True, valid_packet=True):
    secret = secrets.token_bytes(32)
    with socket.socket() as server:
        server.bind(("127.0.0.1", 0))
        server.listen(1)
        server.settimeout(5)
        with subprocess.Popen([binary], stdin=subprocess.PIPE) as child:
            try:
                child.stdin.write(f"{server.getsockname()[1]} {secret.hex()}\n".encode("ascii"))
                child.stdin.close()
                with server.accept()[0] as peer:
                    peer.settimeout(5)
                    peer.sendall(secret if valid_secret else bytes([secret[0] ^ 1]) + secret[1:])
                    if valid_secret:
                        frame = bytearray(24)
                        frame[3], frame[4], frame[7], frame[23] = 20, 0x45, 20, 0x17 if valid_packet else 0
                        peer.sendall(frame[:2])
                        peer.sendall(frame[2:9])
                        peer.sendall(frame[9:])
                        if valid_packet:
                            frame[23] = 0x29
                            if receive(peer, len(frame)) != frame:
                                raise RuntimeError("packet echo mismatch")
                expected = 2 if not valid_secret else (0 if valid_packet else 5)
                if child.wait(timeout=8) != expected:
                    raise RuntimeError(f"packet fixture exited with {child.returncode}, expected {expected}")
            finally:
                if child.poll() is None:
                    child.kill()


if __name__ == "__main__":
    executable = Path(sys.argv[1]).resolve(strict=True)
    for invalid in (b"", b"0 invalid\n", b"65536 invalid\n", b"1234 invalid\n", b"1234 " + b"z" * 64 + b"\n"):
        if subprocess.run([executable], input=invalid, timeout=5).returncode != 1:
            raise RuntimeError("invalid packet channel configuration was accepted")
    exchange(executable, valid_secret=False)
    exchange(executable, valid_packet=False)
    exchange(executable)
