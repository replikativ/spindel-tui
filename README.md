# spindel-tui

[![Clojars Project](https://img.shields.io/clojars/v/org.replikativ/spindel-tui.svg)](https://clojars.org/org.replikativ/spindel-tui)
[![CircleCI](https://circleci.com/gh/replikativ/spindel-tui.svg?style=shield)](https://circleci.com/gh/replikativ/spindel-tui)
[![Slack](https://img.shields.io/badge/slack-join_chat-brightgreen.svg)](https://clojurians.slack.com/archives/C09622F337D)

A reactive terminal UI library for Clojure, built on [JLine 3](https://github.com/jline/jline3) and [Spindel](https://github.com/replikativ/spindel) signals.

## Overview

spindel-tui is a spin-native TUI runner: the render is a Spindel spin that tracks signals, and re-fires *only* when a tracked signal changes — no idle wakeups, no busy-poll. Input and terminal-size changes feed back into the same reactive graph as signals written by the controller's tasks.

- **Spin-native renderer** — render is a `(spin …)` that `track`s the signal-map and emits frames via a `PTerminalSink`. Zero work when nothing changes.
- **Mailbox-fed input** — a world task reads keys, posts them to a Spindel mailbox, and a key-handler task invokes your `:on-key`.
- **Reactive resize** — terminal size lives in a signal; a poller task updates it; the render-spin picks it up via `track`.
- **World-owned lifetime** — the controller owns a fresh Spindel world, or runs in one you supply and leaves it live when it stops.
- **Components** — spinner, progress bar, scrollable list, text input, paginator, timer, help panel.
- **Style system** — colors, borders, padding, margins, alignment via a composable style map API.
- **Markdown rendering** — Markdown with ANSI colors and syntax highlighting (Clojure via [glow](https://github.com/venantius/glow), generic languages built-in).
- **Low-level escape** — raw key reading, alternate screen, cursor control if you want to drop below the signal layer.

## Coordinates

Releases go to [Clojars](https://clojars.org/org.replikativ/spindel-tui) with a
git-derived version. Publication of this line resumes once Spindel has a release
coordinate for the generated POM; until then depend on a commit:

```clojure
org.replikativ/spindel-tui {:git/url "https://github.com/replikativ/spindel-tui"
                             :git/sha "<sha>"}
```

## Quick start

```clojure
(require '[org.replikativ.spindel-tui.tui :as tui])

(def t
  (tui/start!
    {:signals {:counter 0}
     :render  (fn [{:keys [counter]} width height]
                [(str "Counter: " counter)
                 ""
                 "+/- to change  q to quit"])
     :on-key  (fn [signals {:keys [key]}]
                (case key
                  "+" (swap! (:counter signals) inc)
                  "-" (swap! (:counter signals) dec)
                  "q" :quit
                  nil))}))

;; start! returns immediately. Block until the user quits:
((:await-quit t))

;; …or stop it from any thread:
((:stop! t))
```

`start!` returns a controller map; nothing about the calling thread is blocked. `:render` receives a snapshot of the signal values; `:on-key` receives the signal handles and runs with the controller's world selected (`core/with-world`), so `core/current-world` returns it. Return `:quit` from `:on-key` to shut the controller down.

## Architecture

```
   reader task ── offload read-key ──► core/post! ──► input mailbox
                                                          │
                                                          ▼
                                       key-handler task: offload :on-key
                                                          │  swap! on user signal
                                                          ▼
   size-poller task ── offload terminal-size ──► size signal
                                                          │
                                                          ▼
                     render-spin (tracks every signal) ──► observe!
                                                          │  latest frame
                                                          ▼
                     spindel-tui-terminal thread ──► PTerminalSink.render-frame!
```

The reader, size poller, key handler and suspension handler are tasks in the
controller's world. Blocking terminal reads and user callbacks run through
`core/offload`, so the world's executor is never parked. One platform thread,
`spindel-tui-terminal`, paints the newest frame and runs shutdown.

| Work | Runs as | Wakes on |
|---|---|---|
| key reading | reader task, JLine `read-key` with 100ms timeout | actual keypress |
| size polling | size-poller task, every 500ms | resize (rare) |
| `:on-key` | key-handler task, offloaded to the host | mailbox post |
| painting | `spindel-tui-terminal` thread | new frame or stop |
| caller (optional) | `((:await-quit t))` joins shutdown | controller stop |

The render-spin re-fires only when a tracked signal actually changes. A typical idle TUI does zero rendering work between events.

The terminal reader parks when 32 keys are waiting. Programmatic input
through `:post-key!` returns a Spindel receipt. Use `core/on-receipt` to
observe admission. A pending receipt can still succeed, so retry only a
refused key. Input during suspension is ignored. One suspension can wait
behind a running one. Additional requests return cancelled futures.

### The `:render` fn must be pure w.r.t. signals

The render fn MUST NOT call `swap!`/`reset!` on a signal that's in the signal-map — every such signal is tracked by the render-spin, and a write from inside render triggers an immediate re-fire of itself (unbounded recursion). Drive animations from a **driver task** in the controller's world that swaps a tick signal at a fixed cadence; the render-spin will pick it up reactively. See the [Spinner section](#spinner) for the canonical pattern.

## Controller map

`start!` returns:

```clojure
{:world          world           ; the controller's world (owned or supplied)
 :signals        map             ; user signal handles, keyed as in :signals
 :sink           <PTerminalSink> ; the sink in use (JLine by default)
 :running        atom            ; true while alive
 :render-count   atom            ; frames painted (test instrumentation)
 :post-key!      (fn [event])    ; submission receipt, nil when suspended or stopped
 :resize!        (fn [size])     ; submit {:width w :height h}
 :set-mouse!     (fn [on?])      ; toggle mouse reporting at runtime
 :with-suspended (fn [thunk])    ; run thunk with the TUI suspended (see below)
 :stop!          (fn [])         ; request shutdown and join it (10s deadline)
 :await-quit     (fn ([]) ([timeout-ms]))} ; join shutdown started elsewhere
```

Pass `:world` to run inside an existing world. The controller then cancels and
joins its own tasks on stop but leaves the world live; without `:world` it owns
a fresh world and releases it. `:sink` and `:size` run the same controller
headless (see `org.replikativ.spindel-tui.harness`).

With a real terminal, the controller installs SIGINT/SIGTERM handlers and a
shutdown hook while it runs. A signal stops the controller, writes a full reset
(mouse off, cursor on, main screen, ASCII charset, soft reset) straight to
`/dev/tty`, and exits with status 130. Stopping restores the previous handlers.

You can run multiple TUI instances per JVM; nothing is held in a global.

### Suspending for a child process (`$EDITOR`, pagers, …)

`(:with-suspended ctrl)` takes a thunk and runs it with the TUI suspended: input
and rendering are paused, and (for an owned terminal) the tty is returned to its
normal mode + main screen so a child process can take it over. Raw mode,
alt-screen, cursor, and mouse are restored afterwards and a repaint is forced. It
runs the thunk on the host through the controller's suspension task (so the world's
executor isn't blocked for the child's lifetime) and returns a derefable future of
the thunk's result.

```clojure
@((:with-suspended ctrl)
  (fn []
    (-> (ProcessBuilder. [(or (System/getenv "EDITOR") "vi") path])
        (.inheritIO) (.start) (.waitFor))))
```

## Sinks

The render-spin writes frames to a `PTerminalSink`:

```clojure
(defprotocol PTerminalSink
  (render-frame! [this lines width height]))
```

Two impls ship:
- `(sinks/jline-sink terminal)` — default. Wraps a JLine `Display` (which does its own internal line diff).
- `(sinks/mock-sink)` — records every frame to an atom. Use in tests; inspect via `(sinks/frames sink)`.

## Style API

```clojure
(require '[org.replikativ.spindel-tui.style.core :as s])

(def title-style (s/style :fg s/cyan :bold true :padding [0 1]))
(s/render title-style "Hello!")

(s/render (s/style :border s/rounded-border
                   :padding 1
                   :width 40
                   :align :center)
          "Centered in a box")
```

### Colors

```clojure
s/red  s/green  s/yellow  s/blue  s/magenta  s/cyan  s/white  s/black

(s/rgb 255 128 0)
(s/hex "#ff8000")
(s/ansi256 214)
```

### Borders

```clojure
s/normal-border   ; ┌─┐│└─┘
s/rounded-border  ; ╭─╮│╰─╯
s/thick-border    ; ┏━┓┃┗━┛
s/double-border   ; ╔═╗║╚═╝
s/hidden-border   ; invisible (space-only)
```

### Layout

```clojure
(s/join-horizontal :top panel-a panel-b panel-c)
(s/join-vertical :left header body footer)
```

## Components

### Spinner

The spinner needs a tick driver outside `:render` — calling `(swap! (:spin signals) spinner/tick)` from inside `:render` is the canonical footgun. Run it as a task in the controller's world that loops while `@running`.

```clojure
(require '[org.replikativ.spindel-tui.components.spinner :as spinner])

;; In :signals
{:spin (spinner/spinner-state :dots :label "Loading...")}

;; A tick driver task in the controller's world, after start!:
(require '[org.replikativ.spindel.core :as core])

(defn- start-spinner! [{:keys [world running signals]}]
  (core/with-world world
    (core/task-with {:fork-local true}
      (loop []
        (when @running
          (swap! (:spin signals) spinner/tick)
          (core/sleep 80)
          (recur))))))

(def t (tui/start! {...}))
(def driver (start-spinner! t))
;; Without :world the controller owns its world. On quit or :stop! the driver
;; sees @running false and exits, and the controller's release of the world
;; closes it; don't cancel it afterwards (the world is already released).
;;
;; With a world supplied through :world (as demo.clj does), the world outlives
;; the controller, so cancel and join the driver yourself before stopping:
;;   (core/cancel-task! driver)
;;   (core/await-joined driver 10000 false)
;;   ((:stop! t))

;; In :render
(spinner/view spin)  ; with {:keys [spin]} destructured from the values => "⠙ Loading..."
```

Available types: `:dots` `:line` `:pulse` `:moon` `:globe` `:clock` `:arrows` `:bouncing-bar` and more.

### Progress bar

```clojure
(require '[org.replikativ.spindel-tui.components.progress :as prog])

{:bar (prog/progress-state :width 30 :show-percent true :bar-style :thin)}

(swap! (:bar signals) prog/increment)          ; +1% — from :on-key or a driver task
(swap! (:bar signals) prog/set-progress 0.75)  ; 75%

(prog/view bar)               ; in :render; "━━━━━━━━━━━━━━━━━━━━──────────  75%"
```

Bar styles: `:default` `:ascii` `:thin` `:thick` `:blocks` `:arrows` `:dots` `:brackets`.

### Scrollable list

```clojure
(require '[org.replikativ.spindel-tui.components.list :as lst])

{:items (lst/list-state ["Alpha" "Beta" "Gamma"]
                        :title "Pick one"
                        :height 5)}

;; In :on-key — navigation handled automatically
(swap! (:items signals) #(lst/handle-key % event))

(lst/selected-item @(:items signals))   ; => "Beta"
(lst/selected-index @(:items signals))  ; => 1

;; In :render, from the values map
(lst/view items)
```

Navigation: `↑`/`k`/`ctrl+p` up, `↓`/`j`/`ctrl+n` down, `g`/`G` top/bottom, `ctrl+u`/`ctrl+d` page.  
Items can be strings or maps with `:title` / `:description` keys.

### Text input

```clojure
(require '[org.replikativ.spindel-tui.components.text-input :as ti])

{:input (ti/text-input-state :prompt "Search: " :placeholder "type here...")}

;; In :on-key
(swap! (:input signals) #(ti/handle-key % event))

(ti/value @(:input signals))

;; In :render, from the values map
(ti/view input)
```

Supports full readline-style editing: word movement, kill/yank, `ctrl+a`/`ctrl+e`, password echo mode.

## Markdown rendering

```clojure
(require '[org.replikativ.spindel-tui.markdown :as md])

(println (md/render "# Hello\n\nSome **bold** and `code`.\n\n```clojure\n(+ 1 2)\n```"))
```

Supports headings, bold, italic, strikethrough, inline code, fenced code blocks (with syntax highlighting), blockquotes, bullet and numbered lists, tables, links, and images (as alt-text).

## Low-level API

`org.replikativ.spindel-tui.core` exposes the JLine primitives without Spindel — useful for simple scripts or testing JLine in isolation:

```clojure
(require '[org.replikativ.spindel-tui.core :as c])

(c/run-simple
  {:init    {:n 0}
   :view    (fn [state w h] [(str "n = " (:n state))])
   :on-key  (fn [state {:keys [key]}]
              (case key
                "+" (update state :n inc)
                "q" :quit
                state))})
```

This is a synchronous loop — no Spindel, no signals — and it blocks until `:quit`. Use it when you want raw JLine without the reactive machinery.

## Testing

```bash
bin/run-unittests   # clojure -X:test
```

The tests drive the controller headless through `MockSink` and the harness, or a stub JLine terminal — no real terminal needed. See `test/org/replikativ/spindel_tui/tui_test.clj` for the shape.

## Dependencies

| Library | Purpose |
|---|---|
| `org.jline/jline-terminal` | Terminal I/O, raw mode, display diffing |
| `org.replikativ/spindel` | Worlds, reactive signals, spins, tasks, mailboxes |
| `io.github.nextjournal/markdown` | Markdown parsing |
| `venantius/glow` | Clojure syntax highlighting |

## License

MIT
