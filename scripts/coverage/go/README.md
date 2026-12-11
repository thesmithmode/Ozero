# Desktop Go coverage

From the repository root on Windows with Go 1.24.5 or later, run
`go run scripts/coverage/go/main.go -out coverage-go/go.json`.
Run the collector tests with
`go test scripts/coverage/go/main.go scripts/coverage/go/main_test.go`.
The tests also work on Linux, where they cross-compile the instrumented
Windows helper together with its tests. A full measurement requires Windows.

The collector parses the two named production files with Go's AST parser.
For each helper it creates a fresh temporary module with instrumented source,
a recorder and the adjacent test files. Each test process writes its first
hit for each probe before returning from that probe, including in child
processes that later call os.Exit. Tests run without the test result cache.
Both helpers are attempted independently. Only a successful run with hits
from both helpers sets `complete` to true and populates `files`.

On failure the collector exits nonzero and writes a diagnostic report with
`complete: false`, an empty `files` array and a `failures` map keyed by path.
Valid measurements, including hits recorded before a test failure, appear
in `partial_files` for diagnosis only. Targets with missing or corrupt probe
logs contribute no measurements. The aggregate coverage check rejects the
empty `files` array even if both targets recorded some hits.

Each entry in `files` has a repository-relative `path`, a `lines` map
keyed by original line number and a `branches` map keyed by original
`line:column:outcome`. Values are booleans. Count all keys for the denominator
and true values for the numerator. The collector registers every probe
before execution, including probes in uncalled functions.

Line coverage measures statement starts in blocks, select and switch arms, selected
case headers and evaluated predicate or short-circuit operand lines. A line
with multiple probes counts once if any probe ran. Continuation lines of
ordinary calls or literals and package-level data declarations have no
independent statement probes. Branch coverage counts true and false for
each predicate in if and conditional for statements, retaining Go's
short-circuit evaluation. A boolean assignment with && or || branches on
whether to evaluate its right operand. Range counts iteration and normal
exhaustion. Each select or switch arm, including default, has one case
outcome. A switch without default has an additional case outcome at the
switch keyword for the path where no arm matches. A switch without a tag
also records true and false for each predicate in its case expressions.
The probes leave tag evaluation and short-circuit order to Go.
Unconditional loops have no condition outcome.

This collector targets these two standalone helpers. It rejects type switches,
labels and jumps other than continue. Adding production files, build
dependencies or new control-flow forms requires reviewing the probes and
collector tests. Instrumentation adds synchronous I/O and can affect timing.
