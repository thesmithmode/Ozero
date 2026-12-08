# Desktop native runtimes

Use `fetch-natives.py` to stage native resources produced by a completed `Desktop packages` GitHub Actions run. This avoids copying files by hand and keeps the run ID, exact source revision, artifact names, and GitHub-provided archive digests tied together.

Requirements: Python 3, GitHub CLI (`gh`) installed and authenticated for this repository, and a run where all native jobs for the selected platform succeeded. Other jobs in the workflow may have failed.

Find a run ID and its source revision, then pass both explicitly:

```sh
gh run list --workflow .github/workflows/desktop.yml --limit 10
gh run view RUN_ID --json headSha --jq .headSha
python3 desktop/scripts/native/fetch-natives.py --run-id RUN_ID --sha FULL_HEAD_SHA --platform linux
```

Use `--platform windows` to fetch the Windows x64 runtimes. The helper requires the run to use `.github/workflows/desktop.yml`, have the exact source SHA supplied, and contain a successful native job and artifact for every allowlisted component for that platform. A failure in an unrelated coverage or packaging job does not block fetching. The helper checks artifact sizes before download and verifies each artifact's GitHub SHA-256 digest before extracting only files under that component's expected resource directory. It rejects unsafe archive paths and file types, unexpected artifact names, missing runtime files, and digest mismatches. Existing ignored native resources are not changed until every selected artifact passes validation; validated component directories are then replaced with rollback on filesystem errors. The helper does not execute downloaded files.

If `gh api` gets an HTTP error while following GitHub's artifact download redirect on your network, download each native artifact ZIP from that workflow run's Artifacts section into a temporary directory, keeping the names `native-linux-<component>.zip` or `native-windows-<component>.zip`, then retry with `--archive-dir`:

```sh
python3 desktop/scripts/native/fetch-natives.py --run-id RUN_ID --sha FULL_HEAD_SHA --platform linux --archive-dir /path/to/native-zips
```

The helper still reads the run, native-job, artifact-name, size, and SHA-256 metadata live through `gh`; local ZIPs do not bypass provenance or integrity checks. Download failures are reported without printing GitHub CLI error details, which may contain a temporary signed redirect URL.

`desktop/src/main/resources/native/` is ignored by Git. Run the Gradle desktop app normally after fetching the runtimes.
