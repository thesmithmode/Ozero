#!/usr/bin/env python3
"""Build the pinned upstream FPTN host API for one x64 desktop target."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import uuid
import zipfile
from pathlib import Path, PurePosixPath


ROOT = Path(__file__).resolve().parent
PINS = json.loads((ROOT / "pins.json").read_text(encoding="utf-8"))
OVERLAY = ROOT / "overlay"
FPTN_PIN = PINS["upstream"]
DEPENDENCY_PINS = PINS["dependencies"]


BUILD_COMMAND_TIMEOUT_SECONDS = 2 * 60 * 60
MAX_CONAN_SOURCE_ARCHIVE_SIZE = 16 * 1024 * 1024
MAX_CONAN_DEPENDENCY_CACHE_SIZE = 1536 * 1024 * 1024
CONAN_SOURCE_DOWNLOAD_ATTEMPTS = 3


def run(
    args: list[str],
    *,
    env: dict[str, str] | None = None,
    cwd: Path | None = None,
    capture_output: bool = False,
    capture_stderr: bool = False,
) -> str:
    command_name = Path(args[0]).name if args else "unknown command"
    try:
        result = subprocess.run(
            args,
            cwd=cwd,
            env=env,
            check=True,
            stdout=subprocess.PIPE if capture_output or capture_stderr else None,
            stderr=subprocess.PIPE if capture_stderr else subprocess.STDOUT,
            text=True,
            timeout=BUILD_COMMAND_TIMEOUT_SECONDS,
        )
    except subprocess.TimeoutExpired:
        raise RuntimeError(
            f"{command_name} exceeded the {BUILD_COMMAND_TIMEOUT_SECONDS}-second command timeout"
        ) from None
    except subprocess.CalledProcessError as failure:
        output = "\n".join(
            part for part in (failure.stdout, failure.stderr) if part
        )
        lines = output.splitlines()
        diagnostic_markers = (
            "CMake Error",
            "CMake Warning",
            "Could NOT find",
            "Configuring incomplete",
            "Generation step failed",
        )
        diagnostic_indexes = [
            index
            for index, line in enumerate(lines)
            if any(marker in line for marker in diagnostic_markers)
        ]
        diagnostic_context = []
        for index in diagnostic_indexes[-40:]:
            diagnostic_context.extend(lines[max(0, index - 2):min(len(lines), index + 8)])
        details = "\n".join(dict.fromkeys((diagnostic_context + lines[-80:])[-160:]))
        raise RuntimeError(
            f"{command_name} exited with status {failure.returncode}:\n{details}"
        ) from None
    return result.stdout.strip() if capture_output else ""


def git_checkout(repository: str, commit: str, destination: Path) -> Path:
    destination.mkdir(parents=True, exist_ok=True)
    run(["git", "init", str(destination)])
    run(["git", "-C", str(destination), "remote", "add", "origin", repository])
    run(["git", "-C", str(destination), "fetch", "--depth", "1", "origin", commit])
    run(["git", "-C", str(destination), "checkout", "--detach", "FETCH_HEAD"])
    actual = run(["git", "-C", str(destination), "rev-parse", "HEAD"], capture_output=True)
    if actual != commit:
        raise RuntimeError(f"Pinned source verification failed for {repository}")
    return destination


def download_conan_source(
    filename: str,
    url: str,
    expected_size: int,
    expected_sha256: str,
    cache_path: Path,
) -> None:
    validate_conan_source_pin(url, expected_size, expected_sha256)

    cache_path.parent.mkdir(parents=True, exist_ok=True)
    if cache_path.is_symlink():
        cache_path.unlink()
    if cache_path.exists():
        if not cache_path.is_file():
            raise RuntimeError("Conan source cache entry is not a regular file")
        cache_matches = (
            cache_path.stat().st_size == expected_size
            and sha256(cache_path) == expected_sha256
        )
        if cache_matches:
            print(
                f"Verified Conan source: {filename} ({expected_size} bytes, "
                f"SHA-256 {expected_sha256[:12]})"
            )
            return
        cache_path.unlink()

    temporary_path = cache_path.with_name(f"{cache_path.name}.{uuid.uuid4().hex}.part")
    try:
        for attempt in range(CONAN_SOURCE_DOWNLOAD_ATTEMPTS):
            try:
                byte_count, digest = fetch_conan_source(url, temporary_path)
            except urllib.error.HTTPError as error:
                error.close()
                temporary_path.unlink(missing_ok=True)
                if attempt + 1 == CONAN_SOURCE_DOWNLOAD_ATTEMPTS or error.code not in {
                    618,
                    500,
                    502,
                    503,
                    504,
                }:
                    raise RuntimeError(
                        f"Pinned Conan source archive download failed for {filename}"
                    ) from None
                continue
            except (urllib.error.URLError, TimeoutError, ConnectionError):
                temporary_path.unlink(missing_ok=True)
                if attempt + 1 == CONAN_SOURCE_DOWNLOAD_ATTEMPTS:
                    raise RuntimeError(
                        f"Pinned Conan source archive download failed for {filename}"
                    ) from None
                continue

            if byte_count != expected_size or digest != expected_sha256:
                temporary_path.unlink(missing_ok=True)
                if attempt + 1 == CONAN_SOURCE_DOWNLOAD_ATTEMPTS:
                    raise RuntimeError(
                        f"Pinned Conan source archive verification failed for {filename}"
                    )
                continue

            temporary_path.replace(cache_path)
            print(
                f"Verified Conan source: {filename} ({expected_size} bytes, "
                f"SHA-256 {expected_sha256[:12]})"
            )
            return
    finally:
        temporary_path.unlink(missing_ok=True)

    raise RuntimeError(f"Pinned Conan source archive download failed for {filename}")


def validate_conan_source_pin(url: str, expected_size: int, expected_sha256: str) -> None:
    if not url.startswith("https://github.com/"):
        raise RuntimeError("Pinned Conan source URL is not an allowed HTTPS release URL")
    if len(expected_sha256) != 64 or any(
        character not in "0123456789abcdef" for character in expected_sha256
    ):
        raise RuntimeError("Pinned Conan source SHA-256 is invalid")
    if not isinstance(expected_size, int) or isinstance(expected_size, bool) or not (
        1 <= expected_size <= MAX_CONAN_SOURCE_ARCHIVE_SIZE
    ):
        raise RuntimeError("Pinned Conan source size is invalid")

def fetch_conan_source(url: str, temporary_path: Path) -> tuple[int, str]:
    parts = urllib.parse.urlsplit(url)
    query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
    query.append(("ozero-cache-bust", uuid.uuid4().hex))
    request_url = urllib.parse.urlunsplit(parts._replace(query=urllib.parse.urlencode(query)))
    digest = hashlib.sha256()
    byte_count = 0
    with urllib.request.urlopen(request_url, timeout=60) as response:
        with temporary_path.open("wb") as archive:
            while True:
                chunk = response.read(1024 * 1024)
                if not chunk:
                    break
                byte_count += len(chunk)
                if byte_count > MAX_CONAN_SOURCE_ARCHIVE_SIZE:
                    raise RuntimeError("Pinned Conan source archive exceeds its size limit")
                digest.update(chunk)
                archive.write(chunk)
    return byte_count, digest.hexdigest()


def stage_conan_source_cache(cache_root: Path) -> None:
    print("FPTN phase: pinned Conan source prefetch")
    for filename, pin in PINS["conan"]["sources"].items():
        digest = pin["sha256"]
        download_conan_source(
            filename,
            pin["url"],
            pin["size"],
            digest,
            cache_root / "s" / digest,
        )


def stage_pinned_conan_recipes(workspace: Path, env: dict[str, str]) -> None:
    cci_pin = PINS["conan"]["conanCenterIndex"]
    cci_root = git_checkout(
        cci_pin["repository"],
        cci_pin["commit"],
        workspace,
    )
    print("FPTN phase: pinned Conan recipe export")
    for name, recipe_pin in PINS["conan"]["recipes"].items():
        recipe = cci_root / "recipes" / name / "all"
        conanfile = recipe / "conanfile.py"
        conandata = recipe / "conandata.yml"
        version = recipe_pin["version"]
        source_pin = PINS["conan"]["sources"].get(recipe_pin["source"])
        if not conanfile.is_file() or source_pin is None:
            raise RuntimeError(f"Pinned Conan recipe data is incomplete for {name}")
        source_url, source_sha256 = conan_recipe_source_pin(conandata, version)
        if source_url != source_pin["url"] or source_sha256 != source_pin["sha256"]:
            raise RuntimeError(f"Pinned Conan recipe source does not match the archive pin for {name}")
        run(
            [
                "conan",
                "export",
                str(recipe),
                f"--name={name}",
                f"--version={version}",
                "--no-remote",
            ],
            env=env,
        )


def conan_build_profile_args(target: str) -> list[str]:
    if target == "windows-x86_64":
        return ["-s:b", "compiler.cppstd=17"]
    return []


def conan_cache_manifest_path(archive_path: Path) -> Path:
    return archive_path.with_suffix(archive_path.suffix + ".manifest.json")


def conan_package_count(listing: str) -> int:
    try:
        data = json.loads(listing)
    except (TypeError, json.JSONDecodeError):
        return 0
    package_count = 0
    for origin in data.values() if isinstance(data, dict) else ():
        if not isinstance(origin, dict):
            continue
        for recipe in origin.values():
            revisions = recipe.get("revisions", {}) if isinstance(recipe, dict) else {}
            if not isinstance(revisions, dict):
                continue
            package_count += sum(conan_revision_package_count(revision) for revision in revisions.values())
    return package_count


def conan_revision_package_count(recipe_revision: object) -> int:
    packages = recipe_revision.get("packages", {}) if isinstance(recipe_revision, dict) else {}
    if not isinstance(packages, dict):
        return 0
    return sum(
        1 for package in packages.values()
        if isinstance(package, dict) and package.get("revisions")
    )


def verify_conan_cache_archive(archive_path: Path) -> bool:
    manifest_path = conan_cache_manifest_path(archive_path)
    try:
        if archive_path.is_symlink() or manifest_path.is_symlink():
            return False
        if not archive_path.is_file() or not manifest_path.is_file():
            return False
        archive_size = archive_path.stat().st_size
        if not 0 < archive_size <= MAX_CONAN_DEPENDENCY_CACHE_SIZE:
            return False
        manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return False
    return (
        isinstance(manifest, dict)
        and manifest.get("version") == 1
        and manifest.get("size") == archive_size
        and manifest.get("sha256") == sha256(archive_path)
    )


def discard_conan_cache_archive(archive_path: Path) -> None:
    archive_path.unlink(missing_ok=True)
    conan_cache_manifest_path(archive_path).unlink(missing_ok=True)


def write_conan_cache_manifest(archive_path: Path) -> bool:
    try:
        archive_size = archive_path.stat().st_size
        if not 0 < archive_size <= MAX_CONAN_DEPENDENCY_CACHE_SIZE:
            return False
        manifest = {
            "version": 1,
            "size": archive_size,
            "sha256": sha256(archive_path),
        }
        manifest_path = conan_cache_manifest_path(archive_path)
        temporary_manifest = manifest_path.with_name(f"{manifest_path.name}.{uuid.uuid4().hex}.tmp")
        temporary_manifest.write_text(
            json.dumps(manifest, sort_keys=True) + "\n",
            encoding="utf-8",
        )
        temporary_manifest.replace(manifest_path)
        return True
    except OSError:
        return False


def restore_conan_dependency_cache(archive_path: Path, conan_home: Path, env: dict[str, str]) -> bool:
    if not verify_conan_cache_archive(archive_path):
        discard_conan_cache_archive(archive_path)
        return False
    restore_env = env.copy()
    restore_env["CONAN_HOME"] = str(conan_home)
    try:
        run(["conan", "cache", "restore", str(archive_path)], env=restore_env)
        run(["conan", "cache", "check-integrity", "*"], env=restore_env)
        listing = run(
            ["conan", "list", "*:*#*", "--format=json"],
            env=restore_env,
            capture_output=True,
            capture_stderr=True,
        )
        if conan_package_count(listing) == 0:
            raise RuntimeError("Restored Conan dependency cache contains no binary packages")
    except (OSError, RuntimeError, subprocess.TimeoutExpired):
        shutil.rmtree(conan_home, ignore_errors=True)
        print("FPTN Conan dependency cache rejected; continuing with a clean cache")
        return False
    print("FPTN Conan dependency cache restored and verified")
    return True


def save_conan_dependency_cache(archive_path: Path, env: dict[str, str]) -> bool:
    temporary_archive = archive_path.with_name(f"{archive_path.stem}.{uuid.uuid4().hex}.tgz")
    try:
        archive_path.parent.mkdir(parents=True, exist_ok=True)
        listing = run(
            ["conan", "list", "*:*#*", "--format=json"],
            env=env,
            capture_output=True,
            capture_stderr=True,
        )
        if conan_package_count(listing) == 0:
            print("FPTN Conan dependency cache skipped because no packages were found")
            return False
        run(
            ["conan", "cache", "save", "*:*", "--no-source", "--file", str(temporary_archive)],
            env=env,
        )
        if not write_conan_cache_manifest(temporary_archive):
            temporary_archive.unlink(missing_ok=True)
            print("FPTN Conan dependency cache skipped because it exceeded the size limit")
            return False
        temporary_archive.replace(archive_path)
        manifest_path = conan_cache_manifest_path(temporary_archive)
        manifest_path.replace(conan_cache_manifest_path(archive_path))
    except (OSError, RuntimeError, subprocess.TimeoutExpired):
        temporary_archive.unlink(missing_ok=True)
        conan_cache_manifest_path(temporary_archive).unlink(missing_ok=True)
        print("FPTN Conan dependency cache could not be saved; build result is unaffected")
        return False
    print("FPTN Conan dependency cache saved")
    return True


def conan_recipe_source_pin(conandata: Path, version: str) -> tuple[str, str]:
    try:
        contents = conandata.read_text(encoding="utf-8")
    except OSError:
        raise RuntimeError("Pinned Conan recipe source metadata is unavailable") from None
    version_matches = list(
        re.finditer(rf"(?m)^  ['\"]?{re.escape(version)}['\"]?:\s*$", contents)
    )
    if len(version_matches) != 1:
        raise RuntimeError("Pinned Conan recipe source version is ambiguous")
    start = version_matches[0].end()
    next_version = re.search(r"(?m)^  ['\"][^'\"]+['\"]:\s*$", contents[start:])
    end = start + next_version.start() if next_version else len(contents)
    source_block = contents[start:end]

    def field(name: str) -> str:
        matches = re.findall(rf"(?m)^    {name}: ['\"]?([^'\"\s]+)['\"]?\s*$", source_block)
        if len(matches) != 1:
            raise RuntimeError("Pinned Conan recipe source metadata is invalid")
        return matches[0]

    return field("url"), field("sha256")


def conan_source_cache_core_conf_args(cache_root: Path) -> list[str]:
    absolute_cache_root = cache_root.resolve()
    return ["--core-conf", f"core.sources:download_cache={absolute_cache_root}"]


def replace_once(path: Path, old: str, new: str) -> None:
    source = path.read_text(encoding="utf-8")
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"Expected one known upstream source marker in {path.name}")
    path.write_text(source.replace(old, new, 1), encoding="utf-8", newline="\n")


def patch_vpn_manager(source: Path) -> None:
    header = source / "src/fptn-client/vpn/vpn_manager.h"
    replace_once(
        header,
        "  bool IsStarted();\n",
        "  bool IsStarted();\n  bool IsTerminal() const;\n",
    )

    implementation = source / "src/fptn-client/vpn/vpn_manager.cpp"
    text = implementation.read_text(encoding="utf-8")
    marker = "bool VpnManager::IsReconnecting() const { return reconnecting_; }"
    if text.count(marker) != 1:
        raise RuntimeError("Pinned VpnManager source marker changed")
    text = text.replace(
        marker,
        "bool VpnManager::IsTerminal() const { return gave_up_; }\n\n" + marker,
        1,
    )

    clean_call = "config_.route_manager->Clean();"
    if text.count(clean_call) != 2:
        raise RuntimeError("Pinned VpnManager route cleanup call count changed")
    text = text.replace(
        clean_call,
        "if (config_.route_manager) {\n"
        "        config_.route_manager->Clean();\n"
        "      }",
    )
    apply_call = "config_.route_manager->Apply(tun_name);"
    if text.count(apply_call) != 1:
        raise RuntimeError("Pinned VpnManager route apply call count changed")
    text = text.replace(
        apply_call,
        "if (config_.route_manager) {\n"
        "      config_.route_manager->Apply(tun_name);\n"
        "    }",
    )

    text = patch_vpn_manager_lifecycle(text)
    implementation.write_text(text, encoding="utf-8", newline="\n")


def patch_vpn_manager_lifecycle(text: str) -> str:
    start = text.find("bool VpnManager::Stop() {")
    end = text.find("\nstd::size_t VpnManager::GetSendRate()", start)
    if start < 0 or end < 0:
        raise RuntimeError("Pinned VpnManager Stop implementation markers changed")
    stop_implementation = """bool VpnManager::Stop() {
  {
    const std::unique_lock<std::mutex> lock(mutex_);  // mutex

    running_ = false;
  }

  {
    const std::unique_lock<std::mutex> lock(queue_mutex_);  // mutex

    ws_queue_cv_.notify_all();
  }
  {
    const std::unique_lock<std::mutex> lock(reconnect_mutex_);  // mutex

    reconnect_cv_.notify_all();
  }

  if (supervisor_thread_.joinable()) {
    supervisor_thread_.join();
  }
  if (thread_.joinable()) {
    thread_.join();
  }

  for (auto& task : pending_tasks_) {
    if (task.valid()) {
      task.wait();
    }
  }
  pending_tasks_.clear();

  if (config_.virtual_net_interface) {
    config_.virtual_net_interface->Stop();
  }
  if (config_.http_client) {
    config_.http_client->Stop();
  }

  {
    const std::unique_lock<std::mutex> lock(mutex_);  // mutex

    config_.virtual_net_interface.reset();
    config_.http_client.reset();
  }

  return true;
}"""
    text = text[:start] + stop_implementation + text[end:]
    start = text.find("void VpnManager::Supervise() {")
    end = text.find("\n}  // namespace fptn::vpn", start)
    if start < 0 or end < 0:
        raise RuntimeError("Pinned VpnManager supervisor markers changed")
    text = text[:start] + '''void VpnManager::Supervise() {
  while (running_) {
    std::unique_lock<std::mutex> lock(reconnect_mutex_);
    reconnect_cv_.wait_for(lock, std::chrono::milliseconds(100),
        [this]() { return !running_ || !config_.http_client->IsStarted(); });
    if (!running_) break;
    if (!config_.http_client->IsStarted()) {
      reconnecting_ = false;
      gave_up_ = true;
      break;
    }
    if (config_.http_client->IsConnected()) ever_connected_ = true;
  }
}
''' + text[end:]
    backoff_start = text.find("namespace {\nstd::chrono::seconds ReconnectBackoff(")
    backoff_end = text.find("}  // namespace\n", backoff_start)
    if backoff_start < 0 or backoff_end < 0:
        raise RuntimeError("Pinned VpnManager backoff markers changed")
    text = text[:backoff_start] + text[backoff_end + len("}  // namespace\n"):]
    return text


def patch_connection_retry(source: Path) -> None:
    directory = source / "src/fptn-protocol-lib/connection/connection_manager"
    header = directory / "connection_manager.h"
    implementation = directory / "connection_manager.cpp"
    replace_once(header, '#include <functional>\n',
                 '#include <functional>\n#include "ozero_fptn_retry.h"\n')
    replace_once(header, '  std::size_t reconnection_attempts_;\n',
                 '  OzeroFptnRetry ozero_retry_;\n')
    replace_once(implementation, '      reconnection_attempts_(0),\n', '')
    replace_once(implementation, '      config_(std::move(config)) {}  // NOLINT', '''      config_(std::move(config)) {  // NOLINT
  auto connected = config_.common.on_connected_callback;
  config_.common.on_connected_callback = [this, connected]() {
    ozero_retry_.Reset(OzeroFptnRetry::Clock::now());
    if (connected) connected();
  };
}''')
    text = implementation.read_text(encoding="utf-8")
    start = text.find("  // Time window for counting attempts (1 minute)", text.find("void ConnectionManager::Run()"))
    loop = text.find("    {\n      const std::unique_lock<std::mutex> lock(mutex_);", start)
    tail = text.find("    // Calculate time since last window start", loop)
    end = text.find("  running_ = false;\n}", tail)
    if min(start, loop, tail, end) < 0:
        raise RuntimeError("Pinned ConnectionManager retry markers changed")
    attempt = text[loop:tail]
    attempt_start = attempt.find('    {\n      const std::unique_lock<std::mutex> lock(mutex_);')
    attempt_end = attempt.find('    if (!running_) {\n      break;\n    }', attempt_start)
    if attempt_start != 0 or attempt_end < 0:
        raise RuntimeError("Pinned ConnectionManager attempt markers changed")
    attempt = ('    try {\n' + attempt[:attempt_end] + '''    } catch (const std::exception& ex) {
      SPDLOG_ERROR("WebSocket client exception: {}", ex.what());
    } catch (...) {
      SPDLOG_ERROR("WebSocket client unknown exception");
    }
''' + attempt[attempt_end:])
    text = (text[:start] + '''  ozero_retry_.Reset(OzeroFptnRetry::Clock::now());
  while (running_) {
''' + attempt + '''    if (!ozero_retry_.Failed(OzeroFptnRetry::Clock::now())) break;
    if (running_) std::this_thread::sleep_for(std::chrono::milliseconds(200));
  }
  if (running_) SPDLOG_ERROR("Connection failure: Could not establish connection");

''' + text[end:])
    implementation.write_text(text, encoding="utf-8", newline="\n")
    shutil.copy2(OVERLAY / "ozero_fptn_retry.h", directory / "ozero_fptn_retry.h")


def patch_login_source(source: Path) -> None:
    path = source / "src/fptn-protocol-lib/connection/connection_manager/connection_manager.cpp"
    text = path.read_text(encoding="utf-8")
    include_marker = "#include <nlohmann/json.hpp>\n"
    if text.count(include_marker) != 1:
        raise RuntimeError("Pinned ConnectionManager include marker changed")
    text = text.replace(
        include_marker,
        include_marker + "#include <openssl/crypto.h>\n",
        1,
    )

    namespace_marker = "namespace {\n\nstd::string ExtractErrorMessage"
    wiper = """namespace {

class SensitiveStringWiper final {
 public:
  explicit SensitiveStringWiper(std::string* value) : value_(value) {}
  ~SensitiveStringWiper() {
    if (value_ != nullptr && !value_->empty()) {
      OPENSSL_cleanse(value_->data(), value_->size());
    }
  }

 private:
  std::string* value_;
};

std::string ExtractErrorMessage"""
    if text.count(namespace_marker) != 1:
        raise RuntimeError("Pinned ConnectionManager namespace marker changed")
    text = text.replace(namespace_marker, wiper, 1)

    old_request = """  const std::string request = fmt::format(
      R"({{ "username": "{}", "password": "{}" }})", username, password);"""
    new_request = """  std::string request =
      nlohmann::json{{"username", username}, {"password", password}}.dump();
  const SensitiveStringWiper request_wiper(&request);"""
    if text.count(old_request) != 1:
        raise RuntimeError("Pinned ConnectionManager login request marker changed")
    text = text.replace(old_request, new_request, 1)

    unsafe_log = """      SPDLOG_ERROR(
          "Error: Request failed code: {} msg: {}", resp.code, latest_error_);"""
    safe_log = """      SPDLOG_ERROR("Login request failed (HTTP {})", resp.code);"""
    if text.count(unsafe_log) != 1:
        raise RuntimeError("Pinned ConnectionManager login log marker changed")
    text = text.replace(unsafe_log, safe_log, 1)
    path.write_text(text, encoding="utf-8", newline="\n")


def patch_local_time_source(source: Path) -> None:
    # The desktop owns network routing. An upstream NTP lookup would bypass it.
    root = source / "src/fptn-protocol-lib/time"
    replace_once(
        root / "time_provider.h",
        '  explicit TimeProvider(\n'
        '      NtpServers servers = {\n'
        '        {"pool.ntp.org", 123},\n'
        '        {"ru.pool.ntp.org", 123},\n'
        '        {"ntp.ix.ru", 123}\n'
        '      });',
        '  explicit TimeProvider(NtpServers servers = {});',
    )
    replace_once(
        root / "time_provider.cpp",
        '  ntp_thread_ = std::thread([this] {\n'
        '    const std::scoped_lock lock(mutex_);\n'
        '    Refresh();\n'
        '  });',
        '  if (!servers_.empty()) {\n'
        '    ntp_thread_ = std::thread([this] {\n'
        '      const std::scoped_lock lock(mutex_);\n'
        '      Refresh();\n'
        '    });\n'
        '  }',
    )


def copy_overlay(source: Path) -> None:
    host_dir = source / "src/fptn-client/host_api"
    host_dir.mkdir(parents=True, exist_ok=True)
    for name in (
        "CMakeLists.txt",
        "fptn_host_api.cpp",
        "fptn_host_api.h",
        "fptn_host_runner.cpp",
        "ozero_linux_owned_tun_device.h",
        "ozero_windows_packet_tun_device.h",
        "windows_packet_fixture_smoke.py",
    ):
        shutil.copy2(OVERLAY / name, host_dir / name)

    shutil.copy2(ROOT.parents[2] / "tests/native/fptn/windows_packet_fixture.cpp",
                 host_dir / "windows_packet_fixture.cpp")

    shutil.copy2(
        ROOT.parents[3] / "engine-fptn/src/main/cpp/src/censorship_strategy.h",
        host_dir / "censorship_strategy.h",
    )

    client_cmake = source / "src/fptn-client/CMakeLists.txt"
    cmake_text = client_cmake.read_text(encoding="utf-8")
    if "add_subdirectory(host_api)" in cmake_text:
        raise RuntimeError("Pinned FPTN source already contains host_api")
    client_cmake.write_text(
        cmake_text.rstrip() + "\n\n# Ozero host API overlay\nadd_subdirectory(host_api)\n",
        encoding="utf-8",
        newline="\n",
    )


def clone_dependencies(root: Path) -> dict[str, Path]:
    paths: dict[str, Path] = {}
    for name, pin in DEPENDENCY_PINS.items():
        if name == "wintun":
            continue
        paths[name] = git_checkout(
            pin["repository"],
            pin["commit"],
            root / name,
        )
    verify_yaff_compatibility(paths["yaff"])
    return paths


def verify_yaff_compatibility(source: Path) -> None:
    """Ensure the generated-code compiler and support headers share the pinned version."""
    expected_version = DEPENDENCY_PINS["yaff"].get("compatibilityVersion")
    actual_version = (source / "VERSION").read_text(encoding="utf-8").strip()
    if not expected_version or actual_version != expected_version:
        raise RuntimeError("Pinned YaFF source version does not match the compatibility pin")

    cmake = (source / "CMakeLists.txt").read_text(encoding="utf-8")
    version_template = (source / "include/yaff/version.h.in").read_text(encoding="utf-8")
    generator = (source / "src/compilation/cpp_gen.cpp").read_text(encoding="utf-8")
    cmake_markers = (
        'file(STRINGS "${CMAKE_CURRENT_SOURCE_DIR}/VERSION" YAFF_VERSION_STRING)',
        'project(yaff\n    VERSION ${YAFF_VERSION_STRING}',
    )
    if any(cmake.count(marker) != 1 for marker in cmake_markers):
        raise RuntimeError("Pinned YaFF CMake version source changed")
    if version_template.count("#define YAFF_VERSION @YAFF_VERSION_NUMBER@") != 1:
        raise RuntimeError("Pinned YaFF support header version marker changed")
    guard = 'Writer_ |= "#if YAFF_VERSION != " YAFF_STRINGIFY(YAFF_VERSION);'
    if generator.count(guard) != 1:
        raise RuntimeError("Pinned YaFF generated-code compatibility guard changed")


def download_wintun(root: Path) -> tuple[Path, Path]:
    pin = DEPENDENCY_PINS["wintun"]
    archive_path = root / "wintun-0.14.1.zip"
    digest = hashlib.sha256()
    with urllib.request.urlopen(pin["url"], timeout=60) as response, archive_path.open("wb") as output:
        while True:
            chunk = response.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
            output.write(chunk)
    if digest.hexdigest() != pin["sha256"]:
        archive_path.unlink(missing_ok=True)
        raise RuntimeError("Official Wintun archive SHA-256 verification failed")

    extracted = root / "wintun"
    extracted.mkdir()
    with zipfile.ZipFile(archive_path) as archive:
        for entry in archive.infolist():
            entry_path = PurePosixPath(entry.filename)
            if entry_path.is_absolute() or ".." in entry_path.parts:
                raise RuntimeError("Wintun archive contains an unsafe path")
            destination = extracted.joinpath(*entry_path.parts)
            destination.parent.mkdir(parents=True, exist_ok=True)
            if entry.is_dir():
                destination.mkdir(exist_ok=True)
            else:
                with archive.open(entry) as source_file, destination.open("wb") as output:
                    shutil.copyfileobj(source_file, output)

    source_root = next(
        (
            candidate
            for candidate in (extracted, *extracted.iterdir())
            if (candidate / "include/wintun.h").is_file()
            and (candidate / "bin/amd64/wintun.dll").is_file()
        ),
        None,
    )
    if source_root is None:
        raise RuntimeError("Official Wintun archive layout changed")
    return source_root, archive_path


def patch_external_build_files(source: Path, dependencies: dict[str, Path]) -> None:
    protocol_cmake = source / "src/fptn-protocol-lib/CMakeLists.txt"
    replace_once(
        protocol_cmake,
        'add_library("${PROJECT_NAME}_static" STATIC ${FPTN_CLIENT_PROTOCOL_SOURCES})',
        'add_library("${PROJECT_NAME}_static" STATIC ${FPTN_CLIENT_PROTOCOL_SOURCES})\n'
        'set_target_properties("${PROJECT_NAME}_static" PROPERTIES POSITION_INDEPENDENT_CODE ON)',
    )

    replace_once(
        protocol_cmake,
        "set(protobuf_files protocol/protocol.proto)\n",
        'set(Protobuf_IMPORT_DIRS "${CMAKE_CURRENT_SOURCE_DIR}/protocol")\n'
        'set(protobuf_files "${CMAKE_CURRENT_SOURCE_DIR}/protocol/protocol.proto")\n',
    )

    base64_cmake = source / "depends/cmake/FetchBase64.cmake"
    replace_once(
        base64_cmake,
        'set(Base64_SOURCE_DIR "${CMAKE_CURRENT_BINARY_DIR}/_deps/base64-src")',
        'set(Base64_SOURCE_DIR "${FETCHCONTENT_SOURCE_DIR_BASE64}")',
    )

    libtuntap_cmake = source / "depends/cmake/FetchLibTunTap.cmake"
    replace_once(
        libtuntap_cmake,
        'set(Libtuntap_SOURCE_DIR "${CMAKE_BINARY_DIR}/_deps/libtuntap-src")',
        'set(Libtuntap_SOURCE_DIR "${FETCHCONTENT_SOURCE_DIR_LIBTUNTAP}")',
    )

    # Disable upstream dependency examples/tests that are unconditionally added
    # by the pinned CamouflageTLS CMakeLists.
    camouflage_cmake = dependencies["camouflage_tls"] / "CMakeLists.txt"
    lines = camouflage_cmake.read_text(encoding="utf-8").splitlines()
    removals = {
        "add_subdirectory(example)",
        "enable_testing()",
        "add_subdirectory(tests)",
        "include_directories(tests)",
    }
    remaining = [line for line in lines if line.strip() not in removals]
    if len(remaining) == len(lines):
        raise RuntimeError("Pinned CamouflageTLS test/example markers changed")
    camouflage_cmake.write_text("\n".join(remaining) + "\n", encoding="utf-8", newline="\n")

    patch_boringssl_recipe(source)
    patch_yaff_recipe(source)

    # Keep the runtime/compiler mismatch checks strict; only close an upstream
    # diagnostic string which otherwise causes a warning in valid generated code.
    yaff_generator = dependencies["yaff"] / "src/compilation/cpp_gen.cpp"
    replace_once(
        yaff_generator,
        'Writer_ |= "#error \\"Regenerate this file with the matching YaFF compiler";',
        'Writer_ |= "#error \\"Regenerate this file with the matching YaFF compiler\\"";',
    )
    generator_text = yaff_generator.read_text(encoding="utf-8")
    if generator_text.count('Writer_ |= "#if YAFF_VERSION != " YAFF_STRINGIFY(YAFF_VERSION);') != 1:
        raise RuntimeError("Pinned YaFF generated-code compatibility guard changed")


def patch_boringssl_recipe(source: Path) -> None:
    boringssl_recipe = source / ".conan/recipes/boringssl/conanfile.py"
    boringssl_text = boringssl_recipe.read_text(encoding="utf-8")
    strict_install_rewrite = '''        replace_in_file(
            self,
            os.path.join(self.source_folder, "CMakeLists.txt"),
            "  install(TARGETS bssl)\\n",
            "",
        )'''
    tolerant_install_rewrite = '''        replace_in_file(
            self,
            os.path.join(self.source_folder, "CMakeLists.txt"),
            "  install(TARGETS bssl)\\n",
            "",
            strict=False,
        )'''
    if boringssl_text.count(strict_install_rewrite) != 1:
        raise RuntimeError("Pinned BoringSSL install-target recipe marker changed")
    boringssl_text = boringssl_text.replace(strict_install_rewrite, tolerant_install_rewrite, 1)
    boringssl_old = """    def source(self):
        url = "https://github.com/batchar2/boringssl/archive/refs/heads/working-russia-tls-handshake.tar.gz"
        get(self, url, strip_root=True)"""
    boringssl_new = """    def source(self):
        source_dir = os.environ.get("OZERO_FPTN_BORINGSSL_SOURCE")
        if not source_dir:
            raise RuntimeError("Pinned BoringSSL source directory is required")
        shutil.copytree(
            source_dir,
            self.source_folder,
            dirs_exist_ok=True,
            ignore=shutil.ignore_patterns(".git"),
        )"""
    if boringssl_text.count(boringssl_old) != 1:
        raise RuntimeError("Pinned BoringSSL recipe source marker changed")
    boringssl_text = boringssl_text.replace(boringssl_old, boringssl_new, 1)
    if "import shutil\n" not in boringssl_text:
        boringssl_text = boringssl_text.replace(
            "import os\n",
            "import os\nimport shutil\n",
            1,
        )
    boringssl_recipe.write_text(boringssl_text, encoding="utf-8", newline="\n")

def patch_yaff_recipe(source: Path) -> None:
    yaff_recipe = source / ".conan/recipes/yaff/conanfile.py"
    yaff_text = yaff_recipe.read_text(encoding="utf-8")
    yaff_old = """        get(
            self,
            "https://github.com/fptn-project/yaff/archive/refs/heads/main.zip",
            strip_root=True,
        )"""
    yaff_new = """        source_dir = os.environ.get("OZERO_FPTN_YAFF_SOURCE")
        if not source_dir:
            raise RuntimeError("Pinned YaFF source directory is required")
        shutil.copytree(
            source_dir,
            self.source_folder,
            dirs_exist_ok=True,
            ignore=shutil.ignore_patterns(".git"),
        )"""
    if yaff_text.count(yaff_old) != 1:
        raise RuntimeError("Pinned YaFF recipe source marker changed")
    yaff_text = yaff_text.replace(yaff_old, yaff_new, 1)
    yaff_install_rewrite = '''        replace_in_file(
            self,
            os.path.join(self.source_folder, "src", "protoc-plugin", "CMakeLists.txt"),
            "install(TARGETS yaff_protoc_plugin\\n    EXPORT YaFFTargets\\n",
            "install(TARGETS yaff_protoc_plugin\\n",
        )'''
    yaff_tolerant_install_rewrite = '''        replace_in_file(
            self,
            os.path.join(self.source_folder, "src", "protoc-plugin", "CMakeLists.txt"),
            "install(TARGETS yaff_protoc_plugin\\n    EXPORT YaFFTargets\\n",
            "install(TARGETS yaff_protoc_plugin\\n",
            strict=False,
        )'''
    if yaff_text.count(yaff_install_rewrite) != 1:
        raise RuntimeError("Pinned YaFF install-target recipe marker changed")
    yaff_text = yaff_text.replace(yaff_install_rewrite, yaff_tolerant_install_rewrite, 1)
    if "import shutil\n" not in yaff_text:
        yaff_text = yaff_text.replace(
            "import os\n",
            "import os\nimport shutil\n",
            1,
        )
    yaff_recipe.write_text(yaff_text, encoding="utf-8", newline="\n")


def copy_licenses(dependencies: dict[str, Path], wintun_root: Path, output: Path) -> None:
    license_dir = output / "licenses"
    license_dir.mkdir(parents=True, exist_ok=True)
    roots = dict(dependencies)
    if wintun_root.is_dir():
        roots["wintun"] = wintun_root

    for name, root in roots.items():
        candidates = find_licenses(name, root)
        for index, path in enumerate(candidates):
            suffix = "" if index == 0 else f"-{index + 1}"
            output_name = "libtuntap-README.md" if name == "libtuntap" and path.name == "README.md" else f"{name}{suffix}-{path.name}"
            shutil.copy2(path, license_dir / output_name)


def find_licenses(name: str, root: Path) -> list[Path]:
    candidates = sorted(
        path for path in root.iterdir()
        if path.is_file() and path.name.upper().startswith(("LICENSE", "COPYING", "NOTICE"))
    )
    if not candidates:
        candidates = sorted(
            path for path in root.rglob("*")
            if path.is_file()
            and path.name.upper().startswith(("LICENSE", "COPYING", "NOTICE"))
            and ".git" not in path.parts
        )[:8]
    if not candidates and name == "libtuntap":
        readme = root / "README.md"
        if not readme.is_file() or "All the code is licensed under the ISC License." not in readme.read_text(encoding="utf-8"):
            raise RuntimeError("Pinned libtuntap README no longer declares the ISC License")
        candidates = [readme]
    if not candidates:
        raise RuntimeError(f"License or notice was not found for {name}")
    return candidates


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as file:
        for chunk in iter(lambda: file.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def build(
    target: str,
    output: Path,
    conan_cache_archive: Path | None = None,
    save_conan_cache: bool = False,
) -> None:
    if target not in ("linux-x86_64", "windows-x86_64"):
        raise RuntimeError("Only x64 Linux and Windows targets are supported")
    host_system = platform.system().lower()
    expected_system = "linux" if target.startswith("linux") else "windows"
    if host_system != expected_system or platform.machine().lower() not in (
        "x86_64",
        "amd64",
    ):
        raise RuntimeError("The requested FPTN target does not match this x64 runner")

    output.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="ozero-fptn-") as temporary:
        workspace = Path(temporary)
        source = git_checkout(
            FPTN_PIN["repository"],
            FPTN_PIN["commit"],
            workspace / "fptn",
        )
        dependencies = clone_dependencies(workspace / "dependencies")
        dependencies["fptn"] = source
        wintun_root = workspace / "wintun"
        wintun_archive: Path | None = None
        if target == "windows-x86_64":
            wintun_root, wintun_archive = download_wintun(workspace)

        patch_vpn_manager(source)
        patch_login_source(source)
        patch_connection_retry(source)
        patch_local_time_source(source)
        patch_external_build_files(source, dependencies)
        copy_overlay(source)

        build_dir, env = install_build_dependencies(
            target, workspace, source, dependencies, conan_cache_archive, save_conan_cache
        )

        cmake_build = compile_fptn(target, workspace, source, dependencies, wintun_root, build_dir, env)

        library_name = "fptn_desktop_host.dll" if target.startswith("windows") else "libfptn_desktop_host.so"
        matches = list(cmake_build.rglob(library_name))
        if len(matches) != 1:
            raise RuntimeError("FPTN host library build did not produce one expected artifact")
        shutil.copy2(matches[0], output / library_name)
        runner_name = "fptn-desktop-host.exe" if target.startswith("windows") else "fptn-desktop-host"
        runner_matches = list(cmake_build.rglob(runner_name))
        if len(runner_matches) != 1:
            raise RuntimeError("FPTN host runner build did not produce one expected artifact")
        shutil.copy2(runner_matches[0], output / runner_name)
        wintun_dll: Path | None = None
        if target == "windows-x86_64":
            wintun_dll = wintun_root / "bin/amd64/wintun.dll"
            if not wintun_dll.is_file():
                raise RuntimeError("Official x64 Wintun runtime DLL was not found")
            shutil.copy2(wintun_dll, output / "wintun.dll")
        fptn_license = source / "LICENSE"
        if not fptn_license.is_file():
            raise RuntimeError("Pinned FPTN source license was not found")
        shutil.copy2(fptn_license, output / "FPTN-LICENSE.txt")
        copy_licenses(dict(dependencies), wintun_root, output)

        write_build_provenance(target, output, env, library_name, runner_name, wintun_archive, wintun_dll)


def compile_fptn(
    target: str,
    workspace: Path,
    source: Path,
    dependencies: dict[str, Path],
    wintun_root: Path,
    build_dir: Path,
    env: dict[str, str],
) -> Path:
    cmake_build = workspace / "cmake-build"
    configure = [
        "cmake",
        "-S",
        str(source),
        "-B",
        str(cmake_build),
        "-DCMAKE_TOOLCHAIN_FILE=" + str(build_dir / "conan_toolchain.cmake"),
        "-DCMAKE_BUILD_TYPE=Release",
        "-DCMAKE_POSITION_INDEPENDENT_CODE=ON",
        "-DFPTN_VERSION=0.0.0",
        "-DFPTN_BUILD_ONLY_FPTN_LIB=OFF",
        "-DFPTN_BUILD_WITH_GUI_CLIENT=OFF",
        "-DFETCHCONTENT_SOURCE_DIR_BASE64=" + str(dependencies["base64"]),
        "-DFETCHCONTENT_SOURCE_DIR_NTP_CLIENT=" + str(dependencies["ntp_client"]),
        "-DFETCHCONTENT_SOURCE_DIR_CAMOUFLAGETLS=" + str(dependencies["camouflage_tls"]),
    ]
    if target.startswith("linux"):
        configure += [
            "-G",
            "Ninja",
            "-DFETCHCONTENT_SOURCE_DIR_LIBTUNTAP=" + str(dependencies["libtuntap"]),
        ]
    else:
        configure += [
            "-G",
            "Visual Studio 17 2022",
            "-A",
            "x64",
            "-DFETCHCONTENT_SOURCE_DIR_WINTUN=" + str(wintun_root),
        ]
    run(configure, env=env)
    run(
        [
            "cmake",
            "--build",
            str(cmake_build),
            "--config",
            "Release",
            "--target",
            "fptn-desktop-host",
            "fptn-desktop-runner",
            "--parallel",
            "2",
        ],
        env=env,
    )

    if target.startswith("windows"):
        run(["cmake", "--build", str(cmake_build), "--config", "Release",
             "--target", "fptn-packet-fixture", "--parallel", "2"], env=env)
        fixtures = list(cmake_build.rglob("fptn-packet-fixture.exe"))
        if len(fixtures) != 1:
            raise RuntimeError("Windows FPTN packet fixture build did not produce one executable")
        run([sys.executable, str(OVERLAY / "windows_packet_fixture_smoke.py"), str(fixtures[0])], env=env)
    return cmake_build


def install_build_dependencies(
    target: str,
    workspace: Path,
    source: Path,
    dependencies: dict[str, Path],
    conan_cache_archive: Path | None,
    save_conan_cache: bool,
) -> tuple[Path, dict[str, str]]:
    build_dir = workspace / "build"
    env = os.environ.copy()
    env["FPTN_VERSION"] = "0.0.0"
    env["OZERO_FPTN_BORINGSSL_SOURCE"] = str(dependencies["boringssl"])
    env["OZERO_FPTN_YAFF_SOURCE"] = str(dependencies["yaff"])
    env["CONAN_HOME"] = str(workspace / "c")

    run([sys.executable, "-m", "pip", "install", "--disable-pip-version-check",
         f"conan=={PINS['conan']['version']}",
         f"cmake=={PINS['cmake']['pythonPackageVersion']}"], env=env)
    if target.startswith("linux"):
        run([sys.executable, "-m", "pip", "install", "--disable-pip-version-check",
             "ninja==1.13.0"], env=env)
    if conan_cache_archive is not None and restore_conan_dependency_cache(
        conan_cache_archive,
        workspace / "r",
        env,
    ):
        env["CONAN_HOME"] = str(workspace / "r")
    run(["conan", "profile", "detect", "--force"], env=env)
    stage_pinned_conan_recipes(workspace / "conan-center-index", env)
    conan_source_cache = workspace / "conan-source-cache"
    stage_conan_source_cache(conan_source_cache)
    print("FPTN phase: Conan dependency install")
    run(
        [
            "conan",
            "install",
            str(source),
            "--output-folder",
            str(build_dir),
            "--build=missing",
            "-s",
            "compiler.cppstd=17",
            "-o",
            "fptn/*:build_only_fptn_lib=False",
            "-o",
            "fptn/*:with_gui_client=False",
            *conan_build_profile_args(target),
            "-c",
            "tools.cmake.cmaketoolchain:generator="
            + ("Ninja" if target.startswith("linux") else "Visual Studio 17 2022"),
            *conan_source_cache_core_conf_args(conan_source_cache),
        ],
        env=env,
    )
    run(["conan", "cache", "check-integrity", "*"], env=env)
    if save_conan_cache and conan_cache_archive is not None:
        save_conan_dependency_cache(conan_cache_archive, env)
    return build_dir, env


def write_build_provenance(
    target: str,
    output: Path,
    env: dict[str, str],
    library_name: str,
    runner_name: str,
    wintun_archive: Path | None,
    wintun_dll: Path | None,
) -> None:
    provenance = {
        "target": target,
        "upstream": FPTN_PIN,
        "dependencies": DEPENDENCY_PINS,
        "overlay": {
            str(path.relative_to(ROOT)): sha256(path)
            for path in sorted(OVERLAY.iterdir())
            if path.is_file()
        },
        "built_library": {
            "file": library_name,
            "sha256": sha256(output / library_name),
        },
        "built_runner": {
            "file": runner_name,
            "sha256": sha256(output / runner_name),
        },
        "toolchain": {
            "python": platform.python_version(),
            "conan": run(["conan", "--version"], env=env, capture_output=True),
            "cmake": run(["cmake", "--version"], env=env, capture_output=True).splitlines()[0],
        },
        "conan_package_revisions": (
            "Upstream conanfile.py pins package versions; Conan package revisions "
            "are resolved by the configured remote during this build."
        ),
    }
    if wintun_archive is not None:
        provenance["wintun_archive_sha256"] = sha256(wintun_archive)
    if wintun_dll is not None:
        if wintun_archive is None:
            raise RuntimeError("Official Wintun archive provenance is unavailable")
        provenance["wintun_runtime"] = {
            "file": "wintun.dll",
            "sha256": sha256(output / "wintun.dll"),
            "source_archive_sha256": sha256(wintun_archive),
        }
    (output / "provenance.json").write_text(
        json.dumps(provenance, indent=2, sort_keys=True) + "\n",
        encoding="utf-8",
    )
    checksum_files = [output / library_name, output / runner_name, output / "FPTN-LICENSE.txt"]
    if wintun_dll is not None:
        checksum_files.append(output / "wintun.dll")
    checksum_files.extend(sorted((output / "licenses").iterdir()))
    with (output / "SHA256SUMS").open("w", encoding="utf-8", newline="\n") as checksums:
        for path in checksum_files:
            checksums.write(f"{sha256(path)}  {path.relative_to(output).as_posix()}\n")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--target", required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--conan-cache", type=Path)
    parser.add_argument("--save-conan-cache", action="store_true")
    args = parser.parse_args()
    try:
        build(
            args.target,
            args.output.resolve(),
            args.conan_cache.resolve() if args.conan_cache else None,
            args.save_conan_cache,
        )
    except Exception as error:  # CI logs should never include config or credentials.
        print(f"FPTN host runtime staging failed: {type(error).__name__}: {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
