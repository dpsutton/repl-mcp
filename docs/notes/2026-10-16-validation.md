# Validation — 2026-10-16

Validated on an Apple Silicon Mac with Babashka 1.12.216, Temurin Java 25.0.4,
and disposable Clojure 1.12.1 JVMs. No existing application REPL was used.

## Results

| Check | Result |
| --- | --- |
| `python3 tests/integration.py` | 42 tests passed, 20.738 seconds |
| `uv run --with 'mcp==1.30.0' python tests/sdk_smoke.py` | Official client initialized, discovered/read the guide resource, listed tools, evaluated, received a structured error, and closed a session |
| `python3 tests/benchmark.py` | 1,200 seeded evaluations passed against a model of three independent sessions |
| Executable launcher from another working directory | Started and exited cleanly on stdin EOF |

The integration suite checks namespace/history and standard bindings, ordered
multi-form evaluation, reader recovery, first-error termination, independent
human access, wait cancellation, busy sessions, late output provenance, printer
failures, Unicode across chunk/page boundaries, output without flush, an 8 MiB
output flood, artifact retention, failed connects, and shutdown during execution.

A fault-injection TCP proxy drops a response **after** an atom increment has
executed. The tool reports `unknown`; an independent session verifies the atom
is exactly 1, and the original session refuses further evaluation. This is
evidence against automatic retry, not a claim of exactly-once distributed
execution.

v0.2.0 additionally verifies structured errors with bounded ex-data/root cause,
late and orphaned output retrieval, cursor gaps, per-call printer controls,
non-duplicated results, MCP resource discovery, cooperative interruption and
session reuse, ignored interrupts, and protection against stale interrupt IDs.
A raw-thread test verifies that application console output is not redirected.

Latest integration coverage also verifies blocking evaluation by default, slow
results returned alongside disk artifacts, coalesced output previews, final-result
visibility, and successful results preceding a failure.

The official MCP SDK check was rerun for v0.2.0. Benchmark timings below remain
from the initial implementation.

## Local benchmark

Initial implementation run, seed 7319:

| Measurement | Value |
| --- | --- |
| Evaluations / sessions | 1,200 / 3 |
| MCP round-trip median | 1.339 ms |
| MCP round-trip p95 | 2.601 ms |
| MCP round-trip maximum | 11.931 ms |
| Sampled MCP process RSS, min / max | 44.1 / 83.5 MiB |
| Existing one-shot `socket-repl-eval`, median of 10 calls | 24.839 ms |

MCP timings use an already initialized process and open sessions. The old CLI
timings include launching its process and opening a new connection. The
workloads are not identical: the session model mixes scalars, quoted strings,
history assertions, namespace selection, and deliberate exceptions; the old
CLI runs `(+ 1 2)`. These numbers describe interactive overhead on this machine,
not a controlled claim about evaluator speed or a cloud performance estimate.
RSS is sampled periodically, not a continuous peak or a leak-proofing result.

## Limits of this evidence

- Tested against Clojure 1.12.1; no full JVM/OS/version compatibility matrix.
- Tested with the official MCP Python SDK and a JSON-RPC harness, not yet an
  interactive session in the user's chosen agent application.
- Network fault coverage is local TCP injection, not a long remote deployment.
- No guaranteed code termination, process restart recovery, terminal stdin,
  global tap capture, or exactly-once execution guarantee is implemented.
- A custom printer or lazy computation can block a session despite output
  limits. Disconnecting does not prove that JVM work has stopped.
- Stdio process termination loses live sessions; orderly exit removes artifacts.

Reproduce the checks using the commands above. The SDK dependency is test-only;
running the server itself requires just Babashka and the checked-in files.
