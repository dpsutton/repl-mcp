# Developer guide

How repl-mcp works, how to test it, and the rules that keep it safe. The
short form for coding agents is in [AGENTS.md](../AGENTS.md).

## Layout

```
repl-mcp        bash launcher: --help/--version, then `exec bb server.clj`
server.clj      the MCP server (runs in Babashka)
runtime.clj     code loaded into the target JVM (runs in Clojure)
bb.edn          `bb test` and `bb mcp` tasks
docs/guide.md   reference text, also served as the repl-mcp://guide resource
tests/          integration suite, benchmark, official-SDK smoke test
```

## How it works

There are two programs on either side of a TCP socket.

**`server.clj`** runs in Babashka and speaks newline-delimited JSON-RPC
(MCP protocol `2025-06-18`) on stdin/stdout. It keeps the session and
evaluation catalogs in atoms, enforces limits, writes large or slow
captures to a private temp directory as JSONL, and builds bounded previews
for tool results. Every tool returns both `structuredContent` and a text
JSON fallback.

**`runtime.clj`** is sent to the target JVM when a session opens. The server
connects to the ordinary socket REPL, `load-string`s the runtime into a
uniquely named namespace (the `REPL_EVAL_NAMESPACE` placeholder is replaced
first), and switches the connection into `clojure.core.server/prepl` with a
custom bounded printer. That PREPL lasts for the life of the session. From
then on, each `evaluate` sends one envelope. The runtime reads the submitted
code form by form with its own reader, binds `*out*`/`*err*` to bounded
writers tagged with the evaluation ID, and restores `*1/*2/*3` so transport
forms don't pollute history.

`interrupt_evaluation` opens a short-lived second connection to the same
socket server and interrupts the thread recorded for that evaluation ID.

### Evaluation states

`running`, then one of:

- `completed`: every form finished.
- `failed`: a read, eval or print failed. Side effects of earlier forms remain.
- `unknown`: the connection dropped without evidence of completion. The
  session is then unusable, and the server never resubmits.

## Testing

```sh
make test                                   # = bb test, the integration suite
python3 tests/benchmark.py                  # seeded session model, latency, RSS
uv run --with 'mcp==1.30.0' python tests/sdk_smoke.py   # official Python MCP client
```

`tests/integration.py` starts fresh JVMs on OS-assigned loopback ports and
drives the server over stdio. It includes a fault-injection TCP proxy that
drops a response after a side effect has run, which is how the
"no automatic retry" guarantee is tested. By default it uses Clojure 1.12.1
and spec jars from `~/.m2`. Set `REPL_EVAL_TEST_CLASSPATH` to test other
versions.

Never point tests or experiments at a REPL that belongs to a real
application, since evaluations can have side effects.

`REPL_MCP_BENCH_COMPARE` names another one-shot client (called as
`CLIENT -p PORT CODE`) for the benchmark to time against the same JVM.

## Rules to keep

- **stdout is the wire.** Only JSON-RPC messages go to stdout. Diagnostics
  go to stderr. The launcher prints help only when stdin is a terminal.
- **`runtime.clj` depends only on Clojure and the JDK**, and must keep
  working with the plain `clojure.core.server/repl` accept function. Never
  require a custom accept function or an application dependency.
- **Never retry automatically.** An uncertain outcome becomes `unknown`, and a
  lost session is not silently recreated.
- **Waiting, disconnecting and cancelling are different operations.** A
  wait deadline or MCP cancellation only stops waiting. `close_session` with
  `abandon_running` disconnects but does not cancel. Interrupts are
  cooperative and their results are reported honestly.
- **Sessions are explicit.** There is no global default session and no
  default port. IDs select connections; names are labels.
- **Attribute output by evaluation ID.** Never assign output with no ID to
  the current evaluation. Count it as unattributed instead.
- **Everything is bounded:** code size, frame size, printed results, captures,
  sessions, retained evaluations and concurrent requests. When you add a
  feature, give it a limit too.
- **Don't touch JVM-global state.** No `System/setOut`, no global `tap>`
  capture, no `Thread.stop`.
- **No prompt or sentinel parsing.** The PREPL event stream is the protocol.

## Releasing

The version appears in two places, `repl-mcp` (`--version`) and `server.clj`
(`serverInfo`). Bump both together. If you change behaviour that agents
rely on, update `docs/guide.md` and the `server-instructions` string in
`server.clj`.
