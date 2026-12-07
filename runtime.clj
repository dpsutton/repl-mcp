;; Loaded into a unique namespace on the target JVM. No external dependencies.
(ns REPL_EVAL_NAMESPACE
  (:require [clojure.core.server :as server]
            [clojure.test :as test]))

(def ^:dynamic *request* nil)
(def ^:dynamic *emit* nil)
(def ^:dynamic *result-limit* 262144)
(def active-request (atom nil))
(def ^:dynamic *length-cap* 1000)
(def ^:dynamic *level-cap* 30)
(defrecord Completion [id history failed])

(defn slice-end [^String s start length]
  (let [end (min (count s) (+ start length))]
    (if (and (< end (count s)) (> end start)
             (Character/isHighSurrogate (.charAt s (dec end))))
      (dec end)
      end)))

(defn stream-writer [emit id tag]
  ;; PREPL's PrintWriter-on buffers until flush, potentially without a bound.
  ;; This writer emits as writes arrive and captures identity in the closure,
  ;; not from whichever thread eventually flushes a shared buffer.
  (let [sb (StringBuilder.)
        drain! (fn []
                 (let [s (str sb)
                       n (count s)
                       end (if (and (pos? n) (Character/isHighSurrogate (.charAt s (dec n))))
                             (dec n) n)]
                   (when (pos? end)
                     (emit {:tag tag :id id :val (subs s 0 end)})
                     (.delete sb 0 end))))
        write! (fn [^String s]
                 (locking sb
                   (loop [offset 0]
                     (when (< offset (count s))
                       (let [end (min (count s) (+ offset (- 8192 (.length sb))))]
                         (.append sb (.substring s offset end))
                         (drain!)
                         (recur end))))))
        writer (proxy [java.io.Writer] []
                 (write
                   ([x] (write! (cond (string? x) x (number? x) (str (char x))
                                      :else (String. ^chars x))))
                   ([x off len] (write! (if (string? x)
                                         (.substring ^String x off (+ off len))
                                         (String. ^chars x off len)))))
                 (flush [] (locking sb (drain!)))
                 (close [] (locking sb (drain!))))]
    (java.io.PrintWriter. writer true)))

(defn render [value]
  (let [sb (StringBuilder.)
        limited (atom false)
        append! (fn [^String s]
                  (let [remaining (- *result-limit* (.length sb))]
                    (.append sb (.substring s 0 (slice-end s 0 remaining)))
                    (when (> (.length s) remaining)
                      (throw (ex-info "Result capture limit" {::limit true})))))
        writer (proxy [java.io.Writer] []
                 (write
                   ([x] (append! (cond (string? x) x
                                       (number? x) (str (char x))
                                       :else (String. ^chars x))))
                   ([x off len]
                    (append! (if (string? x)
                               (.substring ^String x off (+ off len))
                               (String. ^chars x off len)))))
                 (flush []) (close []))]
    (try
      ;; Depth/sequence limits also bound ordinary nested/infinite collections.
      ;; Custom printers or lazy computations can still block: not a time limit.
      (binding [*out* writer
                *print-length* (min *length-cap* (or *print-length* *length-cap*))
                *print-level* (min *level-cap* (or *print-level* *level-cap*))]
        (pr value))
      (catch clojure.lang.ExceptionInfo e
        (if (::limit (ex-data e)) (reset! limited true) (throw e))))
    {:val (str sb) :capture_complete (not @limited)
     :print_length (min *length-cap* (or *print-length* *length-cap*))
     :print_level (min *level-cap* (or *print-level* *level-cap*))}))

(defn short-text [s n]
  (when s (subs s 0 (slice-end s 0 n))))

(defn diagnostic-data [value]
  ;; Avoid arbitrary application printers and bound both breadth and total work.
  (let [budget (atom 100) truncated (atom false)]
    (letfn [(cut [] (reset! truncated true) "<truncated>")
            (visit [v depth]
              (cond
                (or (neg? (swap! budget dec)) (> depth 4)) (cut)
                (nil? v) nil
                (boolean? v) v
                (integer? v) v
                (and (float? v) (Double/isFinite (double v))) v
                (string? v) (do (when (> (count v) 256) (reset! truncated true))
                               (short-text v 256))
                (or (keyword? v) (symbol? v) (number? v)) (short-text (str v) 256)
                (map? v) (do (when (> (count v) 20) (reset! truncated true))
                            ;; EDN keys are retained as strings to distinguish :k from "k".
                            (into {} (map (fn [[k x]]
                                            [(if (or (nil? k) (boolean? k) (number? k) (keyword? k) (symbol? k) (string? k))
                                               (short-text (pr-str k) 256)
                                               (str "<" (.getName (class k)) ">"))
                                             (visit x (inc depth))])) (take 20 v)))
                (vector? v) (do (when (> (count v) 20) (reset! truncated true))
                               (mapv #(visit % (inc depth)) (take 20 v)))
                :else (do (reset! truncated true) (str "<" (.getName (class v)) ">"))))]
      {:data (visit value 0) :data_truncated @truncated})))

(defn exception-summary [^Throwable e]
  (let [chain (loop [x e seen #{} xs []]
                (if (or (nil? x) (seen x) (= 32 (count xs))) xs
                  (recur (.getCause ^Throwable x) (conj seen x) (conj xs x))))
        root (last chain)
        describe (fn [^Throwable x]
                   (merge {:class (.getName (class x))
                           :message (short-text (.getMessage x) 1000)}
                          (diagnostic-data (ex-data x))))
        frames (remove #(or (.startsWith (.getClassName ^StackTraceElement %) "repl_eval.session_")
                            (.startsWith (.getClassName ^StackTraceElement %) "clojure.core.server$"))
                       (.getStackTrace ^Throwable root))]
    (assoc (describe e) :root_cause (describe root)
           :trace (mapv (fn [^StackTraceElement f]
                          {:class (.getClassName f) :method (.getMethodName f)
                           :file (.getFileName f) :line (.getLineNumber f)}) (take 8 frames))
           :trace_truncated (> (count frames) 8))))

(defn interrupt! [id]
  ;; Serialize with request teardown so a stale interrupt cannot hit the next form batch.
  (locking active-request
    (if (= id (:id @active-request))
      (do (.interrupt ^Thread (:thread @active-request)) {:interrupt_requested true})
      {:interrupt_requested false})))

(defn run-request [id code]
  ;; A private reader prevents incomplete forms and read-line from consuming
  ;; transport commands. Read/eval alternate so in-ns/aliases affect later forms.
  (let [reader (clojure.lang.LineNumberingPushbackReader. (java.io.StringReader. code))
        eof (Object.)
        failed (atom false)
        out (stream-writer *emit* id :out)
        err (stream-writer *emit* id :err)]
    (binding [*request* id
              *in* (java.io.BufferedReader. (java.io.StringReader. ""))
              *out* out *err* err
              test/*test-out* out]
      (loop []
        (let [phase (atom :read-source)
              more? (try
                      (let [[form source] (read+string {:eof eof :read-cond :allow} reader)]
                        (when-not (identical? form eof)
                          (reset! phase :execution)
                          (let [t (System/nanoTime)
                                value (eval form)]
                            (set! *3 *2) (set! *2 *1) (set! *1 value)
                            (reset! phase :print-eval-result)
                            (*emit* (merge {:tag :ret :id id :ns (str *ns*)
                                            :ms (/ (- (System/nanoTime) t) 1e6)
                                            :form (subs source 0 (min 500 (count source)))}
                                           (render value))))
                          true))
                      (catch Throwable e
                        (set! *e e)
                        (reset! failed true)
                        (*emit* (merge {:tag :ret :id id :ns (str *ns*)
                                       :exception true :phase @phase :error (exception-summary e)}
                                      (try (render (Throwable->map e))
                                           (catch Throwable _
                                             {:val "Exception could not be printed"
                                              :capture_complete false}))))
                        false))]
          (when more? (recur)))))
    (->Completion id [*1 *2 *3] @failed)))

(defn request [id code options]
  (locking active-request
    (reset! active-request {:id id :thread (Thread/currentThread)}))
  (try
    (with-bindings (cond-> {}
                     (contains? options :print_length) (assoc #'*print-length* (:print_length options))
                     (contains? options :print_level) (assoc #'*print-level* (:print_level options)))
      (binding [*length-cap* (get options :print_length 1000)
                *level-cap* (get options :print_level 30)]
        (run-request id code)))
    (finally
      (locking active-request
        (reset! active-request nil)
        ;; Do not poison the next socket read with this evaluation's interrupt flag.
        (Thread/interrupted)))))

(defn start [token result-limit]
  (let [wire *out*
        lock (Object.)
        emit (fn [event]
               ;; Never serialize protocol maps using user printer settings.
               (binding [*out* wire *print-length* nil *print-level* nil
                         *print-meta* false *print-readably* true
                         *print-namespace-maps* false]
                 (locking lock (prn event) (flush))))
        output (fn [event]
                 (case (:tag event)
                   :ret (let [v (:val event)]
                          (if (instance? Completion v)
                            (do
                              ;; PREPL has rotated history for the envelope, not
                              ;; the user's forms. Restore the actual form history.
                              (set! *1 (nth (:history v) 0))
                              (set! *2 (nth (:history v) 1))
                              (set! *3 (nth (:history v) 2))
                              (emit {:tag :done :id (:id v) :failed (:failed v)
                                     :ns (str *ns*)}))
                            (throw (ex-info "Unexpected transport evaluation" {}))))
                   ;; Global taps have no reliable request provenance. Do not
                   ;; attribute them to the currently running evaluation.
                   :tap nil
                   (let [s (:val event)]
                     (loop [offset 0]
                       (when (< offset (count s))
                         (let [end (slice-end s offset 8192)]
                           (emit {:tag (:tag event) :id *request* :val (subs s offset end)})
                           (recur end)))))))]
    (binding [*emit* emit *result-limit* result-limit *repl* true]
      (println (str "\n" token)) (flush)
      (emit {:tag :ready :protocol 1 :clojure_version (clojure-version)})
      ;; This PREPL lives for the entire socket session; it is not restarted
      ;; for each MCP call. The wrapper supplies request boundaries, not prompts.
      (server/prepl *in* output :stdin (java.io.BufferedReader. (java.io.StringReader. ""))))))
