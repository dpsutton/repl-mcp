"""Black-box MCP tests. Only owned JVMs and loopback sockets are used."""
import json
import os
from pathlib import Path
import queue
import socket
import subprocess
import threading
import time
import unittest

ROOT = Path(__file__).resolve().parents[1]


def classpath():
    if os.environ.get("REPL_EVAL_TEST_CLASSPATH"):
        return os.environ["REPL_EVAL_TEST_CLASSPATH"]
    repo = Path.home() / ".m2/repository/org/clojure"
    candidates = [repo / "clojure/1.12.1/clojure-1.12.1.jar"]
    for lib in ["spec.alpha", "core.specs.alpha"]:
        matches = sorted(repo.glob(f"{lib}/*/{lib}-*.jar"))
        matches = [p for p in matches if "sources" not in p.name]
        if not matches:
            raise RuntimeError("Set REPL_EVAL_TEST_CLASSPATH to Clojure 1.10+ and spec JARs")
        candidates.append(matches[-1])
    if not all(p.exists() for p in candidates):
        raise RuntimeError("Set REPL_EVAL_TEST_CLASSPATH to Clojure 1.10+ and spec JARs")
    return os.pathsep.join(map(str, candidates))


class JVM:
    def __init__(self):
        code = """(require '[clojure.core.server :as s])
        (println (.getLocalPort (s/start-server {:name "test" :port 0
          :address "127.0.0.1" :accept 'clojure.core.server/repl})))
        (flush) @(promise)"""
        self.p = subprocess.Popen(["java", "-cp", classpath(), "clojure.main", "-e", code],
                                  stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
        q = queue.Queue()
        threading.Thread(target=lambda: q.put(self.p.stdout.readline()), daemon=True).start()
        try:
            self.port = int(q.get(timeout=15).strip())
        except Exception:
            if self.p.poll() is not None:
                print(self.p.stderr.read())
            self.close()
            raise

    def close(self):
        if self.p.poll() is None:
            self.p.terminate()
        try:
            self.p.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.p.kill()
            self.p.wait(timeout=5)
        self.p.stdout.close()
        self.p.stderr.close()


class MCP:
    def __init__(self):
        self.p = subprocess.Popen(["bb", str(ROOT / "server.clj")], cwd=ROOT,
                                  stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                  stderr=subprocess.PIPE, text=True, bufsize=1)
        self.replies = {}
        self.cond = threading.Condition()
        self.errors = []
        self.next_id = 0
        def read():
            for line in self.p.stdout:
                try:
                    msg = json.loads(line)
                    with self.cond:
                        self.replies[msg.get("id")] = msg
                        self.cond.notify_all()
                except Exception as e:
                    self.errors.append((line, repr(e)))
        self.thread = threading.Thread(target=read, daemon=True)
        self.thread.start()
        self.err_thread = threading.Thread(target=lambda: self.errors.extend(self.p.stderr.readlines()), daemon=True)
        self.err_thread.start()
        init = self.call("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                        "clientInfo": {"name": "test", "version": "1"}})
        assert init["result"]["protocolVersion"] == "2025-06-18", init
        self.notify("notifications/initialized", {})

    def send(self, method, params):
        self.next_id += 1
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", "id": self.next_id,
                                      "method": method, "params": params}) + "\n")
        self.p.stdin.flush()
        return self.next_id

    def notify(self, method, params):
        self.p.stdin.write(json.dumps({"jsonrpc": "2.0", "method": method, "params": params}) + "\n")
        self.p.stdin.flush()

    def receive(self, request_id, timeout=20):
        end = time.monotonic() + timeout
        with self.cond:
            while request_id not in self.replies:
                left = end - time.monotonic()
                if left <= 0:
                    raise AssertionError(f"No response for {request_id}; exit={self.p.poll()}; errors={self.errors}")
                self.cond.wait(left)
            return self.replies.pop(request_id)

    def call(self, method, params):
        return self.receive(self.send(method, params))

    def tool(self, tool_name, **args):
        reply = self.call("tools/call", {"name": tool_name, "arguments": args})
        assert "result" in reply, reply
        return reply["result"]["structuredContent"]

    def close(self):
        if self.p.stdin.closed:
            return
        self.p.stdin.close()
        try:
            self.p.wait(timeout=5)
        except subprocess.TimeoutExpired:
            self.p.kill()
            self.p.wait(timeout=5)
            raise AssertionError("MCP server did not exit after stdin EOF")
        self.thread.join(timeout=2)
        self.err_thread.join(timeout=2)
        self.p.stdout.close()
        self.p.stderr.close()


class DropProxy:
    """Drop one result after the JVM has executed it, before client completion."""
    def __init__(self, target_port):
        self.listener = socket.socket()
        self.listener.bind(("127.0.0.1", 0))
        self.listener.listen()
        self.port = self.listener.getsockname()[1]
        self.connections = 0
        self.sockets = []
        self.drop = threading.Event()
        def accept():
            try:
                client, _ = self.listener.accept()
                self.connections += 1
                upstream = socket.create_connection(("127.0.0.1", target_port))
                self.sockets.extend([client, upstream])
                def upload():
                    try:
                        while data := client.recv(65536):
                            upstream.sendall(data)
                    except OSError:
                        pass
                threading.Thread(target=upload, daemon=True).start()
                with upstream.makefile("rb") as r:
                    while line := r.readline():
                        if self.drop.is_set() and b':val "1"' in line and b':tag :ret' in line:
                            client.shutdown(socket.SHUT_RDWR)
                            upstream.shutdown(socket.SHUT_RDWR)
                            break
                        client.sendall(line)
            except OSError:
                pass
        self.thread = threading.Thread(target=accept, daemon=True)
        self.thread.start()

    def close(self):
        for s in self.sockets:
            try:
                s.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            s.close()
        self.listener.close()
        self.thread.join(timeout=2)


class Integration(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.jvm = JVM()

    @classmethod
    def tearDownClass(cls):
        cls.jvm.close()

    def setUp(self):
        self.m = MCP()
        self.addCleanup(lambda: self.m.close())
        session = self.m.tool("open_session", port=self.jvm.port, name="test")
        self.assertIn("session_id", session, session)
        self.sid = session["session_id"]

    def tearDown(self):
        self.m.close()
        self.assertFalse(self.m.errors, self.m.errors)

    def evaluate(self, code, **kwargs):
        return self.m.tool("evaluate", session_id=self.sid, code=code, wait_ms=1000, **kwargs)

    def events(self, evaluation):
        current = self.m.tool("evaluation_status", evaluation_id=evaluation["evaluation_id"])
        if "local_path" in current:
            text = Path(current["local_path"]).read_text()
        else:
            text = self.m.tool("read_output", evaluation_id=evaluation["evaluation_id"], length=16000)["text"]
        return [json.loads(line) for line in text.splitlines()]

    def values(self, evaluation):
        return [e["val"] for e in self.events(evaluation) if e["tag"] == "ret"]

    def test_history_namespace_and_quoting(self):
        e = self.evaluate('(ns scratch.alpha) (def x 8) (+ x 1)')
        self.assertEqual(e["state"], "completed", e)
        self.assertEqual(e["namespace"], "scratch.alpha")
        self.assertEqual(self.values(self.evaluate('[*1 *2 *3]')),
                         ["[9 #'scratch.alpha/x nil]"])
        self.assertEqual(self.values(self.evaluate('(str "quotes: \\\" $HOME `x` \\n" "λ😀")')),
                         ['"quotes: \\\" $HOME `x` \\nλ😀"'])

    def test_reader_error_cannot_eat_next_request(self):
        for code in ['(+ 1', "'", '#_', '([)]', '"unterminated']:
            e = self.evaluate(code)
            self.assertEqual(e["state"], "failed", (code, e))
            self.assertEqual(self.values(self.evaluate('(+ 2 3)')), ["5"])

    def test_first_error_stops_batch_and_preserves_e(self):
        e = self.evaluate('(def side (atom 0)) (/ 1 0) (swap! side inc)')
        self.assertEqual(e["state"], "failed")
        self.assertEqual(self.values(self.evaluate('[@side (some? *e)]')), ['[0 true]'])

    def test_timeout_busy_and_independent_sessions(self):
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(Thread/sleep 600) :finished', wait_ms=10)
        self.assertEqual(e["state"], "running")
        self.assertIn("busy", self.evaluate('(+ 1 2)')["error"])
        t = time.monotonic()
        self.assertIn("sessions", self.m.tool("list_sessions"))
        self.assertLess(time.monotonic() - t, 0.5)
        other = self.m.tool("open_session", port=self.jvm.port)
        o = self.m.tool("evaluate", session_id=other["session_id"], code='*1', wait_ms=1000)
        self.assertEqual(self.values(o), ['nil'])
        done = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=2000)
        self.assertEqual(done["state"], "completed")
        self.assertEqual(self.values(done), ['nil', ':finished'])

    def test_output_streams_are_structured_and_artifacts_local(self):
        e = self.evaluate('(println ":repl-eval/done-1") (binding [*out* *err*] (println "err")) (apply str (repeat 20000 "z"))')
        self.assertEqual(e["state"], "completed", e)
        events = self.events(e)
        self.assertTrue(any(x["tag"] == "out" for x in events))
        self.assertTrue(any(x["tag"] == "err" for x in events))
        self.assertTrue(e["preview_truncated"])
        self.assertTrue(e["capture_complete"])
        self.assertTrue(e["representation_complete"])
        part = self.m.tool("read_output", evaluation_id=e["evaluation_id"], offset=0, length=100)
        self.assertEqual(len(part["text"]), 100)
        self.assertEqual(part["text"], Path(e["local_path"]).read_text()[:100])
        self.assertEqual(Path(e["local_path"]).parent.stat().st_mode & 0o777, 0o700)

    def test_printer_settings_do_not_break_protocol(self):
        e = self.evaluate('(set! *print-length* 2) (set! *print-level* 2) (range 20)')
        self.assertEqual(e["state"], "completed", e)
        self.assertEqual(self.values(e)[-1], '(0 1 ...)')
        self.assertEqual(self.values(self.evaluate('[*print-length* *print-level*]')), ['[2 2]'])

    def test_value_capture_cap_and_infinite_sequence(self):
        e = self.evaluate('(apply str (repeat 500000 "x"))')
        self.assertEqual(e["state"], "completed", e)
        self.assertFalse(e["representation_complete"])
        self.assertLess(e["captured_bytes"], 300000)
        e = self.evaluate('(range)')
        self.assertEqual(e["state"], "completed", e)
        self.assertIn('...', self.values(e)[0])

    def test_session_close_is_not_cancellation(self):
        e = self.m.tool("evaluate", session_id=self.sid, code='(Thread/sleep 500) :ok', wait_ms=0)
        self.assertIn("error", self.m.tool("close_session", session_id=self.sid))
        closed = self.m.tool("close_session", session_id=self.sid, abandon_running=True)
        self.assertFalse(closed["execution_cancelled"])
        status = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertEqual(status["state"], "unknown")

    def test_stdin_is_eof_and_quit_is_user_data(self):
        e = self.evaluate('(read-line) :repl/quit (+ 2 2)')
        self.assertEqual(e["state"], "completed", e)
        self.assertEqual(self.values(e), ['nil', ':repl/quit', '4'])

    def test_server_cleanup_removes_owned_artifacts(self):
        e = self.evaluate('(apply str (repeat 5000 "x"))')
        path = Path(e["local_path"])
        self.m.close()
        self.assertFalse(path.exists())
        self.assertFalse(path.parent.exists())
        self.m = MCP()

    def test_disconnect_after_side_effect_never_retries(self):
        proxy = DropProxy(self.jvm.port)
        self.addCleanup(proxy.close)
        session = self.m.tool("open_session", port=proxy.port)
        self.assertIn("session_id", session, session)
        self.evaluate('(def side-effect-counter (atom 0))')
        proxy.drop.set()
        e = self.m.tool("evaluate", session_id=session["session_id"],
                        code='(swap! user/side-effect-counter inc)', wait_ms=2000)
        self.assertEqual(e["state"], "unknown", e)
        self.assertEqual(self.values(self.evaluate('@side-effect-counter')), ['1'])
        self.assertEqual(proxy.connections, 1)
        again = self.m.tool("evaluate", session_id=session["session_id"], code='42')
        self.assertIn("lost", again["error"])

    def test_human_connection_remains_ordinary(self):
        self.evaluate('(set! *print-length* 1) (ns scratch.robot)')
        with socket.create_connection(("127.0.0.1", self.jvm.port), timeout=3) as s:
            s.sendall(b'(prn [(str *ns*) *1 *print-length*])\n:repl/quit\n')
            chunks = []
            while data := s.recv(4096):
                chunks.append(data)
        self.assertIn('["user" nil nil]', b''.join(chunks).decode())

    def test_output_flood_is_capped_but_session_survives(self):
        e = self.evaluate('(let [chunk (apply str (repeat 8192 "x"))] (dotimes [_ 1000] (print chunk))) :finished')
        if e["state"] == "running":
            e = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=10000)
        self.assertEqual(e["state"], "completed", e)
        self.assertFalse(e["capture_complete"])
        self.assertLessEqual(Path(e["local_path"]).stat().st_size, 4 * 1024 * 1024)
        self.assertLess(len(json.dumps(e)), 12000)
        self.assertEqual(self.values(self.evaluate('(+ 5 6)')), ['11'])

    def test_cancel_wait_does_not_cancel_execution(self):
        request_id = self.m.send("tools/call", {"name": "evaluate", "arguments": {
            "session_id": self.sid, "code": '(Thread/sleep 400) :done', "wait_ms": 10000}})
        time.sleep(0.1)
        self.m.notify("notifications/cancelled", {"requestId": request_id})
        found = self.m.tool("list_evaluations")["evaluations"]
        self.assertEqual(len(found), 1)
        e = self.m.tool("evaluation_status", evaluation_id=found[0]["evaluation_id"], wait_ms=2000)
        self.assertEqual(e["state"], "completed")
        self.assertNotIn(request_id, self.m.replies)

    def test_retention_evicts_files_and_ids(self):
        first = self.evaluate('(apply str (repeat 5000 "x"))')
        small = self.evaluate('0')
        for i in range(64):
            self.assertEqual(self.evaluate(str(i))["state"], "completed")
        self.assertFalse(Path(first["local_path"]).exists())
        self.assertIn("evicted", self.m.tool("read_output", evaluation_id=first["evaluation_id"])["error"])
        self.assertIn("evicted", self.m.tool("read_output", evaluation_id=small["evaluation_id"])["error"])
        self.assertEqual(len(self.m.tool("list_evaluations")["evaluations"]), 64)

    def test_late_output_keeps_original_evaluation_identity(self):
        first = self.evaluate('(future (Thread/sleep 200) (println "late")) :submitted')
        second = self.evaluate('(Thread/sleep 300) :other')
        self.assertIn("late", ''.join(x["val"] for x in self.events(first) if x["tag"] == "out"))
        self.assertNotIn("late", ''.join(x["val"] for x in self.events(second) if x["tag"] == "out"))

    def test_protocol_validation(self):
        listed = self.m.call("tools/list", {})["result"]["tools"]
        self.assertIn("evaluate", [t["name"] for t in listed])
        self.assertIn("error", self.m.tool("evaluate", session_id=self.sid, code='1', wait_ms=-1))
        self.assertIn("error", self.m.tool("close_session", session_id=self.sid, abandon_running="false"))
        self.assertEqual(self.m.call("unknown", {})["error"]["code"], -32601)
        self.assertIn("error", self.m.call("initialize", {}))

    def test_standard_repl_bindings_and_test_output(self):
        e = self.evaluate('(set! *warn-on-reflection* true) [*repl* *warn-on-reflection*]')
        self.assertEqual(self.values(e)[-1], '[true true]')
        e = self.evaluate("(clojure.test/deftest passing (clojure.test/is (= 1 1))) (clojure.test/run-tests 'user)")
        self.assertEqual(e["state"], "completed")
        output = ''.join(x["val"] for x in self.events(e) if x["tag"] == "out")
        self.assertIn("Testing user", output)

    def test_unflushed_print_is_visible_before_completion(self):
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(print "before") (Thread/sleep 500) :done', wait_ms=100)
        self.assertEqual(e["state"], "running", e)
        self.assertEqual(''.join(x["val"] for x in self.events(e) if x["tag"] == "out"), "before")
        done = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=2000)
        self.assertEqual(done["state"], "completed")

    def test_unicode_survives_stream_chunks_and_output_pages(self):
        e = self.evaluate('(print (str "x" (apply str (repeat 5000 "😀"))))')
        self.assertEqual(e["state"], "completed", e)
        expected = "x" + "😀" * 5000
        actual = ''.join(x["val"] for x in self.events(e) if x["tag"] == "out")
        self.assertEqual(actual, expected)
        raw = Path(e["local_path"]).read_text()
        emoji_index = raw.index("😀")
        part = self.m.tool("read_output", evaluation_id=e["evaluation_id"],
                           offset=emoji_index, length=1)
        self.assertEqual(part["text"], "😀")
        self.assertEqual(part["next_offset"], emoji_index + 2)
        invalid = self.m.tool("read_output", evaluation_id=e["evaluation_id"],
                              offset=emoji_index + 1, length=1)
        self.assertIn("error", invalid)

    def test_shutdown_with_running_evaluation(self):
        e = self.m.tool("evaluate", session_id=self.sid, code='(Thread/sleep 3000) :done', wait_ms=1200)
        path = Path(e["local_path"])
        start = time.monotonic()
        self.m.close()
        self.assertLess(time.monotonic() - start, 2)
        self.assertFalse(path.exists())
        self.m = MCP()

    def test_failed_connection_does_not_leave_session(self):
        with socket.socket() as held:
            held.bind(("127.0.0.1", 0))
            result = self.m.tool("open_session", port=held.getsockname()[1])
        self.assertIn("error", result)
        self.assertEqual(len(self.m.tool("list_sessions")["sessions"]), 1)

    def test_print_failure_is_distinct_from_execution_failure(self):
        e = self.evaluate('(defmethod print-method java.util.concurrent.atomic.AtomicInteger [v w] (throw (ex-info "printer" {}))) (java.util.concurrent.atomic.AtomicInteger. 3)')
        self.assertEqual(e["state"], "failed")
        self.assertEqual(self.events(e)[-1]["phase"], "print-eval-result")
        # The value was evaluated and put into history before its printer failed.
        self.assertEqual(self.values(self.evaluate('(.get ^java.util.concurrent.atomic.AtomicInteger *1)')), ['3'])

    def test_default_wait_returns_slow_result_and_file(self):
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(do (Thread/sleep 1150) 3)')
        self.assertEqual(e["state"], "completed", e)
        self.assertEqual(e["last_result"]["val"], "3")
        self.assertEqual(e["last_result"]["val"], "3")
        self.assertEqual(e["storage"], "file")
        self.assertEqual(self.values(e), ['3'])

    def test_noisy_preview_merges_fragments_and_keeps_final_result(self):
        e = self.evaluate('(dotimes [i 40] (println "tick" i)) 3')
        self.assertEqual(e["state"], "completed", e)
        self.assertEqual(len(e["preview"]), 2)
        self.assertEqual(e["preview"][0]["val"], ''.join(f"tick {i}\n" for i in range(40)))
        self.assertEqual(e["last_result"]["val"], "3")
        self.assertEqual(e["last_result"]["val"], "3")
        self.assertEqual(e["successful_results"], 2)

    def test_failed_batch_exposes_prior_results(self):
        reply = self.m.call("tools/call", {"name": "evaluate", "arguments": {
            "session_id": self.sid, "code": '10 20 (/ 1 0) 30'}})["result"]
        self.assertTrue(reply["isError"])
        e = reply["structuredContent"]
        self.assertEqual(e["state"], "failed")
        self.assertEqual(e["successful_results"], 2)
        self.assertEqual(e["last_result"]["val"], "20")
        self.assertTrue(e["failure"]["exception"])
        self.assertEqual(e["failure"]["phase"], "execution")

    def test_rolling_preview_and_late_output_preserve_last_result(self):
        e = self.evaluate(' '.join(str(i) for i in range(30)))
        self.assertEqual(len(e["preview"]), 11)
        self.assertTrue(e["preview_truncated"])
        self.assertEqual(e["last_result"]["val"], "29")
        self.assertEqual(len(self.values(e)), 30)
        e = self.evaluate('(future (Thread/sleep 150) (dotimes [_ 30] (print "late"))) 42')
        time.sleep(.3)
        later = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertEqual(later["last_result"]["val"], "42")
        self.assertIn("late", later["preview"][-1]["val"])

    def test_structured_exception_keeps_data_and_root_before_trace(self):
        e = self.evaluate('(throw (ex-info "outer" {:request-id 42} (ex-info "root" {:reason :bad-input nil :nil-key})))')
        self.assertEqual(e["state"], "failed")
        error = e["failure"]["error"]
        # CompilerException wrappers may appear above the explicitly thrown cause.
        self.assertEqual(error["root_cause"]["message"], "root")
        self.assertEqual(error["root_cause"]["data"][":reason"], ":bad-input")
        self.assertEqual(error["root_cause"]["data"]["nil"], ":nil-key")
        self.assertNotIn("val", e["failure"])
        self.assertLessEqual(len(error["trace"]), 8)
        self.assertFalse(any(f["class"].startswith("repl_eval.session_") for f in error["trace"]))
        raw = Path(e["local_path"]).read_text()
        self.assertIn("request-id", raw)
        self.assertIn("repl_eval.session_", raw)
        self.assertEqual(self.values(self.evaluate('(some? *e)')), ['true'])

    def test_error_data_bounded_independently_of_trace(self):
        e = self.evaluate('(throw (ex-info "big-data" {:items (vec (range 1000))}))')
        error = e["failure"]["error"]["root_cause"]
        self.assertTrue(error["data_truncated"])
        self.assertEqual(len(error["data"][":items"]), 20)
        self.assertLess(len(json.dumps(e)), 20000)

    def test_print_options_and_preview_limit_are_independent(self):
        e = self.m.tool("evaluate", session_id=self.sid, code='(vec (range 20))',
                        print_length=3, print_level=2, preview_chars=200)
        self.assertEqual(e["last_result"]["val"], '[0 1 2 ...]')
        self.assertEqual(e["printing"], {"print_length": 3, "print_level": 2})
        self.assertNotIn("print_length", e["last_result"])
        self.assertEqual(self.values(self.evaluate('[*print-length* *print-level*]')), ['[nil nil]'])
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(apply str (repeat 1500 "x"))', preview_chars=2000)
        self.assertEqual(len(e["last_result"]["val"]), 1502)
        self.assertFalse(e["preview_truncated"])
        self.assertEqual(e["preview"], [])
        for k, v in [('print_length', -1), ('print_level', 101), ('preview_chars', 16001)]:
            self.assertIn("error", self.m.tool("evaluate", session_id=self.sid, code='1', **{k:v}))

    def test_late_output_session_cursor_and_no_rerun(self):
        e = self.evaluate('(future (Thread/sleep 200) (println "after-return")) :submitted')
        time.sleep(.35)
        output = self.m.tool("read_session_output", session_id=self.sid)
        self.assertEqual(''.join(x["val"] for x in output["events"]), "after-return\n")
        self.assertTrue(all(x["evaluation_id"] == e["evaluation_id"] for x in output["events"]))
        self.assertFalse(output["gap"])
        self.assertEqual(self.m.tool("read_session_output", session_id=self.sid,
                                    after=output["next_cursor"])["events"], [])
        later = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertGreater(later["late_output_events"], 0)
        self.assertEqual(later["last_result"]["val"], ":submitted")
        self.assertEqual(self.m.tool("list_sessions")["sessions"][0]["unattributed_events"], 0)

    def test_session_output_reports_eviction_gap(self):
        self.evaluate('(dotimes [_ 200] (print "x"))')
        out = self.m.tool("read_session_output", session_id=self.sid, limit=64)
        self.assertTrue(out["gap"])
        self.assertEqual(len(out["events"]), 64)
        self.assertEqual(out["next_cursor"], out["latest_cursor"])

    def test_raw_thread_output_is_not_hijacked(self):
        import select
        e = self.evaluate('(let [t (Thread. (fn [] (println "raw-thread-console-only") (flush)))] (.start t) (.join t))')
        ready, _, _ = select.select([self.jvm.p.stdout], [], [], 3)
        self.assertTrue(ready)
        self.assertEqual(self.jvm.p.stdout.readline().strip(), "raw-thread-console-only")
        self.assertEqual(self.m.tool("read_session_output", session_id=self.sid)["events"], [])

    def test_interrupt_sleep_and_reuse_session(self):
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(Thread/sleep 30000) :must-not-run', wait_ms=100)
        interrupted = self.m.tool("interrupt_evaluation", evaluation_id=e["evaluation_id"])
        self.assertTrue(interrupted["interrupt_requested"], interrupted)
        done = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=3000)
        self.assertEqual(done["state"], "failed", done)
        self.assertIn("InterruptedException", done["failure"]["error"]["root_cause"]["class"])
        self.assertEqual(self.values(self.evaluate('(+ 1 2)')), ['3'])
        self.assertFalse(self.m.tool("interrupt_evaluation", evaluation_id=e["evaluation_id"])["interrupt_requested"])
        self.assertEqual(len(self.m.tool("list_sessions")["sessions"]), 1)

    def test_interrupt_ignored_does_not_claim_termination(self):
        e = self.m.tool("evaluate", session_id=self.sid,
            code='(let [end (+ (System/nanoTime) 2500000000)] (loop [] (when (< (System/nanoTime) end) (Thread/interrupted) (recur))) :finished)',
            wait_ms=100)
        interrupted = self.m.tool("interrupt_evaluation", evaluation_id=e["evaluation_id"])
        self.assertTrue(interrupted["interrupt_requested"], interrupted)
        self.assertEqual(interrupted["state"], "running")
        self.assertIn("busy", self.evaluate('1')["error"])
        done = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=4000)
        self.assertEqual(done["state"], "completed", done)
        self.assertEqual(self.values(self.evaluate('2')), ['2'])

    def test_discovery_explains_capabilities(self):
        resources = self.m.call("resources/list", {})["result"]["resources"]
        self.assertEqual(resources[0]["uri"], "repl-mcp://guide")
        guide = self.m.call("resources/read", {"uri":"repl-mcp://guide"})["result"]["contents"][0]["text"]
        self.assertIn("interrupt_evaluation", guide)
        self.assertIn("read_session_output", guide)
        self.assertIn("error", self.m.call("resources/read", {"uri":"file:///etc/passwd"}))
        tools = self.m.call("tools/list", {})["result"]["tools"]
        evaluation = next(t for t in tools if t["name"] == "evaluate")
        self.assertIn("independent", evaluation["inputSchema"]["properties"]["preview_chars"]["description"])

    def test_stale_interrupt_does_not_hit_new_evaluation(self):
        old = self.evaluate('1')
        new = self.m.tool("evaluate", session_id=self.sid, code='(Thread/sleep 300) 2', wait_ms=0)
        stale = self.m.tool("interrupt_evaluation", evaluation_id=old["evaluation_id"])
        self.assertFalse(stale["interrupt_requested"])
        done = self.m.tool("evaluation_status", evaluation_id=new["evaluation_id"], wait_ms=2000)
        self.assertEqual(done["state"], "completed")
        self.assertEqual(done["last_result"]["val"], "2")

    def test_orphaned_output_is_available_after_evaluation_eviction(self):
        self.evaluate('(def output-gate (promise))')
        original = self.evaluate('(future @output-gate (print "orphan-output")) :launched')
        for i in range(65):
            self.evaluate(str(i))
        self.evaluate('(deliver output-gate true)')
        deadline = time.monotonic() + 3
        while True:
            out = self.m.tool("read_session_output", session_id=self.sid)
            if out["events"] or time.monotonic() >= deadline:
                break
            time.sleep(.02)
        self.assertEqual(''.join(e["val"] for e in out["events"]), "orphan-output")
        self.assertEqual(out["events"][0]["evaluation_id"], original["evaluation_id"])
        self.assertGreater(self.m.tool("list_sessions")["sessions"][0]["unattributed_events"], 0)
        self.evaluate("(ns-unmap 'user 'output-gate)")

    def test_small_fast_output_stays_in_memory(self):
        large = self.evaluate('(apply str (repeat 5000 "x"))')
        directory = Path(large["local_path"]).parent
        e = self.evaluate('(+ 1 1)')
        self.assertEqual(e["storage"], "memory", e)
        self.assertNotIn("local_path", e)
        self.assertNotIn("artifact_id", e)
        self.assertFalse((directory / (e["evaluation_id"] + ".jsonl")).exists())
        self.assertEqual(self.values(e), ['2'])
        # Waiting to inspect a completed fast result must not make it slow.
        time.sleep(1.1)
        later = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertEqual(later["storage"], "memory", later)
        self.assertEqual(later["duration_ms"], e["duration_ms"])

    def test_slow_small_output_spills_while_running(self):
        e = self.m.tool("evaluate", session_id=self.sid,
                        code='(print "before") (Thread/sleep 1800) 42', wait_ms=0)
        self.assertNotIn("local_path", e)
        # Do not poll during this interval: the timer must spill on its own.
        time.sleep(1.25)
        running = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertEqual(running["state"], "running", running)
        self.assertEqual(running["storage"], "file")
        self.assertIn("duration", running["stored_because"])
        path = Path(running["local_path"])
        self.assertIn("before", path.read_text())
        done = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"], wait_ms=2000)
        self.assertEqual(done["local_path"], str(path))
        self.assertEqual(self.values(done), ['nil', 'nil', '42'])

    def test_size_spill_preserves_earlier_events_exactly_once(self):
        e = self.evaluate('(print "prefix") (print (apply str (repeat 5000 "z"))) :end')
        self.assertEqual(e["storage"], "file", e)
        self.assertIn("output_size", e["stored_because"])
        self.assertEqual(''.join(x["val"] for x in self.events(e) if x["tag"] == "out"),
                         "prefix" + "z" * 5000)
        self.assertEqual(self.values(e), ['nil', 'nil', ':end'])

    def test_late_large_output_can_promote_a_fast_result(self):
        e = self.evaluate('(future (Thread/sleep 200) (print (apply str (repeat 5000 "q")))) :submitted')
        self.assertEqual(e["storage"], "memory", e)
        time.sleep(.4)
        later = self.m.tool("evaluation_status", evaluation_id=e["evaluation_id"])
        self.assertEqual(later["storage"], "file")
        self.assertEqual(later["stored_because"], ['output_size'])
        self.assertEqual(''.join(x["val"] for x in self.events(later) if x["tag"] == "out"), 'q' * 5000)


if __name__ == "__main__":
    unittest.main(verbosity=2)
