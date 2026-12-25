#!/usr/bin/env python3
"""Exercise installed ByeDPI and sing-box with the fresh desktop UI configuration.

Run inside a disposable network namespace with only loopback enabled. This tests
native SOCKS traffic and process cleanup; it does not claim VPN route coverage.
"""
import argparse
import http.server
import json
import os
from pathlib import Path
import runpy
import shutil
import socket
import subprocess
import tempfile
import threading
import time
import zipfile


traffic = runpy.run_path(str(Path(__file__).with_name("smoke_byedpi_traffic.py")))
RESOURCES = {
    "ciadpi": "native/byedpi/linux-x86_64/ciadpi",
    "sing-box": "native/singbox/linux-x86_64/sing-box",
    "libcronet.so": "native/singbox/linux-x86_64/libcronet.so",
}


def extract_installed(directory):
    jars = list(Path("/opt/ozero/lib/app").glob("*.jar"))
    for name, resource in RESOURCES.items():
        matches = []
        for jar in jars:
            with zipfile.ZipFile(jar) as archive:
                if resource in archive.namelist():
                    matches.append(jar)
        if len(matches) != 1:
            raise RuntimeError(f"Installed {name} resource is missing or ambiguous")
        path = directory / name
        with zipfile.ZipFile(matches[0]) as archive, archive.open(resource) as source, path.open("wb") as target:
            shutil.copyfileobj(source, target)
        path.chmod(0o700 if name != "libcronet.so" else 0o600)


def sustained_requests(processes, port, destination_port):
    start = time.monotonic()
    for index in range(6):
        if index:
            time.sleep(0.65)
        for process in processes:
            if process.poll() is not None:
                raise RuntimeError("A native proxy exited during sustained traffic")
        traffic["request_through_socks"](port, destination_port)
    if time.monotonic() - start <= 2.2:
        raise RuntimeError("The traffic observation ended before the reported disconnect window")
    for process in processes:
        if process.poll() is not None:
            raise RuntimeError("A native proxy exited after the last request")


def assert_port_released(port):
    with socket.socket() as probe:
        probe.settimeout(0.5)
        if probe.connect_ex(("127.0.0.1", port)) == 0:
            raise RuntimeError("A native proxy listener remained open after cleanup")


def run(config_path):
    config = json.loads(Path(config_path).read_text(encoding="utf-8"))
    if config.get("socksPort") != 0 or config.get("hostsMode") != "DISABLED" or config.get("hosts") != []:
        raise RuntimeError("The installed fresh profile is not the default desktop configuration")
    args = config.get("args")
    if not isinstance(args, str) or not args or " ".join(args.split()) != args:
        raise RuntimeError("The installed fresh profile has invalid runtime arguments")
    with tempfile.TemporaryDirectory(prefix="ozero-installed-byedpi-") as temp:
        directory = Path(temp)
        extract_installed(directory)
        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), traffic["ResponseHandler"])
        server_thread = threading.Thread(target=server.serve_forever, daemon=True)
        server_thread.start()
        byedpi = None
        singbox = None
        byedpi_port = traffic["reserve_loopback_port"]()
        singbox_port = None
        try:
            byedpi = subprocess.Popen(
                [str(directory / "ciadpi"), "--ip", "127.0.0.1", "--port", str(byedpi_port), *args.split()],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.STDOUT,
            )
            traffic["await_traffic"](byedpi, byedpi_port, server.server_address[1], "installed ByeDPI")
            sustained_requests([byedpi], byedpi_port, server.server_address[1])
            print("OZERO_INSTALLED_BYEDPI_SUSTAINED_OK", flush=True)

            singbox_port = traffic["reserve_loopback_port"]()
            chain = {
                "inbounds": [{"type": "socks", "tag": "socks-in", "listen": "127.0.0.1", "listen_port": singbox_port}],
                "outbounds": [{"type": "socks", "tag": "proxy", "server": "127.0.0.1", "server_port": byedpi_port}],
                "route": {"final": "proxy"},
            }
            chain_path = directory / "sing-box.json"
            chain_path.write_text(json.dumps(chain), encoding="utf-8")
            env = os.environ.copy()
            env["LD_LIBRARY_PATH"] = str(directory)
            singbox = subprocess.Popen(
                [str(directory / "sing-box"), "run", "-c", str(chain_path)],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.STDOUT,
                env=env,
            )
            traffic["await_traffic"](singbox, singbox_port, server.server_address[1], "installed sing-box chain")
            sustained_requests([byedpi, singbox], singbox_port, server.server_address[1])
            print("OZERO_INSTALLED_BYEDPI_CHAIN_SUSTAINED_OK", flush=True)
        finally:
            failures = []
            for process in (singbox, byedpi):
                if process is not None:
                    try:
                        traffic["stop_process"](process)
                        if process.poll() is None:
                            raise RuntimeError("A native proxy was not reaped")
                    except Exception as failure:
                        failures.append(failure)
            server.shutdown()
            server.server_close()
            server_thread.join(timeout=5)
            if server_thread.is_alive():
                failures.append(RuntimeError("The local HTTP server did not stop"))
            for port in (byedpi_port, singbox_port):
                if port is not None:
                    try:
                        assert_port_released(port)
                    except Exception as failure:
                        failures.append(failure)
            if failures:
                raise RuntimeError("Installed ByeDPI smoke cleanup failed") from failures[0]
        print("OZERO_INSTALLED_BYEDPI_CLEANUP_OK", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--runtime-config", required=True)
    run(parser.parse_args().runtime_config)
