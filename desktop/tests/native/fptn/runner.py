import json
import os
import subprocess
import sys

request = dict(version=1, serverHost="192.0.2.1", serverPort=443, username="u", password="p")
ready = dict(event="READY", version=1, interfaceName="ozero-fptn", mtu=1420,
             addresses=["192.0.2.2/32", "2001:db8::2/126"],
             tunnelRoutes=["0.0.0.0/0", "::/0"], bypassRoutes=["192.0.2.1/32"],
             dnsServers=["192.0.2.53", "2001:db8::53"])


def run_fixture(data, environment):
    args = [sys.argv[1]]
    options = dict(capture_output=True, text=True, timeout=5, env=environment)
    scenario = environment.get("FPTN_TEST_CASE", "")
    if scenario in ("disconnect", "buffered_stop") or scenario.startswith("terminal_before_wait"):
        # Keep the controller alive until the runner exits. Closing stdin
        # through communicate(input=...) would also request a normal STOP.
        read_fd, write_fd = os.pipe()
        with os.fdopen(read_fd, "rb") as reader, os.fdopen(write_fd, "wb") as writer:
            writer.write(data.encode())
            writer.flush()
            return subprocess.run(args, stdin=reader, **options)
    return subprocess.run(args, input=data, **options)


def check(payload, scenario="", code=0, events=()):
    data = payload if isinstance(payload, str) else json.dumps(payload) + "\n"
    result = run_fixture(data, dict(os.environ, FPTN_TEST_CASE=scenario))
    assert result.returncode == int(bool(code)), (scenario, result.stdout, result.stderr)
    assert not result.stderr, result.stderr
    actual = [json.loads(line) for line in result.stdout.splitlines()]
    if code:
        failure = actual.pop()
        assert failure["event"] == "ERROR" and failure["code"] == code, failure
        assert failure["message"].startswith("FPTN "), failure
    assert actual == list(events), actual


for invalid in ("", "{}", "{\n", "[]\n", "x" * 65537, {"version": 1},
                dict(request, version=2), dict(request, unknown=True),
                dict(request, password=None), dict(request, interfaceName="other"),
                dict(request, serverPort=65536), dict(request, serverPort=0)):
    check(invalid, code=1)

# Reject non-integer JSON types and values that would become valid only
# after narrowing. A rejected request must never emit a READY event.
for field, valid in (("version", 1), ("serverPort", 443), ("mtu", 1420)):
    for invalid in (True, False, str(valid), float(valid), valid + 0.5,
                    valid - 2**32, valid + 2**32, 2**64 - 1, 2**64):
        check(dict(request, **{field: invalid}), code=1)
check(dict(request, serverPort=1, mtu=0), events=[ready, {"event": "STOPPED"}])

check(dict(request, serverHost="::1"), code=2)
check(dict(request, password="invalid"), code=3)
check(request, "no4", 4)
check(request, "no6", 4)
check(request, "throw", 9)
check(request, "start_fail", 5)
check(request, "start_fail_stop_fail", 8)
check(request, "early", 7)
check(request, "stop_fail", 8, [ready])
check(request, "disconnect", 7, [ready, {"event": "TERMINAL"}])
check(request, events=[ready, {"event": "STOPPED"}])
check(request, "expect_sni", events=[ready, {"event": "STOPPED"}])
check(dict(request, censorshipStrategy="SNI-REALITY-CHROME-149"), "expect_chrome",
      events=[ready, {"event": "STOPPED"}])
# Experimental reconnect preferences are stored locally, not sent to the runner.
check(dict(request, maxReconnectAttempts=3), code=1)
check(dict(request, reconnectPauseSeconds=2), code=1)
check(dict(request, censorshipStrategy=[]), code=1)
check(dict(request, censorshipStrategy="a" * 65), code=1)
check(dict(request, censorshipStrategy="a\0b"), code=1)
# A stop already in the same read as the start request must not wait for EOF.
check(json.dumps(request) + "\nx", "buffered_stop", events=[ready, {"event": "STOPPED"}])
check(request, "stdout_log", events=[ready, {"event": "STOPPED"}])
check(request, "stdout_log_fail", code=3)

# The preflight event precedes DNS and all TUN/manager construction. A
# construction fault would produce code 9 if execution passed the boundary.
preflight = dict(request, preflight=True)
authenticated = {"event": "AUTHENTICATED"}
for scenario in ("dns_throw", "interface_throw", "manager_throw"):
    check(preflight, scenario, code=7, events=[authenticated])  # EOF
check(json.dumps(preflight) + "\nx", "buffered_stop", code=7)

def preflight_exchange(command, scenario=""):
    child = subprocess.Popen([sys.argv[1]], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, text=True,
                             env=dict(os.environ, FPTN_TEST_CASE=scenario))
    try:
        child.stdin.write(json.dumps(preflight) + "\n")
        child.stdin.flush()
        assert json.loads(child.stdout.readline()) == authenticated
        if command is None:
            child.stdin.close()
        else:
            child.stdin.write(command)
            child.stdin.flush()
        events = [json.loads(child.stdout.readline())]
        if command == "CONTINUE\n":
            child.stdin.close()
            events.append(json.loads(child.stdout.readline()))
        assert child.wait(timeout=5) == (0 if command == "CONTINUE\n" else 1)
        assert not child.stderr.read()
        return events
    finally:
        if child.poll() is None:
            child.kill()
            child.wait()

assert preflight_exchange("CONTINUE\n") == [ready, {"event": "STOPPED"}]
for command in (None, "NO\n", "CONTINUEx"):
    events = preflight_exchange(command, "interface_throw")
    assert events[0]["event"] == "ERROR" and events[0]["code"] == 7
for invalid in (1, "true", None, []):
    check(dict(request, preflight=invalid), code=1)
for invalid in (0, 15001, True, 1.5, "1000"):
    check(dict(preflight, loginTimeoutMs=invalid), code=1)
check(dict(request, loginTimeoutMs=1000), code=1)
timeout = run_fixture(json.dumps(dict(preflight, loginTimeoutMs=10)) + "\n",
                      dict(os.environ, FPTN_TEST_CASE="slow_login"))
assert timeout.returncode == 1 and not timeout.stdout and not timeout.stderr
custom = dict(request, mtu=9000, sni="example.invalid", md5Fingerprint="00",
              interfaceName="ozero-fptn")
check(json.dumps(custom) + "\nx", events=[dict(ready, mtu=9000), {"event": "STOPPED"}])

# Check field types at each conversion, including missing keys in an otherwise
# valid-sized request and embedded NULs after JSON decoding.
for field in ("serverHost", "serverPort", "username", "password"):
    missing = dict(request, mtu=576)
    del missing[field]
    check(missing, code=1)
for field in custom:
    check(dict(custom, **{field: []}), code=1)
for field, limit in (("sni", 253), ("md5Fingerprint", 128),
                     ("username", 16384), ("password", 16384)):
    check(dict(request, **{field: "a" * (limit + 1)}), code=1)
    check(dict(request, **{field: "a\0b"}), code=1)
    if field in ("username", "password"):
        check(dict(request, **{field: ""}), code=1)
        check(dict(request, **{field: "a" * limit}), code=3)

check(dict(custom, extra=True), code=1)
check(dict(request, mtu=575), code=1)
check(dict(request, mtu=9001), code=1)
boundary = dict(custom, mtu=576, serverPort=65535, sni="a" * 253, md5Fingerprint="f" * 128)
check(json.dumps(boundary).ljust(65536) + "\n", events=[dict(ready, mtu=576), {"event": "STOPPED"}])
check(json.dumps(boundary).ljust(65537) + "\n", code=1)
check(request, "oversize", 9)
check(request, "oversize_stop_fail", 8)
check(request, "stop_throw", 8, [ready])
check(request, "retained", 8, [ready])

# Failure during construction must not expose credentials or start the tunnel.
for scenario in ("client_throw", "dns_throw", "interface_throw", "manager_throw"):
    check(request, scenario, 9)
check(request, "registration_fail", 9)
check(request, "registration_fail_stop_fail", 8)
check(request, "spurious_exit", events=[ready, {"event": "STOPPED"}])
check(request, "cleanup_name_throw", 8, [ready])


# Even with a live controller, known-dead routes cannot become READY.
# A failed destroy must take priority over the original termination error.
check(request, "terminal_before_wait", 7)
check(request, "terminal_before_wait_stop_fail", 8)


def check_json_failure(result, output, events, failed, invalid, context):
    assert not result.stderr and result.returncode == 1, context
    assert output and output[-1] in (failed, invalid), context
    prefix = output[:-1]
    assert prefix == list(events[:len(prefix)]), context
    assert not prefix or output[-1] == failed, context


def check_json_failures(payload, scenario="", events=(), *, strings=False):
    data = payload if isinstance(payload, str) else json.dumps(payload)
    environment = dict(os.environ, FPTN_TEST_CASE=scenario)
    if strings:
        environment["FPTN_FAIL_STRINGS"] = "1"
    if not data:
        environment["FPTN_FAIL_FALLBACK"] = "1"
    invalid = dict(event="ERROR", code=1, message="FPTN start request is invalid")
    failed = dict(event="ERROR", code=1, message="FPTN host runner failed")
    wire = data + "\n" if data else ""
    baseline = run_fixture(wire, environment)
    assert baseline.returncode in (0, 1) and not baseline.stderr
    for position in range(100):
        result = run_fixture(wire, dict(environment, FPTN_FAIL_JSON=str(position)))
        output = [json.loads(line) for line in result.stdout.splitlines()]
        context = (scenario, position, result.returncode, result.stderr, output)
        if result.stderr == "no fault\n":
            assert position > 0 and result.returncode == baseline.returncode, context
            assert result.stdout == baseline.stdout, context
            return
        if result.stderr == "fallback unavailable\n":
            assert not data and not result.stdout and result.returncode == 1, context
            continue
        check_json_failure(result, output, events, failed, invalid, context)
    raise AssertionError("JSON allocation sweep never completed")


check_json_failures(request, events=[ready])
check_json_failures(request, "stop_fail", [ready])
check_json_failures(request, "terminal_before_wait")
check_json_failures(request, "disconnect", [ready, {"event": "TERMINAL"}])
check_json_failures(request, "start_fail")
check_json_failures(request, "registration_fail_stop_fail")
for malformed in ("{", {}, dict(request, extra=True), dict(request, username=False),
                  dict(request, interfaceName="other"), dict(request, serverPort=0),
                  dict(request, password="invalid")):
    check_json_failures(malformed)
    check_json_failures(malformed, strings=True)

check_json_failures("")
check_json_failures("", strings=True)
check_json_failures(request, "terminal_before_wait", strings=True)
check_json_failures(request, "disconnect", [ready, {"event": "TERMINAL"}], strings=True)
check_json_failures(request, "stop_fail", [ready], strings=True)
check_json_failures(request, "start_fail", strings=True)
check_json_failures(request, "registration_fail_stop_fail", strings=True)
check_json_failures(json.dumps(request).ljust(8192), events=[ready], strings=True)
check_json_failures(dict(request, interfaceName="invalid" * 24), strings=True)
