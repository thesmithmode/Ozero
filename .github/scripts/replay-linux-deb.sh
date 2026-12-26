#!/usr/bin/env bash

set -uo pipefail

artifact_dir="${ARTIFACT_DIR:?artifact directory is required}"
result_dir="${REPLAY_DIR:?diagnostics directory is required}"
raw_dir="$RUNNER_TEMP/ozero-linux-deb-replay-raw"
source_run_id="${SOURCE_RUN_ID:-unvalidated}"
source_sha="${SOURCE_SHA:-unavailable}"
source_artifact_id="${SOURCE_ARTIFACT_ID:-unavailable}"
provenance_outcome="${PROVENANCE_OUTCOME:-success}"
download_outcome="${DOWNLOAD_OUTCOME:-success}"
mkdir -p "$result_dir/diagnostics" "$raw_dir"

package_status=not-run
install_status=not-run
replay_status=not-run
live_traffic_status=not-run
deb_path=
mapfile -d '' packages < <(find "$artifact_dir" -type f -name '*.deb' -print0 2>/dev/null)
if [[ "${#packages[@]}" -eq 1 ]]; then
  package_file="$(basename "${packages[0]}")"
  if [[ "$package_file" =~ ^[A-Za-z0-9][A-Za-z0-9.+_~-]*\.deb$ ]] && dpkg-deb --info "${packages[0]}" >"$raw_dir/package-validation.log" 2>&1; then
    package_status=0
    deb_path="${packages[0]}"
    package_name="$(dpkg-deb --field "$deb_path" Package)"
    printf 'package=%s\n' "$package_name" > "$result_dir/diagnostics/package.txt"
  else
    package_status=1
    echo '::error::The selected artifact did not contain a valid Debian package with a safe filename.'
  fi
else
  package_status=1
  echo '::error::The selected artifact must contain exactly one Debian package.'
fi

update_status=not-run
if [[ "$package_status" -eq 0 ]]; then
  apt_log="$raw_dir/apt-install.raw.log"
  : > "$apt_log"
  echo '>>> apt-get update' >> "$apt_log"
  apt_update_options=(
    -o Acquire::http::Timeout=30
    -o Acquire::https::Timeout=30
    -o Acquire::Retries=2
    -o Acquire::Languages=none
    -o APT::Update::Error-Mode=any
  )
  if timeout 8m sudo apt-get "${apt_update_options[@]}" update >>"$apt_log" 2>&1; then
    update_status=0
  else
    update_status=$?
  fi
  if [[ "$update_status" -eq 0 ]]; then
    echo '>>> apt-get install' >> "$apt_log"
    if timeout 10m sudo apt-get install --yes --no-install-recommends xvfb xauth xdotool dbus-x11 "$deb_path" >>"$apt_log" 2>&1; then
      install_status=0
    else
      install_status=$?
    fi
  fi
  overall_install_status="$install_status"
  if [[ "$update_status" -ne 0 ]]; then
    overall_install_status="$update_status"
  elif [[ "$install_status" -eq 0 ]]; then
    package_name="$(dpkg-deb --field "$deb_path" Package)"
    launcher_path="$(dpkg-query -L "$package_name" | awk '/\/bin\/Ozero$/ {print; exit}')"
    if [[ -z "$launcher_path" || ! -x "$launcher_path" || \
          ! -x /usr/libexec/ozero/ozero-auth-agent || ! -x /usr/bin/pkexec ]]; then
      overall_install_status=1
      echo 'Installed package is missing its launcher or authentication executables.' >> "$apt_log"
    else
      printf 'launcher_path=%s\n' "$launcher_path" >> "$GITHUB_OUTPUT"
    fi
  fi
  if python3 - "$apt_log" "$result_dir/diagnostics/apt-install.log" <<'PY'
from pathlib import Path
import re
import sys

value = "\n".join(Path(sys.argv[1]).read_text(errors="replace").splitlines())
value = re.sub(r"https?://[^\s]+", "<url>", value)
value = re.sub(r"(?i)(password|token|secret|private[-_ ]?key|authorization)(=|:)\s*\S+", r"\1\2<redacted>", value)
value = re.sub(r"\bAKIA[0-9A-Z]{16}\b", "<aws-key-redacted>", value)
value = re.sub(r"\beyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b", "<jwt-redacted>", value)
Path(sys.argv[2]).write_text(value + "\n", encoding="utf-8")
PY
  then
    :
  else
    overall_install_status=1
  fi
  printf 'update_status=%s\ninstall_status=%s\noverall_status=%s\n' \
    "$update_status" "$install_status" "$overall_install_status" > "$result_dir/diagnostics/install-status.txt"
  install_status="$overall_install_status"
  if [[ "$update_status" -ne 0 ]]; then
    echo '::error::apt-get update failed; see the sanitized replay diagnostics artifact.'
  elif [[ "$install_status" -ne 0 ]]; then
    echo '::error::Installing the selected Debian package or Xvfb tools failed; see sanitized replay diagnostics.'
  fi
fi

if [[ "$package_status" -eq 0 && "$install_status" -eq 0 ]]; then
  if python3 desktop/tests/smoke_linux_deb_replay.py \
    --launcher "$launcher_path" \
    --output-dir "$result_dir/harness" >"$raw_dir/harness-stdout.raw.log" 2>&1; then
    replay_status=0
  else
    replay_status=$?
  fi
  if python3 - "$raw_dir/harness-stdout.raw.log" "$result_dir/diagnostics/harness-stdout.log" <<'PY'
from pathlib import Path
import re
import sys

value = "\n".join(Path(sys.argv[1]).read_text(errors="replace").splitlines())
value = re.sub(r"https?://[^\s]+", "<url>", value)
value = re.sub(r"(?i)(password|token|secret|private[-_ ]?key|authorization)(=|:)\s*\S+", r"\1\2<redacted>", value)
value = re.sub(r"\bAKIA[0-9A-Z]{16}\b", "<aws-key-redacted>", value)
value = re.sub(r"\beyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]+\.[A-Za-z0-9_-]+\b", "<jwt-redacted>", value)
Path(sys.argv[2]).write_text(value + "\n", encoding="utf-8")
PY
  then
    sed 's/^/REPLAY: /' "$result_dir/diagnostics/harness-stdout.log"
  else
    replay_status=1
    echo '::error::Harness stdout could not be sanitized.'
  fi

  live_report="$result_dir/diagnostics/live-traffic.json"
  if timeout --kill-after=15s 15m sudo --preserve-env=GITHUB_ACTIONS "$(command -v python3)" -I -B \
      desktop/tests/smoke_linux_deb_live.py \
      --sha "$source_sha" --launcher "$launcher_path" --output "$live_report" \
      >"$raw_dir/live-traffic-stdout.log" 2>"$raw_dir/live-traffic-stderr.log"; then
    live_traffic_status=0
    cat "$live_report"
    echo 'OZERO_INSTALLED_LIVE_TRAFFIC_OK'
  else
    live_traffic_status=$?
    echo '::error::Installed live traffic smoke failed; only its safe scenario summary is retained.'
    if [[ -f "$live_report" ]]; then
      cat "$live_report"
    fi
  fi
fi

printf 'package_status=%s\ninstall_status=%s\nreplay_status=%s\nlive_traffic_status=%s\n' \
  "$package_status" "$install_status" "$replay_status" "$live_traffic_status" >> "$GITHUB_OUTPUT"
{
  echo '# Linux Debian artifact replay'
  echo
  echo "- Source run: $source_run_id"
  echo "- Source commit: $source_sha"
  echo "- Source artifact ID: $source_artifact_id"
  echo "- Provenance validation: $provenance_outcome"
  echo "- Artifact download: $download_outcome"
  echo "- Package validation status: $package_status"
  echo "- apt and package install status: $install_status"
  echo "- Replay harness status: $replay_status"
  echo "- Installed live traffic status: $live_traffic_status"
} > "$result_dir/summary.md"
if [[ -f "$result_dir/harness/summary.txt" ]]; then
  {
    echo
    echo 'Harness summary:'
    sed 's/^/    /' "$result_dir/harness/summary.txt"
  } >> "$result_dir/summary.md"
else
  echo 'Harness summary was not produced.' >> "$result_dir/summary.md"
fi
cat "$result_dir/summary.md" >> "$GITHUB_STEP_SUMMARY"
sed 's/^/REPLAY SUMMARY: /' "$result_dir/summary.md"

if [[ "$provenance_outcome" != success || "$download_outcome" != success || \
      "$package_status" != 0 || "$install_status" != 0 || "$replay_status" != 0 || \
      "$live_traffic_status" != 0 ]]; then
  echo '::error::Debian replay did not complete successfully. Review the sanitized diagnostics artifact.'
  exit 1
fi
