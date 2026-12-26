#!/usr/bin/env python3
"""Public HTTPS over installed Opera SOCKS and a fixture CONNECT peer, not policy TUN.

The client and fixture API/peer have only loopback networking. The peer forwards
one explicitly checked github.com:443 connection through the inherited channel;
the runner egress is unprivileged. No real Opera service is contacted.
"""

import argparse
from contextlib import ExitStack
import os
from pathlib import Path
import runpy
import socket
import tempfile
import threading
from types import SimpleNamespace

opera = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_opera.py"))))
https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_warp_https.py"))))
proxy_https = SimpleNamespace(**runpy.run_path(str(Path(__file__).with_name("smoke_linux_deb_proxy_https.py"))))
require = opera.require
SCRIPT = str(Path(__file__).resolve())


class RelayProxy(opera.ProxyHandler):
    def handle(self):
        self.authorize()
        self.wfile.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        self.wfile.flush()
        channel = self.server.channel
        channel.sendall(b"H")
        https.bridge(self.connection, channel)
        self.server.record("relayed")
        self.server.completed.set()


def exercise(descriptor):
    require(os.geteuid() != 0, "Fixture must run unprivileged")
    require({name for _, name in socket.if_nameindex()} == {"lo"}, "Expected loopback-only namespace")
    with https.inherited_channel(descriptor) as channel, tempfile.TemporaryDirectory(prefix="ozero-opera-https-") as temp:
        channel.settimeout(15)
        target = https.public_ipv4(socket.inet_ntoa(opera.receive_exact(channel, 4)))
        channel.settimeout(10)
        proxy_https.direct_blocked(target)
        directory = Path(temp)
        binary = opera.extract_binary(directory)
        ca, tls = opera.certificates(directory)
        with ExitStack() as stack:
            api = stack.enter_context(opera.serving(opera.ApiHandler, tls, 443))
            proxy = stack.enter_context(opera.serving(RelayProxy, tls))
            proxy.target = f"{target}:443"
            proxy.channel = channel
            proxy.completed = threading.Event()
            port = opera.free_port()
            command = [str(binary), "-bind-address", f"127.0.0.1:{port}", "-socks-mode", "-country", "EU",
                       "-api-address", "127.0.0.1", "-api-login", opera.API_USER,
                       "-api-password", opera.API_PASSWORD,
                       "-override-proxy-address", f"127.0.0.1:{proxy.server_address[1]}",
                       "-cafile", str(ca), "-timeout", "5s", "-init-retries", "1", "-verbosity", "60"]
            with opera.running(command, directory, port):
                proxy_https.socks_https(port, target)
                # Threaded peer must have completed its relay before fixtures close.
                require(proxy.completed.wait(timeout=10), "Fixture relay did not finish")
                require(api.events == ["subscriber", "device"], "Fixture API registration incomplete")
                require(proxy.events == ["connect", "relayed"] and not proxy.errors, "Fixture relay failed")
            proxy_https.direct_blocked(target)
    print("OZERO_INSTALLED_LINUX_OPERA_NATIVE_SOCKS_FIXTURE_HTTPS_OK", flush=True)


def isolated(uid, parent_net, descriptor):
    proxy_https.isolated(uid, parent_net, descriptor, exercise)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    args = parser.parse_args()
    proxy_https.launch(args.owner_uid, SCRIPT)


if __name__ == "__main__":
    main()
