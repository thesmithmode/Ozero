#!/usr/bin/env python3

import argparse
import hashlib
import os
from pathlib import Path
import re
import time
import urllib.error
import urllib.parse
import urllib.request


MAX_ARCHIVE_BYTES = 512 * 1024 * 1024
SHA256_PATTERN = re.compile(r"[0-9a-f]{64}")


def add_cache_buster(url):
    parts = urllib.parse.urlsplit(url)
    query = urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
    query.append(("ozero_retry", str(time.time_ns())))
    return urllib.parse.urlunsplit(parts._replace(query=urllib.parse.urlencode(query)))


def download_asset(url, destination, expected_sha256):
    if urllib.parse.urlsplit(url).scheme != "https":
        raise ValueError("Pinned runtime assets must use HTTPS")
    if not SHA256_PATTERN.fullmatch(expected_sha256):
        raise ValueError("Pinned runtime assets require a lowercase SHA-256 digest")

    destination = Path(destination)
    temporary = destination.with_name(destination.name + ".download")
    try:
        request = urllib.request.Request(url, headers={"User-Agent": "Ozero desktop asset staging"})
        try:
            download_to(request, temporary)
        except urllib.error.HTTPError as error:
            if error.code != 618:
                error.close()
                raise
            error.close()
            retry_url = add_cache_buster(url)
            retry_request = urllib.request.Request(
                retry_url,
                headers={"User-Agent": "Ozero desktop asset staging"},
            )
            try:
                download_to(retry_request, temporary)
            except urllib.error.HTTPError as retry_error:
                retry_error.close()
                raise

        actual_sha256 = hash_file(temporary)
        if actual_sha256 != expected_sha256:
            raise RuntimeError("Pinned runtime asset SHA-256 mismatch")
        os.replace(temporary, destination)
    finally:
        temporary.unlink(missing_ok=True)


def download_to(request, destination):
    byte_count = 0
    with urllib.request.urlopen(request, timeout=300) as response:
        with Path(destination).open("wb") as output:
            while True:
                block = response.read(1024 * 1024)
                if not block:
                    break
                byte_count += len(block)
                if byte_count > MAX_ARCHIVE_BYTES:
                    raise RuntimeError("Pinned runtime asset exceeds the maximum archive size")
                output.write(block)


def hash_file(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as source:
        while block := source.read(1024 * 1024):
            digest.update(block)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--url", required=True)
    parser.add_argument("--output", required=True, type=Path)
    parser.add_argument("--sha256", required=True)
    arguments = parser.parse_args()
    download_asset(arguments.url, arguments.output, arguments.sha256)


if __name__ == "__main__":
    main()
