"""Run with: uv run --with 'mcp==1.30.0' python tests/sdk_smoke.py"""
import asyncio
from importlib.metadata import version
from mcp import ClientSession, StdioServerParameters
from mcp.client.stdio import stdio_client
from integration import JVM, ROOT


async def main():
    jvm = JVM()
    try:
        async with stdio_client(StdioServerParameters(command="bb", args=[str(ROOT / "server.clj")])) as (r, w):
            async with ClientSession(r, w) as client:
                init = await client.initialize()
                assert "repl-mcp://guide" in init.instructions
                resources = await client.list_resources()
                assert resources.resources[0].uri == "repl-mcp://guide" or str(resources.resources[0].uri) == "repl-mcp://guide"
                guide = await client.read_resource("repl-mcp://guide")
                assert "interrupt_evaluation" in guide.contents[0].text
                tools = await client.list_tools()
                assert "evaluate" in [tool.name for tool in tools.tools]
                opened = await client.call_tool("open_session", {"port": jvm.port})
                assert not opened.isError, opened
                sid = opened.structuredContent["session_id"]
                result = await client.call_tool("evaluate", {
                    "session_id": sid, "code": '(println "SDK") (+ 1 2)', "wait_ms": 1000})
                assert not result.isError, result
                assert result.structuredContent["state"] == "completed", result
                assert result.structuredContent["last_result"]["val"] == "3", result
                failure = await client.call_tool("evaluate", {"session_id": sid, "code": '(/ 1 0)'})
                assert failure.isError and failure.structuredContent["state"] == "failed", failure
                closed = await client.call_tool("close_session", {"session_id": sid})
                assert not closed.isError, closed
                print(f"Official MCP Python SDK {version('mcp')}: initialize, tools, evaluation, errors, close OK")
    finally:
        jvm.close()


asyncio.run(main())
