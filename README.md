# repl-mcp

An MCP server that gives coding agents (Claude Code, Codex, OpenCode, or any
MCP client) a persistent session on an ordinary Clojure socket REPL.

You point it at a port, and the agent evaluates code there. It keeps its
namespace, `*1`/`*2`/`*3` and `*e` between calls, and gets results, stdout
and exceptions back as structured data. There's nothing to add to your
application: any JVM started with a standard `clojure.core.server/repl`
socket works. Large or slow output is saved to local files the agent can page
through, and an evaluation is never silently re-run after a lost connection.

It pairs with [mb-env](https://github.com/dpsutton/mb-env), which starts
Metabase dev JVMs with a socket REPL and passes repl-mcp to the agents it
launches.

## Requirements

- [Babashka](https://babashka.org) (`bb`) 1.12+ on the machine running the
  MCP client
- Clojure 1.12+ on the target JVM (which doesn't need Babashka)
- For the tests: Python 3, Java, and Clojure jars in `~/.m2`

## Install

```sh
git clone git@github.com:dpsutton/repl-mcp.git && cd repl-mcp
make install                      # writes ~/bin/repl-mcp
make install INSTALL_BIN=~/.local/bin/repl-mcp   # or choose a location
```

`make install` writes a two-line wrapper that runs this checkout, so
`git pull` updates it. Make sure the install directory is on your `PATH`, or
use the absolute path in your client config.

## Connect your agent

Start your application with a socket REPL as usual, for example:

```sh
clj -J'-Dclojure.server.repl={:port 6006 :accept clojure.core.server/repl}'
```

Then register the server with your MCP client. For Claude Code:

```sh
claude mcp add clojure-repl -- repl-mcp --stdio
```

For clients configured with JSON:

```json
{
  "mcpServers": {
    "clojure-repl": { "command": "repl-mcp", "args": ["--stdio"] }
  }
}
```

Ask the agent to `open_session` on port 6006. From then on it reuses the
returned `session_id` for `evaluate`. The server's MCP instructions and the
`repl-mcp://guide` resource teach the rest, so you don't need to explain the
tools.

There is no config file and no daemon. The MCP client starts and stops the
server, which never listens on a port of its own. Only connect to REPLs you
trust: a socket REPL runs arbitrary code with the application's privileges,
and repl-mcp adds no authentication. Use loopback or an SSH tunnel.

## Tools

| Tool | Purpose |
| --- | --- |
| `open_session` / `close_session` | connect to `host:port` (host defaults to 127.0.0.1) / disconnect |
| `evaluate` | evaluate code, waiting for the result by default |
| `evaluation_status` | check on, or wait for, a slow evaluation |
| `read_output` | page through a large captured result |
| `read_session_output` | read recent and late stdout/stderr (from futures, for example) |
| `interrupt_evaluation` | cooperative thread interrupt for one evaluation |
| `list_sessions` / `list_evaluations` | recover IDs without resubmitting work |

## Documentation

- [Guide](docs/guide.md): full semantics, limits, output storage and failure
  handling (the same text agents read as `repl-mcp://guide`)
- [Developer guide](docs/developer-guide.md): how it works, testing, and
  the rules to keep
- [Validation notes](docs/notes/2026-10-16-validation.md)
