# repl-mcp

Babashka owns the stdio MCP server (`server.clj`). `runtime.clj` runs inside a
real Clojure JVM and must depend only on Clojure/JDK libraries. Keep runtime
changes compatible with ordinary `clojure.core.server/repl` entrypoints.

Run `bb test` against disposable JVMs. Never use an existing development REPL
for destructive tests. stdout belongs exclusively to MCP JSON-RPC messages.

Preserve explicit session ownership, per-evaluation output attribution, bounded
artifacts, and no automatic resubmission after uncertain outcomes. Waiting,
disconnecting, and cancelling execution are different operations. Do not add
global default-session selection or prompt/sentinel parsing for evaluations.

docs/guide.md is served to agents as the repl-mcp://guide resource; keep it and
the server-instructions string in server.clj accurate when behaviour changes.
Bump the version in both repl-mcp and server.clj. See docs/developer-guide.md.
