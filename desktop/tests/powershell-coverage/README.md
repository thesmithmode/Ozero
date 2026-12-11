# Windows service script tests

Run in a fresh, unprivileged PowerShell 7.4+ process from the repository root.
Choose a new report file in an existing directory. The runner writes the report
only after all assertions pass and returns a nonzero exit code on failure.

```sh
pwsh -NoProfile -File desktop/tests/powershell-coverage/run.ps1 -Report /tmp/ps.json
```

The runner parses the three shipped service scripts and NetworkServicePackage.psm1,
adds probes at original AST offsets and executes temporary copies. It replaces
service commands, native executables, filesystem commands, process inspection,
signatures, hashes, administrator identity, environment paths and the deletion
deadline with in-memory fixtures. The module import loads the temporary copy.
The runner removes its temporary directory in a finally block. Use a fresh process
because mock functions and state have global scope. Only run reviewed sources.
Command validation does not sandbox arbitrary .NET expressions.

The JSON root contains a `files` array. Each entry has a repository-relative
`path`, a `lines` object and a `branches` object. Boolean values record whether
the corresponding probe ran at least once. Count true values over all keys for
each metric. Coordinates start at one.

* Line keys are statement start lines in named blocks and statement blocks,
  excluding function declarations. Statements sharing a line share a hit.
  Expression continuations and pipeline stages do not get independent probes.
* Branch keys use `line:column:condition:true` and `line:column:condition:false`
  for each if, elseif or while condition. Foreach uses `line:column:foreach:item`
  on body entry and `line:column:foreach:complete` on reaching the next statement.
  Short-circuit operands and exceptional edges have no separate counters.
  The duplicate thumbprint guard in update currently has an uncovered true
  outcome because the earlier signature check rejects malformed pins.

The first uninstall case characterizes a missing module dependency in a clean
session with a running service. Subsequent cases explicitly import the module
to exercise stop and recovery behavior. Revisit the first assertion if the
uninstaller starts importing the module itself. These fixtures verify decisions
and operation ordering. Actual Windows command binding, permissions, certificates,
service transitions and package contents still require integration checks.
