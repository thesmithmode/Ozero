#!/usr/bin/env python3
import argparse
import os
from pathlib import Path
import subprocess
import tempfile
import uuid

import smoke_linux_deb_helper_cleanup as smoke


STATE_DIRECTORY = Path("/run/ozero-vpn")
SHUTDOWN_MARKER = STATE_DIRECTORY / "package-shutdown"


def package_version(package_file):
    return subprocess.check_output(
        ["dpkg-deb", "--field", str(package_file), "Version"],
        text=True,
    ).strip()


def upgraded_package(package_file, destination):
    destination.mkdir(parents=True, exist_ok=True)
    root = destination / "package-root"
    subprocess.run(["dpkg-deb", "--raw-extract", str(package_file), str(root)], check=True, timeout=60)
    control_file = root / "DEBIAN/control"
    lines = control_file.read_text(encoding="utf-8").splitlines()
    version_indexes = [index for index, line in enumerate(lines) if line.startswith("Version:")]
    if len(version_indexes) != 1:
        raise RuntimeError("Debian package does not contain exactly one Version field")
    old_version = lines[version_indexes[0]].partition(":")[2].strip()
    next_version = old_version + ".1"
    if subprocess.run(
        ["dpkg", "--compare-versions", next_version, "gt", old_version],
        check=False,
    ).returncode != 0:
        raise RuntimeError("Could not create a Debian package version newer than the installed version")
    lines[version_indexes[0]] = "Version: " + next_version
    control_file.write_text("\n".join(lines) + "\n", encoding="utf-8")
    output = destination / "ozero-upgrade.deb"
    # The fixture changes only Version; skip release-grade compression.
    subprocess.run(
        ["dpkg-deb", "--build", "--root-owner-group", "-Zgzip", "-z1", str(root), str(output)],
        check=True,
        timeout=120,
    )
    if package_version(output) != next_version:
        raise RuntimeError("Debian upgrade package has an unexpected version")
    return output, next_version


def run_dpkg(*arguments):
    result = subprocess.run(
        ["dpkg", *arguments],
        check=False,
        capture_output=True,
        text=True,
        timeout=300,
    )
    if result.returncode != 0:
        raise RuntimeError("Debian package lifecycle command failed: " + " ".join(arguments))


def start_active_vpn(namespace, owner_uid, shim):
    broker = smoke.start_broker(namespace, owner_uid, shim)
    tunnel_id = str(uuid.uuid4())
    tunnel = smoke.start_lease(
        broker,
        tunnel_id,
        {"version": 1, "mode": "fptn-tun", "interfaceName": "ozero-fptn"},
    )
    if tunnel.get("ok") is not True:
        broker.process.kill()
        broker.process.wait(timeout=5)
        raise RuntimeError("Installed helper could not create a TUN for package lifecycle validation")
    smoke.run_ip(namespace, "link", "set", "dev", "ozero-fptn", "mtu", "1500", "up")
    route_id = str(uuid.uuid4())
    route = smoke.start_lease(broker, route_id, smoke.route_plan())
    if route.get("ok") is not True:
        smoke.close_broker(broker, Path(tempfile.gettempdir()) / ("ozero-release-" + uuid.uuid4().hex))
        raise RuntimeError("Installed helper could not activate routes for package lifecycle validation")
    smoke.assert_network_state(namespace, clean=False)
    return broker, tunnel_id, route_id


def close_cleanly(broker):
    if broker.process.poll() is None:
        raise RuntimeError("Package maintenance did not stop the active helper broker")
    if broker.process.returncode != 0:
        raise RuntimeError("Package maintenance reported incomplete VPN cleanup")


def verify_clean_vpn_state(namespace, broker, tunnel_id, route_id):
    close_cleanly(broker)
    smoke.assert_network_state(namespace, clean=True)
    smoke.assert_state_absent(tunnel_id, route_id)
    smoke.assert_interface_absent(namespace, "ozero-fptn")


def package_status(package_name, field):
    return subprocess.check_output(
        ["dpkg-query", "-W", "-f=${" + field + "}", package_name],
        text=True,
    ).strip()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--owner-uid", type=int, required=True)
    parser.add_argument("--package-file", type=Path, required=True)
    arguments = parser.parse_args()
    if os.geteuid() != 0 or arguments.owner_uid <= 0:
        raise RuntimeError("Run this smoke as root with the invoking user's UID")
    package_file = arguments.package_file.resolve(strict=True)
    package_name = subprocess.check_output(
        ["dpkg-deb", "--field", str(package_file), "Package"],
        text=True,
    ).strip()
    if package_status(package_name, "Status") != "install ok installed":
        raise RuntimeError("The Debian package must be installed before its lifecycle smoke")
    old_version = package_version(package_file)

    # Run the exact installed postinst entry point dpkg uses when a removal is
    # unwound. This is a maintainer-script replay, not an actual interruption of dpkg.
    if package_name != "ozero":
        raise RuntimeError("Unexpected package name in installed DEB acceptance")
    subprocess.run([smoke.HELPER, "shutdown"], check=True, timeout=90)
    try:
        if not SHUTDOWN_MARKER.exists():
            raise RuntimeError("Did not enter package maintenance before rollback")
        subprocess.run(["/var/lib/dpkg/info/ozero.postinst", "abort-remove"], check=True, timeout=90)
        if SHUTDOWN_MARKER.exists():
            raise RuntimeError("Installed postinst left new VPN sessions blocked after abort-remove")
    finally:
        # Keep later runner checks independent even when this regression is present.
        subprocess.run([smoke.HELPER, "resume"], check=True, timeout=90)

    namespace = "ozero-deb-lifecycle-" + uuid.uuid4().hex[:12]
    subprocess.run([smoke.IP, "netns", "add", namespace], check=True, timeout=10)
    active_brokers = []
    try:
        smoke.run_ip(namespace, "link", "set", "lo", "up")
        with tempfile.TemporaryDirectory(prefix="ozero-deb-lifecycle-") as temporary:
            directory = Path(temporary)
            os.chmod(directory, 0o755)
            *_, shim = smoke.write_resolvectl_shim(directory)
            upgrade_file, next_version = upgraded_package(package_file, directory)

            broker, tunnel_id, route_id = start_active_vpn(namespace, arguments.owner_uid, shim)
            active_brokers.append(broker)
            run_dpkg("--install", str(upgrade_file))
            if package_status(package_name, "Version") != next_version:
                raise RuntimeError("Debian package upgrade did not install the newer version")
            verify_clean_vpn_state(namespace, broker, tunnel_id, route_id)
            if SHUTDOWN_MARKER.exists():
                raise RuntimeError("Debian package upgrade did not resume VPN helper sessions")

            broker, tunnel_id, route_id = start_active_vpn(namespace, arguments.owner_uid, shim)
            active_brokers.append(broker)
            run_dpkg("--remove", package_name)
            verify_clean_vpn_state(namespace, broker, tunnel_id, route_id)
            if package_status(package_name, "Status") != "deinstall ok config-files":
                raise RuntimeError("Debian package removal did not leave the expected purgeable state")
            if not SHUTDOWN_MARKER.is_file():
                raise RuntimeError("Debian package removal did not keep VPN sessions blocked")
            if package_status(package_name, "Version") == old_version:
                raise RuntimeError("Debian package removal unexpectedly restored the original version")
    finally:
        for broker in active_brokers:
            if broker.process.poll() is None:
                try:
                    smoke.close_broker(broker, Path(tempfile.gettempdir()) / ("ozero-release-" + uuid.uuid4().hex))
                except BaseException:
                    broker.process.kill()
                    broker.process.wait(timeout=5)
        subprocess.run([smoke.IP, "netns", "del", namespace], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    print("OZERO_LINUX_DEB_PACKAGE_LIFECYCLE_OK")


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print("Debian package lifecycle smoke failed: " + type(failure).__name__ + ": " + str(failure))
        raise
