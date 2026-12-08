# Desktop native runtimes

Use `fetch-natives.py` to stage native resources produced by a successful `Desktop packages` GitHub Actions run. This avoids copying files by hand and keeps the run ID, exact source revision, artifact names, and GitHub-provided archive digests tied together.

Requirements: Python 3, GitHub CLI (`gh`) installed and authenticated for this repository, and a successful run with all native jobs for the selected platform.

Find a run ID and its source revision, then pass both explicitly:

```sh
gh run list --workflow .github/workflows/desktop.yml --limit 10
gh run view RUN_ID --json headSha --jq .headSha
python3 desktop/scripts/native/fetch-natives.py --run-id RUN_ID --sha FULL_HEAD_SHA --platform linux
```

Use `--platform windows` to fetch the Windows x64 runtimes. The helper requires the successful run to use `.github/workflows/desktop.yml`, have the exact source SHA supplied, and contain the complete allowlisted native artifact set for that platform. It verifies each artifact's GitHub SHA-256 digest before extracting only files under that component's expected resource directory. It rejects unsafe archive paths, links, unexpected artifact names, missing runtime files, and digest mismatches. Existing ignored native resources are not changed until every selected artifact passes validation; validated component directories are then replaced with rollback on filesystem errors. The helper does not execute downloaded files.

`desktop/src/main/resources/native/` is ignored by Git. Run the Gradle desktop app normally after fetching the runtimes.
