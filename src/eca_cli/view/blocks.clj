(ns eca-cli.view.blocks
  "Per-item block renderers for the chat area: assistant text, user message,
  tool call (collapsed + expanded with arguments / output / sub-items),
  thinking, hook, system, link, what a turn used. Each item type maps to a
  vector of pre-wrapped display lines in `render-item-lines`. Message text
  goes through the markdown renderer; colours come from `eca-cli.theme` roles."
  (:require [charm.ansi.width :as aw]
            [clojure.string :as str]
            [eca-cli.graphics :as graphics]
            [eca-cli.markdown :as markdown]
            [eca-cli.paths :as paths]
            [eca-cli.theme :as theme]
            [eca-cli.view.welcome :as welcome]
            [eca-cli.wrap :as wrap]))

(defn- paint [role s] (theme/paint role s))

(defn format-duration
  "`850ms` → nil (not worth showing), `12s`, `2m 5s`."
  [ms]
  (when (and (number? ms) (>= ms 1000))
    (let [secs (quot (long ms) 1000)]
      (if (< secs 60)
        (str secs "s")
        (str (quot secs 60) "m" (when (pos? (mod secs 60)) (str " " (mod secs 60) "s")))))))

(defn friendly-number
  "52900 → \"52.9K\", 1000000 → \"1M\", 999 → \"999\". Locale-independent."
  [n]
  (when (number? n)
    (let [fmt (fn [x suffix]
                (let [s (str (/ (Math/round (* 10.0 x)) 10.0))]
                  (str (if (str/ends-with? s ".0") (subs s 0 (- (count s) 2)) s) suffix)))]
      (cond
        (>= (abs n) 1000000) (fmt (/ n 1000000.0) "M")
        (>= (abs n) 1000)    (fmt (/ n 1000.0) "K")
        :else                (str (long n))))))

(defn turn-time
  "How long a turn took, `ms`: `9.8s` under a minute, then `1m 12s`, `1m`,
  `1h 5m`, as eca-emacs tells it."
  [ms]
  (if (< ms 59950)
    (format "%.1fs" (/ ms 1000.0))
    (let [secs (Math/round (/ (double ms) 1000))
          h    (quot secs 3600)
          m    (quot (mod secs 3600) 60)
          s    (mod secs 60)]
      (if (zero? h)
        (str m "m" (when (pos? s) (str " " s "s")))
        (str h "h" (when (pos? m) (str " " m "m")))))))

(defn turn-usage-text
  "The line telling what a turn used (a `:turn-usage` item), what it has of
  its model, how long it took, the tokens the model generated, how fast it
  generated them over the turn and its cost:
  `claude-sonnet-4-5 · 9.8s · 412 output tokens · 87 tok/s · $0.03`. Nil
  when none."
  [{:keys [model total-ms output-tokens tps cost]}]
  (not-empty
    (str/join " · " (remove nil? [(some-> model (str/split #"/") last)
                                  (when (number? total-ms) (turn-time total-ms))
                                  (when (number? output-tokens)
                                    (str (friendly-number output-tokens) " output token"
                                         (when (not= 1 output-tokens) "s")))
                                  (when (number? tps) (str (long tps) " tok/s"))
                                  (some->> cost str not-empty (str "$"))]))))

(defn- render-box
  "`text` in a box `width` columns wide, titled `label`."
  [label text width]
  (let [box-w   (max 4 width)
        inner-w (max 1 (- box-w 4))
        fill-n  (max 0 (- box-w 4 (count label) 1))
        top     (str (paint :border "┌─ ") (paint :muted label)
                     (paint :border (str " " (apply str (repeat fill-n "─")) "┐")))
        bot     (paint :border (str "└" (apply str (repeat (- box-w 2) "─")) "┘"))
        side    (paint :border "│")
        lines   (when (seq (str text))
                  (mapcat (fn [line]
                            (let [wrapped (wrap/wrap-text line inner-w)]
                              (mapv (fn [l]
                                      (let [pad (apply str (repeat (max 0 (- inner-w (theme/width l))) " "))]
                                        (str side " " l pad " " side)))
                                    wrapped)))
                          (str/split-lines (str text))))]
    (vec (concat [top] lines [bot]))))

;; --- Blocks: a bar along their lines ---
;;
;; Tool calls, reasoning and hooks run along a bar coloured by what they are
;; and how they're doing, as the other ECA clients draw them (eca-emacs' bars,
;; the webview's cards), after a chevron telling they expand: › collapsed, ⌄
;; expanded. The label follows the bar and a space, as in eca-emacs in a
;; terminal; content goes one column further in, along the bar. The bar tells
;; a tool call succeeded, failed or waits for approval: no ✓ or ✗.

(def ^:private bar-glyph "▍")

(def ^:private label-indent
  "Columns before a block's label: chevron, bar, space."
  3)

(def content-indent
  "Columns before a block's content: one further in than its label."
  4)

(defn- subagent?
  "A tool call running a sub-agent: its `subagent` details, its steps, or the
  native tool's name before those arrive (`eca-cli.chat/spawn-call?`)."
  [item]
  (boolean (or (:subagent-chat-id item) (seq (:sub-items item))
               (and (= "spawn_agent" (:name item)) (contains? #{nil "eca"} (:server item))))))

(defn bar-role
  "The role colouring the bar along `item`, as eca-emacs and the webview
  colour it: a tool call by its state (prepared or running, waiting for
  approval, succeeded, failed or rejected); a sub-agent in its own colour
  whatever its tool calls do, unless it failed; reasoning and hooks in the
  colour of their label, a hook that failed in red."
  [item]
  (let [failed? (or (= :rejected (:state item))
                    (and (= :called (:state item)) (boolean (:error? item))))]
    (case (:type item)
      :thinking :bar-reason
      :hook     (if (= :failed (:status item)) :bar-error :bar-hook)
      :user     :user-bar
      (cond
        failed?                   :bar-error
        (subagent? item)          :bar-subagent
        (= :called (:state item)) :bar-success
        (= :run (:state item))    :bar-pending
        :else                     :bar-running))))

(defn label-role
  "The role of a tool call's label, as eca-emacs colours it: green, the
  colour of function names, whatever its state (its bar tells that); a
  sub-agent's in its bar's colour, bold while it waits for approval."
  [item]
  (cond-> [(if (subagent? item) :bar-subagent :tool-label)]
    (= :run (:state item)) (conj :bold)))

(defn expandable?
  "Whether `item`'s block has content to show expanded, which its chevron
  tells: a tool call's arguments, output, diff, command or steps, a
  thought's text, a hook's output."
  [item]
  (let [some-text? #(not (str/blank? (str %)))]
    (case (:type item)
      :thinking  (some-text? (:text item))
      :hook      (some-text? (:out-text item))
      :tool-call (boolean (or (some-text? (:args-text item)) (some-text? (:out-text item)) (:edit item)
                              (get-in item [:arguments :command]) (seq (:sub-items item))))
      false)))

(defn- focus-text
  "`s` highlighted, readable on dark and light terminals alike (reverse video
  of a mid grey), just the text, not the rest of the row."
  [s]
  (paint :focus (theme/strip-ansi s)))

(defn- along
  "What a block's further lines start with: its bar, in `role`, under the
  first line's, then the column of its label."
  [role]
  (str " " (paint role bar-glyph) " "))

(defn content-prefix
  "What the content lines of `item`'s block start with: its bar, then one
  column further in than its label. An approval's keys line takes it too."
  [item]
  (str (along (bar-role item)) " "))

(defn- block-lines
  "A block's lines along its bar: `label-rows`, the first after its chevron
  (when it expands) and its bar; then `content-rows`, one column further in;
  then `nested` rows, the blocks of a sub-agent with their own bar after
  this one, in the column of the label. Blank rows keep just the bar. A
  focused block has its first row highlighted, chevron and bar aside."
  [item label-rows content-rows nested]
  (let [role    (bar-role item)
        bar     (str " " (paint role bar-glyph))
        line    (fn [prefix row] (if (str/blank? (theme/strip-ansi row)) bar (str prefix row)))
        chevron (if (expandable? item) (paint :chevron (if (:expanded? item) "⌄" "›")) " ")
        head    (cond-> (str (first label-rows)) (:focused? item) focus-text)]
    (vec (concat [(str chevron (paint role bar-glyph) " " head)]
                 (map #(line (along role) %) (rest label-rows))
                 (map #(line (content-prefix item) %) content-rows)
                 (map #(line (along role) %) nested)))))

(defn- running-mark
  "The mark a tool call being prepared or running ends its label with: the
  only state its bar doesn't tell on its own, as in eca-emacs."
  [item]
  (when (#{:preparing :running} (:state item))
    (paint (bar-role item) " ◌")))

(def ^:private diff-max-lines 500)

(defn render-diff
  "Colourise a server-computed unified-diff string into display lines.
  Input is the normalized `:edit` map (see `eca-cli.chat/Edit`); only `:diff`
  is read here. Each line is coloured by its leading character: `-` removed
  and `+` added (red and green, or on red and green tints once the
  terminal's background is known, the sign keeping its colour), `@@` cyan
  (hunk header), everything else grey (context). No hunk computation — the
  server already chose the context.
  Lines flow through the ANSI/CJK-aware `wrap-text` at `width`. Diffs over 500
  rendered lines are clipped with a `[truncated]` footer. Cost is bounded in
  BOTH dimensions — total diff size and per-line length — so this stays O(1) in
  the size of the underlying edit even though `render-item-lines` re-runs it on
  every ~50ms render tick while an edit awaits approval."
  [{:keys [diff]} width]
  (let [inner-w  (max 1 width)
        ;; Clamp each source line before wrapping. wrap-text's hard-break is
        ;; super-linear per line, and the diff-max-lines cap can't short-circuit
        ;; within a single line — so one pathological newline-free line (a
        ;; minified asset, a huge base64 blob) would hang the render loop. Cap
        ;; at a few visual rows' worth of chars; the tail is elided.
        line-cap (* 4 inner-w)
        ;; Bound total work BEFORE the eager `str/split-lines` (which fully
        ;; materializes a String[] — the lazy `take` below can't short-circuit
        ;; it). At most (diff-max-lines+1) lines of (line-cap+1) chars can ever
        ;; survive truncation, so scanning past that prefix is pure waste. This
        ;; keeps a huge server diff from re-splitting megabytes every tick.
        budget   (* (inc diff-max-lines) (inc line-cap))
        raw      (str diff)
        clamped  (if (> (count raw) budget) (subs raw 0 budget) raw)
        styled   (mapcat
                  (fn [line]
                    (let [line (if (> (count line) line-cap)
                                 (str (subs line 0 line-cap) "…")
                                 line)
                          [role mark] (cond
                                        (str/starts-with? line "@@") [:diff-hunk]
                                        (str/starts-with? line "+")  [:diff-add :diff-add-mark]
                                        (str/starts-with? line "-")  [:diff-del :diff-del-mark]
                                        :else                        [:diff-ctx])]
                      (map-indexed (fn [i row]
                                     (if (and mark (zero? i) (seq row))
                                       (str (paint [role mark] (subs row 0 1)) (paint role (subs row 1)))
                                       (paint role row)))
                                   (wrap/wrap-text line inner-w))))
                  (str/split-lines clamped))
        ;; Realize at most one line past the cap — `styled` is lazy, so this
        ;; short-circuits wrapping on huge diffs instead of forcing the whole body.
        head    (vec (take (inc diff-max-lines) styled))]
    (if (> (count head) diff-max-lines)
      (conj (subvec head 0 diff-max-lines)
            (paint :diff-hunk "[truncated]"))
      head)))

(defn prefixed
  "`first-prefix` before the first line, `rest-prefix` before the others."
  [lines first-prefix rest-prefix]
  (if (seq lines)
    (into [(str first-prefix (first lines))] (map #(str rest-prefix %)) (rest lines))
    []))

(declare render-item-lines)

(defn remember-keys
  "What an approve & remember saves for a tool call: nil for most tools (the
  whole tool), the shell commands not remembered yet for a shell call (its
  `:shell` breakdown, see `eca-cli.chat/content->shell`). An empty vector
  means there's nothing left to remember."
  [tool]
  (when-let [shell (:shell tool)]
    (->> (:commands shell)
         (keep (fn [{:keys [approval-key remembered?]}]
                 (when (and approval-key (not remembered?)) approval-key)))
         distinct
         vec)))

(defn- shell-lines
  "A shell call as the command it runs. While it waits for approval
  (`:approval?`), or when it chains several commands, each command follows,
  coloured by what an approve & remember does with it: remembered already
  (green), would be remembered (yellow), or always asks. `width` columns,
  as content of the block."
  [item width]
  (let [raw        (str (get-in item [:arguments :command]))
        cmds       (get-in item [:shell :commands])
        pending?   (:approval? item)
        role-of    (fn [{:keys [approval-key remembered?]}]
                     (cond (nil? approval-key) nil
                           remembered?         :success
                           pending?            :warning))
        inner-w    (max 1 (- width 2))
        always?    (some #(nil? (:approval-key %)) cmds)
        breakdown? (or (> (count cmds) 1) (and pending? always?))
        raw-role   (when (= 1 (count cmds)) (role-of (first cmds)))
        cmd-lines  (fn [{:keys [command args approval-key remembered?] :as c}]
                     (let [note  (cond (and pending? (nil? approval-key)) "(always asks)"
                                       remembered?                        "(remembered)")
                           lines (-> (mapv #(paint (role-of c) %)
                                           (wrap/wrap-text (str/join " " (cons command args))
                                                           (max 1 (- inner-w 2))))
                                     (prefixed (str "  " (paint :muted "↳") " ") "    "))
                           last' (str (peek lines) "  " (paint :muted note))]
                       (cond
                         (nil? note)                  lines
                         (<= (theme/width last') width) (conj (pop lines) last')
                         :else                        (conj lines (str "    " (paint :muted note))))))]
    (vec (concat
           (prefixed (mapv #(paint raw-role %) (wrap/wrap-text raw inner-w))
                     (str (paint :muted "$") " ") "  ")
           (when breakdown? (mapcat cmd-lines cmds))
           (when-let [wd (get-in item [:arguments :working_directory])]
             [(paint :muted (str "in " wd))])
           (when (get-in item [:shell :background?])
             [(paint :muted "runs in the background")])))))

(defn shell-result
  "A shell call's output split as the server writes it (`Exit code: N`, then
  `Stderr:` and `Stdout:` sections): `{:exit :stderr :stdout}`. Output in any
  other form (a timeout, a background job started) is all `:stdout`. Nil when
  there is none."
  [text]
  (when (seq (str text))
    (if-let [[_ code err out] (re-matches #"(?s)Exit code: (-?\d+)(?:\nStderr:\n(.*?))?(?:\nStdout:\n(.*))?"
                                          (str text))]
      {:exit (parse-long code) :stderr err :stdout out}
      {:stdout (str text)})))

(defn- shell-output-text
  "A shell call's output without the server's section headers."
  [{:keys [stderr stdout]}]
  (not-empty (str/join "\n" (remove str/blank? [stderr stdout]))))

(defn- strip-cd-prefix
  "`cmd` without a leading `cd <working dir> && `: noise, as the call runs there."
  [cmd]
  (let [cwd (System/getProperty "user.dir")]
    (if-let [[m path] (re-find #"^cd\s+(\S+)\s*(?:&&|;)\s*" cmd)]
      (if (= path cwd) (subs cmd (count m)) cmd)
      cmd)))

(def ^:private shell-command-max-lines 3)
(def ^:private shell-preview-max-lines 3)

(defn- shell-preview-lines
  "Claude Code style: the first lines of the output under a `⎿`, each kept to
  one row of `width` columns, then how many more there are. Stderr is red
  when the call failed."
  [{:keys [stderr stdout exit]} width]
  (let [failed? (and exit (not (zero? exit)))
        clean   (fn [s] (-> (theme/strip-ansi s) (str/replace "\t" "  ") str/trimr))
        lines   (concat (map (fn [l] [(if failed? :error :muted) l])
                             (some-> stderr not-empty str/split-lines))
                        (map (fn [l] [:muted l])
                             (some-> stdout not-empty str/split-lines)))
        lines   (vec (drop-while #(str/blank? (second %)) lines))
        lines   (loop [ls lines] (if (and (seq ls) (str/blank? (second (peek ls)))) (recur (pop ls)) ls))
        shown   (take shell-preview-max-lines lines)
        more    (- (count lines) (count shown))
        inner-w (max 1 (- width 2))
        rows    (if (seq shown)
                  (mapv (fn [[role l]]
                          (let [l (clean l)]
                            (paint role (if (> (theme/width l) inner-w) (aw/truncate l inner-w :tail "…") l))))
                        shown)
                  [(paint :muted "(no output)")])
        rows    (cond-> rows
                  (pos? more) (conj (paint :muted (str "… +" more (if (= 1 more) " line" " lines")
                                                       " (ctrl+o to view)"))))]
    (prefixed rows (str (paint :muted "⎿") " ") "  ")))

(defn- steps-badge [item]
  (when (seq (:sub-items item))
    (paint :muted (str "  ▸ " (count (:sub-items item)) " steps"))))

(defn- shell-collapsed-rows
  "A collapsed shell call, as Claude Code shows it: the whole command (up to
  a few rows, its line breaks kept) as its label, then a preview of its
  output as its content: [label-rows content-rows]. A failed call says its
  exit code; a background one says so."
  [item duration width]
  (let [cmd      (strip-cd-prefix (str/trim (str (get-in item [:arguments :command]))))
        inner-w  (max 1 (- width label-indent 2))
        rows     (mapcat #(wrap/wrap-text % inner-w) (str/split-lines cmd))
        clipped? (> (count rows) shell-command-max-lines)
        rows     (cond-> (vec (take shell-command-max-lines rows))
                   clipped? (update (dec shell-command-max-lines)
                                    #(let [l (str/trimr %)]
                                       (str (if (>= (theme/width l) inner-w)
                                              (aw/truncate l (dec inner-w) :tail "")
                                              l)
                                            "…"))))
        rows     (mapv #(paint (label-role item) %) rows)
        res      (shell-result (:out-text item))
        exit     (:exit res)
        suffix   (str (when (and exit (not (zero? exit))) (paint :error (str "  exit " exit)))
                      (when (get-in item [:shell :background?]) (paint :muted "  · background"))
                      (steps-badge item)
                      (or duration ""))
        labels   (prefixed rows (str (paint :muted "$") " ") "  ")
        last'    (str (peek labels) suffix)
        labels   (cond
                   (str/blank? (theme/strip-ansi suffix))           labels
                   (<= (+ label-indent (theme/width last')) width)  (conj (pop labels) last')
                   :else                                            (conj labels (str "  " (str/triml suffix))))]
    [labels
     (case (:state item)
       :called   (shell-preview-lines res (- width content-indent))
       :running  [(str (paint :muted "⎿") " " (paint :muted "running…"))]
       :rejected [(str (paint :muted "⎿") " " (paint :muted "rejected"))]
       nil)]))

(defn display-path
  "`path` as shown above a diff: relative to the working directory when inside
  it, else with the home directory abbreviated to `~`."
  [path]
  (let [path (str path)
        cwd  (System/getProperty "user.dir")]
    (if (and (seq cwd) (str/starts-with? path (str cwd "/")))
      (subs path (inc (count cwd)))
      (paths/home-relative path))))

(defn- file-name [path]
  (some-> path str not-empty (str/replace #"/+$" "") (str/split #"/") last not-empty))

(defn edit-label
  "What a file change shows next to its summary, as eca-emacs does: the file
  name, then `+added −removed`. Nil without an edit."
  [edit]
  (when edit
    (str (some->> (file-name (:path edit)) (paint :accent) (str " "))
         " " (paint :diff-add-mark (str "+" (or (:lines-added edit) 0)))
         " " (paint :diff-del-mark (str "−" (or (:lines-removed edit) 0))))))

(defn- tool-call-lines
  "A tool call along its bar. Collapsed, its label: its summary, a file
  change's file and line counts, the answer to a question it asked, a
  sub-agent's steps, how long it took. Expanded, its name and summary, then
  its diff, its command and output, or its arguments and output, and a
  sub-agent's blocks."
  [item width]
  (let [name     (:name item)
        summary  (or (:summary item) name)
        edit     (:edit item)
        duration (some->> (format-duration (:total-ms item)) (str "  ") (paint :muted))
        inner-w  (max 1 (- width content-indent))
        shell?   (and (:shell item) (get-in item [:arguments :command]))]
    (cond
      (:expanded? item)
      (let [header (str (paint :bold name) "  " (paint (label-role item) summary) (or (edit-label edit) "")
                        (steps-badge item) (or duration "") (or (running-mark item) ""))
            body   (cond
                     edit
                     (concat
                       (when (seq (str (:path edit)))
                         (map #(paint :accent %) (wrap/wrap-text (display-path (:path edit)) inner-w)))
                       (render-diff edit inner-w))

                     shell?
                     (let [res  (shell-result (:out-text item))
                           exit (:exit res)]
                       (concat (shell-lines item inner-w)
                               (when res
                                 (render-box (if (and exit (not (zero? exit)))
                                               (str "Output · exit " exit)
                                               "Output")
                                             (or (shell-output-text res) "(no output)")
                                             inner-w))))

                     :else
                     (concat
                       (when (:args-text item)
                         (render-box "Arguments" (:args-text item) inner-w))
                       (when (:out-text item)
                         (render-box "Output" (:out-text item) inner-w))))
            nested (mapcat #(render-item-lines % (max 1 (- width label-indent))) (:sub-items item))]
        (block-lines item [header] body nested))

      shell?
      (let [[labels content] (shell-collapsed-rows item duration width)]
        (block-lines item labels content nil))

      :else
      (let [;; A question it asked the user (ask_user), answered.
            answer (cond
                     (:cancelled? item)     (paint :muted "  ✗ cancelled")
                     (some? (:answer item)) (str "  " (paint :success "→") " "
                                                 (let [a (str/replace (str (:answer item)) #"\s+" " ")]
                                                   (if (> (count a) 60) (str (subs a 0 59) "…") a))))
            label  (paint (label-role item) summary)]
        (block-lines item
                     [(str label (or (edit-label edit) "") (or answer "") (steps-badge item)
                           (or duration "") (or (running-mark item) ""))]
                     nil nil)))))

(defn- thinking-lines
  "Reasoning along its bar, in the colour of its label: `Thinking…`, then
  `Thought for 3s`; expanded, its text."
  [item width]
  (let [label (if (= :thought (:status item))
                (str "Thought" (some->> (format-duration (:total-ms item)) (str " for ")))
                "Thinking…")
        body  (when (and (:expanded? item) (seq (:text item)))
                (mapcat #(map (fn [l] (paint :thinking l))
                              (wrap/wrap-text % (max 1 (- width content-indent))))
                        (str/split-lines (:text item))))]
    (block-lines item [(paint :thinking label)] body nil)))

(defn- hook-lines
  "A hook along its bar: its name, in its bar's colour as eca-emacs has
  it, and how it went; expanded, its output."
  [item width]
  (let [status (:status item)
        label  (case status :running "running…" :ok "ok" :failed "failed" "…")
        body   (when (and (:expanded? item) (seq (str (:out-text item))))
                 (render-box "Output" (:out-text item) (max 4 (- width content-indent))))]
    (block-lines item [(str (paint :bar-hook (:name item)) "  " (paint (if (= :failed status) :error :muted) label))]
                 body nil)))

(defn question-lines
  "A question's text (`eca-cli.question`), rendered as markdown."
  [text width]
  (vec (markdown/render (str text) (max 1 width))))

(defn- question-item-lines
  "`? question` then the answer, `cancelled`, or that it waits."
  [item width]
  (vec (concat
         (prefixed (question-lines (:question item) (- width 2)) (str (paint :accent-bold "?") " ") "  ")
         (cond
           (:cancelled? item)     [(str "  " (paint :muted "✗ cancelled"))]
           (some? (:answer item)) (prefixed (wrap/wrap-text (:answer item) (max 1 (- width 4)))
                                            (str "  " (paint :success "→") " ") "    ")
           :else                  [(str "  " (paint :muted "waiting for your answer…"))]))))

(defn- image-lines
  "An image the agent produced: its kind, size and where it was saved, the
  image itself between them where the terminal shows images
  (`eca-cli.graphics`), or what would let it, inside tmux."
  [item width]
  (let [kind (some-> (:media-type item) (str/replace #"^image/" ""))
        size (when-let [b (:bytes item)]
               (if (< b 1024) (str b " B") (str (Math/round (/ b 1024.0)) " KB")))
        head (str (paint :accent "▣") " " (paint :bold "image")
                  (some->> (not-empty (str/join " · " (remove nil? [kind size]))) (str "  ") (paint :muted)))
        note (fn [role text] (map #(str "  " (paint role %)) (wrap/wrap-text text (max 1 (- width 2)))))]
    (if-let [path (:path item)]
      (vec (concat [head]
                   (some-> (graphics/placement item width) graphics/rows)
                   (note :md-url path)
                   (when-let [hint (and (= "image/png" (:media-type item)) (:hint graphics/*support*))]
                     (note :muted hint))))
      [head (str "  " (paint :error (str "couldn't save it: " (:error item))))])))

(defn- flag-lines
  "A flag (checkpoint) as a rule across the chat: `── ⚑ text ─────`."
  [item width]
  (let [w     (max 8 width)
        label (str " ⚑ " (:text item) " ")
        label (if (> (theme/width label) (- w 4)) (str (subs label 0 (max 1 (- w 6))) "… ") label)
        fill  (max 0 (- w 2 (theme/width label)))]
    [(str (paint :accent "──") (paint :accent-bold label) (paint :accent (apply str (repeat fill "─"))))]))

(def ^:private railed
  "Item types drawn along a bar, which highlight their focus themselves,
  their bar aside."
  #{:user :tool-call :thinking :hook})

(defn render-item-lines [item width]
  (let [lines
        (case (:type item)
          :user
          ;; The bar of blocks along the message, in their bar's column, as
          ;; the other ECA clients mark user turns, on a background tinted
          ;; from its colour across the rows, as eca-emacs has it
          ;; (`theme/band`). The text stops short of the last column, which
          ;; the live region leaves plain (`eca-cli.render/fill-erase`).
          ;; Blank lines frame it.
          (let [body (markdown/render (:text item) (max 1 (- width label-indent 1)) {:at-refs? true})
                rows (vec (if (seq body) body [""]))
                rows (cond-> rows (:focused? item) (update 0 focus-text))
                bar  (str " " (paint :user-bar bar-glyph))]
            (-> [""]
                (into (map #(theme/band :user-band (if (str/blank? (theme/strip-ansi %)) bar (str bar " " %))))
                      rows)
                (conj "")))

          (:assistant-text :streaming-text)
          ;; From the first column, no marker, as eca-emacs: the bars of
          ;; blocks and user messages tell the rest apart.
          (vec (markdown/render (:text item) (max 1 width)))

          :server-note
          ;; The server's own messages (command output such as /context,
          ;; notices): markdown in the system colour, marked apart from the
          ;; assistant's reply. Its line breaks are kept, so grids and
          ;; aligned columns stay as laid out.
          (prefixed (markdown/render (:text item) (max 1 (- width 2)) {:base :server-note})
                    (str (paint :server-note "•") " ") "  ")

          :turn-usage
          ;; What the turn used, right under its answer (see
          ;; `eca-cli.view/separated?`): muted, aligned with the answer's text.
          (if-let [text (turn-usage-text item)]
            (mapv #(paint :muted %) (wrap/wrap-text text (max 1 width)))
            [])

          :tool-call (tool-call-lines item width)
          :thinking  (thinking-lines item width)
          :hook      (hook-lines item width)
          :question  (question-item-lines item width)
          :flag      (flag-lines item width)
          :image     (image-lines item width)
          :welcome   (welcome/render item width)

          :url
          (let [inner-w (max 1 (- width 2))]
            (vec (concat (prefixed (wrap/wrap-text (str (or (not-empty (:title item)) (:url item))) inner-w)
                                   (str (paint :accent "↗") " ") "  ")
                         (when (seq (:title item))
                           (map #(str "  " (paint :md-url %)) (wrap/wrap-text (str (:url item)) inner-w))))))

          :system
          ;; "⚠ " = 2 cols → inner budget = width - 2. Callers sometimes
          ;; include the ⚠ themselves; don't print it twice. `:level :info`
          ;; is for notes that aren't warnings (e.g. /help).
          (let [text (str/replace-first (str (:text item)) #"^⚠\s*" "")
                icon (if (= :info (:level item)) (paint :accent "•") (paint :warning "⚠"))]
            (prefixed (wrap/wrap-text text (max 1 (- width 2))) (str icon " ") "  "))

          [])]
    (if (and (:focused? item) (seq lines) (not (railed (:type item))))
      ;; The first line with something on it.
      (let [i (or (first (keep-indexed #(when-not (str/blank? (theme/strip-ansi %2)) %1) lines)) 0)]
        (assoc (vec lines) i (focus-text (nth lines i))))
      lines)))

(defn copy-text
  "What copying a block (`y` in the transcript) takes: a message's or
  thought's text, an edit's diff, a shell call's command and output, another
  tool call's output (its arguments when it has none). Nil when empty."
  [item]
  (not-empty
    (str/trim
      (str
        (case (:type item)
          (:user :assistant-text :server-note :thinking) (:text item)
          :hook (:out-text item)
          :tool-call
          (cond
            (:edit item) (get-in item [:edit :diff])

            (and (:shell item) (get-in item [:arguments :command]))
            (let [out (some-> (shell-result (:out-text item)) shell-output-text)]
              (str "$ " (strip-cd-prefix (str/trim (str (get-in item [:arguments :command]))))
                   (when out (str "\n" out))))

            :else (or (not-empty (:out-text item)) (:args-text item)))
          nil)))))
