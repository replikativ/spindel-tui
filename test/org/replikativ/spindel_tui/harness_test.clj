(ns org.replikativ.spindel-tui.harness-test
  "Self-test for the headless TUI harness."
  (:require [clojure.test :refer [deftest is]]
            [org.replikativ.spindel.core :as core]
            [org.replikativ.spindel-tui.sinks :as sinks]
            [org.replikativ.spindel-tui.harness :as h])
  (:import [java.util.concurrent CountDownLatch TimeUnit]))

(deftest stop-joins-suspended-work
  (let [h (h/harness {:render (fn [_ _ _] ["ready"])})
        started (promise)
        finished (promise)
        unblock (CountDownLatch. 1)]
    (try
      ((:with-suspended h)
       (fn []
         (deliver started true)
         (try
           (.await unblock 5 TimeUnit/SECONDS)
           (finally (deliver finished true)))))
      (is (= true (deref started 5000 ::timeout)))
      ((:stop! h))
      (is (realized? finished) "stop waits for suspended work to exit")
      (finally
        (.countDown unblock)
        ((:stop! h))))))

(defn- await-frame [ctrl matches?]
  ((:await-frame ctrl) matches? 5000 ::timeout))

(deftest harness-renders-and-drives-keys
  (let [ctrl (h/harness {:signals {:n 0}
                         :render (fn [{:keys [n]} _ _] [(str "n=" n)])
                         :on-key (fn [signals _] (swap! (:n signals) inc))})]
    (try
      (is (= ["n=0"] (:lines (await-frame ctrl (constantly true)))))
      ((:send-key ctrl) {:key "x"})
      (is (= ["n=1"] (:lines (await-frame ctrl #(= ["n=1"] (:lines %))))))
      (is (= "n=1" ((:text ctrl))))
      (finally ((:stop! ctrl))))))

(deftest with-suspended-pauses-input-and-output-then-forces-repaint
  (let [thunk-entered (promise)
        release-thunk (promise)
        computed (promise)
        seen (atom [])
        resumed-key (promise)
        sink (sinks/mock-sink)
        invalidations (atom 0)]
    (with-redefs [sinks/mock-sink
                  (fn []
                    (reify
                      clojure.lang.ILookup
                      (valAt [_ k] (get sink k))
                      (valAt [_ k fallback] (get sink k fallback))
                      sinks/PTerminalSink
                      (render-frame! [_ lines w ht] (sinks/render-frame! sink lines w ht))
                      (invalidate! [_] (swap! invalidations inc))))]
      (let [ctrl (h/harness {:signals {:n 0}
                             :render (fn [{:keys [n]} _ _]
                                       (when (= n 9) (deliver computed true))
                                       [(str "n=" n)])
                             :on-key (fn [_ event]
                                       (swap! seen conj (:key event))
                                       (when (= "q" (:key event)) (deliver resumed-key true)))})]
        (try
          (is (= ["n=0"] (:lines (await-frame ctrl (constantly true)))))
          (let [job ((:with-suspended ctrl)
                     (fn []
                       (deliver thunk-entered (identical? (:world ctrl) (core/current-world)))
                       (deref release-thunk 5000 ::timeout)))]
            (is (= true (deref thunk-entered 5000 ::timeout)))
            ((:send-key ctrl) {:key "discard"})
            ((:set! ctrl) :n 9)
            (is (= true (deref computed 5000 ::timeout)))
            (is (= ["n=0"] ((:last ctrl))))
            (deliver release-thunk :done)
            (is (= :done (deref job 5000 ::timeout)))
            (let [repainted (await-frame ctrl #(= ["n=9"] (:lines %)))]
              (is (= ["n=9"] (:lines repainted)))
              (is (= 1 @invalidations))
              ;; Force a second repaint without mutating a signal.
              (is (= :same (deref ((:with-suspended ctrl) (constantly :same)) 5000 ::timeout)))
              (is (= ["n=9"] (:lines (await-frame ctrl #(and (not (identical? repainted %))
                                                             (= ["n=9"] (:lines %)))))))
              (is (= 2 @invalidations)))
            ((:send-key ctrl) {:key "q"})
            (is (= true (deref resumed-key 5000 ::timeout)))
            (is (= ["q"] @seen)))
          (finally
            (deliver release-thunk :cleanup)
            ((:stop! ctrl))))))))

(deftest harness-resize-drives-render
  (let [ctrl (h/harness {:render (fn [_ w ht] [(str w "x" ht)])
                         :size {:width 100 :height 40}})
        upstream (core/world)]
    (try
      (is (= ["100x40"] (:lines (await-frame ctrl (constantly true)))))
      (let [unobserve (core/observe! (core/signal upstream {:width 60 :height 20})
                                     (fn [{:keys [width height]} error?]
                                       (when-not error? ((:resize ctrl) width height))))]
        (try
          (is (= {:width 60 :height 20 :lines ["60x20"]}
                 (await-frame ctrl #(= 60 (:width %)))))
          (finally (unobserve))))
      (finally
        ((:stop! ctrl))
        (core/release-world! upstream)
        (is (true? (core/await-complete upstream 5000 false)))))))

(deftest a-busy-handler-retains-accepted-keys-and-reports-overflow
  (let [entered (promise)
        release (promise)
        seen (atom [])
        h (h/harness {:render (fn [_ _ _] ["ready"])
                      :on-key (fn [_ k]
                                (when (zero? k)
                                  (deliver entered true)
                                  (deref release 5000 nil))
                                (swap! seen conj k)
                                (when (= k 32) :quit))})]
    (try
      ((:send-key h) 0)
      (is (true? (deref entered 3000 false)))
      (let [receipts (mapv (:send-key h) (range 1 34))]
        (core/host-call! (:world h) (constantly nil))
        (is (= (conj (vec (repeat 32 :accepted)) :full) (mapv deref receipts))))
      (deliver release true)
      (is ((:await-quit h) 5000))
      (is (= (vec (range 33)) @seen))
      (finally (deliver release true) ((:stop! h))))))

(deftest refused-suspension-settles-its-job
  (let [entered (promise)
        release (promise)
        h (h/harness {:render (fn [_ _ _] ["ready"])})]
    (try
      ((:with-suspended h) #(do (deliver entered true) (deref release 5000 nil)))
      (is (true? (deref entered 3000 false)))
      (let [next-job ((:with-suspended h) (constantly :ok))
            full ((:with-suspended h) (constantly :unexpected))]
        (is (thrown? java.util.concurrent.CancellationException (deref full 3000 ::timeout)))
        (deliver release true)
        (is (= :ok (deref next-job 3000 ::timeout))))
      (finally (deliver release true) ((:stop! h))))))
