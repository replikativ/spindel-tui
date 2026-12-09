(ns org.replikativ.spindel-tui.harness
  "Headless access to the same controller, mailbox and frame delivery as a terminal."
  (:require [clojure.string :as str]
            [org.replikativ.spindel-tui.sinks :as sinks]
            [org.replikativ.spindel-tui.tui :as tui]))

(defn strip-ansi
  "Remove ANSI escape sequences so rendered frames can be asserted on as plain text."
  [s]
  (str/replace s #"\[[0-9;?]*[A-Za-z]" ""))

(defn- await-frame [sink matches? timeout-ms timeout-val]
  (let [frames (:frames sink)
        result (promise)
        key (Object.)]
    (add-watch frames key (fn [_ _ _ updated]
                            (let [frame (peek updated)]
                              (when (matches? frame) (deliver result frame)))))
    (try
      (when-let [frame (some #(when (matches? %) %) (rseq @frames))]
        (deliver result frame))
      (deref result timeout-ms timeout-val)
      (finally (remove-watch frames key)))))

(defn harness
  "Start a TUI with a recording sink. Returns the controller plus :frames,
   :last and :text accessors, :send-key, :get, :set! and :resize helpers, and
   :await-frame (fn [matches? timeout-ms timeout-val]).

   Key and resize helpers submit events asynchronously. To wait for rendered
   output, match a recorded frame by its contents, dimensions or identity."
  [opts]
  (let [sink (sinks/mock-sink)
        ctrl (tui/start! (assoc opts :sink sink))
        signals (:signals ctrl)]
    (assoc ctrl
           :frames #(sinks/frames sink)
           :last #(:lines (last (sinks/frames sink)))
           :text #(->> (sinks/frames sink) last :lines (str/join "\n") strip-ansi)
           :send-key (:post-key! ctrl)
           :get (fn [k] @(get signals k))
           :set! (fn [k v] (reset! (get signals k) v))
           :resize (fn [width height] ((:resize! ctrl) {:width width :height height}))
           :await-frame (fn [matches? timeout-ms timeout-val]
                          (await-frame sink matches? timeout-ms timeout-val)))))
