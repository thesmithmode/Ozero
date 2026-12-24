"""Check pseudonymous identities in a bounded, linear dot push.

CI detects after publication; run --local-range BEFORE AFTER on prepared commits
before publishing. This checks metadata syntax, not account ownership. Branch
creation, deletion, force pushes and merges require separate review.
"""

import argparse
import json
import os
from pathlib import Path
import re
import subprocess
import sys

# GitHub documents a maximum of 2048 commit records in a push event:
# https://docs.github.com/en/webhooks/webhook-events-and-payloads#push
MAX_COMMITS = 2048
MAX_EVENT_BYTES = 32 * 1024 * 1024
MAX_COMMIT_BYTES = 4 * 1024 * 1024
DOT_REF = "refs/heads/dot"
OID = re.compile(r"[0-9a-f]{40}")
LOGIN = rb"[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?"
# GitHub documents ID+USERNAME and legacy USERNAME noreply addresses:
# https://docs.github.com/en/account-and-profile/reference/email-addresses-reference#your-noreply-email-address
CONTACT_PATTERN = (
    rb"(" + LOGIN + rb") <(?:[1-9][0-9]{0,19}\+)?(" + LOGIN
    + rb")@users\.noreply\.github\.com>"
)
IDENTITY = re.compile(CONTACT_PATTERN + rb" [0-9]+ [+-][0-9]{4}", re.IGNORECASE)
ATTRIBUTION_CONTACT = re.compile(CONTACT_PATTERN, re.IGNORECASE)
ATTRIBUTION_TRAILER = re.compile(rb"^[ \t]*(?:Co-authored-by|Signed-off-by)[ \t]*:[ \t]*(.*)$", re.IGNORECASE)


class IdentityCheckError(Exception):
    """Only fixed error codes, never unchecked Git data or event content."""


def require(condition, code):
    if not condition:
        raise IdentityCheckError(code)


def checked_oid(value):
    require(
        isinstance(value, str) and OID.fullmatch(value) is not None and value != "0" * 40,
        "INVALID_COMMIT_ID",
    )
    return value


def git(*args):
    # Never relay Git errors: they may contain author metadata or local paths.
    try:
        result = subprocess.run(
            ["git", "--no-replace-objects", *args],
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            check=False,
            timeout=120,
        )
    except (OSError, subprocess.TimeoutExpired):
        raise IdentityCheckError("GIT_COMMAND_FAILED") from None
    require(result.returncode == 0, "GIT_COMMAND_FAILED")
    return result.stdout


def matches_pseudonym(match):
    return match is not None and match.group(1).lower() == match.group(2).lower()


def check_identity(value):
    return matches_pseudonym(IDENTITY.fullmatch(value))


def check_attribution_trailers(message):
    # Standard author/sign-off trailers also persist public identities even
    # when both Git metadata fields are pseudonymous.
    for line in message.splitlines():
        trailer = ATTRIBUTION_TRAILER.fullmatch(line)
        if trailer is not None:
            identity = ATTRIBUTION_CONTACT.fullmatch(trailer.group(1).strip())
            require(matches_pseudonym(identity), "ATTRIBUTION_NOT_PSEUDONYMOUS")


def raw_parent_and_identity(oid):
    checked_oid(oid)
    require(git("cat-file", "-t", oid).strip() == b"commit", "INVALID_COMMIT_OBJECT")
    try:
        size = int(git("cat-file", "-s", oid))
    except ValueError:
        raise IdentityCheckError("INVALID_COMMIT_OBJECT") from None
    require(0 < size <= MAX_COMMIT_BYTES, "INVALID_COMMIT_OBJECT")
    raw = git("cat-file", "commit", oid)
    headers, separator, message = raw.partition(b"\n\n")
    require(len(raw) == size and bool(separator), "INVALID_COMMIT_OBJECT")

    def fields(prefix):
        return [line[len(prefix):] for line in headers.split(b"\n") if line.startswith(prefix)]

    trees = fields(b"tree ")
    parents = fields(b"parent ")
    authors = fields(b"author ")
    committers = fields(b"committer ")
    require(len(trees) == 1, "INVALID_COMMIT_OBJECT")
    require(len(parents) == 1, "NONLINEAR_COMMIT_RANGE")
    require(len(authors) == 1 and len(committers) == 1, "INVALID_COMMIT_OBJECT")
    require(check_identity(authors[0]), "AUTHOR_IDENTITY_NOT_PSEUDONYMOUS")
    require(check_identity(committers[0]), "COMMITTER_IDENTITY_NOT_PSEUDONYMOUS")
    check_attribution_trailers(message)
    try:
        checked_oid(trees[0].decode("ascii"))
        return checked_oid(parents[0].decode("ascii"))
    except UnicodeDecodeError:
        raise IdentityCheckError("INVALID_COMMIT_OBJECT") from None


def check_range(before, after, expected=None):
    before, after = checked_oid(before), checked_oid(after)
    require(before != after, "EMPTY_COMMIT_RANGE")
    visited = set()
    current = after
    while current != before:
        require(len(visited) < MAX_COMMITS and current not in visited, "COMMIT_RANGE_LIMIT")
        if expected is not None:
            require(current in expected, "INCOMPLETE_PUSH_RANGE")
        visited.add(current)
        current = raw_parent_and_identity(current)
    if expected is not None:
        require(visited == expected, "INCOMPLETE_PUSH_RANGE")
    return len(visited)


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        require(key not in result, "MALFORMED_EVENT")
        result[key] = value
    return result


def parse_push_event(path):
    try:
        with Path(path).open("rb") as event_file:
            raw = event_file.read(MAX_EVENT_BYTES + 1)
        require(len(raw) <= MAX_EVENT_BYTES, "MALFORMED_EVENT")
        event = json.loads(raw, object_pairs_hook=unique_object)
    except (OSError, UnicodeError, json.JSONDecodeError, RecursionError):
        raise IdentityCheckError("MALFORMED_EVENT") from None
    require(isinstance(event, dict), "MALFORMED_EVENT")
    require(event.get("ref") == DOT_REF, "NOT_DOT_PUSH")
    # Creation, deletion and non-fast-forward pushes need separate owner review.
    require(all(event.get(key) is False for key in ("created", "deleted", "forced")), "UNSUPPORTED_PUSH")
    before, after = checked_oid(event.get("before")), checked_oid(event.get("after"))
    require(before != after, "EMPTY_COMMIT_RANGE")
    commits = event.get("commits")
    require(isinstance(commits, list) and 0 < len(commits) <= MAX_COMMITS, "INCOMPLETE_PUSH_RANGE")
    require(all(isinstance(item, dict) for item in commits), "MALFORMED_EVENT")
    expected = {checked_oid(item.get("id")) for item in commits}
    require(len(expected) == len(commits) and after in expected and before not in expected, "INCOMPLETE_PUSH_RANGE")
    head = event.get("head_commit")
    require(isinstance(head, dict) and checked_oid(head.get("id")) == after, "INCOMPLETE_PUSH_RANGE")
    return before, after, expected


def check_push(event_path, event_sha):
    before, after, expected = parse_push_event(event_path)
    require(checked_oid(event_sha) == after, "HEAD_MISMATCH")
    require(git("rev-parse", "HEAD").strip() == after.encode("ascii"), "HEAD_MISMATCH")
    # The existing checkout is depth one. Fetch only the bounded number of
    # event commits, never the complete historical repository.
    if len(expected) > 1:
        git("fetch", "--quiet", "--no-tags", f"--depth={len(expected)}", "origin", after)
    # An omitted/truncated event record cannot hide a commit: the actual raw
    # parent chain must reach before and have exactly the event's commit IDs.
    return check_range(before, after, expected)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--local-range", nargs=2, metavar=("BEFORE", "AFTER"))
    args = parser.parse_args(argv)
    try:
        if args.local_range:
            count = check_range(*args.local_range)
        else:
            require(os.environ.get("GITHUB_EVENT_NAME") == "push", "NOT_DOT_PUSH")
            require(os.environ.get("GITHUB_REF") == DOT_REF, "NOT_DOT_PUSH")
            path = os.environ.get("GITHUB_EVENT_PATH")
            require(bool(path), "MALFORMED_EVENT")
            count = check_push(path, os.environ.get("GITHUB_SHA"))
    except IdentityCheckError as failure:
        print(f"Dot commit identity check failed: {failure}", file=sys.stderr)
        return 1
    print(f"Dot commit identity check passed ({count} new commits)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
