#!/usr/bin/env python3
"""Build and stage the pinned official URnetwork C ABI for desktop packages."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
import zipfile
import uuid
from pathlib import Path, PurePosixPath


SCRIPT_PATH = Path(__file__).resolve()
REPOSITORY_ROOT = SCRIPT_PATH.parents[4]
LOCK_PATH = SCRIPT_PATH.with_name("lock.json")
RESOURCE_ROOT = REPOSITORY_ROOT / "desktop/src/main/resources/native/urnetwork-sdk"
TARGETS = {
    "linux-x86_64": {
        "system": "Linux",
        "artifact": "libURnetworkSdk.so",
        "resource_directory": "linux-x86_64",
        "license_target": "linux",
    },
    "windows-x86_64": {
        "system": "Windows",
        "artifact": "URnetworkSdk.dll",
        "resource_directory": "windows-x86_64",
        "license_target": "windows",
    },
}


class StagingError(RuntimeError):
    pass


def fail(message: str) -> None:
    raise StagingError(message)


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def run(command: list[str], *, cwd: Path | None = None, env: dict[str, str] | None = None) -> None:
    print("+ " + subprocess.list2cmdline(command), flush=True)
    try:
        subprocess.run(command, cwd=cwd, env=env, check=True)
    except (OSError, subprocess.CalledProcessError) as exc:
        fail(f"URnetwork SDK staging command failed: {command[0]}")


def download_verified(url: str, expected_sha256: str, destination: Path) -> None:
    destination.parent.mkdir(parents=True, exist_ok=True)
    request = urllib.request.Request(url, headers={"User-Agent": "Ozero-URnetwork-SDK-Stager/1"})
    try:
        with urllib.request.urlopen(request, timeout=60) as response, destination.open("wb") as output:
            shutil.copyfileobj(response, output, length=1024 * 1024)
    except Exception as exc:
        destination.unlink(missing_ok=True)
        fail(f"Could not download pinned build tool: {url} ({type(exc).__name__})")
    actual = sha256_file(destination)
    if actual != expected_sha256:
        destination.unlink(missing_ok=True)
        fail(f"SHA-256 mismatch for pinned build tool: {url}")


def checked_archive_path(root: Path, archive_path: str) -> Path:
    normalized = archive_path.replace("\\", "/")
    parsed = PurePosixPath(normalized)
    if parsed.is_absolute() or any(part in ("", ".", "..") for part in parsed.parts):
        fail("Toolchain archive contains an unsafe path")
    if parsed.parts and ":" in parsed.parts[0]:
        fail("Toolchain archive contains a drive-qualified path")
    root_resolved = root.resolve()
    target = (root / Path(*parsed.parts)).resolve()
    if target != root_resolved and not target.is_relative_to(root_resolved):
        fail("Toolchain archive path escapes its extraction directory")
    return target


def extract_zip_safely(archive_path: Path, destination: Path) -> None:
    destination.mkdir(parents=True, exist_ok=True)
    try:
        with zipfile.ZipFile(archive_path) as archive:
            for item in archive.infolist():
                if item.is_dir():
                    checked_archive_path(destination, item.filename.rstrip("/\\"))
                    continue
                target = checked_archive_path(destination, item.filename)
                unix_mode = item.external_attr >> 16
                if stat.S_ISLNK(unix_mode):
                    fail("Toolchain ZIP contains a symbolic link")
                target.parent.mkdir(parents=True, exist_ok=True)
                with archive.open(item) as source, target.open("wb") as output:
                    shutil.copyfileobj(source, output, length=1024 * 1024)
    except (OSError, zipfile.BadZipFile) as exc:
        fail(f"Could not safely extract pinned ZIP ({type(exc).__name__})")


def extract_tar_safely(archive_path: Path, destination: Path) -> None:
    destination.mkdir(parents=True, exist_ok=True)
    try:
        mode = "r:gz" if archive_path.name.endswith(".tar.gz") else "r:xz"
        with tarfile.open(archive_path, mode) as archive:
            for item in archive.getmembers():
                checked_archive_path(destination, item.name.rstrip("/"))
            archive.extractall(destination, filter="data")
    except (OSError, tarfile.TarError) as exc:
        fail(f"Could not safely extract pinned tarball ({type(exc).__name__})")


def git_checkout(repository: str, commit: str, destination: Path) -> Path:
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail(f"Invalid immutable source commit pin for {repository}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    run(["git", "init", "--quiet", str(destination)])
    run(["git", "-C", str(destination), "remote", "add", "origin", f"https://github.com/{repository}.git"])
    run(["git", "-C", str(destination), "fetch", "--quiet", "--depth=1", "origin", commit])
    run(["git", "-C", str(destination), "checkout", "--quiet", "--detach", "FETCH_HEAD"])
    result = subprocess.run(
        ["git", "-C", str(destination), "rev-parse", "HEAD"],
        check=True,
        capture_output=True,
        text=True,
    )
    if result.stdout.strip() != commit:
        fail(f"Checked out an unexpected immutable source revision for {repository}")
    return destination


def submodule_commits(repository: Path) -> dict[str, str]:
    result = subprocess.run(
        ["git", "-C", str(repository), "ls-tree", "-r", "HEAD"],
        check=True,
        capture_output=True,
        text=True,
    )
    commits: dict[str, str] = {}
    for line in result.stdout.splitlines():
        metadata, path = line.split("\t", 1)
        mode, object_type, commit = metadata.split()
        if mode == "160000" and object_type == "commit":
            commits[PurePosixPath(path).name] = commit
    return commits


def collect_sources(
    lock: dict, workspace: Path, target: str
) -> tuple[dict[str, Path], dict[str, str], dict[str, str]]:
    upstream = lock["upstream"]
    sources: dict[str, Path] = {}
    revisions: dict[str, str] = {}
    sdk = upstream["sdk"]
    sources["sdk"] = git_checkout(sdk["repository"], sdk["commit"], workspace / "sdk")
    revisions["sdk"] = sdk["commit"]

    source_lock = upstream["buildSourceLock"]
    source_lock_root = git_checkout(
        source_lock["repository"], source_lock["commit"], workspace / "build-source-lock"
    )
    sources["build-source-lock"] = source_lock_root
    revisions["build-source-lock"] = source_lock["commit"]
    pinned_gitlinks = submodule_commits(source_lock_root)
    overrides = source_lock.get("sdkLocalReplacementOverrides", {})
    if not isinstance(overrides, dict) or set(overrides) - set(source_lock["dependencies"]):
        fail("SDK local replacement overrides do not match the pinned dependency set")
    for name, commit in upstream["buildSourceLock"]["dependencies"].items():
        if pinned_gitlinks.get(name) != commit:
            fail(f"Dependency pin {name} does not match the pinned build source lock")
        selected_commit = commit
        if name in overrides:
            override = overrides[name]
            if (
                not isinstance(override, dict)
                or set(override) != {"commit", "reason"}
                or not isinstance(override["commit"], str)
                or not re.fullmatch(r"[0-9a-f]{40}", override["commit"])
                or not isinstance(override["reason"], str)
                or not override["reason"].strip()
                or override["commit"] == commit
            ):
                fail(f"Invalid SDK local replacement override for {name}")
            selected_commit = override["commit"]
        sources[name] = git_checkout(
            f"urnetwork/{name}", selected_commit, workspace / name
        )
        revisions[name] = selected_commit

    if target == "windows-x86_64":
        windows = upstream["windowsBuildScript"]
        sources["windows-build"] = git_checkout(
            windows["repository"], windows["commit"], workspace / "windows-build"
        )
        revisions["windows-build"] = windows["commit"]
    return sources, revisions, pinned_gitlinks


def generate_third_party_notice(
    sdk_root: Path, target: str
) -> tuple[str, list[dict], list[str]]:
    sdk = json.loads((sdk_root / "license_data.json").read_text(encoding="utf-8"))
    entries = [
        entry for entry in sdk.get("entries", [])
        if entry.get("origin") in {"go", "extra"} and target in entry.get("apps", [])
    ]
    if not entries:
        fail(f"Pinned URnetwork license catalog has no desktop notices for {target}")

    texts = sdk.get("texts")
    if not isinstance(texts, dict):
        fail("Pinned URnetwork license catalog has no text map")
    collected_texts: dict[str, str] = {}
    normalized_entries = []

    for entry in sorted(entries, key=lambda item: (item.get("origin", ""), item.get("name", ""))):
        name = entry.get("name")
        spdx = entry.get("spdx")
        text_id = entry.get("text")
        text = texts.get(text_id) if isinstance(text_id, str) else None
        if (
            not isinstance(name, str)
            or not isinstance(spdx, str)
            or not spdx.strip()
            or not isinstance(text_id, str)
            or not isinstance(text, str)
            or not text.strip()
        ):
            fail("Pinned URnetwork license catalog contains an incomplete desktop notice")
        collected_texts[text_id] = text
        normalized_entries.append(
            {
                "name": name,
                "version": entry.get("version"),
                "origin": entry.get("origin"),
                "kind": entry.get("kind"),
                "spdx": spdx,
                "url": entry.get("url", ""),
                "copyright": entry.get("copyright", ""),
                "notice": entry.get("notice", ""),
                "catalogTextId": text_id,
            }
        )

    return render_third_party_notice(normalized_entries, collected_texts), normalized_entries, sorted(collected_texts)


def render_third_party_notice(normalized_entries: list[dict], collected_texts: dict[str, str]) -> str:
    lines = [
        "Third-party component notices for the URnetwork SDK C ABI.",
        "Generated from the pinned SDK license_data.json for this desktop target.",
        "",
        "Components:",
    ]
    for entry in normalized_entries:
        version = f" {entry['version']}" if entry["version"] else ""
        lines.append(
            f"- {entry['name']}{version}; origin: {entry['origin']}; "
            f"SPDX: {entry['spdx']}; source: {entry['url']}; "
            f"license-text-id: {entry['catalogTextId']}"
        )
        if entry["copyright"]:
            lines.extend(["  Copyright:", *[f"    {line}" for line in entry["copyright"].splitlines()]])
        if entry["notice"]:
            lines.extend(["  Notice:", *[f"    {line}" for line in entry["notice"].splitlines()]])
    lines.extend(["", "License texts:"])
    for text_id, text in sorted(collected_texts.items()):
        lines.extend(["", f"===== catalog text {text_id} =====", text.rstrip()])
    return "\n".join(lines) + "\n"


def go_sum_hash_manifest(go_sum_path: Path) -> list[dict[str, str]]:
    modules: dict[tuple[str, str], dict[str, str]] = {}
    for line in go_sum_path.read_text(encoding="utf-8").splitlines():
        module, version, checksum = line.split()
        if version.endswith("/go.mod"):
            version = version.removesuffix("/go.mod")
            hash_kind = "goMod"
        else:
            hash_kind = "module"
        modules.setdefault((module, version), {"module": module, "version": version})[
            hash_kind
        ] = checksum
    return [modules[key] for key in sorted(modules)]


def find_file(root: Path, filename: str) -> Path:
    matches = list(root.rglob(filename))
    if not matches:
        fail(f"Pinned toolchain archive is missing {filename}")
    return matches[0]


def verify_elf_x64(path: Path) -> None:
    data = path.read_bytes()[:20]
    if len(data) < 20 or data[:4] != b"\x7fELF" or data[18:20] != b"\x3e\x00":
        fail("URnetwork output is not an x86_64 ELF shared library")


def verify_pe_x64(path: Path) -> None:
    with path.open("rb") as source:
        header = source.read(64)
        if len(header) < 64 or header[:2] != b"MZ":
            fail("URnetwork output is not a Windows PE DLL")
        pe_offset = int.from_bytes(header[0x3C:0x40], "little")
        source.seek(pe_offset)
        pe_header = source.read(6)
    if len(pe_header) < 6 or pe_header[:4] != b"PE\x00\x00" or pe_header[4:6] != b"\x64\x86":
        fail("URnetwork output is not an x86_64 Windows DLL")


def publish_staged_directory(staged: Path, destination: Path) -> None:
    if destination.is_symlink():
        fail("Refusing to replace a symlinked URnetwork SDK resource directory")
    backup = destination.with_name(f"{destination.name}.previous-{uuid.uuid4().hex}")
    moved_previous = False
    if destination.exists():
        os.replace(destination, backup)
        moved_previous = True
    try:
        os.replace(staged, destination)
    except OSError:
        if moved_previous and not destination.exists():
            os.replace(backup, destination)
        raise
    if moved_previous:
        shutil.rmtree(backup)


SDK_CANONICAL_MODULE_PATHS = {
    "github.com/urnetwork/glog": "github.com/urnetwork/glog/v2026",
    "github.com/urnetwork/quic-go": "github.com/urnetwork/quic-go/v2026",
}
SDK_CANONICAL_MODULE_VERSION = "v2026.0.0"
SDK_MODULE_PATH_COMPATIBILITY_PATCH = """canonical modules: github.com/urnetwork/glog/v2026, github.com/urnetwork/quic-go/v2026
canonical version: v2026.0.0
module files: sdk/go.mod, sdk/cgo/go.mod, connect/go.mod
source trees: sdk, connect
"""

BOOTSTRAP_DNS_CONNECT_COMMIT = "1520fafe560adc96264cf8e237ee886169a87eec"
BOOTSTRAP_DNS_ORIGINAL = '''func bootstrapPlainDnsName(settings *DohSettings, name string) bool {
	name = normalizeInternalDohName(name)
	if name == "" {
		return false
	}
	for _, domain := range settings.BootstrapPlainDnsDomains {
		domain = normalizeInternalDohName(domain)
		if domain == "" {
			continue
		}
		if name == domain || strings.HasSuffix(name, "."+domain) {
			return true
		}
	}
	return false
}'''
BOOTSTRAP_DNS_REPLACEMENT = '''func bootstrapPlainDnsName(_ *DohSettings, _ string) bool {
	return false
}'''


def disable_bootstrap_plain_dns(sources: dict[str, Path], lock: dict) -> str:
    """Disable only the pinned SDK's host-side bootstrap plain DNS fallback."""
    revision = lock.get("upstream", {}).get("buildSourceLock", {}).get(
        "sdkLocalReplacementOverrides", {}
    ).get("connect", {}).get("commit")
    if revision != BOOTSTRAP_DNS_CONNECT_COMMIT:
        fail("URnetwork bootstrap DNS patch requires the reviewed connect revision")
    path = sources["connect"] / "net_http_doh_bootstrap.go"
    if not path.is_file():
        fail("Pinned URnetwork bootstrap DNS source is missing")
    original = path.read_text(encoding="utf-8")
    if original.count(BOOTSTRAP_DNS_ORIGINAL) != 1 or original.count('\t"strings"\n') != 1:
        fail("Pinned URnetwork bootstrap DNS source does not match the reviewed patch")
    if original.count("strings.") != 1:
        fail("Pinned URnetwork bootstrap DNS source has unexpected strings use")
    caller_path = sources["connect"] / "net_http_doh.go"
    if not caller_path.is_file():
        fail("Pinned URnetwork DoH source is missing")
    caller = caller_path.read_text(encoding="utf-8")
    if caller.count("bootstrapPlainDnsName(") != 2 or caller.count("self.bootstrapLookupIP(") != 1:
        fail("Pinned URnetwork bootstrap DNS callers do not match the reviewed source")
    patched = original.replace(BOOTSTRAP_DNS_ORIGINAL, BOOTSTRAP_DNS_REPLACEMENT)
    patched = patched.replace('\t"strings"\n', "")
    path.write_text(patched, encoding="utf-8", newline="\n")
    return hashlib.sha256(patched.encode("utf-8")).hexdigest()


def install_control_pins(sources: dict[str, Path], lock: dict) -> str:
    """Install the reviewed, per-NetworkSpace desktop control-name pin seam."""
    if lock.get("upstream", {}).get("sdk", {}).get("commit") != "e3e8fb3db456d9d0c4927522c4e64d746409bd36":
        fail("URnetwork control pins require the reviewed SDK revision")
    source = sources["sdk"] / "network_space.go"
    original = source.read_text(encoding="utf-8")
    field = "\tclientStrategy *connect.ClientStrategy\n"
    update = "self.clientStrategy.SetInternalDohSettings(spaceControlDohSettings(&current))"
    if original.count(field) != 1 or original.count(update) != 1:
        fail("Pinned SDK control DNS anchors changed")
    patched = original.replace(field, field + "\tozeroControlPins map[string][]string\n")
    patched = patched.replace(update, "self.clientStrategy.SetInternalDohSettings(self.ozeroDohSettings(&current))")
    patched = apply_control_pin_replacements(patched)
    source.write_text(patched, encoding="utf-8", newline="\n")
    for name, target in (
        ("ozero_control_pins.go", sources["sdk"] / "ozero_control_pins.go"),
        ("ozero_control_pins_test.go", sources["sdk"] / "ozero_control_pins_test.go"),
        ("ozero_control_pins_cgo.go", sources["sdk"] / "cgo" / "ozero_control_pins_cgo.go"),
    ):
        if target.exists():
            fail("Pinned SDK already contains the Ozero control pin source")
        shutil.copyfile(Path(__file__).with_name(name), target)
    return hashlib.sha256(patched.encode("utf-8")).hexdigest()


def apply_control_pin_replacements(patched: str) -> str:
    replacements = control_pin_constructor_replacements() + control_pin_manager_replacements()
    for before, after in replacements:
        if patched.count(before) != 1:
            fail("Pinned SDK early control-pin anchors changed")
        patched = patched.replace(before, after, 1)
    return patched


def control_pin_constructor_replacements() -> list[tuple[str, str]]:
    signature = """func newNetworkSpaceWithConnectSettingsAndApiAlt(
	ctx context.Context,
	key NetworkSpaceKey,
	values NetworkSpaceValues,
	storagePath string,
	connectSettings *connect.ConnectSettings,
	hostedIncompatible bool,
	apiAltEnabled bool,
) *NetworkSpace {"""
    replacement = """func newNetworkSpaceWithConnectSettingsAndApiAlt(
	ctx context.Context,
	key NetworkSpaceKey,
	values NetworkSpaceValues,
	storagePath string,
	connectSettings *connect.ConnectSettings,
	hostedIncompatible bool,
	apiAltEnabled bool,
) *NetworkSpace {
	return ozeroNewNetworkSpace(ctx, key, values, storagePath, connectSettings, hostedIncompatible, apiAltEnabled, nil)
}

func ozeroNewNetworkSpace(
	ctx context.Context,
	key NetworkSpaceKey,
	values NetworkSpaceValues,
	storagePath string,
	connectSettings *connect.ConnectSettings,
	hostedIncompatible bool,
	apiAltEnabled bool,
	pins map[string][]string,
) *NetworkSpace {"""
    return [
        (signature, replacement),
        (
            "\tclientStrategySettings.DohSettings = spaceControlDohSettings(&values)\n",
            "\tclientStrategySettings.DohSettings = spaceControlDohSettings(&values)\n"
            "\tif pins != nil {\n"
            "\t\tif clientStrategySettings.DohSettings.DnsResolverSettings == nil { clientStrategySettings.DohSettings.DnsResolverSettings = connect.DefaultDnsResolverSettings() }\n"
            "\t\tclientStrategySettings.DohSettings.DnsResolverSettings.DohServerHostAddrs = ozeroClonePins(pins)\n\t}\n",
        ),
        (
            "\t\tclientStrategy:                clientStrategy,\n"
            "\t\tclientStrategySettings:        clientStrategySettings,\n"
            "\t\thostedIncompatible:            hostedIncompatible,\n",
            "\t\tclientStrategy:                clientStrategy,\n"
            "\t\tozeroControlPins:               ozeroClonePins(pins),\n"
            "\t\tclientStrategySettings:        clientStrategySettings,\n"
            "\t\thostedIncompatible:            hostedIncompatible,\n",
        ),
    ]


def control_pin_manager_replacements() -> list[tuple[str, str]]:
    return [
        ("\tapiAltDisabled bool\n", "\tapiAltDisabled bool\n\tozeroControlPins map[string][]string\n"),
        (
            "func newNetworkSpaceManagerWithContextAndApiAlt(ctx context.Context, storagePath string, apiAltEnabled bool) *NetworkSpaceManager {\n",
            "func newNetworkSpaceManagerWithContextAndApiAlt(ctx context.Context, storagePath string, apiAltEnabled bool) *NetworkSpaceManager {\n"
            "\treturn ozeroNewNetworkSpaceManager(ctx, storagePath, apiAltEnabled, nil)\n}\n\n"
            "func ozeroNewNetworkSpaceManager(ctx context.Context, storagePath string, apiAltEnabled bool, pins map[string][]string) *NetworkSpaceManager {\n",
        ),
        (
            "\t\tapiAltDisabled:                    !apiAltEnabled,\n",
            "\t\tapiAltDisabled:                    !apiAltEnabled,\n\t\tozeroControlPins:                  ozeroClonePins(pins),\n",
        ),
        (
            "\tnetworkSpaceManager.load()\n\treturn networkSpaceManager\n",
            "\tif err := networkSpaceManager.load(); pins != nil && err != nil && !os.IsNotExist(err) {\n"
            "\t\tnetworkSpaceManager.Close()\n\t\treturn nil\n\t}\n\treturn networkSpaceManager\n",
        ),
        (
            "\treturn newNetworkSpaceWithConnectSettingsAndApiAlt(self.ctx, key, values, storagePath, newNetworkSpaceConnectSettings(), false, !self.apiAltDisabled)\n",
            "\tif self.ozeroControlPins != nil && !ozeroCompatibleControlSpace(&key, &values) { return nil }\n"
            "\tsettings := newNetworkSpaceConnectSettings()\n"
            "\tif settings.Log == nil { settings.Log = connect.NewNoopLogger() }\n"
            "\treturn ozeroNewNetworkSpace(self.ctx, key, values, storagePath, settings, false, !self.apiAltDisabled, self.ozeroControlPins)\n",
        ),
        (
            "func (self *NetworkSpace) applyInPlaceValues(values *NetworkSpaceValues) bool {\n",
            "func (self *NetworkSpace) applyInPlaceValues(values *NetworkSpaceValues) bool {\n"
            "\tself.stateLock.Lock()\n\tpinned, key := self.ozeroControlPins != nil, self.key\n\tself.stateLock.Unlock()\n"
            "\tif pinned && !ozeroCompatibleControlSpace(&key, values) { return false }\n",
        ),
        (
            "\tpreviousValues := copyValues\n\tcallback(&copyValues)\n",
            "\tpreviousValues := copyValues\n\tcallback(&copyValues)\n"
            "\tif self.ozeroControlPins != nil && !ozeroCompatibleControlSpace(key, &copyValues) { return nil }\n",
        ),
        (
            "\tif values.MigrationHostName == toKey.HostName {\n\t\tvalues.MigrationHostName = \"\"\n\t}\n",
            "\tif values.MigrationHostName == toKey.HostName {\n\t\tvalues.MigrationHostName = \"\"\n\t}\n"
            "\tif self.ozeroControlPins != nil && !ozeroCompatibleControlSpace(toKey, &values) { return false }\n",
        ),
        (
            "\treplacementNetworkSpaces := map[NetworkSpaceKey]*NetworkSpace{}\n",
            "\tif self.ozeroControlPins != nil {\n"
            "\t\tfor _, state := range storedState.NetworkSpaces {\n"
            "\t\t\tif state == nil || !ozeroCompatibleControlSpace(&state.Key, &state.Values) { return fmt.Errorf(\"incompatible saved URnetwork space\") }\n"
            "\t\t}\n\t}\n\treplacementNetworkSpaces := map[NetworkSpaceKey]*NetworkSpace{}\n",
        ),
        (
            "\t\treplacement.setNetworkSpaceManager(self)\n",
            "\t\tif replacement == nil { return fmt.Errorf(\"incompatible saved URnetwork space\") }\n"
            "\t\treplacement.setNetworkSpaceManager(self)\n",
        ),
        (
            "\tcopyNetworkSpace.setNetworkSpaceManager(self)\n",
            "\tif copyNetworkSpace == nil { return nil }\n\tcopyNetworkSpace.setNetworkSpaceManager(self)\n",
        ),
        (
            "\ttoNetworkSpace.setNetworkSpaceManager(self)\n",
            "\tif toNetworkSpace == nil { return false }\n\ttoNetworkSpace.setNetworkSpaceManager(self)\n",
        ),
        (
            "\treplacement := self.newNetworkSpace(*key, closedNetworkSpace.valuesCopy(), self.envStoragePath(key))\n\treplacement.setNetworkSpaceManager(self)\n",
            "\treplacement := self.newNetworkSpace(*key, closedNetworkSpace.valuesCopy(), self.envStoragePath(key))\n"
            "\tif replacement == nil { return }\n\treplacement.setNetworkSpaceManager(self)\n",
        ),
    ]


def install_client_registration(sources: dict[str, Path], lock: dict) -> None:
    if lock.get("upstream", {}).get("sdk", {}).get("commit") != "e3e8fb3db456d9d0c4927522c4e64d746409bd36":
        fail("URnetwork client registration requires the reviewed SDK revision")
    target = sources["sdk"] / "cgo" / "ozero_registration_cgo.go"
    if target.exists():
        fail("Pinned SDK already contains the Ozero registration source")
    shutil.copyfile(Path(__file__).with_name(target.name), target)


def install_provide_control(sources: dict[str, Path], lock: dict) -> None:
    if lock.get("upstream", {}).get("sdk", {}).get("commit") != "e3e8fb3db456d9d0c4927522c4e64d746409bd36":
        fail("URnetwork provide control requires the reviewed SDK revision")
    for name, target in (
        ("ozero_provide.go", sources["sdk"] / "ozero_provide.go"),
        ("ozero_provide_test.go", sources["sdk"] / "ozero_provide_test.go"),
        ("ozero_provide_cgo.go", sources["sdk"] / "cgo" / "ozero_provide_cgo.go"),
    ):
        if target.exists():
            fail("Pinned SDK already contains the Ozero provide control source")
        shutil.copyfile(Path(__file__).with_name(name), target)


def install_linux_provider_snapshot(sources: dict[str, Path], lock: dict) -> str:
    """Bind the SDK's provider grid to the current controller and destination event."""
    if lock.get("upstream", {}).get("sdk", {}).get("commit") != "e3e8fb3db456d9d0c4927522c4e64d746409bd36":
        fail("URnetwork provider snapshot requires the reviewed SDK revision")
    source = sources["sdk"] / "connect_view_controller.go"
    patched = source.read_text(encoding="utf-8")
    replacements = (
        ("\tgeneration uint64\n\t// providerGridPointList", "\tgeneration uint64\n\tozeroEpoch uint64\n\t// providerGridPointList"),
        ("\tgeneration uint64\n\n\tsideLength", "\tgeneration uint64\n\tozeroEpoch uint64\n\n\tsideLength"),
        ("\t\t\tgrid.generation = self.generation\n", "\t\t\tgrid.generation = self.generation\n\t\t\tgrid.ozeroEpoch = self.ozeroEpoch\n"),
        (
            "func (self *ConnectViewController) ConnectLocationChanged(location *ConnectLocation) {\n"
            "\tretainRemoteGrid := false\n\tselectedLocationChanged := false\n\tfunc() {\n"
            "\t\tself.stateLock.Lock()\n\t\tdefer self.stateLock.Unlock()\n",
            "func (self *ConnectViewController) ConnectLocationChanged(location *ConnectLocation) {\n"
            "\tretainRemoteGrid := false\n\tselectedLocationChanged := false\n\tfunc() {\n"
            "\t\tself.stateLock.Lock()\n\t\tdefer self.stateLock.Unlock()\n\t\tself.ozeroEpoch++\n",
        ),
    )
    for before, after in replacements:
        if patched.count(before) != 1:
            fail("Pinned SDK provider snapshot anchors changed")
        patched = patched.replace(before, after, 1)
    source.write_text(patched, encoding="utf-8", newline="\n")
    for name, target in (
        ("ozero_provider_ready.go", sources["sdk"] / "ozero_provider_ready.go"),
        ("ozero_provider_ready_test.go", sources["sdk"] / "ozero_provider_ready_test.go"),
        ("ozero_provider_ready_cgo.go", sources["sdk"] / "cgo" / "ozero_provider_ready_cgo.go"),
    ):
        if target.exists():
            fail("Pinned SDK already contains the Ozero provider snapshot source")
        shutil.copyfile(Path(__file__).with_name(name), target)
    return hashlib.sha256(patched.encode("utf-8")).hexdigest()


def canonicalize_urnetwork_module_paths(contents: str, *, go_mod: bool) -> str:
    """Rewrite the old SDK paths to match the pinned modules' /v2026 module paths."""
    for old_path, canonical_path in SDK_CANONICAL_MODULE_PATHS.items():
        contents = re.sub(
            re.escape(old_path) + r"(?!/v2026)",
            canonical_path,
            contents,
        )
        if go_mod:
            contents = re.sub(
                rf"(?m)^([ \t]*){re.escape(canonical_path)}[ \t]+v0\.0\.0([ \t]*(?://.*)?)$",
                rf"\g<1>{canonical_path} {SDK_CANONICAL_MODULE_VERSION}\g<2>",
                contents,
            )
    return contents


def apply_sdk_module_path_compatibility_patch(sources: dict[str, Path], lock: dict) -> str:
    """Normalize pinned SDK/connect sources to one canonical path per fork."""
    expected_lock = {
        "canonicalVersion": SDK_CANONICAL_MODULE_VERSION,
        "modules": {
            old_path: {"canonicalPath": canonical_path, "source": old_path.rsplit("/", 1)[-1]}
            for old_path, canonical_path in SDK_CANONICAL_MODULE_PATHS.items()
        },
    }
    configured_lock = lock.get("upstream", {}).get("modulePathCompatibility")
    if configured_lock != expected_lock:
        fail("URnetwork module path compatibility lock does not match the pinned fork modules")
    module_files = {
        sources["sdk"] / "go.mod": {"glog": "../glog", "quic-go": "../quic-go"},
        sources["sdk"] / "cgo/go.mod": {"glog": "../../glog", "quic-go": "../../quic-go"},
        sources["connect"] / "go.mod": {"glog": "../glog", "quic-go": "../quic-go"},
    }
    for go_mod_path, relative_replacements in module_files.items():
        if not go_mod_path.is_file():
            fail(f"Pinned URnetwork source is missing {go_mod_path.name}")
        contents = canonicalize_urnetwork_module_paths(
            go_mod_path.read_text(encoding="utf-8"), go_mod=True
        )
        for old_path, canonical_path in SDK_CANONICAL_MODULE_PATHS.items():
            if f"{canonical_path} {SDK_CANONICAL_MODULE_VERSION}" not in contents:
                fail(f"Pinned URnetwork module file is missing canonical requirement {canonical_path}")
            dependency = "glog" if old_path.endswith("/glog") else "quic-go"
            relative_path = relative_replacements[dependency]
            if f"replace {canonical_path} => {relative_path}" not in contents:
                fail(f"Pinned URnetwork module file has an unexpected replacement for {canonical_path}")
            if re.search(re.escape(old_path) + r"(?!/v2026)", contents):
                fail(f"Pinned URnetwork module file contains a non-canonical path for {old_path}")
        go_mod_path.write_text(contents, encoding="utf-8", newline="\n")

    normalize_sdk_source_paths((sources["sdk"], sources["connect"]))

    patch_description = SDK_MODULE_PATH_COMPATIBILITY_PATCH + json.dumps(
        configured_lock, sort_keys=True, separators=(",", ":")
    )
    return hashlib.sha256(patch_description.encode("utf-8")).hexdigest()


def normalize_sdk_source_paths(source_roots: tuple[Path, Path]) -> None:
    for source_root in source_roots:
        nested_modules = {
            module_file.parent
            for module_file in source_root.rglob("go.mod")
            if module_file.parent != source_root
            and not (source_root.name == "sdk" and module_file.parent == source_root / "cgo")
        }
        for source_path in source_root.rglob("*.go"):
            if any(source_path.is_relative_to(module_root) for module_root in nested_modules):
                continue
            original = source_path.read_text(encoding="utf-8")
            normalized = canonicalize_urnetwork_module_paths(original, go_mod=False)
            if normalized != original:
                source_path.write_text(normalized, encoding="utf-8", newline="\n")
            for old_path in SDK_CANONICAL_MODULE_PATHS:
                if re.search(re.escape(old_path) + r"(?!/v2026)", normalized):
                    fail(f"Pinned URnetwork source retains a non-canonical import for {old_path}")


def dns_test_overlay(connect: Path, temp: Path, native_test: Path) -> Path:
    target = connect / native_test.name
    if target.exists():
        fail("Pinned connect source already contains the Ozero DNS test")
    shutil.copyfile(native_test, target)
    empty = temp / "ozero-empty-test.go"
    empty.write_text("package connect\n", encoding="utf-8")
    replacements = {
        str(path.resolve()): str(empty.resolve())
        for path in connect.glob("*_test.go")
        if path != target
    }
    overlay = temp / "ozero-dns-test-overlay.json"
    overlay.write_text(json.dumps({"Replace": replacements}), encoding="utf-8")
    return overlay


def run_control_pins_test(go_binary: Path, sdk: Path, temp: Path, env: dict) -> None:
    empty = temp / "ozero-sdk-empty-test.go"
    empty.write_text("package sdk\n", encoding="utf-8")
    replacements = {
        str(path.resolve()): str(empty.resolve())
        for path in sdk.glob("*_test.go")
        if path.name not in {"ozero_control_pins_test.go", "ozero_provider_ready_test.go", "ozero_provide_test.go"}
    }
    overlay = temp / "ozero-sdk-pins-overlay.json"
    overlay.write_text(json.dumps({"Replace": replacements}), encoding="utf-8")
    run([str(go_binary), "test", "-overlay", str(overlay), "-count=1", "-run",
         "^TestOzero(ControlPins|ProviderReady|Provide)$", "."],
        cwd=sdk, env=env)


def verify_control_pins_abi(library: Path, env: dict) -> None:
    # Resolve the exact C ABI name and exercise only the invalid-handle guard.
    # No NetworkSpace, network access, credentials, or route changes are involved.
    probe = (
        "import ctypes,sys; "
        "lib=ctypes.CDLL(sys.argv[1]); fn=lib.urnet_ozero_set_control_pins; "
        "fn.argtypes=[ctypes.c_uint64,ctypes.c_char_p]; fn.restype=ctypes.c_bool; "
        "assert fn(0,b'{}') is False; "
        "new=lib.urnet_ozero_new_pinned_network_space_manager; "
        "new.argtypes=[ctypes.c_char_p,ctypes.c_char_p]; new.restype=ctypes.c_uint64; "
        "assert new(b'',b'{}') == 0; "
        "provide=lib.urnet_ozero_set_providing; "
        "provide.argtypes=[ctypes.c_uint64,ctypes.c_bool]; provide.restype=ctypes.c_bool; "
        "assert provide(0,False) is False; assert provide(0,True) is False; "
        "endpoint=lib.urnet_ozero_registration_endpoint; "
        "endpoint.argtypes=[ctypes.c_uint64,ctypes.POINTER(ctypes.c_void_p)]; endpoint.restype=ctypes.c_void_p; "
        "err=ctypes.c_void_p(); assert not endpoint(0,ctypes.byref(err)); "
        "register=lib.urnet_ozero_register_client; "
        "register.argtypes=[ctypes.c_uint64,ctypes.c_char_p,ctypes.c_int64,ctypes.POINTER(ctypes.c_void_p)]; "
        "register.restype=ctypes.c_void_p; assert not register(0,b'{}',100,ctypes.byref(err))"
    )
    run([sys.executable, "-c", probe, str(library)], cwd=library.parent, env=env)


def verify_linux_provider_abi(library: Path, env: dict) -> None:
    probe = (
        "import ctypes,sys; "
        "lib=ctypes.CDLL(sys.argv[1]); fn=lib.urnet_ozero_provider_ready; "
        "fn.argtypes=[ctypes.c_uint64,ctypes.c_char_p]; fn.restype=ctypes.c_bool; "
        "assert fn(0,b'{}') is False"
    )
    run([sys.executable, "-c", probe, str(library)], cwd=library.parent, env=env)


def build_linux(lock: dict, sources: dict[str, Path], temp: Path) -> tuple[Path, dict]:
    tools = lock["toolchains"]
    go_pin = tools["go"]["linuxX64"]
    zig_pin = tools["zig"]
    go_archive = temp / "go-linux.tar.gz"
    zig_archive = temp / "zig-linux.tar.xz"
    download_verified(go_pin["url"], go_pin["sha256"], go_archive)
    download_verified(zig_pin["url"], zig_pin["sha256"], zig_archive)
    go_root = temp / "go-toolchain"
    zig_root = temp / "zig-toolchain"
    extract_tar_safely(go_archive, go_root)
    extract_tar_safely(zig_archive, zig_root)
    go_binary = go_root / "go/bin/go"
    zig_binary = find_file(zig_root, "zig")
    if not go_binary.is_file() or not zig_binary.is_file():
        fail("Pinned Go or Zig executable is missing after extraction")

    cgo = sources["sdk"] / lock["upstream"]["sdk"]["cgoModulePath"]
    go_mod_path = cgo / "go.mod"
    module_path_patch_sha256 = apply_sdk_module_path_compatibility_patch(sources, lock)
    bootstrap_dns_sha256 = disable_bootstrap_plain_dns(sources, lock)
    control_pins_sha256 = install_control_pins(sources, lock)
    install_provide_control(sources, lock)
    install_client_registration(sources, lock)
    provider_snapshot_sha256 = install_linux_provider_snapshot(sources, lock)
    match = re.search(r"(?m)^go\s+([0-9]+\.[0-9]+\.[0-9]+)\s*$", go_mod_path.read_text(encoding="utf-8"))
    if match is None or match.group(1) != tools["go"]["version"]:
        fail("Pinned SDK cgo module Go directive does not match the locked Go toolchain")
    if not (cgo / "go.sum").is_file():
        fail("Pinned SDK cgo module has no go.sum")

    env = os.environ.copy()
    env["PATH"] = os.pathsep.join([str(go_binary.parent), str(zig_binary.parent), env.get("PATH", "")])
    env["WARP_VERSION"] = lock["sdkVersion"]
    env["GOFLAGS"] = "-mod=readonly"
    env["GOTOOLCHAIN"] = "local"
    env["LINUX_AMD64_CC"] = f"{zig_binary} cc -target {zig_pin['linuxTarget']}"
    env["GOOS"] = "linux"
    env["GOARCH"] = "amd64"
    env["CGO_ENABLED"] = "1"
    env["GOEXPERIMENT"] = "greenteagc"
    run([str(go_binary), "version"], cwd=cgo, env=env)
    env["CC"] = env["LINUX_AMD64_CC"]
    run_control_pins_test(go_binary, sources["sdk"], temp, env)
    run(["make", "build_linux_amd64"], cwd=cgo, env=env)

    native_test = Path(__file__).with_name("ozero_bootstrap_dns_test.go")
    overlay = dns_test_overlay(sources["connect"], temp, native_test)
    env["CC"] = env["LINUX_AMD64_CC"]
    run(
        [str(go_binary), "test", "-overlay", str(overlay), "-count=1", "-run", "^TestOzeroBootstrapDns$", "."],
        cwd=sources["connect"],
        env=env,
    )

    output = cgo / "build/linux/amd64/libURnetworkSdk.so"
    if not output.is_file() or output.stat().st_size == 0:
        fail("Pinned URnetwork SDK build did not produce libURnetworkSdk.so")
    verify_elf_x64(output)
    verify_control_pins_abi(output, env)
    verify_linux_provider_abi(output, env)
    return output, {
        "go": {"version": tools["go"]["version"], **go_pin},
        "zig": {"version": zig_pin["version"], "url": zig_pin["url"], "sha256": zig_pin["sha256"]},
        "modulePathCompatibilitySha256": module_path_patch_sha256,
        "bootstrapDnsSourceSha256": bootstrap_dns_sha256,
        "controlPinsSourceSha256": control_pins_sha256,
        "providerSnapshotSourceSha256": provider_snapshot_sha256,
    }


def build_windows(lock: dict, sources: dict[str, Path], temp: Path) -> tuple[Path, dict]:
    tools = lock["toolchains"]
    go_pin = tools["go"]["windowsX64"]
    llvm_pin = tools["llvmMingw"]
    go_archive = temp / "go-windows.zip"
    llvm_archive = temp / "llvm-mingw-windows.zip"
    download_verified(go_pin["url"], go_pin["sha256"], go_archive)
    download_verified(llvm_pin["url"], llvm_pin["sha256"], llvm_archive)
    go_root = temp / "go-toolchain"
    llvm_root = temp / "llvm-mingw-toolchain"
    extract_zip_safely(go_archive, go_root)
    extract_zip_safely(llvm_archive, llvm_root)
    go_binary = find_file(go_root, "go.exe")
    mingw_bin = find_file(llvm_root, "x86_64-w64-mingw32-clang.exe").parent
    if not (mingw_bin / "llvm-readobj.exe").is_file():
        fail("Pinned llvm-mingw archive is missing llvm-readobj.exe")

    cgo = sources["sdk"] / lock["upstream"]["sdk"]["cgoModulePath"]
    go_mod_path = cgo / "go.mod"
    module_path_patch_sha256 = apply_sdk_module_path_compatibility_patch(sources, lock)
    bootstrap_dns_sha256 = disable_bootstrap_plain_dns(sources, lock)
    control_pins_sha256 = install_control_pins(sources, lock)
    install_provide_control(sources, lock)
    install_client_registration(sources, lock)
    match = re.search(r"(?m)^go\s+([0-9]+\.[0-9]+\.[0-9]+)\s*$", go_mod_path.read_text(encoding="utf-8"))
    if match is None or match.group(1) != tools["go"]["version"]:
        fail("Pinned SDK cgo module Go directive does not match the locked Go toolchain")
    if not (cgo / "go.sum").is_file():
        fail("Pinned SDK cgo module has no go.sum")

    env = os.environ.copy()
    env["PATH"] = os.pathsep.join([str(go_binary.parent), str(mingw_bin), env.get("PATH", "")])
    env["GOFLAGS"] = "-mod=readonly"
    env["GOTOOLCHAIN"] = "local"
    env["GOEXPERIMENT"] = "greenteagc"
    env["CC"] = str(mingw_bin / "x86_64-w64-mingw32-clang.exe")
    env["CGO_ENABLED"] = "1"
    run_control_pins_test(go_binary, sources["sdk"], temp, env)
    script = sources["windows-build"] / lock["upstream"]["windowsBuildScript"]["path"]
    shell = shutil.which("pwsh") or shutil.which("powershell")
    if shell is None:
        fail("PowerShell is required to invoke the pinned upstream Windows SDK build script")
    run(
        [
            shell,
            "-NoLogo",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-File",
            str(script),
            "-Version",
            lock["sdkVersion"],
            "-SdkDir",
            str(cgo),
            "-Architectures",
            "amd64",
        ],
        cwd=sources["windows-build"],
        env=env,
    )
    output = cgo / "build/windows/amd64/URnetworkSdk.dll"
    if not output.is_file() or output.stat().st_size == 0:
        fail("Pinned URnetwork SDK build did not produce URnetworkSdk.dll")
    verify_pe_x64(output)
    verify_control_pins_abi(output, env)
    return output, {
        "go": {"version": tools["go"]["version"], **go_pin},
        "llvmMingw": {
            "version": llvm_pin["version"],
            "runtime": llvm_pin["runtime"],
            "url": llvm_pin["url"],
            "sha256": llvm_pin["sha256"],
        },
        "modulePathCompatibilitySha256": module_path_patch_sha256,
        "bootstrapDnsSourceSha256": bootstrap_dns_sha256,
        "controlPinsSourceSha256": control_pins_sha256,
    }


def collect_staging_source_files(
    sdk_root: Path, sdk_entry: dict, sources: dict[str, Path], lock: dict,
    toolchain: dict, target: str,
) -> tuple[Path, Path, dict, dict]:
    module_dir = sdk_root / sdk_entry["cgoModulePath"]
    go_sum_path = module_dir / "go.sum"
    source_lock = lock["upstream"]["buildSourceLock"]
    source_lock_root = sources["build-source-lock"]
    source_lock_modules = source_lock_root / ".gitmodules"
    source_files = {
        "urnetworkModulePathCompatibilityPatchSha256": toolchain["modulePathCompatibilitySha256"],
        "urnetworkBootstrapDnsSourceSha256": toolchain["bootstrapDnsSourceSha256"],
        "urnetworkControlPinsSourceSha256": toolchain["controlPinsSourceSha256"],
        "urnetworkControlPinsSdkSha256": sha256_file(Path(__file__).with_name("ozero_control_pins.go")),
        "urnetworkControlPinsCgoSha256": sha256_file(Path(__file__).with_name("ozero_control_pins_cgo.go")),
        "urnetworkControlPinsTestSha256": sha256_file(Path(__file__).with_name("ozero_control_pins_test.go")),
        "urnetworkProvideSdkSha256": sha256_file(Path(__file__).with_name("ozero_provide.go")),
        "urnetworkProvideCgoSha256": sha256_file(Path(__file__).with_name("ozero_provide_cgo.go")),
        "urnetworkRegistrationCgoSha256": sha256_file(Path(__file__).with_name("ozero_registration_cgo.go")),
        "urnetworkProvideTestSha256": sha256_file(Path(__file__).with_name("ozero_provide_test.go")),
        "urnetworkBootstrapDnsTestSha256": sha256_file(Path(__file__).with_name("ozero_bootstrap_dns_test.go")),
        "cgoMakefileSha256": sha256_file(module_dir / "Makefile"),
        "cgoHeaderSha256": sha256_file(module_dir / "include/urnetwork_sdk.h"),
        "sdkGoModSha256": sha256_file(sdk_root / "go.mod"),
        "buildSourceLockGitmodulesSha256": sha256_file(source_lock_modules),
        "connectGoModSha256": sha256_file(sources["connect"] / "go.mod"),
        "connectSctpGoModSha256": sha256_file(sources["connect"] / "sctp/go.mod"),
    }
    if target == "linux-x86_64":
        source_files.update({
            "urnetworkProviderSnapshotSourceSha256": toolchain["providerSnapshotSourceSha256"],
            "urnetworkProviderSnapshotSdkSha256": sha256_file(Path(__file__).with_name("ozero_provider_ready.go")),
            "urnetworkProviderSnapshotCgoSha256": sha256_file(Path(__file__).with_name("ozero_provider_ready_cgo.go")),
            "urnetworkProviderSnapshotTestSha256": sha256_file(Path(__file__).with_name("ozero_provider_ready_test.go")),
        })
    if target == "windows-x86_64":
        windows_script = sources["windows-build"] / lock["upstream"]["windowsBuildScript"]["path"]
        source_files["windowsBuildScriptSha256"] = sha256_file(windows_script)
    return module_dir, go_sum_path, source_lock, source_files


def write_staging_manifest(
    staged_directory: Path, target: str, target_info: dict, sdk_entry: dict,
    sdk_root: Path, sdk_license: Path, module_dir: Path, go_sum_path: Path,
    source_lock: dict, source_files: dict, pinned_gitlinks: dict[str, str],
    revisions: dict[str, str], toolchain: dict, lock_bytes: bytes,
    staged_artifact: Path, notice_path: Path, notice_entries: list[dict],
    license_text_ids: list[str],
) -> None:
    manifest = {
        "schemaVersion": 1,
        "target": target,
        "sdk": {
            "repository": sdk_entry["repository"],
            "commit": sdk_entry["commit"],
            "cgoGoModSha256": sha256_file(module_dir / "go.mod"),
            "cgoGoSumSha256": sha256_file(module_dir / "go.sum"),
            "licenseSha256": sha256_file(sdk_license),
            "licenseCatalogSha256": sha256_file(sdk_root / sdk_entry["licenseCatalogPath"]),
        },
        "sourceLock": {
            "repository": source_lock["repository"],
            "commit": source_lock["commit"],
            "pinnedSubmodules": dict(sorted(pinned_gitlinks.items())),
            "dependenciesUsed": {
                name: revisions[name]
                for name in sorted(source_lock["dependencies"])
            },
            "sdkLocalReplacementOverrides": source_lock.get(
                "sdkLocalReplacementOverrides", {}
            ),
            "sdkSubmoduleIgnored": pinned_gitlinks.get("sdk"),
        },
        "sourceRevisions": revisions,
        "buildInputs": {
            "sourceFiles": source_files,
            "goModuleHashes": go_sum_hash_manifest(go_sum_path),
        },
        "toolchains": toolchain,
        "stager": {
            "scriptSha256": sha256_file(SCRIPT_PATH),
            "lockSha256": hashlib.sha256(lock_bytes).hexdigest(),
        },
        "artifact": {
            "file": target_info["artifact"],
            "sha256": sha256_file(staged_artifact),
            "sizeBytes": staged_artifact.stat().st_size,
        },
        "notices": {
            "file": "THIRD-PARTY-LICENSES.txt",
            "sha256": sha256_file(notice_path),
            "components": notice_entries,
            "includedLicenseTexts": license_text_ids,
        },
    }
    (staged_directory / "build-manifest.json").write_text(
        json.dumps(manifest, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
        newline="\n",
    )


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--target", choices=sorted(TARGETS), required=True)
    args = parser.parse_args()
    target = args.target
    target_info = TARGETS[target]

    if platform.system() != target_info["system"]:
        fail(f"{target} must be staged on a {target_info['system']} runner")
    if platform.machine().lower() not in {"x86_64", "amd64"}:
        fail(f"{target} requires an x86_64 CI runner")

    lock_bytes = LOCK_PATH.read_bytes()
    lock = json.loads(lock_bytes)
    if lock.get("schemaVersion") != 1:
        fail("Unsupported URnetwork SDK source lock schema")
    temp_parent = os.environ.get("RUNNER_TEMP") or tempfile.gettempdir()
    destination = RESOURCE_ROOT / target_info["resource_directory"]
    RESOURCE_ROOT.mkdir(parents=True, exist_ok=True)

    with tempfile.TemporaryDirectory(prefix="ozero-urnetwork-sdk-", dir=temp_parent) as work:
        work_root = Path(work)
        source_root = work_root / "source"
        sources, revisions, pinned_gitlinks = collect_sources(lock, source_root, target)
        tool_root = work_root / "tools"
        tool_root.mkdir()
        if target == "linux-x86_64":
            artifact, toolchain = build_linux(lock, sources, tool_root)
        else:
            artifact, toolchain = build_windows(lock, sources, tool_root)

        sdk_entry = lock["upstream"]["sdk"]
        sdk_root = sources["sdk"]
        sdk_license = sdk_root / sdk_entry["licensePath"]
        if not sdk_license.is_file():
            fail("Pinned URnetwork SDK MPL license file is missing")
        notice, notice_entries, license_text_ids = generate_third_party_notice(
            sdk_root, target_info["license_target"]
        )

        staged_directory = Path(
            tempfile.mkdtemp(prefix=f".{target_info['resource_directory']}-stage-", dir=RESOURCE_ROOT)
        )
        staged_artifact = staged_directory / target_info["artifact"]
        shutil.copyfile(artifact, staged_artifact)
        shutil.copyfile(sdk_license, staged_directory / "LICENSE")
        notice_path = staged_directory / "THIRD-PARTY-LICENSES.txt"
        notice_path.write_text(notice, encoding="utf-8", newline="\n")

        module_dir, go_sum_path, source_lock, source_files = collect_staging_source_files(
            sdk_root, sdk_entry, sources, lock, toolchain, target
        )
        write_staging_manifest(
            staged_directory, target, target_info, sdk_entry, sdk_root, sdk_license,
            module_dir, go_sum_path, source_lock, source_files, pinned_gitlinks,
            revisions, toolchain, lock_bytes, staged_artifact, notice_path,
            notice_entries, license_text_ids,
        )
        try:
            publish_staged_directory(staged_directory, destination)
        finally:
            if staged_directory.exists():
                shutil.rmtree(staged_directory)

    print(f"Staged verified URnetwork SDK C ABI for {target} at {destination}")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except StagingError as exc:
        print(f"URnetwork SDK staging failed: {exc}", file=sys.stderr)
        sys.exit(1)
