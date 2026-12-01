(ns org.replikativ.spindel-tui.demo
  "Integrated demo showcasing all spindel-tui components."
  (:require [org.replikativ.spindel-tui.tui :as tui]
            [org.replikativ.spindel-tui.style.core :as s]
            [org.replikativ.spindel-tui.components.text-input :as ti]
            [org.replikativ.spindel-tui.components.list :as lst]
            [org.replikativ.spindel-tui.components.spinner :as spinner]
            [org.replikativ.spindel-tui.components.progress :as prog]
            [org.replikativ.spindel.core :as core]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------
;; Demo View
;; ---------------------------------------------------------------------------

(defn- pad-line
  "Pad a line to exactly the given width."
  [line target-width]
  (let [current-width (s/string-width line)
        padding (max 0 (- target-width current-width))]
    (str line (apply str (repeat padding " ")))))

(defn- box-line
  "Create a line inside a box: │ content ... │"
  [content inner-width]
  (let [content-width (s/string-width content)
        padding (max 0 (- inner-width content-width))]
    (str "│ " content (apply str (repeat padding " ")) " │")))

(defn demo-view
  "Render demo with all components."
  [{:keys [mode messages]
    input-state :input list-state :list spinner-state :spinner progress-state :progress}
   width height]
  (let [;; Layout calculations - use full width
        inner-width (- width 4)  ; Account for "│ " and " │"
        panel-height (max 5 (quot (- height 10) 2))

        ;; Header
        title "Spindel TUI Component Demo"
        header (str "╭─ " (s/render (s/style :fg s/cyan :bold true) title) " "
                    (apply str (repeat (max 0 (- width (count title) 6)) "─")) "╮")

        ;; Mode indicator
        mode-str (pad-line (str "  Mode: " (name mode) " │ Tab: switch │ +/-: progress │ q: quit") width)

        ;; Separator
        separator (str "├" (apply str (repeat (- width 2) "─")) "┤")

        ;; Content based on mode
        content-lines
        (case mode
          :input
          (let [input-view (ti/view input-state)
                label "Text Input"]
            [(str "│ " (s/render (s/style :bold true) label)
                  (apply str (repeat (max 0 (- inner-width (count label))) " ")) " │")
             (box-line input-view inner-width)
             (box-line "" inner-width)])

          :list
          (let [list-view (lst/view list-state)
                lines (str/split-lines list-view)
                label (str "List (" (inc (lst/selected-index list-state)) "/" (lst/item-count list-state) ")")]
            (concat
             [(str "│ " (s/render (s/style :bold true) label)
                   (apply str (repeat (max 0 (- inner-width (count label))) " ")) " │")]
             (map #(box-line % inner-width) (take panel-height lines))))

          [(box-line "" inner-width)])

        ;; Status section
        spinner-view (spinner/view spinner-state)
        progress-view (prog/view progress-state)
        status-lines
        [(str "│ " (s/render (s/style :bold true) "Status")
              (apply str (repeat (max 0 (- inner-width 6)) " ")) " │")
         (box-line spinner-view inner-width)
         (box-line progress-view inner-width)]

        ;; Messages section
        msg-label "Messages"
        msg-lines
        (concat
         [(str "│ " (s/render (s/style :bold true :fg s/yellow) msg-label)
               (apply str (repeat (max 0 (- inner-width (count msg-label))) " ")) " │")]
         (map #(box-line (str "  " %) inner-width) (take 3 messages)))

        ;; Footer
        footer (str "╰" (apply str (repeat (- width 2) "─")) "╯")]

    ;; Combine all lines, padding each to full width
    (map #(pad-line % width)
         (concat
          [header]
          [mode-str]
          [separator]
          content-lines
          [separator]
          status-lines
          [separator]
          msg-lines
          [footer]))))

;; ---------------------------------------------------------------------------
;; Demo Key Handler
;; ---------------------------------------------------------------------------

(defn demo-on-key
  "Handle keys for demo."
  [signals {:keys [key] :as event}]
  (let [mode @(:mode signals)]
    (cond
      ;; Quit
      (or (= key "q") (= key "ctrl+c"))
      :quit

      ;; Switch mode
      (= key "tab")
      (do
        (swap! (:mode signals) #(if (= % :input) :list :input))
        (swap! (:messages signals) #(cons "Switched mode" (take 10 %))))

      ;; Progress controls
      (= key "+")
      (do
        (swap! (:progress signals) prog/increment)
        (swap! (:messages signals) #(cons "Progress +1%" (take 10 %))))

      (= key "-")
      (do
        (swap! (:progress signals) prog/decrement)
        (swap! (:messages signals) #(cons "Progress -1%" (take 10 %))))

      ;; Mode-specific handling
      (= mode :input)
      (do
        (swap! (:input signals) #(ti/handle-key % event))
        (when (= key "enter")
          (let [val (ti/value @(:input signals))]
            (swap! (:messages signals) #(cons (str "Input: " val) (take 10 %)))
            (swap! (:input signals) ti/reset))))

      (= mode :list)
      (do
        (swap! (:list signals) #(lst/handle-key % event))
        (when (= key "enter")
          (let [item (lst/selected-item @(:list signals))]
            (swap! (:messages signals) #(cons (str "Selected: " item) (take 10 %)))))))))

;; ---------------------------------------------------------------------------
;; Demo Driver
;; ---------------------------------------------------------------------------

(defn- start-spinner-driver! [{:keys [world running signals]}]
  (let [spinner-signal (:spinner signals)]
    (binding [core/*world* world]
      (core/task-with {:fork-local true}
                      (loop []
                        (when @running
                          (swap! spinner-signal spinner/tick)
                          (core/sleep 80)
                          (recur)))))))

(defn demo!
  "Run the component demo and return the controller once it stops.
   Optional controller options can supply a sink for headless use."
  ([] (demo! {}))
  ([opts]
   (let [world (core/world {:inline? false})]
     (try
       (let [t (tui/start!
                (assoc (merge
                        {:signals {:mode      :input
                                   :input     (ti/text-input-state
                                               :prompt "Enter text: "
                                               :placeholder "Type here...")
                                   :list      (lst/list-state
                                               ["Option 1" "Option 2" "Option 3"
                                                "Option 4" "Option 5" "Option 6"]
                                               :title "Select Item"
                                               :height 5)
                                   :spinner   (spinner/spinner-state :dots :label "Processing...")
                                   :progress  (prog/progress-state :width 20 :show-percent true)
                                   :messages  ["Welcome to the demo!"
                                               "Press Tab to switch modes"
                                               "+/- to adjust progress"]}
                         :render demo-view
                         :on-key demo-on-key}
                        opts)
                       :world world))]
         (try
           (let [driver (start-spinner-driver! t)]
             (try
               ((:await-quit t))
               (finally
                 (core/cancel-task! driver)
                 (when-not (core/await-joined driver 10000 false)
                   (throw (ex-info "Demo spinner did not join" {}))))))
           (finally ((:stop! t))))
         t)
       (finally
         (core/release-world! world)
         (when-not (core/await-complete world 10000 false)
           (throw (ex-info "Demo world did not complete" {}))))))))

(defn -main [& _args]
  (demo!))

(comment
  (def t (demo!))
  ((:stop! t)))
