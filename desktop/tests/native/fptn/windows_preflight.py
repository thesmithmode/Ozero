import json
import os
import subprocess
import sys

request = dict(version=1, serverHost="192.0.2.1", serverPort=443,
               username="u", password="p", preflight=True)
channel = dict(packetPort=12345, packetSecret="a" * 64)
continuation = dict(command="CONTINUE", **channel)


def exchange(command, *, environment=None, scenario="interface_throw", partial=False,
             error_code=7):
    env = dict(os.environ, FPTN_TEST_CASE=scenario)
    env.pop("FPTN_REJECT_PACKET_CHANNEL", None)
    env.update(environment or {})
    child = subprocess.Popen([sys.argv[1]], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                             stderr=subprocess.PIPE, text=True, env=env)
    try:
        child.stdin.write(json.dumps(request) + "\n")
        child.stdin.flush()
        assert json.loads(child.stdout.readline()) == {"event": "AUTHENTICATED"}
        if command is None:
            child.stdin.close()
        else:
            child.stdin.write(command + ("" if partial else "\n"))
            child.stdin.flush()
            if partial:
                child.stdin.close()
        event = json.loads(child.stdout.readline())
        if scenario == "":
            assert event["event"] == "READY"
            child.stdin.close()
            assert json.loads(child.stdout.readline()) == {"event": "STOPPED"}
            assert child.wait(timeout=5) == 0
        else:
            assert event["event"] == "ERROR" and event["code"] == error_code
            assert child.wait(timeout=5) == 1
        assert not child.stderr.read()
    finally:
        if child.poll() is None:
            child.kill()
            child.wait()


exchange(json.dumps(continuation), scenario="")
exchange(json.dumps(continuation), error_code=9)
exchange(json.dumps(continuation), partial=True)
for invalid in (None, "CONTINUE", "{}", "{", json.dumps(dict(continuation, command="STOP")),
                json.dumps(dict(continuation, extra=True)),
                json.dumps(dict(command="CONTINUE", packetPort=12345)),
                json.dumps(dict(continuation, packetPort=0)),
                json.dumps(dict(continuation, packetPort=True)),
                json.dumps(dict(continuation, packetSecret="bad")),
                '{"command":"STOP","command":"CONTINUE","packetPort":12345,'
                '"packetSecret":"' + "a" * 64 + '"}', "x" * 513):
    exchange(invalid)
exchange(json.dumps(continuation), environment={"FPTN_REJECT_PACKET_CHANNEL": "1"})

# Legacy startup still accepts channel parameters in its original request.
legacy = dict(request, **channel)
del legacy["preflight"]
result = subprocess.run([sys.argv[1]], input=json.dumps(legacy) + "\n", text=True,
                        capture_output=True, timeout=5)
events = [json.loads(line) for line in result.stdout.splitlines()]
assert result.returncode == 0 and [e["event"] for e in events] == ["READY", "STOPPED"]
assert not result.stderr

# A preflight request cannot configure the packet channel early.
early = subprocess.run([sys.argv[1]], input=json.dumps(dict(request, **channel)) + "\n",
                       text=True, capture_output=True, timeout=5)
assert early.returncode == 1 and json.loads(early.stdout)["code"] == 1
