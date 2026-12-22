#!/usr/bin/env python3
"""Publish allowlisted installed DEB evidence. Raw diagnostics stay private."""

import argparse
import json
import re
from pathlib import Path


ENGINES = ("BYEDPI", "FPTN", "MASQUE", "WARP", "OPERA", "SINGBOX",
           "MASTERDNS", "URNETWORK", "GFVPN", "TGWSS", "AUTO")
FIELDS = ("installation", "localTraffic", "controlledTraffic", "liveTraffic")
MAX_BYTES = 1024 * 1024
LOCAL_STEPS = (
    "installed-client", "ipv4-marker-response-verified", "ipv6-marker-response-verified",
    "dns-tcp-through-tunnel-verified", "network-restoration-verified", "local-traffic",
    "helper-exit-verified",
)
RESTORE_STEPS = ("routing-interfaces-ports-processes-restored", "resolver-and-leases-restored")
REFUSAL_STEPS = ("expected-refusal", *RESTORE_STEPS, "fixture-removed")
RETRY_STEPS = (*LOCAL_STEPS, "same-namespace-home-restored")
HANDOVER_STAGES = ("competitor-active", "handover", "traffic-dns-split", "stop-restore",
                   "rollback", "takeover", "final-cleanup")


def unique_object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError("duplicate JSON key")
        result[key] = value
    return result


def read_evidence(path, sha):
    # Limit input size and never copy arbitrary strings into public output.
    with path.open("rb") as stream:
        raw = stream.read(MAX_BYTES + 1)
    if len(raw) > MAX_BYTES:
        raise ValueError("oversized evidence")
    data = json.loads(raw, object_pairs_hook=unique_object)
    if (not isinstance(data, dict) or type(data.get("schemaVersion")) is not int
            or data["schemaVersion"] != 1 or data.get("sha") != sha):
        raise ValueError("invalid evidence")
    return data


def passed_steps(steps, expected):
    if not isinstance(steps, list) or len(steps) != len(expected):
        return False
    return all(isinstance(step, dict) and step.get("name") == name
               and step.get("status") == "passed" for step, name in zip(steps, expected))


def local_evidence(data):
    if data.get("mode") != "installed-deb" or data.get("status") != "passed":
        raise ValueError("invalid local result")
    scenarios = data.get("scenarios")
    if not isinstance(scenarios, list) or not scenarios:
        raise ValueError("missing local scenarios")
    iterations = set()
    seen = set()
    expected = {
        "sing-box-lifecycle": (*LOCAL_STEPS, *RESTORE_STEPS),
        "ipv4-policy-refusal": REFUSAL_STEPS,
        "ipv6-policy-refusal": REFUSAL_STEPS,
        "sing-box-retry-ipv4": RETRY_STEPS,
        "sing-box-retry-ipv6": RETRY_STEPS,
    }
    for scenario in scenarios:
        if not isinstance(scenario, dict):
            raise ValueError("invalid local scenario")
        name = scenario.get("name")
        if (not isinstance(name, str) or name not in expected
                or scenario.get("engine") != "sing-box" or scenario.get("status") != "passed"
                or not passed_steps(scenario.get("steps"), expected[name])):
            raise ValueError("invalid local scenario")
        if name == "sing-box-lifecycle":
            iteration = scenario.get("iteration")
            if type(iteration) is not int or iteration < 1 or iteration in iterations:
                raise ValueError("invalid lifecycle iteration")
            iterations.add(iteration)
        elif name in seen:
            raise ValueError("duplicate local scenario")
        seen.add(name)
    if seen != set(expected) or iterations != set(range(1, len(iterations) + 1)):
        raise ValueError("incomplete local scenarios")


def aggregate(directory, sha, require_live=False, require_handover=False):
    rows = {engine: dict.fromkeys(FIELDS, "not-run") for engine in ENGINES}
    handover = {"fixture": "not-run", "karing": "not-run"}
    valid_sha = isinstance(sha, str) and re.fullmatch(r"[0-9a-f]{40}", sha) is not None
    invalid = not valid_sha
    local_status = "not-run"
    errors = (OSError, ValueError, UnicodeError, RecursionError)
    try:
        local = read_evidence(directory / "linux-deb-acceptance.json", sha)
        if local.get("mode") == "installed-deb" and local.get("status") == "failed":
            local_status = "failed"
        local_evidence(local)
        local_status = "passed"
        rows["SINGBOX"]["installation"] = "passed"
        rows["SINGBOX"]["localTraffic"] = "passed"
    except errors:
        invalid = True
        if local_status != "failed" and (directory / "linux-deb-acceptance.json").exists():
            local_status = "invalid"

    live_path = directory / "live.json"
    if live_path.exists():
        try:
            live = read_evidence(live_path, sha)
            scenarios = live.get("scenarios")
            if not isinstance(scenarios, list) or len(scenarios) != 3:
                raise ValueError("invalid live scenarios")
            levels = {"byedpi": ("BYEDPI", "installed-helper-native"),
                      "sing-box": ("SINGBOX", "installed-native-socks"),
                      "gfvpn": ("GFVPN", "installed-vless-tcp-peer")}
            statuses = {}
            for scenario in scenarios:
                if not isinstance(scenario, dict):
                    raise ValueError("invalid live evidence")
                engine = scenario.get("engine")
                if not isinstance(engine, str) or engine not in levels or engine in statuses:
                    raise ValueError("invalid live engine")
                row, level = levels[engine]
                status = scenario.get("status")
                if scenario.get("level") != level or status not in ("passed", "failed"):
                    raise ValueError("invalid live evidence")
                if engine in ("sing-box", "gfvpn"):
                    cycles = scenario.get("cycles")
                    if (type(cycles) is not int or not 0 <= cycles <= 2
                            or (status == "passed" and cycles != 2)):
                        raise ValueError("invalid native cycles")
                statuses[engine] = (row, status)
            for engine, (row, status) in statuses.items():
                if engine == "gfvpn":
                    rows[row]["controlledTraffic"] = status
                    if status == "passed":
                        rows[row]["installation"] = "passed"
                else:
                    rows[row]["liveTraffic"] = status
                if status != "passed":
                    invalid = True
        except errors:
            invalid = True
    elif require_live:
        invalid = True

    handover_path = directory / "handover.json"
    if handover_path.exists():
        try:
            data = read_evidence(handover_path, sha)
            competitor = data.get("competitor")
            status = data.get("status")
            if (data.get("scenario") != "vpn-handover" or competitor not in ("fixture", "karing")
                    or status not in ("passed", "failed", "unsupported")):
                raise ValueError("invalid handover")
            if status == "passed" and not passed_steps(data.get("stages"), HANDOVER_STAGES):
                raise ValueError("incomplete handover")
            handover[competitor] = status
            if status == "failed" or (require_handover and status != "passed"):
                invalid = True
        except errors:
            invalid = True
    elif require_handover:
        invalid = True
    return {"schemaVersion": 1, "sha": sha if valid_sha else "invalid", "mode": "installed-deb",
            "evidenceValid": not invalid, "localAcceptance": local_status,
            "engines": rows, "handover": handover}


def markdown(report):
    lines = ["## Installed Linux DEB", "", f"SHA: `{report['sha']}`", "",
             "Evidence valid: " + ("yes" if report["evidenceValid"] else "no"), "",
             "| Engine | Installed client | Local policy traffic | Controlled peer | External HTTPS |",
             "| --- | --- | --- | --- | --- |"]
    for engine, row in report["engines"].items():
        lines.append("| " + " | ".join((engine, *(row[field] for field in FIELDS))) + " |")
    lines.extend(("", "Local acceptance: " + report["localAcceptance"] + ".",
                  "External BYEDPI: installed helper/native HTTPS. "
                  "External SINGBOX: installed native SOCKS HTTPS, two starts and stops.",
                  "Controlled GFVPN: installed client, local VLESS/TCP peer, two starts and stops "
                  "and peer loss/recovery. No public GFVPN traffic is claimed.",
                  "Not-run means no verified installed evidence for that field.",
                  "VPN handover (bidirectional): fixture " + report["handover"]["fixture"]
                  + ", real Karing " + report["handover"]["karing"] + "."))
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input-dir", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, required=True)
    parser.add_argument("--sha", required=True)
    parser.add_argument("--summary", type=Path)
    parser.add_argument("--require-live", action="store_true")
    parser.add_argument("--require-handover", action="store_true")
    args = parser.parse_args()
    if not re.fullmatch(r"[0-9a-f]{40}", args.sha):
        parser.error("sha must be a full lowercase commit SHA")
    report = aggregate(args.input_dir, args.sha, args.require_live, args.require_handover)
    args.output_dir.mkdir(parents=True, exist_ok=True)
    (args.output_dir / "installed-deb-report.json").write_text(
        json.dumps(report, indent=2) + "\n", encoding="utf-8")
    summary = markdown(report)
    (args.output_dir / "installed-deb-report.md").write_text(summary, encoding="utf-8")
    if args.summary:
        with args.summary.open("a", encoding="utf-8") as stream:
            stream.write(summary)
    return 0 if report["evidenceValid"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
