"""Seeded session-model exercise and local latency/RSS measurements."""
import json
import os
import random
import statistics
import subprocess
import time
from integration import JVM, MCP


def main():
    rng = random.Random(7319)
    jvm, m = JVM(), None
    try:
        m = MCP()
        sessions = [m.tool("open_session", port=jvm.port)["session_id"] for _ in range(3)]
        histories = {s: ["nil", "nil", "nil"] for s in sessions}
        latencies, rss = [], []
        def eval_(sid, code):
            start = time.perf_counter()
            result = m.tool("evaluate", session_id=sid, code=code, wait_ms=1000)
            latencies.append((time.perf_counter() - start) * 1000)
            return result
        for i in range(1200):
            sid = rng.choice(sessions)
            history = histories[sid]
            choice = rng.randrange(5)
            if choice == 0:
                code = "(assert (= [*1 *2 *3] '[" + " ".join(history) + "]))"
                value = "nil"
            elif choice == 1:
                # JSON escaping is valid for these Clojure string literals.
                code = json.dumps('λ "quoted" $HOME `shell`\n', ensure_ascii=False)
                value = code
            elif choice == 2:
                result = eval_(sid, '(throw (ex-info "expected" {}))')
                assert result["state"] == "failed", result
                continue
            elif choice == 3:
                code, value = "(do (in-ns 'user) :same-ns)", ":same-ns"
            else:
                code = value = str(rng.randrange(100000))
            result = eval_(sid, code)
            assert result["state"] == "completed", result
            values = [event["val"] for event in result["preview"] + ([result["last_result"]] if "last_result" in result else []) if event["tag"] == "ret"]
            assert values == [value], (code, values, value)
            histories[sid] = [value] + history[:2]
            if i % 50 == 0:
                rss.append(int(subprocess.check_output(["ps", "-o", "rss=", "-p", str(m.p.pid)], text=True)))
        ordered = sorted(latencies)
        summary = {"seed": 7319, "evaluations": len(latencies), "sessions": len(sessions),
                   "mcp_roundtrip_ms": {"median": round(statistics.median(latencies), 3),
                                        "p95": round(ordered[int(.95 * len(ordered))], 3),
                                        "max": round(max(latencies), 3)},
                   "sampled_mcp_rss_mib": {"min": round(min(rss) / 1024, 1),
                                            "max": round(max(rss) / 1024, 1)}}
        old_client = os.environ.get("REPL_MCP_BENCH_COMPARE")
        if old_client:
            elapsed = []
            for _ in range(10):
                start = time.perf_counter()
                p = subprocess.run([str(old_client), "-p", str(jvm.port), "(+ 1 2)"],
                                   capture_output=True, text=True, timeout=10, check=True)
                assert "3" in p.stdout, p.stdout
                elapsed.append((time.perf_counter() - start) * 1000)
            summary["old_oneshot_cli_ms"] = {"samples": 10,
                                            "median": round(statistics.median(elapsed), 3)}
        print(json.dumps(summary, indent=2))
    finally:
        if m:
            m.close()
        jvm.close()


if __name__ == "__main__":
    main()
