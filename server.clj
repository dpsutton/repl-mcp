#!/usr/bin/env bb
(ns repl-eval.server
  (:require [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket InetSocketAddress]
           [java.io BufferedReader InputStreamReader OutputStreamWriter]
           [java.nio.file Files]
           [java.nio.file.attribute PosixFilePermissions]))

(def protocol-version "2025-06-18")
(def server-instructions
  "Connect to an existing ordinary Clojure socket REPL with open_session(host, port), then reuse session_id. evaluate waits for completion unless wait_ms is explicitly supplied. Read last_result and failure; preview contains other recent events without duplicating those results. Values are printed Clojure, not JSON objects. Slow or large outputs and exceptions also get local_path; files are on the MCP host and are removed on eviction or shutdown. read_output pages full captured JSONL; read_session_output retrieves recent late stdout/stderr using a cursor. print_length/print_level bound the Clojure printer; preview_chars independently bounds returned text. Global JVM streams/loggers are untouched. A busy session rejects concurrent work. Wait deadlines and MCP cancellation only stop waiting. interrupt_evaluation is cooperative and does not stop child tasks or guarantee termination. Never automatically retry unknown evaluations. Read repl-mcp://guide for details and examples.")
(def root (.getParent (io/file *file*)))
(def sessions (atom {}))
(def evaluations (atom {}))
(def requests (atom {}))
(def initialized (atom false))
(def ready (atom false))
(def stopping (atom false))
(def wire-out *out*)
(def wire-lock (Object.))
(def catalog-lock (Object.))
(def max-sessions 16)
(def max-evaluations 64)
(def max-artifact-bytes (* 4 1024 1024))
(def spill-bytes 4000)
(def spill-ms 1000)
(def result-limit (* 256 1024))
(def max-line (* 2 1024 1024))
(def artifact-dir
  (str (Files/createTempDirectory
         "repl-eval-"
         (into-array java.nio.file.attribute.FileAttribute
                     [(PosixFilePermissions/asFileAttribute
                        (PosixFilePermissions/fromString "rwx------"))]))))

(defn uuid [prefix] (str prefix (java.util.UUID/randomUUID)))
(defn prefix [^String s n]
  (let [end (min (count s) n)
        end (if (and (< end (count s)) (pos? end)
                     (Character/isHighSurrogate (.charAt s (dec end))))
              (dec end) end)]
    (subs s 0 end)))
(defn fail [message] (throw (ex-info message {:tool-error true})))
(defn bounded-int [x default lo hi field]
  (let [x (if (nil? x) default x)]
    (when-not (and (integer? x) (<= lo x hi))
      (fail (str field " must be an integer in [" lo ", " hi "]")))
    x))
(defn required-string [args k]
  (let [v (get args k)]
    (when-not (and (string? v) (not (str/blank? v)))
      (fail (str (name k) " must be a nonempty string")))
    v))
(defn send! [message]
  (binding [*out* wire-out]
    (locking wire-lock (println (json/generate-string message)) (flush))))

(defn line! [^BufferedReader reader limit]
  ;; BufferedReader.readLine is unbounded. Reject oversized protocol frames.
  ;; Read chunks rather than crossing the interpreter/Java boundary per char.
  (let [sb (StringBuilder.)
        buf (char-array 8192)]
    (loop []
      (.mark reader 8192)
      (let [n (.read reader buf 0 8192)]
        (if (= -1 n)
          (when (pos? (.length sb)) (str sb))
          (let [chunk (String. buf 0 n)
                newline (.indexOf chunk "\n")
                take-n (if (neg? newline) n newline)]
            (when (> (+ (.length sb) take-n) limit)
              (throw (ex-info "Protocol frame exceeds limit" {})))
            (.append sb (.substring chunk 0 take-n))
            (if (neg? newline)
              (recur)
              (do (.reset reader) (.skip reader (inc newline)) (str sb)))))))))

(defn elapsed-ms [s]
  (or (:duration_ms s) (/ (- (System/nanoTime) (:started-nanos s)) 1e6)))

(defn maybe-spill! [e]
  (locking e
    (let [s @e
          reasons (cond-> []
                    (or (:failure s) (> (:captured_bytes s) spill-bytes) (:preview_truncated s))
                    (conj (if (:failure s) "exception" "output_size"))
                    (>= (elapsed-ms s) spill-ms) (conj "duration"))]
      (when (and (not (:evicted s)) (seq reasons))
        (try
          (when-not (:path s)
            (let [path (str (io/file artifact-dir (str (:evaluation_id s) ".jsonl")))]
              (spit path (:buffer s) :encoding "UTF-8")
              (swap! e assoc :path path :buffer nil)))
          (swap! e assoc :stored_because reasons :storage_error nil)
          (catch Exception ex
            (swap! e assoc :storage_error (ex-message ex))))))))

(defn compact-event [s event]
  (cond-> (dissoc event :print_length :print_level :event_index)
    (= (:ns event) (:namespace s)) (dissoc :ns)
    (:capture_complete event) (dissoc :capture_complete)
    (:error event) (dissoc :val)))

(defn eval-view [e]
  (let [s @e
        pinned (set (keep :event_index [(:last_result s) (:failure s)]))]
    (cond-> (assoc (select-keys s [:evaluation_id :session_id :state :namespace :error
                                  :event_count :preview_truncated :capture_complete
                                  :successful_results :printing :preview_chars
                                  :late_output_events :captured_bytes :stored_because])
                   :preview (mapv #(compact-event s %) (remove #(pinned (:event_index %)) (:preview s)))
                   :storage (if (:path s) "file" "memory") :duration_ms (elapsed-ms s))
      (:last_result s) (assoc :last_result (compact-event s (:last_result s)))
      (:failure s) (assoc :failure (compact-event s (:failure s)))
      (:storage_error s) (assoc :storage_error (:storage_error s))
      (:path s) (assoc :local_path (:path s)))))

(defn session-view [s]
  (select-keys @s [:session_id :name :host :port :state :active_evaluation :last_evaluation
                  :clojure_version :namespace :error :unattributed_events :output_sequence]))

(defn get-session [id]
  (or (get @sessions id) (fail "Unknown session_id; open a session first")))
(defn get-evaluation [id]
  (or (get @evaluations id) (fail "Unknown or evicted evaluation_id")))

(defn finish! [e state extra]
  (locking e
    (when (= "running" (:state @e))
      (swap! e merge {:state state :duration_ms (elapsed-ms @e)} extra)
      (maybe-spill! e)
      (deliver (:done @e) true))))

(defn lose! [s message]
  (locking s
    (when-not (= "closed" (:state @s))
      (swap! s assoc :state "lost" :error message))
    (when-let [e (get @evaluations (:active_evaluation @s))]
      (finish! e "unknown" {:error "Connection lost; execution may have occurred or may still be running. Never retried."}))
    (swap! s assoc :active_evaluation nil)
    (try (.close ^Socket (:socket @s)) (catch Exception _))))

(defn append-event! [e event]
  (locking e
   (when-not (:evicted @e)
    (let [event (dissoc event :id)
          line (str (json/generate-string event) "\n")
          bytes (alength (.getBytes line "UTF-8"))
          s @e
          limit (:preview_chars s 1000)
          short (cond-> (assoc event :event_index (:event_count s))
                  (string? (:val event)) (update :val #(prefix % limit)))
          previous (peek (:preview s))
          merge? (and (contains? #{:out :err} (:tag event))
                      (= (:tag event) (:tag previous)))
          combined (if merge? (str (:val previous) (:val short)) (:val short))
          short (if merge? (assoc short :val (prefix combined limit)) short)
          candidates (conj (if merge? (pop (:preview s)) (:preview s)) short)
          preview (loop [events candidates]
                    (if (or (> (count events) 12)
                            (> (reduce + 0 (map #(count (:val % "")) events)) (max 4000 limit)))
                      (recur (subvec events 1))
                      events))]
      (when (and (:capture_complete s) (<= (+ (:captured_bytes s) bytes) max-artifact-bytes))
        (if-let [path (:path s)]
          (spit path line :append true :encoding "UTF-8")
          (swap! e update :buffer str line))
        (swap! e update :captured_bytes + bytes))
      (when (> (+ (:captured_bytes s) bytes) max-artifact-bytes)
        (swap! e assoc :capture_complete false))
      (when (false? (:capture_complete event))
        (swap! e assoc :representation_complete false))
      (swap! e update :event_count inc)
      (swap! e assoc :preview preview)
      (when (or (not= (:val event) (:val (cond-> event
                                          (string? (:val event)) (update :val #(prefix % limit)))))
                (and merge? (> (count combined) limit))
                (< (count preview) (count candidates)))
        (swap! e assoc :preview_truncated true))
      ;; Pin the result independently of output, including late background prints.
      (when (and (not= "running" (:state s)) (contains? #{:out :err} (:tag event)))
        (swap! e update :late_output_events (fnil inc 0)))
      (when (= :ret (:tag event))
        (swap! e assoc :printing (select-keys event [:print_length :print_level]))
        (if (:exception event)
          (swap! e assoc :failure short)
          (swap! e #(-> % (assoc :last_result short)
                        (update :successful_results (fnil inc 0))))))
      (maybe-spill! e)))))

(defn record-session-output! [s event]
  ;; Independent cursor stream: never drain another client's reads, never guess an owner.
  (let [sequence (inc (:output_sequence @s 0))
        value (:val event "")
        entry {:sequence sequence :tag (:tag event) :evaluation_id (:id event)
               :val (prefix value 1000) :truncated (> (count value) 1000)}]
    (swap! s assoc :output_sequence sequence
           :output (vec (take-last 64 (conj (:output @s []) entry))))))

(defn session-output [args]
  (let [s (get-session (required-string args :session_id))
        after (bounded-int (:after args) 0 0 Long/MAX_VALUE "after")
        limit (bounded-int (:limit args) 32 1 64 "limit")
        snapshot @s
        events (vec (take limit (filter #(> (:sequence %) after) (:output snapshot))))]
    {:session_id (:session_id snapshot) :events events
     :next_cursor (if (seq events) (:sequence (peek events)) after)
     :latest_cursor (:output_sequence snapshot)
     :gap (boolean (and (seq (:output snapshot))
                        (< after (dec (:sequence (first (:output snapshot)))))))}))

(defn consume! [s event]
  (when-not (and (map? event) (keyword? (:tag event)))
    (throw (ex-info "Invalid PREPL event" {})))
  (locking s
    (when (contains? #{:out :err} (:tag event)) (record-session-output! s event))
    (let [id (:id event)
          e (get @evaluations id)]
      (cond
        (= :done (:tag event))
        (do
          (when-not (and e (= id (:active_evaluation @s)))
            (throw (ex-info "Unexpected evaluation completion" {})))
          (swap! s assoc :active_evaluation nil :namespace (:ns event))
          (finish! e (if (:failed event) "failed" "completed") {:namespace (:ns event)}))

        (and e (= (:session_id @e) (:session_id @s)))
        (append-event! e event)

        ;; Background threads without conveyed bindings are not assigned to
        ;; whichever evaluation happens to be running when output arrives.
        :else (swap! s update :unattributed_events (fnil inc 0))))))

(defn read-session! [s]
  (try
    (loop []
      (if-let [line (line! (:reader @s) max-line)]
        (do (consume! s (edn/read-string line)) (recur))
        (lose! s "Socket closed")))
    (catch Exception e (lose! s (str "PREPL connection failed: " (ex-message e))))))

(defn open-session* [args control?]
  (let [port (bounded-int (:port args) nil 1 65535 "port")
        host (or (:host args) "127.0.0.1")
        name (:name args)
        _ (when-not (and (string? host) (not (str/blank? host))) (fail "host must be a string"))
        _ (when (and name (not (string? name))) (fail "name must be a string"))
        id (uuid "session-")
        ns-name (str "repl-eval.session-" (str/replace id "-" ""))
        token (uuid "REPL-EVAL-READY-")
        socket (Socket.)
        s (atom {:session_id id :name name :host host :port port :state "connecting"
                 :socket socket :control? control? :namespace "user" :active_evaluation nil :unattributed_events 0 :output_sequence 0 :output []})]
    (locking catalog-lock
      (when @stopping (fail "MCP server is stopping"))
      (if control?
        (when (some #(:control? @%) (vals @sessions)) (fail "Another interrupt control connection is active"))
        (when (>= (count (remove #(:control? @%) (vals @sessions))) max-sessions)
          (fail "Session limit reached; close a session")))
      (swap! sessions assoc id s))
    (try
      (.connect socket (InetSocketAddress. host port) 5000)
      (.setSoTimeout socket 10000)
      (.setTcpNoDelay socket true)
      (let [reader (BufferedReader. (InputStreamReader. (.getInputStream socket) "UTF-8"))
            writer (OutputStreamWriter. (.getOutputStream socket) "UTF-8")
            source (str/replace (slurp (io/file root "runtime.clj")) "REPL_EVAL_NAMESPACE" ns-name)
            code (str "(do (load-string " (pr-str source) ") "
                      "(try (" ns-name "/start " (pr-str token) " " result-limit ")"
                      " (finally (remove-ns '" ns-name "))))\n")]
        (swap! s assoc :reader reader :writer writer :runtime-ns ns-name)
        (.write writer code) (.flush writer)
        ;; Only bootstrap scans text. After this nonce line, all frames are EDN.
        (loop [remaining 65536]
          (let [line (line! reader remaining)]
            (when (nil? line) (fail "Socket closed before PREPL handshake"))
            (when-not (= token line)
              (recur (- remaining (inc (count line)))))))
        (let [hello (edn/read-string (or (line! reader max-line) "nil"))]
          (when-not (and (= :ready (:tag hello)) (= 1 (:protocol hello)))
            (fail "Invalid PREPL handshake"))
          (swap! s assoc :state "ready" :clojure_version (:clojure_version hello)))
        (.setSoTimeout socket 0)
        (swap! s assoc :reader-task (future (read-session! s)))
        (session-view s))
      (catch Exception e
        (lose! s (ex-message e))
        (swap! sessions dissoc id)
        (fail (str "Cannot open " host ":" port ": " (ex-message e)))))))

(defn open-session! [args] (open-session* args false))

(defn reserve-evaluation! [session-id]
  (locking catalog-lock
    (when @stopping (fail "MCP server is stopping"))
    (when (>= (count @evaluations) max-evaluations)
      (if-let [[id old] (first (sort-by (comp :created_at deref val)
                                       (remove #(= "running" (:state @(val %))) @evaluations)))]
        (do (locking old (swap! old assoc :evicted true)
                     (when-let [path (:path @old)] (io/delete-file path true)))
            (swap! evaluations dissoc id))
        (fail "Evaluation retention limit reached; all evaluations are active")))
    (let [id (uuid "eval-")
          e (atom {:evaluation_id id :session_id session-id :state "running"
                   :created_at (System/currentTimeMillis) :started-nanos (System/nanoTime)
                   :buffer "" :done (promise)
                   :successful_results 0 :event_count 0 :preview [] :preview_truncated false
                   :capture_complete true :representation_complete true :captured_bytes 0})]
      (swap! evaluations assoc id e)
      ;; Spill slow work even when it produces no output and nobody polls it.
      ;; Completion releases this waiter immediately for fast evaluations.
      (future
        (when (= ::slow (deref (:done @e) spill-ms ::slow))
          (maybe-spill! e)))
      e)))

(defn wait-view [e wait-ms cancelled]
  (let [end (when wait-ms (+ (System/nanoTime) (* wait-ms 1000000)))]
    (loop []
      (when (and (= "running" (:state @e)) (not @cancelled)
                 (or (nil? end) (< (System/nanoTime) end)))
        (deref (:done @e) 50 false)
        (recur))))
  (assoc (eval-view e) :representation_complete (:representation_complete @e)))

(defn evaluate! [args cancelled]
  (let [s (get-session (required-string args :session_id))
        code (required-string args :code)
        options (into {} (for [[k hi] [[:print_length 10000] [:print_level 100]]
                              :when (contains? args k)]
                          [k (bounded-int (get args k) nil 0 hi (name k))]))
        preview-chars (bounded-int (:preview_chars args) 1000 100 16000 "preview_chars")
        wait-ms (when (contains? args :wait_ms)
                  (bounded-int (:wait_ms args) nil 0 10000 "wait_ms"))]
    (when (> (count code) 131072) (fail "code exceeds 131072 characters"))
    (let [e (locking s
              (when-not (= "ready" (:state @s)) (fail "Session is lost or closed; open a new session explicitly"))
              (when (:active_evaluation @s) (fail (str "Session busy: " (:active_evaluation @s))))
              (let [e (reserve-evaluation! (:session_id @s))
                    id (:evaluation_id @e)]
                (swap! e assoc :preview_chars preview-chars)
                (swap! s assoc :active_evaluation id :last_evaluation id)
                ;; A bounded socket write happens on its own task. Closing a
                ;; blocked socket unblocks Java's writer without a retry.
                (future
                  (let [sent (promise)
                        watchdog (future
                                   (when (= ::timeout (deref sent 5000 ::timeout))
                                     (lose! s "Submission deadline exceeded; outcome unknown")))]
                    (try
                      (let [writer (:writer @s)]
                        (.write ^OutputStreamWriter writer
                                (str "(" (:runtime-ns @s) "/request " (pr-str id) " " (pr-str code) " " (pr-str options) ")\n"))
                        (.flush ^OutputStreamWriter writer))
                      (catch Exception ex (lose! s (ex-message ex)))
                      (finally (deliver sent true) (future-cancel watchdog)))))
                e))]
      (wait-view e wait-ms cancelled))))

(defn close-session! [args]
  (let [id (required-string args :session_id)
        s (get-session id)]
    (when (and (contains? args :abandon_running) (not (boolean? (:abandon_running args))))
      (fail "abandon_running must be a boolean"))
    (locking s
      (when (and (:active_evaluation @s) (not (true? (:abandon_running args))))
        (fail "Session has running work. Set abandon_running=true to disconnect; this does not cancel execution."))
      (lose! s "Session closed by caller")
      (swap! s assoc :state "closed")
      (swap! sessions dissoc id)
      {:session_id id :state "closed" :execution_cancelled false})))

(defn interrupt-evaluation! [args]
  (let [id (required-string args :evaluation_id)
        e (get-evaluation id)]
    (if (not= "running" (:state @e))
      {:evaluation_id id :interrupt_requested false :state (:state @e)}
      (let [s (get-session (:session_id @e))
            control (open-session* (select-keys @s [:host :port]) true)
            control-id (:session_id control)]
        (try
          (let [reply (evaluate! {:session_id control-id
                                 :code (str "(" (:runtime-ns @s) "/interrupt! " (pr-str id) ")")}
                                (atom false))]
            (when-not (= "completed" (:state reply))
              (fail "Interrupt outcome unknown; inspect evaluation_status before retrying"))
            (merge {:evaluation_id id :state (:state @e)
                    :note "Cooperative interrupt only; observe evaluation_status for completion. Child tasks are not interrupted."}
                   (edn/read-string (get-in reply [:last_result :val]))))
          (finally (close-session! {:session_id control-id :abandon_running true})))))))

(defn read-output! [args]
  (let [e (get-evaluation (required-string args :evaluation_id))
        offset (bounded-int (:offset args) 0 0 Integer/MAX_VALUE "offset")
        length (bounded-int (:length args) 8000 1 16000 "length")]
    ;; Lock prevents eviction/write races. Retention eviction takes this lock too.
    (locking e
      (when (:evicted @e) (fail "Evaluation output was evicted"))
      (with-open [r (if-let [path (:path @e)]
                     (io/reader path :encoding "UTF-8")
                     (java.io.BufferedReader. (java.io.StringReader. (:buffer @e))))]
        (loop [left offset]
          (when (pos? left)
            (let [n (.skip r left)]
              (when (pos? n) (recur (- left n))))))
        (.mark r 1)
        (let [c (.read r)]
          (when (and (not= -1 c) (Character/isLowSurrogate (char c)))
            (fail "offset splits a Unicode surrogate pair; use next_offset from the previous response")))
        (.reset r)
        (let [buf (char-array length)
              n (.read r buf)
              text (if (neg? n) "" (String. buf 0 n))
              text (if (and (pos? n) (Character/isHighSurrogate (aget buf (dec n))))
                     (let [c (.read r)] (if (= -1 c) text (str text (char c))))
                     text)]
          {:evaluation_id (:evaluation_id @e) :offset offset
           :next_offset (+ offset (count text)) :text text
           :state (:state @e) :capture_complete (:capture_complete @e)})))))

(defn schema [properties required]
  {:type "object" :properties properties :required required :additionalProperties false})
(def string-prop {:type "string"})
(def wait-prop {:type "integer" :minimum 0 :maximum 10000
                :description "Optional early-return deadline in milliseconds; execution continues."})
(def tools
  [{:name "open_session" :description "Open an independent persistent PREPL session on an ordinary Clojure socket REPL. No application dependency required."
    :inputSchema (schema {:host {:type "string" :default "127.0.0.1"}
                          :port {:type "integer" :minimum 1 :maximum 65535}
                          :name string-prop} ["port"])}
   {:name "list_sessions" :description "List this MCP process's sessions, including busy and lost sessions."
    :inputSchema (schema {} [])}
   {:name "list_evaluations" :description "Find retained evaluation IDs, including work whose original MCP call was cancelled or disconnected."
    :inputSchema (schema {} [])}
   {:name "evaluate" :description "Evaluate Clojure forms in order and wait for completion by default; stop at first error. Supply wait_ms only to return early. Results are returned even when also saved to disk. A wait deadline does not cancel execution. Never automatically retry unknown outcomes. stdin is EOF."
    :inputSchema (schema {:session_id string-prop :code string-prop :wait_ms wait-prop
                          :print_length {:type "integer" :minimum 0 :maximum 10000
                                         :description "Per-call collection item limit; default respects session setting capped at 1000. Does not change session defaults."}
                          :print_level {:type "integer" :minimum 0 :maximum 100
                                        :description "Per-call nesting depth; default respects session setting capped at 30."}
                          :preview_chars {:type "integer" :minimum 100 :maximum 16000 :default 1000
                                          :description "Characters per response event; independent of printer limits and full capture. Increase to inspect a larger result without changing printer realization."}} ["session_id" "code"])}
   {:name "evaluation_status" :description "Observe or wait for an existing evaluation without submitting it again."
    :inputSchema (schema {:evaluation_id string-prop :wait_ms (assoc wait-prop :default 0)} ["evaluation_id"])}
   {:name "interrupt_evaluation" :description "Request a cooperative Java thread interrupt for this exact evaluation. Does not guarantee termination or interrupt child tasks. Uses a temporary control connection to the same socket server. Observe evaluation_status afterward."
    :inputSchema (schema {:evaluation_id string-prop} ["evaluation_id"])}
   {:name "read_session_output" :description "Read bounded recent stdout/stderr from this session, including late background output. Pass next_cursor as after for subsequent reads. gap means older output was evicted. Only output routed through session writers can be captured; JVM-global streams are untouched."
    :inputSchema (schema {:session_id string-prop
                          :after {:type "integer" :minimum 0 :default 0}
                          :limit {:type "integer" :minimum 1 :maximum 64 :default 32}} ["session_id"])}
   {:name "read_output" :description "Read a slice of captured JSONL events from memory or a local file. Offsets/lengths are UTF-16 character units. Captures are bounded and evicted after 64 retained evaluations or server exit."
    :inputSchema (schema {:evaluation_id string-prop
                          :offset {:type "integer" :minimum 0}
                          :length {:type "integer" :minimum 1 :maximum 16000}}
                         ["evaluation_id"])}
   {:name "close_session" :description "Close a socket session. Explicit abandonment is required for active work; disconnection is not cancellation."
    :inputSchema (schema {:session_id string-prop :abandon_running {:type "boolean" :default false}} ["session_id"])}])

(defn call-tool [name args cancelled]
  (let [tool (first (filter #(= name (:name %)) tools))]
    (when-not tool (fail (str "Unknown tool: " name)))
    (when-not (map? args) (fail "arguments must be an object"))
    (when (seq (remove (set (keys (get-in tool [:inputSchema :properties]))) (keys args)))
      (fail "Unknown tool argument"))
    (case name
      "open_session" (open-session! args)
      "list_sessions" {:sessions (mapv session-view (remove #(:control? @%) (vals @sessions)))}
      "list_evaluations" {:evaluations (mapv #(select-keys @% [:evaluation_id :session_id :state :created_at])
                                             (sort-by #(-> % deref :created_at) (vals @evaluations)))}
      "evaluate" (evaluate! args cancelled)
      "evaluation_status" (wait-view (get-evaluation (required-string args :evaluation_id))
                                     (bounded-int (:wait_ms args) 0 0 10000 "wait_ms") cancelled)
      "read_output" (read-output! args)
      "read_session_output" (session-output args)
      "interrupt_evaluation" (interrupt-evaluation! args)
      "close_session" (close-session! args))))

(defn result! [id result] (send! {:jsonrpc "2.0" :id id :result result}))
(defn error! [id code message] (send! {:jsonrpc "2.0" :id id :error {:code code :message message}}))
(defn tool-result [data error?]
  {:content [{:type "text" :text (json/generate-string data)}]
   :structuredContent data :isError error?})

(defn dispatch! [message]
  (let [{:keys [id method params]} message]
    (cond
      (or (not (map? message)) (not= "2.0" (:jsonrpc message)) (not (string? method)))
      (error! id -32600 "Invalid JSON-RPC request")

      (not (contains? message :id))
      (case method
        "notifications/initialized" (when @initialized (reset! ready true))
        "notifications/cancelled" (when-let [cancelled (get @requests (:requestId params))]
                                    (reset! cancelled true))
        nil)

      (= method "initialize")
      (if (compare-and-set! initialized false true)
        (result! id {:protocolVersion protocol-version :capabilities {:tools {} :resources {}}
                     :serverInfo {:name "repl-mcp" :version "0.2.0"}
                     :instructions server-instructions})
        (error! id -32600 "Already initialized"))

      (= method "ping") (result! id {})
      (not @ready) (error! id -32600 "Initialize the MCP connection first")
      (= method "resources/list")
      (result! id {:resources [{:uri "repl-mcp://guide" :name "repl-mcp guide"
                               :description "Capabilities, examples, response fields, capture limits, background output and cooperative interruption."
                               :mimeType "text/markdown"}]})
      (= method "resources/read")
      (if (= "repl-mcp://guide" (:uri params))
        (result! id {:contents [{:uri "repl-mcp://guide" :mimeType "text/markdown"
                                :text (slurp (io/file root "docs" "guide.md"))}]})
        (error! id -32602 "Unknown resource URI"))
      (= method "tools/list") (result! id {:tools tools})
      (= method "tools/call")
      (let [cancelled (atom false)]
        (cond
          (contains? @requests id) (error! id -32600 "Duplicate active request id")
          (>= (count @requests) 32) (error! id -32000 "Too many active requests")
          :else
          (do
            (swap! requests assoc id cancelled)
            (future
              (try
                (let [data (call-tool (:name params) (or (:arguments params) {}) cancelled)]
                  (when-not @cancelled
                    (result! id (tool-result data (contains? #{"failed" "unknown"} (:state data))))))
                (catch Exception e
                  (when-not @cancelled
                    (result! id (tool-result {:error (ex-message e)} true))))
                (finally (swap! requests dissoc id)))))))
      :else (error! id -32601 "Method not found"))))

(defn cleanup! []
  (when (locking catalog-lock (compare-and-set! stopping false true))
    (doseq [[_ s] @sessions] (lose! s "MCP process stopping"))
    (doseq [[_ e] @evaluations]
      (locking e (swap! e assoc :evicted true)
               (when-let [path (:path @e)] (io/delete-file path true))))
    (try (io/delete-file artifact-dir true) (catch Exception _))))

(.addShutdownHook (Runtime/getRuntime) (Thread. cleanup!))
(try
  (let [reader (BufferedReader. (InputStreamReader. System/in "UTF-8"))]
    (loop []
      (when-let [line (line! reader max-line)]
        (try (dispatch! (json/parse-string line true))
             (catch Exception _ (error! nil -32700 "Invalid JSON")))
        (recur))))
  (finally (cleanup!) (shutdown-agents)))
