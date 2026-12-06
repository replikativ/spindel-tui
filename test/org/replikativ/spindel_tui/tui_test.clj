(ns org.replikativ.spindel-tui.tui-test
  (:require [clojure.test :refer [deftest is testing]]
            [org.replikativ.spindel.core :as core]
            [org.replikativ.spindel-tui.harness :as h]
            [org.replikativ.spindel-tui.sinks :as sinks]
            [org.replikativ.spindel-tui.tui :as tui])
  (:import [java.io PrintWriter StringWriter]
           [java.util.concurrent LinkedBlockingQueue TimeUnit]
           [org.jline.terminal Attributes Size Terminal]
           [org.jline.utils NonBlocking]))

(def ^:private timeout-ms 5000)

(defn- background [f]
  (let [result (promise)]
    (Thread/startVirtualThread
     ^Runnable #(deliver result (try (f) (catch Throwable error error))))
    result))

(defn- controller-threads []
  (into #{} (comp (filter #(-> ^Thread % .getName (.startsWith "spindel-tui-")))
                  (map #(.threadId ^Thread %)))
        (keys (Thread/getAllStackTraces))))

(deftest repeated-start-stop-completes-owned-worlds-and-joins-threads
  (let [before (controller-threads)]
    (dotimes [_ 5]
      (let [ctrl (h/harness {:signals {:n 42}
                             :render (fn [{:keys [n]} _ _] [(str n)])})]
        (try
          (is (= {:lines ["42"] :width 80 :height 24}
                 ((:await-frame ctrl) (constantly true) timeout-ms ::timeout)))
          (is (= 1 (count (remove before (controller-threads)))))
          (finally ((:stop! ctrl))))
        ((:stop! ctrl))
        (is (false? @(:running ctrl)))
        (is (true? ((:await-quit ctrl) 0)))
        (is (true? (core/await-complete (:world ctrl) timeout-ms false)))
        (is (= before (controller-threads)))))))

(deftest supplied-world-remains-live-and-render-is-withdrawn
  (let [world (core/world)
        other-mailbox (core/mailbox world)
        other-task (core/with-world world (core/task (core/take! other-mailbox)))
        renders (atom 0)]
    (try
      (let [ctrl (h/harness {:world world
                             :signals {:n 1}
                             :render (fn [{:keys [n]} _ _] (swap! renders inc) [(str n)])})]
        (try
          (is (identical? world (:world ctrl)))
          (is (map? ((:await-frame ctrl) (constantly true) timeout-ms ::timeout)))
          (finally ((:stop! ctrl))))
        (reset! (get-in ctrl [:signals :n]) 2)
        (is (= 2 (core/value (get-in ctrl [:signals :n]) timeout-ms ::timeout)))
        (is (= 1 @renders) "the supplied world no longer runs the view")
        (core/post! other-mailbox :unrelated)
        (is (= :unrelated (core/value other-task timeout-ms ::timeout)))
        (is (true? (core/await-joined other-task timeout-ms false)))
        (is (false? (core/complete? world))))
      (finally
        (core/release-world! world)
        (is (true? (core/await-complete world timeout-ms false)))))))

(defn- test-terminal [dimensions out closed]
  (let [initial (Attributes.)
        mode (atom initial)
        writer (PrintWriter. out)]
    (reify Terminal
      (getAttributes [_] @mode)
      (setAttributes [_ attrs] (reset! mode attrs))
      (enterRawMode [_] (let [prev @mode] (reset! mode (Attributes.)) prev))
      (getSize [_] (let [[w h] @dimensions] (Size. w h)))
      (writer [_] writer)
      (close [_] (deliver closed (identical? initial @mode))))))

(deftest terminal-input-and-resize-through-the-controller
  (let [out (StringWriter.)
        closed (promise)
        dimensions (atom [80 24])
        terminal (test-terminal dimensions out closed)
        normal-attrs (.getAttributes ^Terminal terminal)
        events (LinkedBlockingQueue.)
        rendered (promise)
        seen (atom [])
        key-worlds (atom [])
        render-thread (promise)
        world (core/world {:inline? false})]
    (try
      (with-redefs [tui/create-terminal (constantly terminal)
                    tui/read-key (fn [_ ms] (.poll events ms TimeUnit/MILLISECONDS))
                    sinks/jline-sink
                    (fn [_]
                      (reify sinks/PTerminalSink
                        (render-frame! [_ lines width height]
                          (deliver render-thread (.getName (Thread/currentThread)))
                          (when (and (= [90 30] [width height]) (= ["abc"] lines))
                            (deliver rendered true)))
                        (invalidate! [_])))]
        (let [ctrl (tui/start! {:world world
                                :signals {:text ""}
                                :render (fn [{:keys [text]} _ _] [text])
                                :on-key (fn [signals event]
                                          (swap! key-worlds conj (core/current-world))
                                          (swap! seen conj (:key event))
                                          (if (= "q" (:key event))
                                            :quit
                                            (swap! (:text signals) str (:key event))))})]
          (try
            (doseq [k ["a" "b" "c"]] (.offer events {:key k}))
            (reset! dimensions [90 30])
            (is (= true (deref rendered timeout-ms ::timeout)))
            (is (= "spindel-tui-terminal" (deref render-thread timeout-ms ::timeout)))
            (let [job ((:with-suspended ctrl)
                       #(identical? normal-attrs (.getAttributes ^Terminal terminal)))]
              (is (= true (deref job timeout-ms ::timeout)))
              (is (not (identical? normal-attrs (.getAttributes ^Terminal terminal)))))
            (.offer events {:key "q"})
            (is (true? ((:await-quit ctrl) timeout-ms)))
            (is (= ["a" "b" "c" "q"] @seen))
            (is (every? #(identical? world %) @key-worlds))
            (finally ((:stop! ctrl))))))
      (is (= true (deref closed timeout-ms ::timeout)) "cooked attributes restored before close")
      (is (.contains (str out) (str (char 27) "(B" (char 15))))
      (finally
        (core/release-world! world)
        (is (true? (core/await-complete world timeout-ms false)))))))

(deftest concurrent-stop-waits-for-the-reader-to-join
  (let [started (promise)
        interrupted (promise)
        finish (promise)
        closed (promise)
        terminal (test-terminal (atom [80 24]) (StringWriter.) closed)
        before (controller-threads)]
    (with-redefs [tui/create-terminal (constantly terminal)
                  sinks/jline-sink (fn [_] (sinks/mock-sink))
                  tui/read-key
                  (fn [_ _]
                    (deliver started true)
                    (try
                      (.poll (LinkedBlockingQueue.) timeout-ms TimeUnit/MILLISECONDS)
                      (catch InterruptedException error
                        ;; The reader remains in cleanup until the test allows it to exit.
                        (deliver interrupted true)
                        (deref finish timeout-ms ::timeout)
                        (throw error))))]
      (let [ctrl (tui/start! {:render (fn [_ _ _] ["frame"])})]
        (try
          (is (= true (deref started timeout-ms ::timeout)))
          (let [stop-one (background #((:stop! ctrl)))]
            (is (= true (deref interrupted timeout-ms ::timeout)))
            (let [stop-two (background #((:stop! ctrl)))]
              (is (false? ((:await-quit ctrl) 0)))
              (is (false? (realized? stop-one)))
              (is (false? (realized? closed)))
              (deliver finish true)
              (is (nil? (deref stop-one timeout-ms ::timeout)))
              (is (nil? (deref stop-two timeout-ms ::timeout)))))
          (finally
            (deliver finish true)
            ((:stop! ctrl))))
        (is (= true (deref closed timeout-ms ::timeout)))
        (is (true? (core/await-complete (:world ctrl) timeout-ms false)))
        (is (= before (controller-threads)))))))

(deftest mock-sink-records-frames
  (let [s (sinks/mock-sink)]
    (is (= 0 (sinks/frame-count s)))
    (sinks/render-frame! s ["hello"] 80 24)
    (is (= [{:lines ["hello"] :width 80 :height 24}] (sinks/frames s)))))
(defn- nbr
  "A NonBlockingReader over a fixed string (what read-mouse-sgr reads from
   after the `ESC [ <` introducer is already consumed)."
  [^String s]
  (NonBlocking/nonBlocking "test" (java.io.StringReader. s)))

(deftest read-mouse-sgr-classifies-wheel
  (let [parse #'tui/read-mouse-sgr]
    (testing "wheel up (button 64) and down (65), draining through the terminator"
      (is (= {:key :scroll-up}   (parse (nbr "64;10;20M"))))
      (is (= {:key :scroll-down} (parse (nbr "65;10;20M")))))
    (testing "ctrl+wheel keeps the wheel bit (button 64|16 = 80 → still up)"
      (is (= {:key :scroll-up}   (parse (nbr "80;1;1M")))))
    (testing "a plain click (button 0, no wheel bit) is :mouse, not a scroll"
      (is (= {:key :mouse}       (parse (nbr "0;5;5M"))))
      (is (= {:key :mouse}       (parse (nbr "0;5;5m")))))))
