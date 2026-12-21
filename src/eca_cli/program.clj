(ns eca-cli.program
  "charm.clj's `run` with two changes:

  - The event loop. charm handles one message per 10 ms tick and renders
    after each, so input is capped at ~100 keys a second: pasting a stack
    trace took half a minute. This loop wakes as soon as a message arrives,
    handles everything queued, then renders once.
  - The renderer (`eca-cli.render`): inline, with the chat in the
    terminal's history, or full screen, frame by frame.

  - The input loop knows Shift+Tab, Ctrl+J and Shift+Enter, takes the
    terminal's OSC replies (its background colour) as `:osc` messages
    rather than keys, and can pause, for Ctrl+G's editor (see `external`).
  - `:setup`, run with the terminal once it's in raw mode, before `:init`.

  Adapted from `charm.program/run` (de.timokramer/charm.clj 0.2.71, MIT
  License); its command execution and resize check are reused as they are.
  Revisit when bumping charm."
  (:require [charm.input.handler :as input]
            [charm.input.keymap :as km]
            [charm.message :as msg]
            [charm.program :as program]
            [charm.terminal :as term]
            [clojure.core.async :as a]
            [eca-cli.render :as render])
  (:import [org.jline.keymap KeyMap]
           [org.jline.terminal Attributes Terminal]
           [org.jline.utils NonBlockingReader Signals]))

(def ^:private execute-cmd!      @#'program/execute-cmd!)
(def ^:private check-window-size! @#'program/check-window-size!)

(def ^:private read-timeout-ms 100)

(defn- keymap
  "charm's keymap, plus keys it doesn't know (they'd arrive as :unknown):
  Shift+Tab (CSI Z, terminfo's `kcbt`), and Shift+Enter where the terminal
  tells it from Enter (kitty's CSI 13;2u, xterm's modifyOtherKeys
  CSI 27;2;13~)."
  [terminal]
  (doto ^KeyMap (km/create-keymap terminal)
    (.bind {:type :tab :shift true} "[Z")
    (.bind {:type :enter :shift true} "[13;2u")
    (.bind {:type :enter :shift true} "[27;2;13~")))

(def ^:private read-csi-sequence @#'input/read-csi-sequence)
(def ^:private read-ss3-sequence @#'input/read-ss3-sequence)

(defn- read-char
  "The next character's code, or -1 after `read-timeout-ms` (or at the end)."
  [^NonBlockingReader reader]
  (try (.read reader (long read-timeout-ms)) (catch java.io.IOException _ -1)))

(def ^:private osc-max-length
  "Longer than any reply eca-cli asks for: past it, it isn't one."
  1024)

(defn- read-osc
  "An OSC sequence's text after `ESC ]`, its first character `c` read
  already, up to its terminator (BEL, or ESC \\); nil if it stops short."
  [reader c]
  (loop [sb (doto (StringBuilder.) (.append (char c)))]
    (let [c (read-char reader)]
      (cond
        (neg? c)                         nil
        (= 7 c)                          (str sb)
        (= 27 c)                         (when (= (int \\) (read-char reader)) (str sb))
        (> (.length sb) osc-max-length)  nil
        :else                            (recur (.append sb (char c)))))))

(declare char-events)

(defn- escape-events
  "The events an ESC starts, the ESC read: charm's escape sequences (keys,
  Alt+key, mouse) or a sequence only a terminal sends. An OSC sequence,
  such as its answer to `eca-cli.terminal/background-query`, is an
  `{:type :osc :text …}` event (`:text` nil when cut short): read as
  keys, it would type `11;rgb:…` into the prompt. ESC ] then a non-digit
  is Alt+] and the key after it. A reply of kitty's graphics protocol
  (ESC _ G, which eca-cli asks not to get, see `eca-cli.graphics`) is an
  `:apc` event, dropped; ESC _ then anything else is Alt+_ and that key."
  [reader km]
  (let [c (read-char reader)]
    (cond
      (neg? c)       [(input/parse-input 27 nil km)]
      (= c (int \[)) [(input/parse-input 27 (read-csi-sequence reader read-timeout-ms) km)]
      (= c (int \O)) [(input/parse-input 27 (read-ss3-sequence reader read-timeout-ms) km)]
      (= c (int \])) (let [d (read-char reader)]
                       (cond
                         (neg? d)                     [(input/parse-input 27 "]" km)]
                         (Character/isDigit (char d)) [{:type :osc :text (read-osc reader d)}]
                         :else                        (into [(input/parse-input 27 "]" km)]
                                                            (char-events reader km d))))
      (= c (int \_)) (let [d (read-char reader)]
                       (cond
                         (neg? d)       [(input/parse-input 27 "_" km)]
                         (= d (int \G)) [{:type :apc :text (read-osc reader d)}]
                         :else          (into [(input/parse-input 27 "_" km)]
                                              (char-events reader km d))))
      :else          [(input/parse-input 27 (str (char c)) km)])))

(defn- char-events
  "The events character `c` starts: LF is Ctrl+J (charm reads it as Enter,
  but in raw mode Enter sends CR, so Ctrl+J can insert a newline instead)."
  [reader km c]
  (cond
    (= 27 c) (escape-events reader km)
    (= 10 c) [{:type :runes :runes "j" :ctrl true}]
    :else    [(input/parse-input c)]))

(defn- read-events
  "The next input events, one but for an Alt+] followed by another key,
  or nil after `read-timeout-ms`: charm's `read-event` with Ctrl+J and the
  terminal's OSC replies (see `char-events` and `escape-events`)."
  [^Terminal terminal km]
  (let [reader (.reader terminal)
        c      (read-char reader)]
    (when-not (neg? c)
      (char-events reader km c))))

(defn- event->msg
  "A charm input event as a message, as `charm.program`'s input loop does;
  nil for an OSC sequence cut short and for graphics replies."
  [event]
  (case (:type event)
    :osc   (when (:text event) {:type :osc :text (:text event)})
    :apc   nil
    :mouse (let [raw-button (:button event)
                 wheel      (case (int raw-button)
                              4 :wheel-up 5 :wheel-down 6 :wheel-left 7 :wheel-right nil)]
             (msg/mouse (or wheel (:action event))
                        (if wheel :none (case (int raw-button) 0 :left 1 :middle 2 :right :none))
                        (:x event) (:y event)
                        :ctrl (:ctrl event) :alt (:alt event) :shift (:shift event)))
    :focus (msg/focus)
    :blur  (msg/blur)
    (msg/key-press (if (= :runes (:type event)) (:runes event) (:type event))
                   :ctrl (:ctrl event) :alt (:alt event) :shift (:shift event))))

(defn- start-input-loop!
  "Read the terminal's input into `msg-chan` until `running?` turns false;
  nothing is read while `paused?` (another program has the terminal).
  Returns the thread."
  [^Terminal terminal msg-chan running? paused?]
  (let [km     (keymap terminal)
        thread (Thread.
                 (fn []
                   (while @running?
                     (try
                       (if @paused?
                         (Thread/sleep 20)
                         (doseq [m (keep event->msg (read-events terminal km))]
                           (a/put! msg-chan m)))
                       (catch InterruptedException _
                         (reset! running? false))
                       (catch Exception _
                         ;; Read errors while shutting down.
                         nil)))))]
    (.setDaemon thread true)
    (.start thread)
    thread))

(def ^:private max-batch
  "Messages handled before rendering anyway, so a flood can't freeze the screen."
  1000)

(defn- bracketed-paste!
  "Turn the terminal's bracketed paste on or off: pasted text then comes
  between :paste-start and :paste-end keys, so its newlines can stay text
  instead of acting as Enter (see `eca-cli.state`)."
  [^org.jline.terminal.Terminal terminal on?]
  (doto (.writer terminal)
    (.write (if on? "\u001b[?2004h" "\u001b[?2004l"))
    (.flush)))

(defn external
  "A message for a cmd to return: run `run` (no arguments) with the terminal
  handed over to it (an editor), then deliver `(done result)` as a message.
  `run`'s result, or `{:error message}` if it throws."
  [run done]
  {:type ::external :run run :done done})

(defn- run-external!
  "Run an `external` message's fn with the terminal back in its normal
  state: input not read, cooked mode, no bracketed paste, nothing drawn.
  Then everything is as it was and the next frame draws afresh."
  [{:keys [terminal renderer paused? original-attrs]} m]
  (reset! paused? true)
  ;; The input loop finishes the read it's in.
  (Thread/sleep (+ read-timeout-ms 30))
  (let [raw (term/get-attributes terminal)]
    (try
      (render/suspend! renderer)
      (bracketed-paste! terminal false)
      (term/set-attributes terminal original-attrs)
      ((:run m))
      (catch Throwable e
        {:error (or (ex-message e) (str e))})
      (finally
        (doseq [restore [(fn [] (term/set-attributes terminal raw))
                         (fn [] (bracketed-paste! terminal true))
                         (fn [] (render/resume! renderer))]]
          (try (restore) (catch Throwable _ nil)))
        (reset! paused? false)))))

(defn- handle!
  "Apply message `m`; false when it asks to quit."
  [m state renderer msg-chan update ctx]
  (cond
    (msg/quit? m)        false
    (= :error (:type m)) (throw (:error m))

    (= ::external (:type m))
    (let [result (run-external! ctx m)]
      (a/put! msg-chan ((:done m) result))
      true)

    :else
    (do (when (= :window-size (:type m))
          (render/resize! renderer (:width m) (:height m) (System/currentTimeMillis)))
        (let [[new-state cmd] (update @state m)]
          (reset! state new-state)
          (execute-cmd! cmd msg-chan))
        true)))

(defn run
  "Like `charm.program/run`, with `:frame` (state -> what `eca-cli.render`
  draws, see `eca-cli.view/frame`) for `:view`. Options `:init :update
  :frame`, and `:setup`, run with the terminal in raw mode before `:init`
  (best effort: what it throws is ignored); returns the final state."
  [{:keys [init update frame setup]}]
  (let [terminal                   (term/create-terminal)
        ^Attributes original-attrs (term/enter-raw-mode terminal)
        _                          (when setup
                                     (try (setup terminal) (catch Throwable _ nil)))
        renderer                   (render/create terminal)
        msg-chan                   (a/chan 256)
        running?                   (atom true)
        paused?                    (atom false)
        last-size                  (atom {:width 0 :height 0})
        init-result                (if (fn? init) (init) [init nil])
        [initial-state init-cmd]   (if (vector? init-result) init-result [init-result nil])
        state                      (atom initial-state)
        ctx                        {:terminal terminal :renderer renderer :paused? paused?
                                    :original-attrs original-attrs}
        draw!                      #(render/frame! renderer (frame @state) (System/currentTimeMillis))]
    (try
      (render/start! renderer)
      (bracketed-paste! terminal true)
      (Signals/register "WINCH" (reify Runnable
                                  (run [_] (check-window-size! terminal msg-chan last-size))))
      (Signals/register "INT" (reify Runnable
                                (run [_] (a/put! msg-chan (msg/key-press "c" :ctrl true)))))
      (check-window-size! terminal msg-chan last-size)

      (let [^Thread input-thread (start-input-loop! terminal msg-chan running? paused?)]
        (execute-cmd! init-cmd msg-chan)
        (draw!)
        (loop []
          (when @running?
            ;; Wake on the first message (at most 10 ms idle), take all the
            ;; queued ones, render once. Idle, a frame put off (a repaint
            ;; waiting for a resize to settle) is drawn when due.
            (if-let [m (a/alt!! msg-chan ([m] m) (a/timeout 10) ([_] nil))]
              (do (loop [m m, n 1]
                    (if (handle! m state renderer msg-chan update ctx)
                      (when-let [next-m (and (< n max-batch) (a/poll! msg-chan))]
                        (recur next-m (inc n)))
                      (reset! running? false)))
                  (when @running? (draw!)))
              (when (render/due? renderer (System/currentTimeMillis))
                (draw!)))
            (recur)))
        (.interrupt input-thread))
      @state

      (finally
        (reset! running? false)
        (a/close! msg-chan)
        ;; Each cleanup is independent: even a broken output stream must
        ;; not keep the terminal in raw mode or leave its cursor hidden.
        (doseq [restore [(fn [] (bracketed-paste! terminal false))
                         (fn [] (render/finish! renderer (frame @state) (System/currentTimeMillis)))
                         (fn [] (render/stop! renderer))
                         (fn [] (term/set-attributes terminal original-attrs))
                         (fn [] (term/close terminal))]]
          (try (restore) (catch Throwable _ nil)))))))
