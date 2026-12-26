#!/usr/bin/env python3
"""Public HTTPS over installed MASQUE SOCKS and an isolated CONNECT-IP fixture.

The H2/H3 peer, certificates and account are test fixtures, not Cloudflare.
Only a single github.com:443 relay crosses the inherited Unix socket. The
client verifies the public HTTPS certificate using the system trust store.
This exercises native SOCKS, not the application policy TUN.
"""

import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import runpy
import socket
import subprocess
import tempfile
from types import SimpleNamespace

masque = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_masque.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
proxy_https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_proxy_https.py"))))
require = masque.require
SCRIPT = str(Path(__file__).resolve())


def exercise(descriptor, peer_path, transport):
    require(transport in ("h2", "h3"), "Unsupported fixture transport")
    require(os.geteuid() != 0, "Fixture must run unprivileged")
    require({name for _, name in socket.if_nameindex()} == {"lo"}, "Expected loopback-only namespace")
    peer = Path(peer_path).resolve(strict=True)
    with https.inherited_channel(descriptor) as channel, tempfile.TemporaryDirectory(prefix="ozero-masque-https-") as temp:
        channel.settimeout(15)
        public_ip = socket.inet_ntoa(masque.receive(channel, 4))
        https.public_ipv4(public_ip)  # The runner relay independently connects only to this checked address.
        channel.settimeout(30)
        target = masque.TARGET[0]
        proxy_https.direct_blocked(target)
        proxy_https.direct_blocked(public_ip)
        directory = Path(temp)
        binary, hook = masque.extract_installed(directory)
        events = directory / "peer.log"
        marker = directory / "ready"
        revision = directory / "ready.revision"
        peer_env = {"PATH": "/usr/bin:/bin", "HOME": str(directory), "LANG": "C",
                    "OZERO_MASQUE_HTTPS_FD": str(channel.fileno())}
        client_env = {"PATH": "/usr/bin:/bin", "HOME": str(directory), "LANG": "C",
                      "OZERO_MASQUE_READY_FILE": str(marker)}
        with ExitStack() as stack:
            server = stack.enter_context(masque.process(
                [str(peer), str(directory), transport], directory, events, peer_env,
                stdin=subprocess.PIPE, pass_fds=(channel.fileno(),),
            ))
            channel.close()
            masque.wait_for(lambda: any(line.startswith("READY ") for line in masque.contents(events).splitlines()),
                            15, "peer startup", [server])
            line = next(line for line in masque.contents(events).splitlines() if line.startswith("READY "))
            peer_port = int(line.split()[1])
            require(0 < peer_port < 65536, "Invalid fixture peer port")
            socks_port = masque.free_port()
            command = [str(binary), "--config", str(directory / "valid.json"), "socks",
                       "--bind", "127.0.0.1", "--port", str(socks_port), "--connect-port", str(peer_port),
                       "--always-reconnect", "--no-tunnel-ipv6", "--on-connect", str(hook),
                       "--on-disconnect", str(hook)]
            if transport == "h2":
                command.append("--http2")
            client = stack.enter_context(masque.process(command, directory, directory / "client.log", client_env))
            masque.wait_for(lambda: "CONNECT" in masque.contents(events).splitlines() and
                            marker.exists() and revision.exists(), 30, "initial tunnel", [server, client])
            proxy_https.socks_https(socks_port, target)
            masque.wait_for(lambda: "HTTPS_RELAYED" in masque.contents(events).splitlines(),
                            10, "HTTPS relay", [server, client])
            lines = masque.contents(events).splitlines()
            require(lines.count("CONNECT") == 1 and lines.count("HTTPS_RELAYED") == 1,
                    "Unexpected fixture tunnel or relay count")
            require(not any(line.startswith("ERROR ") for line in lines), "Fixture peer error")
            require(marker.exists() and client.poll() is None, "MASQUE disconnected during HTTPS")
            server.stdin.write(b"quit\n")
            server.stdin.flush()
            require(server.wait(timeout=10) == 0, "Fixture peer did not exit cleanly")
        proxy_https.direct_blocked(target)
        proxy_https.direct_blocked(public_ip)
    print("OZERO_INSTALLED_LINUX_MASQUE_" + transport.upper() + "_NATIVE_SOCKS_FIXTURE_HTTPS_OK", flush=True)


def isolated(uid, parent_net, descriptor, peer, transport):
    proxy_https.isolated(uid, parent_net, descriptor, exercise, peer, transport)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--peer", required=True)
    parser.add_argument("--transport", choices=("h2", "h3"), required=True)
    args = parser.parse_args()
    peer = Path(args.peer).resolve(strict=True)
    proxy_https.launch(args.owner_uid, SCRIPT, peer, args.transport)


if __name__ == "__main__":
    main()
