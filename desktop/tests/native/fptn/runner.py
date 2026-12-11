import json
import os
import select
import subprocess
import sys

request = dict(version=1, serverHost="192.0.2.1", serverPort=443, username="u", password="p")
ready = dict(event="READY", version=1, interfaceName="ozero-fptn", mtu=1420,
             addresses=["192.0.2.2/32", "2001:db8::2/126"],
             tunnelRoutes=["0.0.0.0/0", "::/0"], bypassRoutes=["192.0.2.1/32"],
             dnsServers=["192.0.2.53", "2001:db8::53"])


def check(payload, scenario="", code=0, events=()):
    data = payload if isinstance(payload, str) else json.dumps(payload) + "\n"
    with subprocess.Popen([sys.argv[1]], stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                          env=dict(os.environ, FPTN_TEST_CASE=scenario)) as process:
        try:
            if scenario == "disconnect":
                process.stdin.write(data.encode())
                process.stdin.flush()
                prefix = b""
                while prefix.count(b"\n") < 3:
                    if not select.select([process.stdout], [], [], 5)[0]:
                        raise subprocess.TimeoutExpired(process.args, 5)
                    chunk = os.read(process.stdout.fileno(), 4096)
                    if not chunk:
                        break
                    prefix += chunk
                data = None
            output, stderr = process.communicate(data.encode() if data else None, timeout=5)
            if scenario == "disconnect":
                output = prefix + output
        except subprocess.TimeoutExpired:
            process.kill()
            raise
        assert process.returncode == int(bool(code)), (scenario, output, stderr)
        assert not stderr, stderr
        actual = [json.loads(line) for line in output.splitlines()]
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
custom = dict(request, mtu=9000, sni="example.invalid", md5Fingerprint="00",
              interfaceName="ozero-fptn")
check(json.dumps(custom) + "\nx", events=[dict(ready, mtu=9000), {"event": "STOPPED"}])
