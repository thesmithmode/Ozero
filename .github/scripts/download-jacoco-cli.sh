#!/usr/bin/env bash
set -euo pipefail

artifact=org/jacoco/org.jacoco.cli/0.8.14/org.jacoco.cli-0.8.14-nodeps.jar
expected=811c7f8c6b358c5d68a8973cfa867f6892be7a671b697a4b13c4b447e6daf75c
output=${1:?output path required}
temporary="${output}.download"
trap 'rm -f "$temporary"' EXIT
rm -f "$output" "$temporary"
for base in https://repo.maven.apache.org/maven2 https://maven-central.storage-download.googleapis.com/maven2; do
  if curl --fail --silent --show-error --location --retry 3 --retry-all-errors --retry-delay 2 \
    --connect-timeout 10 --max-time 60 "$base/$artifact" --output "$temporary" && \
    printf '%s  %s\n' "$expected" "$temporary" | sha256sum --check --status; then
    mv "$temporary" "$output"
    exit 0
  fi
  rm -f "$temporary"
done
echo '::warning::JaCoCo CLI download or SHA-256 verification failed; aggregate will be marked incomplete.'
