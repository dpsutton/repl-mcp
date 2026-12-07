# repl-mcp guide

This is the full reference. MCP clients can also read it as the
`repl-mcp://guide` resource. For installation see the README.

A stdio MCP server for ordinary Clojure socket REPLs. Each session owns one
persistent TCP connection and enters Clojure's built-in PREPL once. No
application dependency, custom accept function, or additional JVM port is
required.

## Run

Requires Babashka (`bb`, tested with 1.12.216) on the MCP host and Clojure 1.12+
on the target JVM. The target need not have Babashka installed.

Start your application as usual with a standard socket REPL, for example:

```sh
clj -J'-Dclojure.server.repl={:port 6006 :accept clojure.core.server/repl}'
```

If an existing alias already opens a socket REPL, just use its port.

Configure your MCP client with this stdio server entry (adapt the enclosing
configuration to your client):

```json
{
  "mcpServers": {
    "clojure-repl": {
      "command": "repl-mcp",
      "args": ["--stdio"]
    }
  }
}
```

Alternatively, use `bb` as the command and the absolute `server.clj` path as
its sole argument. The working directory does not matter. The launcher is a
stdio server, not a one-shot shell evaluation command. The MCP client owns its
lifetime; there is no auto-spawned background daemon or global default port.

## Discovery

The MCP handshake advertises tools, resources, server version and usage instructions.
`tools/list` describes every tool and its JSON argument schema. `resources/list`
exposes `repl-mcp://guide`; `resources/read` returns this document. Agents can
learn the interface through MCP without shell access. `repl-mcp --help` describes
launcher usage for humans.

## Tools

1. `open_session` with `{"port":6006,"name":"debug-api"}` returns a
   `session_id`. `host` defaults to `127.0.0.1`.
2. `evaluate` with `{"session_id":"…","code":"(+ 1 2)"}`
   waits for completion and returns an evaluation ID, state, bounded event previews, and a local artifact
   only when output is large or execution takes at least one second.
   Supply `wait_ms` (0–10000) only when an early return is wanted. Disk storage
   never replaces the returned result.
3. `evaluation_status` observes that ID, optionally waiting up to 10 seconds.
4. `read_output` pages the artifact using `evaluation_id`, `offset`, and
   `length`. Offsets are UTF-16 character units, not bytes. Use `next_offset`
   for subsequent pages; a page may include one extra unit to keep an emoji
   or another surrogate pair intact.
5. `list_sessions` and `list_evaluations` recover IDs without resubmitting work.
6. `read_session_output` reads recent session stdout/stderr, including late output.
   Pass `next_cursor` back as `after` to read only new events. Reads do not drain
   the buffer. `gap:true` means older events were evicted; individual `truncated`
   flags identify shortened values. The ring holds 64 events, up to 1,000 UTF-16
   characters each; the default page holds 32 events. It is an inspection feed,
   not a durable log. Known `evaluation_id`s point back to full evaluation captures.
7. `interrupt_evaluation` requests a cooperative Java thread interrupt for an
   exact `evaluation_id`. See interruption semantics below.
8. `close_session` releases a socket. Active work requires
   `abandon_running:true`, which **disconnects, not cancels** execution.

Session names are labels; IDs select connections. Multiple sessions may target
the same port. Definitions are shared in the JVM; namespace selection, REPL
history, and dynamic bindings belong to each session. Human socket connections
remain ordinary REPLs.

An evaluation is `running`, `completed`, `failed`, or `unknown`. `failed` means
reading, evaluating, or printing a form failed; preceding side effects remain.
`unknown` means the connection was lost without completion evidence. Work is
never automatically repeated, and a lost session is never silently recreated.

A wait deadline or MCP cancellation ends waiting only. The process continues
reading the socket. Use `list_evaluations` if the original tool response was
cancelled before you received its ID. One evaluation may run per session;
another submission gets a busy error. Other sessions and status tools remain
responsive.

## PREPL and code semantics

The client loads `runtime.clj` into a unique namespace using `load-string` over
the normal socket. It enters `clojure.core.server/prepl`, the implementation
under `io-prepl`, with a custom bounded event printer. That PREPL remains alive
for the session. The temporary namespace is removed when it returns normally.

Each submitted code string is read/evaluated form by form using a private
Clojure reader. This matters: an incomplete form cannot consume the next
request, and namespace changes affect the reading of subsequent forms.
Processing stops at the first error. The protocol wrapper restores `*1/*2/*3`
after PREPL processes the envelope, so transport forms do not pollute history.
`*e` holds the last exception. `clojure.test/*test-out*` follows session output.

This is not a terminal: stdin is EOF; interactive input, nested interactive
REPLs, and terminal UI programs are not supported. `:repl/quit` inside submitted
code is a value, not a transport control; use `close_session` to disconnect.
`interrupt_evaluation` uses a short-lived control connection to the same socket
server. `interrupt_requested:true` means the interrupt was delivered, not that
the computation stopped. Inspect `evaluation_status` for completion. Sleeping or
otherwise interruptible work usually throws; CPU loops and native code may ignore
it. Child tasks are not interrupted. No `Thread.stop`, JVM-global stream changes,
or automatic retries are used. Stale evaluation IDs cannot interrupt later work.
There is no arbitrary evaluation-kill operation. A blocked lazy value or custom
printer can still hang a session; bounds limit output size, not execution time.

`*out*`/`*err*` use bounded per-request writers that stream without waiting for
a newline or explicit flush. Events carry evaluation IDs. Futures that convey dynamic bindings
retain their originating ID, even if output arrives after evaluation completion.
Such output can extend an artifact after `completed` (which means synchronous
forms finished, not every background task). Output without a known ID is
counted as unattributed, never assigned to the current evaluation; it is still
available in `read_session_output` if it reached this session's writers.
`late_output_events` counts attributed output arriving after completion. A prior
MCP response cannot change: reread status/output or use the session cursor feed.
Raw Java threads without conveyed Clojure bindings generally write to the JVM
console instead. Such output never reaches this transport and cannot increment
its unattributed counter. Direct
`System/out`, logging to other sinks, and global `tap>` values are not captured.
The latter has no reliable request provenance; tap capture is not part of v1.

## Reading failures and larger results

Failures have an `error` object inside `failure`: `message`, `class`, bounded
`data`, `root_cause`, and up to eight root-cause stack frames. Transport wrapper
frames are removed only from this short trace. The saved exception event retains
`Throwable->map` as printed Clojure text under the normal capture bounds.
Diagnostic data uses a safe JSON projection: EDN map keys and keywords are
strings (e.g. `":reason"`); scalars and vectors are preserved where possible.
Unsupported objects become class labels. Data has depth, item, string and total
node limits with `data_truncated` marking omissions. It is not a lossless encoding
of arbitrary Clojure values. Inspect `*e` for the live exception.

For a larger response, without recomputing when a capture already exists, use
`read_output`. For a new evaluation needing a larger display:

```json
{"session_id":"…","code":"(vec (range 50))","print_length":50,"print_level":10,"preview_chars":4000}
```

## Output files and bounds

Small, fast evaluations stay in memory. An evaluation spills to a UTF-8 JSONL
file when any of these conditions holds:

- An exception occurs, preserving the bounded full exception capture.
- Captured JSONL exceeds 4,000 bytes, or the response preview would truncate.
- Elapsed time reaches **1,000 ms**, measured monotonically from submission
  until completion (including transport and printing, excluding session setup).

Slow evaluations spill while still running, even without output or polling.
Spilling preserves all earlier captured events in order, then appends new ones.
Completed fast results do not spill merely because you inspect them later;
late background output can still trigger a size spill.

Responses report `storage` (`memory` or `file`) and `duration_ms`. File-backed
responses also include `local_path` and `stored_because`
(`output_size`, `duration`, `exception`, or a combination). `read_output` works for either storage
mode without forcing a file. A storage failure is reported as `storage_error`.

Files live in a private `repl-eval-*` temporary directory **on the MCP host**,
even when the JVM is remote. Each line
contains an `out`, `err`, or `ret` event. Return values are printed Clojure text,
not JSON conversions of Clojure objects. Files can be read or searched with
ordinary local file tools, or paged through `read_output`.

- Previews: most recent events, at most 12 events and 4,000 value characters,
  at most 1,000 per event. Adjacent stdout/stderr fragments of the same kind
  are merged in the preview; saved JSONL preserves original events. `preview_chars`
  changes the per-event response limit (100–16,000); the preview's total value
  budget grows to that limit when it exceeds 4,000.
- `last_result` pins the last successful result independently of stdout.
  `successful_results` counts successful form results; `failure` exposes the
  failing event separately. These summaries are bounded to 1,000 value characters
  each by default. They appear once: pinned result/failure events are excluded
  from `preview`. Failed batches retain MCP error status and preceding results.
  Shared printer metadata is in `printing`; matching namespace and successful
  capture flags are omitted from individual response events, retained in JSONL.
- Each printed result: 256 Ki UTF-16 characters. Printing also uses at most
  1,000 items per collection and depth 30 by default, respecting stricter session
  settings. Per-call `print_length` (0–10,000) and `print_level` (0–100) override
  those defaults for this call without changing session defaults. These control
  Clojure realization/printing, independently of `preview_chars`.
- Capture: at most 4 MiB. Further events are drained but not stored.
- Retention: at most 64 evaluations; oldest terminal evaluations/files are
  evicted to admit new ones. Running evaluations are never evicted.
- Sessions: at most 16, plus one transient interrupt control connection. Concurrent MCP requests: at most 32.
- Code: at most 131,072 characters. Incoming frames: at most 2 Mi characters.

`preview_truncated` means consult the artifact. `capture_complete:false` means
the artifact itself omitted events at its storage limit.
`representation_complete:false` means a returned value hit its character cap.
Even when both are true, collection/depth printer limits still apply: a full
printed representation is not a promise to realize or retain an entire value.
Each saved return event records its `print_length` and `print_level`.

Files are removed on orderly MCP exit. Forced termination can leave the private
directory behind; its path appears in tool results. There is no cross-process
session or artifact recovery and no pruning of other processes' directories.
The server uses no external storage or telemetry.

Socket REPL access permits arbitrary code execution with the application's
privileges. Connect only to trusted applications through loopback or an SSH
tunnel; this client does not add authentication to the Clojure socket server.

## Tests

```sh
bb test
```

Tests launch fresh JVMs and use OS-assigned loopback ports. They do not contact
existing development REPLs. Python 3 and Java are required. By default the suite
uses cached Clojure 1.12.1 and spec JARs under `~/.m2`. To choose another version:

```sh
REPL_EVAL_TEST_CLASSPATH='/path/clojure.jar:/path/spec.alpha.jar:/path/core.specs.alpha.jar' bb test
```

Coverage includes session bindings, reader errors, independent human sessions,
side effects followed by lost responses, cancellation of waiting, output limits,
late asynchronous output, file retention, and cleanup.

Additional checks:

```sh
python3 tests/benchmark.py
uv run --with 'mcp==1.30.0' python tests/sdk_smoke.py
```

The benchmark runs 1,200 seeded evaluations against a session-history model and
reports local round-trip latency and sampled process RSS. Set
`REPL_MCP_BENCH_COMPARE` to another one-shot client (called as `CLIENT -p PORT
CODE`) to time it against the same disposable JVM. The SDK check
uses the official Python MCP client; `uv` downloads its test-only dependencies.
See [the validation notes](notes/2026-10-16-validation.md) for the measured results and coverage limits.

MCP uses newline-delimited JSON-RPC over stdio, protocol `2025-06-18`, with
`tools/list`, `tools/call`, initialization, ping, and cancellation notifications.
Tool results include both `structuredContent` and a text JSON fallback.
