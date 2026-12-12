(ns org.replikativ.spindel-tui.tui
  "A terminal controller driven by a Spindel world."
  (:require [org.replikativ.spindel.incremental.interval :as iv]
            [org.replikativ.spindel.core :as core]
            [org.replikativ.spindel-tui.sinks :as sinks])
  (:import [clojure.lang IBlockingDeref IDeref IPending]
           [java.util.concurrent ArrayBlockingQueue Callable CancellationException
            FutureTask TimeUnit TimeoutException]
           [org.jline.terminal TerminalBuilder Terminal]
           [org.jline.utils Display AttributedString]
           [sun.misc Signal SignalHandler]))

;; =============================================================================
;; Terminal
;; =============================================================================

(defn create-terminal ^Terminal []
  (-> (TerminalBuilder/builder)
      (.system true)
      (.build)))

(defn terminal-size [^Terminal t]
  (let [s (.getSize t)
        w (.getColumns s)
        h (.getRows s)]
    {:width (if (pos? w) w 80)
     :height (if (pos? h) h 24)}))

(defn enter-raw-mode! [^Terminal t]
  (.enterRawMode t))

(defn write! [^Terminal t ^String s]
  (let [w (.writer t)]
    (.write w s)
    (.flush w)))

(defn alt-screen-on! [t] (write! t "[?1049h"))
(defn alt-screen-off! [t] (write! t "[?1049l"))
(defn cursor-hide! [t] (write! t "[?25l"))
(defn cursor-show! [t] (write! t "[?25h"))

;; Mouse reporting: 1000 = button events (incl. wheel), 1006 = SGR extended
;; encoding (`ESC[<b;x;yM`), which read-key parses. Enabling captures the mouse,
;; so the terminal's own text-selection then needs Shift — hence it's toggleable
;; via start!'s :set-mouse!. (char 27) is the ESC byte these CSI strings need.
(def ^:private ^String esc (str (char 27)))
(defn mouse-on!  [t] (write! t (str esc "[?1000h" esc "[?1006h")))
(defn mouse-off! [t] (write! t (str esc "[?1000l" esc "[?1006l")))

;; Charset reset: designate ASCII to G0 (`ESC ( B`) and SI (shift-in, 0x0f) back
;; to G0. Clears a stuck VT100 line-drawing (G1/SO) state that neither
;; `stty sane` nor an alt-screen reset fixes — the wedge symptom in dvergr #4.
(defn charset-reset! [t] (write! t (str esc "(B" (char 15))))

;; The full terminal-restore sequence as one string: mouse off, cursor shown,
;; alt-screen off, charset reset, then a DECSTR soft reset (`ESC [ ! p`). Emitted
;; on the signal path straight to /dev/tty, where the JLine writer may be
;; unusable.
(def ^:private ^String reset-seq
  (str esc "[?1000l" esc "[?1006l"    ; mouse off
       esc "[?25h"                     ; cursor show
       esc "[?1049l"                   ; alt-screen off
       esc "(B" (char 15)              ; charset: G0 = ASCII + SI
       esc "[!p"))                     ; DECSTR soft reset

(defn- restore-tty!
  "Write `reset-seq` directly to the controlling tty. Used from the signal
   handler, where the JLine terminal writer may be in a bad state after an
   interrupt — /dev/tty always reaches the real terminal."
  []
  (try
    (with-open [w (java.io.FileWriter. "/dev/tty")]
      (.write w reset-seq)
      (.flush w))
    (catch Throwable _ nil)))

;; =============================================================================
;; Display (legacy shim — new code should go through sinks/PTerminalSink)
;; =============================================================================

(defn create-display
  "Legacy helper retained for callers that build Display manually.
   Prefer (sinks/jline-sink terminal)."
  [^Terminal t]
  (let [d (Display. t true)]
    (.setDelayLineWrap d true)
    d))

(defn- pad-to-width
  [s width]
  (let [current-len (.columnLength (AttributedString/fromAnsi (str s)))
        padding (max 0 (- width current-len))]
    (str s (apply str (repeat padding " ")))))

(defn render-lines!
  "Legacy direct-to-Display render. Kept for backwards compatibility with
   callers that built their own loop. New code should construct a sink
   via (sinks/jline-sink terminal) and call (sinks/render-frame! ...)."
  [^Display d lines cols rows]
  (.resize d rows cols)
  (let [truncated-lines (take rows lines)
        padded-lines (mapv #(pad-to-width % cols) truncated-lines)
        empty-line (apply str (repeat cols " "))
        full-lines (into padded-lines
                         (repeat (max 0 (- rows (count padded-lines))) empty-line))
        als (mapv #(AttributedString/fromAnsi %) full-lines)
        jlist (java.util.ArrayList. ^java.util.Collection als)]
    (.update d jlist -1)))

;; =============================================================================
;; Input
;; =============================================================================

(defn- read-mouse-sgr
  "Parse an SGR mouse report after the `ESC [ <` introducer: `b;x;y(M|m)`.
   We only need the button field (the first number) to classify wheel events,
   so we accumulate it, then DRAIN through the terminating M/m so no trailing
   bytes leak into the next key. Wheel = button bit 0x40; low bit 0=up, 1=down.
   Returns {:key :scroll-up/:scroll-down} for the wheel, {:key :mouse} for a
   click/drag we don't act on, nil on a truncated sequence."
  [^org.jline.utils.NonBlockingReader r]
  (loop [btn 0 digit? false]
    (let [c (.read r 50)]
      (cond
        (< c 0) nil
        (and (>= c 48) (<= c 57)) (recur (+ (* btn 10) (- c 48)) true)
        :else
        (do ;; non-digit ends the button field; drain to the M/m terminator
          (when-not (or (= c 77) (= c 109))
            (loop [g 0]
              (let [d (.read r 50)]
                (when (and (>= d 0) (not= d 77) (not= d 109) (< g 32))
                  (recur (inc g))))))
          (if (and digit? (pos? (bit-and btn 0x40)))
            (if (zero? (bit-and btn 0x01))
              {:key :scroll-up}
              {:key :scroll-down})
            {:key :mouse}))))))

(defn read-key
  "Read key with timeout. Returns nil on timeout, or {:key ... :char ...}"
  [^Terminal t timeout-ms]
  (let [r (.reader t)
        ch (.read r (long timeout-ms))]
    (when (>= ch 0)
      (cond
        (= ch 27) ; ESC
        (let [ch2 (.read r 50)]
          (if (< ch2 0)
            {:key "escape"}
            (if (= ch2 91) ; CSI sequence: ESC [
              (let [ch3 (.read r 50)]
                (cond
                  (= ch3 65) {:key :up}
                  (= ch3 66) {:key :down}
                  (= ch3 67) {:key :right}
                  (= ch3 68) {:key :left}
                  (= ch3 72) {:key "home"}
                  (= ch3 70) {:key "end"}
                  (= ch3 60) (read-mouse-sgr r) ; ESC [ < … → SGR mouse
                  (and (>= ch3 48) (<= ch3 57))
                  (let [ch4 (.read r 50)]
                    (if (= ch4 126)
                      {:key (case ch3
                              49 "home"
                              52 "end"
                              53 "page_up"
                              54 "page_down"
                              :unknown)}
                      {:key :unknown}))
                  :else {:key :unknown}))
              {:key (str "alt-" (char ch2))})))
        (= ch 13) {:key "enter"}
        (= ch 127) {:key "backspace"}
        (= ch 9) {:key "tab"}
        (= ch 3) {:key "ctrl+c"}
        ;; Any other control byte → "ctrl+<letter>" (1=ctrl+a … 26=ctrl+z). This
        ;; covers ctrl+t (20), ctrl+o (15), etc. uniformly; the few cased above
        ;; (enter/tab/ctrl+c) are matched first and keep their names.
        (and (>= ch 1) (<= ch 26)) {:key (str "ctrl+" (char (+ 96 ch)))}
        :else {:key (str (char ch)) :char (char ch)}))))

(defn signal-values
  "Read current values from a controller's signal handles. Call from host code."
  [signal-map]
  (into {} (map (fn [[k signal]] [k @signal])) signal-map))

(def ^:private shutdown-timeout-ms 10000)
(def ^:dynamic ^:private *controller-callback* nil)

(defn- log-error! [operation error]
  (binding [*out* *err*]
    (println operation (.getMessage ^Throwable error))))

(defn- run-cleanups! [cleanups]
  (let [errors (reduce (fn [errors cleanup]
                         (try (cleanup) errors
                              (catch Throwable error (conj errors error))))
                       [] cleanups)]
    (when-let [^Throwable error (first errors)]
      (doseq [^Throwable suppressed (rest errors)] (.addSuppressed error suppressed))
      (throw error))))

(defn- activate-terminal! [terminal mouse?]
  (enter-raw-mode! terminal)
  (alt-screen-on! terminal)
  (cursor-hide! terminal)
  (when mouse? (mouse-on! terminal)))

(defn- restore-terminal! [^Terminal terminal attrs]
  (run-cleanups! [#(mouse-off! terminal)
                  #(cursor-show! terminal)
                  #(alt-screen-off! terminal)
                  #(charset-reset! terminal)
                  #(when attrs (.setAttributes terminal attrs))]))

(defn- install-terminal-hooks! [stop!]
  (let [runtime (Runtime/getRuntime)
        shutdown-hook (Thread. ^Runnable #(try (stop!) (catch Throwable _))
                               "spindel-tui-cleanup")
        handler (reify SignalHandler
                  (handle [_ _]
                    (try (stop!) (catch Throwable _))
                    (restore-tty!)
                    (System/exit 130)))]
    (.addShutdownHook runtime shutdown-hook)
    (let [previous (into []
                         (keep (fn [name]
                                 (try
                                   (let [sig (Signal. name)]
                                     [sig (Signal/handle sig handler)])
                                   (catch IllegalArgumentException _ nil)
                                   (catch SecurityException _ nil))))
                         ["INT" "TERM"])]
      (fn []
        (run-cleanups!
         (conj (mapv (fn [[sig old-handler]] #(Signal/handle sig old-handler))
                     previous)
               #(try (.removeShutdownHook runtime shutdown-hook)
                     (catch IllegalStateException _))))))))

(defn- render-root [render signal-map size-sig]
  (core/spin
   (let [{:keys [width height]} (iv/get-new (core/track size-sig))
         entries (vec signal-map)
         values (loop [i 0 values {}]
                  (if (< i (count entries))
                    (let [[k handle] (nth entries i)
                          value (iv/get-new (core/track handle))]
                      (recur (inc i) (assoc values k value)))
                    values))]
     {:lines (vec (render values width height)) :width width :height height})))

(defn- start-reader! [running input-token read-event mailbox]
  (core/task-with {:fork-local? true}
                  (try
                    (loop []
                      (when @running
                        (if @input-token
                          (when-let [event (core/offload read-event)]
                            (core/put! mailbox event))
                          (core/sleep 50))
                        (recur)))
                    (catch Exception error
                      (when @running (log-error! "input reader" error))))))

(defn- start-size-poller! [running read-size resize!]
  (core/task-with {:fork-local? true}
                  (loop [previous nil]
                    (core/sleep 500)
                    (when @running
                      (let [size (core/offload read-size)]
                        (when (not= size previous) (resize! size))
                        (recur size))))))

(defn- start-key-handler! [mailbox handle-key!]
  (core/task-with {:fork-local? true}
                  (loop []
                    (let [event (core/take! mailbox)]
                      (core/offload #(handle-key! event))
                      (recur)))))

(defn- start-suspension-handler! [mailbox]
  (core/task-with {:fork-local? true}
                  (loop []
                    (let [^FutureTask job (core/take! mailbox)]
                      (core/offload #(.run job))
                      (recur)))))

(defn- suspension-job [jobs thunk]
  (proxy [FutureTask IDeref IBlockingDeref IPending]
         [(reify Callable (call [_] (thunk)))]
    (deref
      ([] (.get ^FutureTask this))
      ([timeout-ms timeout-val]
       (try (.get ^FutureTask this timeout-ms TimeUnit/MILLISECONDS)
            (catch TimeoutException _ timeout-val))))
    (isRealized [] (.isDone ^FutureTask this))
    (done [] (swap! jobs disj this))))

(defn start!
  "Start a Spindel TUI. Returns a controller without waiting for the first frame.

   Options
   - :signals  Map of keys to initial values, each allocated as a Spindel signal.
   - :render   Pure (fn [values width height] -> lines), given a snapshot of
               all the user signal values.
   - :on-key   (fn [signal-map event] -> any). Runs on the host with :world
               selected with core/with-world. Return :quit to shut down the controller.
   - :world    An existing Spindel world. By default the controller owns a new one.
   - :sink     Optional terminal sink for headless use.
   - :size     Initial headless dimensions, default 80x24.
   - :mouse?   Enable mouse reporting on startup, default true.

   The controller exposes :world, :signals (the user signal handles), :sink,
   :running and :render-count. :post-key! returns a submission receipt
   (:accepted or a refusal such as :full), or nil while stopped or suspended.
   Terminal reads park when the input buffer fills. :resize!
   submits a size map, and :set-mouse! changes mouse reporting.

   :stop! requests shutdown and joins it, with a deadline. From an owned
   callback it requests shutdown and returns so the callback can exit.
   :await-quit joins shutdown initiated by a key or another caller. Its
   optional timeout in milliseconds returns false if the owner is still live.

   :with-suspended runs a thunk on the host with the world bound and gives it
   exclusive use of the terminal until it returns. One job can wait behind a
   running suspension. A refused job is cancelled. It returns a derefable
   future. The controller restores terminal mode and repaints on resume."
  [{:keys [signals render on-key world sink size mouse?]
    :or {mouse? true size {:width 80 :height 24}}}]
  (let [owned-world? (nil? world)
        world (or world (core/world {:inline? false}))
        running (atom true)
        render-count (atom 0)
        wake (ArrayBlockingQueue. 1)
        paint! #(.offer wake :paint)
        latest-frame (atom nil)
        painted-frame (volatile! nil)
        terminal-lock (Object.)
        input-lock (Object.)
        input-token (atom (Object.))
        mouse-enabled? (atom mouse?)
        jobs (atom #{})
        resources (atom {})
        shutdown-error (atom nil)
        request-stop! (fn []
                        (compare-and-set! running true false)
                        (.offer wake :stop))
        cleanup! (fn []
                   (let [{:keys [reader size-poller key-handler suspension-handler
                                 unobserve detach-hooks terminal attrs handles]} @resources
                         readers (keep identity [reader size-poller])
                         workers (keep identity [key-handler suspension-handler])
                         tasks (concat readers workers)]
                     (run-cleanups!
                      (concat
                       (map (fn [task] #(core/cancel-task! task)) readers)
                       (when detach-hooks [detach-hooks])
                       (when unobserve [unobserve])
                       ;; The suspension task's cancellation interrupts the host work.
                       [#(doseq [^FutureTask job (locking jobs @jobs)] (.cancel job false))]
                       (map (fn [task] #(core/cancel-task! task)) workers)
                       (map (fn [task]
                              #(when-not (core/await-joined task shutdown-timeout-ms false)
                                 (throw (ex-info "TUI task did not join" {}))))
                            tasks)
                       (when terminal
                         [#(locking terminal-lock (restore-terminal! terminal attrs))
                          #(.close ^Terminal terminal)])
                       (map (fn [handle] #(core/release! handle)) (into (vec handles) tasks))
                       (when owned-world?
                         [#(core/release-world! world)
                          #(when-not (core/await-complete world shutdown-timeout-ms false)
                             (throw (ex-info "TUI world did not complete" {})))])))))
        ;; Cross-world notifications and terminal reads enter as host items.
        ;; The second running check also fences items queued before shutdown.
        ingress! (fn [f]
                   (when @running
                     (try
                       (core/send-world! world #(when @running (f)))
                       (catch clojure.lang.ExceptionInfo error
                         (when (or @running (not= ::core/released (:type (ex-data error))))
                           (throw error))))))]
    (try
      (let [^Terminal terminal (when-not sink (create-terminal))
            _ (when terminal (swap! resources assoc :terminal terminal))
            attrs (when terminal (.getAttributes terminal))
            _ (when terminal (swap! resources assoc :attrs attrs))
            sink (or sink (sinks/jline-sink terminal))
            signal-map (into {} (map (fn [[k initial]] [k (core/signal world initial)])) signals)
            size-sig (core/signal world (if terminal (terminal-size terminal) size))
            input-mailbox (core/mailbox world {:capacity 32})
            suspension-mailbox (core/mailbox world {:capacity 1})
            root (core/with-world world (render-root render signal-map size-sig))
            _ (swap! resources assoc :handles [root size-sig input-mailbox suspension-mailbox])
            resize! (fn [size] (ingress! #(reset! size-sig size)))
            post-key! (fn [event]
                        (when-let [token (and @running @input-token)]
                          (core/submit! input-mailbox [token event])))
            read-event (fn []
                         (locking input-lock
                           (when-let [token (and @running @input-token)]
                             (when-let [event (read-key terminal 100)]
                               [token event]))))
            handle-key! (fn [[token event]]
                          (when (and on-key @running (identical? token @input-token))
                            (core/with-world world
                              (binding [*controller-callback* running]
                                (try
                                  (when (= :quit (on-key signal-map event)) (request-stop!))
                                  (catch Exception error
                                    (when @running (log-error! "on-key" error))))))))
            suspend-terminal! (fn [thunk]
                                (core/with-world world
                                  (binding [*controller-callback* running]
                                    (try
                                      (locking terminal-lock
                                        (when-not @running (throw (CancellationException.)))
                                        (reset! input-token nil)
                                      ;; Wait for the outstanding terminal read before handing it off.
                                        (locking input-lock
                                          (when terminal (restore-terminal! terminal attrs))))
                                      (thunk)
                                      (finally
                                        (locking terminal-lock
                                          (when @running
                                            (when terminal (activate-terminal! terminal @mouse-enabled?))
                                            (sinks/invalidate! sink)
                                            (vreset! painted-frame nil)
                                            (reset! input-token (Object.))
                                            (paint!))))))))
            with-suspended (fn [thunk]
                             (let [job (suspension-job jobs #(suspend-terminal! thunk))]
                               (locking jobs
                                 (when-not @running (throw (CancellationException.)))
                                 (swap! jobs conj job))
                               (try
                                 (core/on-receipt
                                  (core/submit! suspension-mailbox job)
                                  (fn [status failed?]
                                    (when (or failed? (not= :accepted status))
                                      (.cancel ^FutureTask job false))))
                                 job
                                 (catch Throwable error
                                   (.cancel ^FutureTask job false)
                                   (throw error)))))
            owner (doto (Thread.
                         ^Runnable
                         (fn []
                           (try
                             (while @running
                               (.take wake)
                               (locking terminal-lock
                                 (when (and @running @input-token)
                                   (when-let [{:keys [lines width height] :as frame} @latest-frame]
                                     (when-not (identical? frame @painted-frame)
                                       (sinks/render-frame! sink lines width height)
                                       (vreset! painted-frame frame)
                                       (swap! render-count inc))))))
                             (catch Throwable error (reset! shutdown-error error))
                             (finally
                               (request-stop!)
                               (try (cleanup!)
                                    (catch Throwable error
                                      (if-let [^Throwable prior @shutdown-error]
                                        (.addSuppressed prior error)
                                        (reset! shutdown-error error)))))))
                         "spindel-tui-terminal")
                    (.setDaemon true))
            join-owner! (fn [timeout-ms]
                          (if timeout-ms
                            (when (pos? timeout-ms) (.join owner (long timeout-ms)))
                            (.join owner))
                          (if (.isAlive owner)
                            false
                            (if-let [error @shutdown-error] (throw error) true)))
            stop! (fn []
                    (request-stop!)
                    (when-not (or (identical? owner (Thread/currentThread))
                                  (identical? running *controller-callback*))
                      (when-not (join-owner! shutdown-timeout-ms)
                        (throw (ex-info "TUI controller did not stop" {})))))
            await-quit (fn
                         ([] (try (join-owner! nil)
                                  (catch InterruptedException error
                                    (stop!)
                                    (throw error))))
                         ([timeout-ms] (join-owner! timeout-ms)))]
        (when terminal (activate-terminal! terminal mouse?))
        (swap! resources assoc :unobserve
               (core/observe! root
                              (fn [frame error?]
                                (when @running
                                  (if error?
                                    (log-error! "render" frame)
                                    (do (reset! latest-frame frame) (paint!)))))))
        (core/with-world world
          (swap! resources assoc :key-handler (start-key-handler! input-mailbox handle-key!))
          (swap! resources assoc :suspension-handler (start-suspension-handler! suspension-mailbox))
          (when terminal
            (swap! resources assoc :reader
                   (start-reader! running input-token read-event input-mailbox))
            (swap! resources assoc :size-poller
                   (start-size-poller! running #(terminal-size terminal) resize!))))
        (when terminal
          (swap! resources assoc :detach-hooks (install-terminal-hooks! stop!)))
        (.start owner)
        {:world world
         :signals signal-map
         :sink sink
         :running running
         :render-count render-count
         :post-key! post-key!
         :resize! resize!
         :set-mouse! (fn [enabled?]
                       (locking terminal-lock
                         (when (and terminal @running)
                           (reset! mouse-enabled? enabled?)
                           (when @input-token
                             (if enabled? (mouse-on! terminal) (mouse-off! terminal))))))
         :with-suspended with-suspended
         :stop! stop!
         :await-quit await-quit})
      (catch Throwable error
        (request-stop!)
        (try (cleanup!)
             (catch Throwable cleanup-error (.addSuppressed error cleanup-error)))
        (throw error)))))

;; =============================================================================
;; Demo
;; =============================================================================

(defn demo-view [{cnt :counter msgs :messages} width height]
  (let [w (max 40 width)
        h (max 10 height)
        bar (str "+" (apply str (repeat (- w 2) "-")) "+")
        empty-line (str "|" (apply str (repeat (- w 2) " ")) "|")
        pad (fn [s]
              (let [text (str "| " s)
                    padding (max 0 (- w (count text) 1))]
                (str text (apply str (repeat padding " ")) "|")))]
    (concat
     [bar
      (pad (str "Spindel TUI - Counter: " cnt))
      bar]
     (map pad (take (- h 6) msgs))
     (repeat (max 0 (- h 6 (count msgs))) empty-line)
     [(pad "q:quit  +/-:counter  other:log")
      bar])))

(defn demo-on-key [signals {:keys [key]}]
  (case key
    "q" :quit
    "ctrl+c" :quit
    "+" (swap! (:counter signals) inc)
    "-" (swap! (:counter signals) dec)
    (swap! (:messages signals)
           #(vec (take 100 (cons (str "Key: " (pr-str key)) %))))))

(defn demo!
  "Run the built-in demo. Returns the controller; blocks on await-quit."
  []
  (let [t (start! {:signals {:counter 0
                             :messages ["Welcome to Spindel TUI!"
                                        "Press keys to interact."]}
                   :render demo-view
                   :on-key demo-on-key})]
    ((:await-quit t))
    t))

(comment
  (def t (demo!))
  ((:stop! t)))
