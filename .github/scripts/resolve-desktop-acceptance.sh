#!/usr/bin/env bash
set -Eeuo pipefail

# The caller supplies only a run ID and SHA. Neither may become shell code.
[[ "${SOURCE_RUN_ID:?}" =~ ^[0-9]+$ && "${SOURCE_SHA:?}" =~ ^[0-9a-f]{40}$ ]]
repo="${GITHUB_REPOSITORY:?}"
run="$(gh api "repos/$repo/actions/runs/$SOURCE_RUN_ID")"
branch="${SOURCE_BRANCH:-PC}"
[[ "$branch" == PC || "$branch" == dot || "$branch" == codex ]]
jq -e --arg repo "$repo" --arg sha "$SOURCE_SHA" --arg branch "$branch" '
  .repository.full_name == $repo and .head_repository.full_name == $repo and
  .event == "push" and .head_branch == $branch and .head_sha == $sha and
  (.path == ".github/workflows/desktop.yml" or (.path | startswith(".github/workflows/desktop.yml@")))
' <<< "$run" >/dev/null
jobs="$(gh api --paginate --slurp "repos/$repo/actions/runs/$SOURCE_RUN_ID/jobs?filter=latest&per_page=100")"
jq -e '[.[].jobs[] | select(.name == "linux-deb-build" and .conclusion == "success")] | length == 1' <<< "$jobs" >/dev/null
artifacts="$(gh api --paginate --slurp "repos/$repo/actions/runs/$SOURCE_RUN_ID/artifacts?per_page=100")"
artifact="$(jq -ce --argjson id "$SOURCE_RUN_ID" '
  [.[].artifacts[] | select(.name == "ozero-linux-deb-candidate" and .expired == false and
    .size_in_bytes > 0 and .workflow_run.id == $id)] |
  if length == 1 then .[0] else error("Expected one active Debian artifact") end
' <<< "$artifacts")"
if [[ "${REQUIRE_INSTALLED_JOB:-false}" == true ]]; then
  jq -e '[.[].jobs[] | select(.name == "linux-deb" and .conclusion == "success")] | length == 1' <<< "$jobs" >/dev/null
fi
id="$(jq -r '.id' <<< "$artifact")"
digest="$(jq -r '.digest // empty' <<< "$artifact")"
[[ "$id" =~ ^[0-9]+$ && "$digest" =~ ^sha256:[0-9a-f]{64}$ ]]
if [[ -n "${EXPECTED_ARTIFACT_ID:-}" ]]; then
  [[ "$id" == "$EXPECTED_ARTIFACT_ID" ]]
fi
archive="${RUNNER_TEMP:?}/acceptance-artifact.zip"
gh api "repos/$repo/actions/artifacts/$id/zip" > "$archive"
printf '%s  %s\n' "${digest#sha256:}" "$archive" | sha256sum --check --status
python3 -I -B .github/scripts/unpack-desktop-acceptance.py "$archive" "$RUNNER_TEMP/acceptance-package.deb"
printf 'artifact_id=%s\n' "$id" >> "${GITHUB_OUTPUT:?}"
