(ns eca-cli.view.blocks-test
  (:require [clojure.string]
            [clojure.test :refer [deftest is testing]]
            [eca-cli.graphics :as graphics]
            [eca-cli.theme :as theme]
            [eca-cli.view.blocks :as blocks]))

(deftest bar-role-test
  (testing "a tool call's bar tells its state, as in eca-emacs and the webview"
    (is (= :bar-running (blocks/bar-role {:type :tool-call :state :preparing})))
    (is (= :bar-running (blocks/bar-role {:type :tool-call :state :running})))
    (is (= :bar-pending (blocks/bar-role {:type :tool-call :state :run})))
    (is (= :bar-success (blocks/bar-role {:type :tool-call :state :called})))
    (is (= :bar-error (blocks/bar-role {:type :tool-call :state :called :error? true})))
    (is (= :bar-error (blocks/bar-role {:type :tool-call :state :rejected}))))
  (testing "a sub-agent keeps its colour whatever its tool calls do, unless it fails"
    (is (= :bar-subagent (blocks/bar-role {:type :tool-call :state :running :subagent-chat-id "s"})))
    (is (= :bar-subagent (blocks/bar-role {:type :tool-call :state :called
                                           :sub-items [{:type :tool-call :state :called :error? true}]})))
    (is (= :bar-subagent (blocks/bar-role {:type :tool-call :state :preparing :name "spawn_agent"}))
        "before its details arrive")
    (is (= :bar-error (blocks/bar-role {:type :tool-call :state :called :error? true :subagent-chat-id "s"}))))
  (testing "reasoning and hooks: the colour of their label; a failed hook red"
    (is (= :bar-reason (blocks/bar-role {:type :thinking})))
    (is (= :bar-hook (blocks/bar-role {:type :hook :status :ok})))
    (is (= :bar-error (blocks/bar-role {:type :hook :status :failed})))))

(defn- plain [lines] (mapv theme/strip-ansi lines))

(deftest label-colours-test
  (testing "a tool call's label is green whatever its state, as eca-emacs': its bar tells the state"
    (is (= [:tool-label] (blocks/label-role {:type :tool-call :state :called})))
    (is (= [:tool-label] (blocks/label-role {:type :tool-call :state :called :error? true})))
    (is (= [:tool-label :bold] (blocks/label-role {:type :tool-call :state :run})) "bold while it waits")
    (is (= {:fg 2} (theme/style-of :tool-label))))
  (testing "a sub-agent's, in the colour of its bar"
    (is (= [:bar-subagent] (blocks/label-role {:type :tool-call :state :running :subagent-chat-id "s"})))
    (is (clojure.string/includes?
          (first (blocks/render-item-lines {:type :tool-call :state :called :name "spawn_agent"
                                            :summary "explorer" :subagent-chat-id "s"} 80))
          (theme/paint :bar-subagent "explorer"))))
  (testing "a failed call: red bar, green label"
    (let [[line] (blocks/render-item-lines {:type :tool-call :state :called :error? true :summary "Fetching x"} 80)]
      (is (clojure.string/includes? line (theme/paint :bar-error "▍")))
      (is (clojure.string/includes? line (theme/paint :tool-label "Fetching x")))))
  (testing "expanded, its summary after its name"
    (is (clojure.string/includes?
          (first (blocks/render-item-lines {:type :tool-call :state :called :name "read_file" :summary "a.clj"
                                            :out-text "x" :expanded? true} 80))
          (str (theme/paint :bold "read_file") "  " (theme/paint :tool-label "a.clj")))))
  (testing "a shell call's command, its label, after a grey $"
    (is (= (str (theme/paint :chevron "›") (theme/paint :bar-success "▍") " "
                (theme/paint :muted "$") " " (theme/paint :tool-label "bb test"))
           (first (blocks/render-item-lines {:type :tool-call :state :called :name "shell_command"
                                             :arguments {:command "bb test"}
                                             :shell {:commands [{:command "bb" :args ["test"]}]}
                                             :out-text "Exit code: 0\nStdout:\nok"} 80)))))
  (testing "reasoning grey, label and text; a hook's name in its bar's colour"
    (let [lines (blocks/render-item-lines {:type :thinking :status :thought :total-ms 3000 :text "hmm"
                                           :expanded? true} 80)]
      (is (clojure.string/ends-with? (first lines) (theme/paint :thinking "Thought for 3s")))
      (is (clojure.string/ends-with? (second lines) (theme/paint :thinking "hmm"))))
    (is (clojure.string/includes? (first (blocks/render-item-lines {:type :hook :name "lint" :status :ok} 80))
                                  (theme/paint :bar-hook "lint")))))

(deftest block-rails-test
  (testing "chevron when it expands, the bar in its state's colour, a space, the label"
    (let [[line] (blocks/render-item-lines {:type :tool-call :state :called :summary "Reading a.clj"
                                            :args-text "{}"} 80)]
      (is (= "›▍ Reading a.clj" (theme/strip-ansi line)))
      (is (= (str (theme/paint :chevron "›") (theme/paint :bar-success "▍") " " (theme/paint :tool-label "Reading a.clj"))
             line))))
  (testing "nothing to expand: no chevron"
    (is (= [" ▍ Reading a.clj"]
           (plain (blocks/render-item-lines {:type :tool-call :state :called :summary "Reading a.clj"} 80)))))
  (testing "no ✓ or ✗, the bar tells; a call running ends with ◌ in its colour"
    (is (= [(str " " (theme/paint :bar-error "▍") " " (theme/paint :tool-label "grep"))]
           (blocks/render-item-lines {:type :tool-call :state :called :error? true :summary "grep"} 80)))
    (is (= [(str " " (theme/paint :bar-running "▍") " " (theme/paint :tool-label "grep") (theme/paint :bar-running " ◌"))]
           (blocks/render-item-lines {:type :tool-call :state :running :summary "grep"} 80))))
  (testing "expanded: ⌄, then the content along the bar, one column further in than the label"
    (let [lines (plain (blocks/render-item-lines {:type :tool-call :state :called :name "read_file"
                                                  :summary "a.clj" :out-text "hello" :expanded? true} 40))]
      (is (= "⌄▍ read_file  a.clj" (first lines)))
      (is (every? #(clojure.string/starts-with? % " ▍  ") (rest lines)))
      (is (some #(clojure.string/includes? % "│ hello") lines))
      (is (every? #(<= (theme/width %) 40) lines))))
  (testing "a sub-agent's blocks: their own bar after its own, in the column of its label"
    (is (= ["⌄▍ spawn_agent  explorer  ▸ 1 steps" " ▍  ▍ Reading b.clj"]
           (plain (blocks/render-item-lines
                    {:type :tool-call :state :called :name "spawn_agent" :summary "explorer"
                     :subagent-chat-id "s" :expanded? true
                     :sub-items [{:type :tool-call :state :called :summary "Reading b.clj"}]}
                    40)))))
  (testing "reasoning: the chevron once it has text, its text along the bar"
    (is (= [" ▍ Thinking…"] (plain (blocks/render-item-lines {:type :thinking :status :thinking} 80))))
    (is (= ["›▍ Thought for 3s"]
           (plain (blocks/render-item-lines {:type :thinking :status :thought :total-ms 3000 :text "hmm"} 80))))
    (is (= ["⌄▍ Thought" " ▍  first" " ▍" " ▍  second"]
           (plain (blocks/render-item-lines {:type :thinking :status :thought :text "first\n\nsecond"
                                             :expanded? true} 80)))
        "a blank line keeps just the bar"))
  (testing "a hook: its name and how it went, red when it failed"
    (is (= [" ▍ lint  ok"] (plain (blocks/render-item-lines {:type :hook :name "lint" :status :ok} 80))))
    (is (= ["⌄▍ lint  failed" " ▍  ┌─ Output ─────┐" " ▍  │ boom         │" " ▍  └──────────────┘"]
           (plain (blocks/render-item-lines {:type :hook :name "lint" :status :failed :out-text "boom"
                                             :expanded? true} 20))))))

(deftest render-item-lines-test
  (testing ":user item — 3 lines, the message along a coloured bar, in the blocks' bar column"
    (let [lines (blocks/render-item-lines {:type :user :text "hello"} 80)]
      (is (= ["" " ▍ hello" ""] (plain lines)))
      (is (clojure.string/starts-with? (second lines) (str " " (theme/sgr :user-bar) "▍")))))

  (testing ":user item — every wrapped line carries the bar, short of the last column; markdown applies"
    (is (= ["" " ▍ one two" " ▍ three" ""]
           (plain (blocks/render-item-lines {:type :user :text "one **two** three"} 11))))
    (is (= ["" " ▍ one" " ▍ two" ""]
           (plain (blocks/render-item-lines {:type :user :text "one two"} 10)))))

  (testing ":user item — its rows on a band tinted from the bar's colour, as eca-emacs"
    (binding [theme/*profile* {:colors theme/truecolor :polarity :dark :background [40 42 54]
                               :palette {4 [189 147 249]}}]
      (let [lines (blocks/render-item-lines {:type :user :text "hello\n\nworld"} 80)
            on    (theme/sgr :user-band)]
        (is (= ["" " ▍ hello" " ▍" " ▍ world" ""] (plain lines)))
        (is (= (theme/band :user-band (str " " (theme/paint :user-bar "▍") " hello")) (second lines)))
        (is (every? #(clojure.string/starts-with? % (str on theme/erase-line)) (subvec lines 1 4))
            "the blank line inside too")
        (is (= "" (first lines) (peek lines)) "the framing lines aren't")))
    (testing "no band where the background is unknown"
      (is (not (clojure.string/includes? (second (blocks/render-item-lines {:type :user :text "hi"} 80))
                                         theme/erase-line)))))

  (testing ":assistant-text item — from the first column, no marker"
    (let [lines (plain (blocks/render-item-lines {:type :assistant-text :text "line1\nline2"} 80))]
      (is (= ["line1" "line2"] lines))))

  (testing ":assistant-text renders markdown, across the whole width"
    (is (= ["• a" "• b"]
           (plain (blocks/render-item-lines {:type :assistant-text :text "- a\n- b"} 80))))
    (is (= ["aaaa bbbb" "cccc"]
           (plain (blocks/render-item-lines {:type :assistant-text :text "aaaa bbbb cccc"} 9)))))

  (testing ":streaming-text item — no marker either"
    (let [lines (plain (blocks/render-item-lines {:type :streaming-text :text "streaming"} 80))]
      (is (= ["streaming"] lines))))

  (testing ":tool-call with summary"
    (let [lines (blocks/render-item-lines {:type :tool-call :state :called :summary "read foo.clj"} 80)]
      (is (= 1 (count lines)))
      (is (clojure.string/includes? (first lines) "read foo.clj"))))

  (testing ":tool-call falls back to name"
    (let [lines (blocks/render-item-lines {:type :tool-call :state :called :name "read_file"} 80)]
      (is (clojure.string/includes? (first lines) "read_file"))))

  (testing ":system item"
    (let [lines (blocks/render-item-lines {:type :system :text "Connection lost"} 80)]
      (is (= 1 (count lines)))
      (is (clojure.string/includes? (first lines) "Connection lost"))
      (is (clojure.string/includes? (first lines) "⚠"))))

  (testing "unknown type"
    (is (= [] (blocks/render-item-lines {:type :unknown} 80)))))

(deftest render-item-lines-rich-test
  (testing "collapsed tool-call renders 1 line"
    (let [lines (blocks/render-item-lines
                  {:type :tool-call :state :called :name "read_file"
                   :summary "foo.clj" :expanded? false :focused? false} 80)]
      (is (= 1 (count lines)))))

  (testing "expanded tool-call with args and output renders multiple lines with content"
    (let [lines (blocks/render-item-lines
                  {:type :tool-call :state :called :name "read_file"
                   :summary "foo.clj" :args-text "{\"path\":\"foo.clj\"}"
                   :out-text "content here" :expanded? true :focused? false} 80)]
      (is (> (count lines) 1))
      (is (some #(clojure.string/includes? % "foo.clj") lines))
      (is (some #(clojure.string/includes? % "content") lines))))

  (testing "collapsed thinking renders 1 line with its chevron"
    (let [lines (blocks/render-item-lines
                  {:type :thinking :id "r1" :text "I should..."
                   :status :thought :expanded? false :focused? false} 80)]
      (is (= 1 (count lines)))
      (is (clojure.string/starts-with? (theme/strip-ansi (first lines)) "›▍"))))

  (testing "expanded thinking renders > 1 line with text content"
    (let [lines (blocks/render-item-lines
                  {:type :thinking :id "r1" :text "I should think carefully."
                   :status :thought :expanded? true :focused? false} 80)]
      (is (> (count lines) 1))
      (is (some #(clojure.string/includes? % "I should") lines))))

  (testing "collapsed hook renders 1 line with status"
    (let [lines (blocks/render-item-lines
                  {:type :hook :id "h1" :name "pre-tool"
                   :status :ok :expanded? false :focused? false} 80)]
      (is (= 1 (count lines)))
      (is (clojure.string/includes? (first lines) "pre-tool"))))

  (testing "eca__spawn_agent collapsed with sub-items shows step count"
    (let [lines (blocks/render-item-lines
                  {:type :tool-call :state :called :name "eca__spawn_agent"
                   :summary "explorer" :expanded? false :focused? false
                   :sub-items [{:type :tool-call :name "read_file" :state :called
                                :expanded? false :focused? false}]} 80)]
      (is (= 1 (count lines)))
      (is (clojure.string/includes? (first lines) "▸"))))

  (testing "eca__spawn_agent expanded renders sub-items indented"
    (let [lines (blocks/render-item-lines
                  {:type :tool-call :state :called :name "eca__spawn_agent"
                   :summary "explorer" :expanded? true :focused? false
                   :sub-items [{:type :tool-call :name "read_file" :state :called
                                :summary "foo.clj" :expanded? false :focused? false}]} 80)]
      (is (> (count lines) 1))
      (is (some #(clojure.string/starts-with? % " ▍  ▍ ") (plain (rest lines)))))))

(deftest format-duration-test
  (is (nil? (blocks/format-duration 850)) "under a second is noise")
  (is (nil? (blocks/format-duration nil)))
  (is (= "12s" (blocks/format-duration 12400)))
  (is (= "2m" (blocks/format-duration 120000)))
  (is (= "2m 5s" (blocks/format-duration 125000))))

(deftest turn-time-test
  (is (= "9.8s" (blocks/turn-time 9800)))
  (is (= "0.0s" (blocks/turn-time 0)))
  (is (= "59.9s" (blocks/turn-time 59949)))
  (is (= "1m" (blocks/turn-time 59960)) "a minute, not 60.0s")
  (is (= "1m 12s" (blocks/turn-time 72400)))
  (is (= "1h 5m" (blocks/turn-time 3900000)))
  (is (= "2h" (blocks/turn-time 7200000))))

(deftest turn-usage-lines-test
  (let [item  {:type :turn-usage :model "anthropic/claude-sonnet-4-5" :total-ms 9800
               :output-tokens 412 :input-tokens 45200 :cost "0.03"}
        lines (fn [item width] (plain (blocks/render-item-lines item width)))]
    (testing "the model, the time, the output tokens and the cost, aligned with the answer's text"
      (is (= ["claude-sonnet-4-5 · 9.8s · 412 output tokens · $0.03"] (lines item 80)))
      (is (clojure.string/includes? (first (blocks/render-item-lines item 80)) (theme/sgr :muted))))
    (testing "minutes, thousands of tokens, a model behind two providers"
      (is (= ["claude-opus-4-5 · 1m 12s · 2.4K output tokens · $1.20"]
             (lines {:type :turn-usage :model "openrouter/anthropic/claude-opus-4-5" :total-ms 72400
                     :output-tokens 2400 :cost "1.20"} 80))))
    (testing "what it lacks is left out, like the cost with a subscription; one token"
      (is (= ["gpt-5.2 · 0.4s · 1 output token"]
             (lines {:type :turn-usage :model "openai/gpt-5.2" :total-ms 400 :output-tokens 1} 80))))
    (testing "wrapped to a narrow terminal rather than cut, which loses the colours"
      (let [narrow (lines item 24)]
        (is (< 1 (count narrow)))
        (is (every? #(<= (theme/width %) 24) narrow))
        (is (= "claude-sonnet-4-5 · 9.8s" (first narrow)))))
    (testing "nothing to tell: no line"
      (is (= [] (blocks/render-item-lines {:type :turn-usage} 80))))))

(deftest activity-details-test
  (testing "a finished tool call shows how long it took"
    (is (= [" ▍ $ bb test  12s"]
           (plain (blocks/render-item-lines
                    {:type :tool-call :state :called :summary "$ bb test" :total-ms 12000} 80)))))
  (testing "a tool call awaiting approval has its summary in bold"
    (is (clojure.string/includes?
          (first (blocks/render-item-lines {:type :tool-call :state :run :summary "rm -rf"} 80))
          (str (theme/sgr [:tool-label :bold]) "rm -rf"))))
  (testing "thoughts show their duration"
    (is (= [" ▍ Thought for 3s"]
           (plain (blocks/render-item-lines {:type :thinking :status :thought :total-ms 3000} 80))))
    (is (= [" ▍ Thinking…"]
           (plain (blocks/render-item-lines {:type :thinking :status :thinking} 80)))))
  (testing "expanded tool call shows its output"
    (let [lines (plain (blocks/render-item-lines
                         {:type :tool-call :state :called :name "shell" :summary "ls"
                          :out-text "a.txt" :expanded? true} 40))]
      (is (some #(clojure.string/includes? % "Output") lines))
      (is (some #(clojure.string/includes? % "a.txt") lines)))))

(deftest url-item-test
  (is (= ["↗ ECA docs" "  https://eca.dev"]
         (plain (blocks/render-item-lines {:type :url :title "ECA docs" :url "https://eca.dev"} 80))))
  (is (= ["↗ https://eca.dev"]
         (plain (blocks/render-item-lines {:type :url :title "" :url "https://eca.dev"} 80)))))

(deftest system-item-test
  (testing "a ⚠ already in the text is not doubled"
    (is (= ["⚠ No models available"]
           (plain (blocks/render-item-lines {:type :system :text "⚠ No models available"} 80)))))
  (testing "multi-line system text keeps its indentation"
    (is (= ["⚠ Last lines:" "  │ boom"]
           (plain (blocks/render-item-lines {:type :system :text "Last lines:\n│ boom"} 80))))))

(deftest server-note-test
  (testing "the server's message keeps its lines (the /context grid), marked with • not ◆"
    (is (= ["• Context Usage"
            "  "
            "  🟦⬜  Instructions:"
            "  ⬜⬜    🟦 System prompt  648 tokens (0.1%)"]
           (plain (blocks/render-item-lines
                    {:type :server-note
                     :text "Context Usage\n\n🟦⬜  Instructions:\n⬜⬜    🟦 System prompt  648 tokens (0.1%)"}
                    80)))))
  (testing "markdown still applies, in the system colour"
    (let [[line] (blocks/render-item-lines {:type :server-note :text "**Skills**"} 80)]
      (is (= "• Skills" (theme/strip-ansi line)))
      (is (clojure.string/includes? line (theme/sgr :server-note))))))

(deftest focus-test
  (testing "the focused block's label is highlighted as one plain run, chevron and bar aside"
    (let [[line] (blocks/render-item-lines
                   {:type :tool-call :state :called :summary "read" :focused? true} 20)]
      (is (= (str " " (theme/paint :bar-success "▍") " " (theme/sgr :focus) "read" theme/reset) line)))
    (let [[line] (blocks/render-item-lines
                   {:type :thinking :status :thought :text "hmm" :focused? true} 20)]
      (is (= (str (theme/paint :chevron "›") (theme/paint :bar-reason "▍") " " (theme/paint :focus "Thought"))
             line)))))

(def ^:private ansi-red   "\033[31m")
(def ^:private ansi-green "\033[32m")
(def ^:private ansi-grey  "\033[38;5;245m")
(def ^:private ansi-cyan  "\033[36m")

(deftest render-diff-test
  (testing "each line coloured by leading character"
    (let [lines (blocks/render-diff
                  {:diff "@@ -1,2 +1,2 @@\n-removed\n+added\n unchanged"} 80)]
      (is (= 4 (count lines)))
      (is (clojure.string/starts-with? (nth lines 0) ansi-cyan))  ; hunk header, as git
      (is (clojure.string/starts-with? (nth lines 1) ansi-red))   ; removed
      (is (clojure.string/starts-with? (nth lines 2) ansi-green)) ; added
      (is (clojure.string/starts-with? (nth lines 3) ansi-grey))  ; context
      (is (clojure.string/includes? (nth lines 1) "removed"))
      (is (clojure.string/includes? (nth lines 2) "added"))))

  (testing "on a known background, changed lines are tinted and their sign keeps its colour"
    (binding [theme/*profile* {:colors 256 :polarity :dark}]
      (let [[_ del add] (blocks/render-diff {:diff "@@ -1 +1 @@\n-old\n+new"} 80)]
        (is (= (str (theme/sgr {:fg 1 :bg 52}) "-" theme/reset (theme/sgr {:bg 52}) "old" theme/reset) del))
        (is (= (str (theme/sgr {:fg 2 :bg 22}) "+" theme/reset (theme/sgr {:bg 22}) "new" theme/reset) add)))))

  (testing ">500 rendered lines truncate with a [truncated] footer"
    (let [big   (clojure.string/join "\n" (repeat 600 "+x"))
          lines (blocks/render-diff {:diff big} 80)]
      (is (= 501 (count lines)))
      (is (clojure.string/includes? (last lines) "[truncated]"))))

  (testing "truncation boundary is exact: 500 lines untouched, 501 clipped"
    (let [d500 (clojure.string/join "\n" (map #(str "+" %) (range 500)))
          d501 (clojure.string/join "\n" (map #(str "+" %) (range 501)))
          l500 (blocks/render-diff {:diff d500} 80)
          l501 (blocks/render-diff {:diff d501} 80)]
      (is (= 500 (count l500)))
      (is (not-any? #(clojure.string/includes? % "[truncated]") l500))
      (is (= 501 (count l501)))
      (is (clojure.string/includes? (last l501) "[truncated]"))))

  (testing "total diff size is bounded before split — a huge multi-line diff stays cheap"
    ;; Guards the eager str/split-lines DoS: cost must not scale with total
    ;; diff size. A million-line diff renders the same 501 lines as any large diff.
    (let [huge  (clojure.string/join "\n" (repeat 1000000 "+x"))
          lines (blocks/render-diff {:diff huge} 80)]
      (is (= 501 (count lines)))
      (is (clojure.string/includes? (last lines) "[truncated]"))))

  (testing "empty / whitespace diff handled without throwing"
    (is (vector? (blocks/render-diff {:diff ""} 80)))
    (is (vector? (blocks/render-diff {:diff "   "} 80))))

  (testing "a pathological newline-free line is length-capped (no O(n²) wrap hang)"
    (let [big   (str "+" (apply str (repeat 1000000 "x")))
          lines (blocks/render-diff {:diff big} 80)]
      ;; 4 rows of 80 cols + elision → a handful of lines, not thousands
      (is (< (count lines) 10))
      (is (clojure.string/includes? (last lines) "…")))))

(deftest render-item-lines-diff-test
  (let [edit {:path "/tmp/foo.clj" :diff "@@ -1,1 +1,1 @@\n-a\n+b"
              :lines-added 1 :lines-removed 1}]
    (testing "expanded :tool-call with :edit renders the diff (delegates to render-diff)"
      (let [lines (blocks/render-item-lines
                    {:type :tool-call :state :called :name "edit_file"
                     :summary "foo.clj" :edit edit :expanded? true :focused? false} 80)]
        (is (some #(clojure.string/includes? % "@@") lines))
        (is (some #(clojure.string/includes? % (str ansi-red "-")) lines))
        (is (some #(clojure.string/includes? % (str ansi-green "+")) lines))
        (is (every? #(clojure.string/starts-with? % " ▍  ") (plain (rest lines))) "along the bar")
        ;; fallback boxes must NOT appear
        (is (not-any? #(clojure.string/includes? % "┌─ Arguments") lines))))

    (testing "expanded :tool-call without :edit still renders arguments/output boxes"
      (let [lines (blocks/render-item-lines
                    {:type :tool-call :state :called :name "read_file"
                     :summary "foo.clj" :args-text "{\"path\":\"foo.clj\"}"
                     :out-text "content here" :expanded? true :focused? false} 80)]
        (is (some #(clojure.string/includes? % "Arguments") lines))
        (is (some #(clojure.string/includes? % "content") lines))))

    (testing "collapsed one-liner shows +N −M badge"
      (let [lines (blocks/render-item-lines
                    {:type :tool-call :state :called :name "edit_file"
                     :summary "foo.clj" :edit edit :expanded? false :focused? false} 80)]
        (is (= 1 (count lines)))
        (is (clojure.string/includes? (first lines) "+1"))
        (is (clojure.string/includes? (first lines) "−1"))))

    (testing "collapsed one-liner names the file, as eca-emacs: summary, file, +N −M"
      (let [line (theme/strip-ansi
                   (first (blocks/render-item-lines
                            {:type :tool-call :state :called :name "edit_file"
                             :summary "Editing" :edit edit :expanded? false :focused? false} 80)))]
        (is (= "›▍ Editing foo.clj +1 −1" line))))

    (testing "a new file shows +N −0 with its name"
      (let [line (theme/strip-ansi
                   (first (blocks/render-item-lines
                            {:type :tool-call :state :called :name "write_file" :summary "Creating"
                             :edit {:path "/tmp/a/new.md" :diff "+x" :lines-added 1 :lines-removed 0}} 80)))]
        (is (= "›▍ Creating new.md +1 −0" line))))

    (testing "expanded: the header names the file and the path tops the diff"
      (let [lines (plain (blocks/render-item-lines
                           {:type :tool-call :state :called :name "edit_file"
                            :summary "Editing" :edit edit :expanded? true} 80))]
        (is (= "⌄▍ edit_file  Editing foo.clj +1 −1" (first lines)))
        (is (= " ▍  /tmp/foo.clj" (second lines)))))))

(def ^:private sh {:commands [{:command "git" :args ["status"] :approval-key "git status"}]})

(defn- shell-item [m]
  (merge {:type :tool-call :state :called :name "shell_command" :summary "$ git st..." :shell sh} m))

(deftest shell-result-test
  (is (= {:exit 0 :stderr nil :stdout "a\nb"} (blocks/shell-result "Exit code: 0\nStdout:\na\nb")))
  (is (= {:exit 1 :stderr "boom" :stdout "ok"} (blocks/shell-result "Exit code: 1\nStderr:\nboom\nStdout:\nok")))
  (is (= {:exit 0 :stderr nil :stdout nil} (blocks/shell-result "Exit code: 0")))
  (is (= {:stdout "Command timed out after 10 ms"} (blocks/shell-result "Command timed out after 10 ms")))
  (is (nil? (blocks/shell-result nil))))

(deftest shell-collapsed-test
  (testing "the whole command, not the server's cropped summary, then an output preview"
    (is (= ["›▍ $ git status && git log --oneline -5  2s"
            " ▍  ⎿ one"
            " ▍    two"
            " ▍    three"
            " ▍    … +2 lines (ctrl+o to view)"]
           (plain (blocks/render-item-lines
                    (shell-item {:arguments {:command "git status && git log --oneline -5"}
                                 :out-text "Exit code: 0\nStdout:\none\ntwo\nthree\nfour\nfive"
                                 :total-ms 2300})
                    80)))))
  (testing "a `cd <working dir> &&` prefix is dropped"
    (is (= "›▍ $ ls"
           (first (plain (blocks/render-item-lines
                           (shell-item {:arguments {:command (str "cd " (System/getProperty "user.dir") " && ls")}
                                        :out-text "Exit code: 0\nStdout:\na"})
                           80))))))
  (testing "a failure says its exit code, its stderr in red"
    (let [lines (blocks/render-item-lines
                  (shell-item {:error? true :arguments {:command "bb test"}
                               :out-text "Exit code: 1\nStderr:\nboom\nStdout:\nok"})
                  80)]
      (is (= ["›▍ $ bb test  exit 1" " ▍  ⎿ boom" " ▍    ok"] (plain lines)))
      (is (clojure.string/starts-with? (first lines) (str (theme/paint :chevron "›") (theme/paint :bar-error "▍"))))
      (is (clojure.string/includes? (second lines) (str ansi-red "boom")))))
  (testing "no output, running, rejected"
    (is (= ["›▍ $ touch a" " ▍  ⎿ (no output)"]
           (plain (blocks/render-item-lines (shell-item {:arguments {:command "touch a"} :out-text "Exit code: 0"}) 80))))
    (is (= ["›▍ $ sleep 5" " ▍  ⎿ running…"]
           (plain (blocks/render-item-lines (shell-item {:state :running :arguments {:command "sleep 5"}}) 80))))
    (is (= ["›▍ $ rm -rf /" " ▍  ⎿ rejected"]
           (plain (blocks/render-item-lines (shell-item {:state :rejected :arguments {:command "rm -rf /"}}) 80)))))
  (testing "a long multi-line command keeps its lines, clipped after three rows"
    (is (= ["›▍ $ cat <<'EOF' > x" " ▍   line1" " ▍   line2…  · background" " ▍  ⎿ running…"]
           (plain (blocks/render-item-lines
                    (shell-item {:state :running :shell (assoc sh :background? true)
                                 :arguments {:command "cat <<'EOF' > x\nline1\nline2\nline3\nEOF"}})
                    40)))))
  (testing "long output lines are kept to one row"
    (let [lines (plain (blocks/render-item-lines
                         (shell-item {:arguments {:command "cat big"}
                                      :out-text (str "Exit code: 0\nStdout:\n" (apply str (repeat 200 "x")))})
                         40))]
      (is (= 2 (count lines)))
      (is (clojure.string/ends-with? (second lines) "…"))
      (is (<= (theme/width (second lines)) 40))))
  (testing "expanded: the output box drops the server's headers"
    (let [lines (plain (blocks/render-item-lines
                         (shell-item {:expanded? true :arguments {:command "bb test"}
                                      :out-text "Exit code: 1\nStderr:\nboom"})
                         60))]
      (is (some #(clojure.string/includes? % "Output · exit 1") lines))
      (is (some #(clojure.string/includes? % "boom") lines))
      (is (not-any? #(clojure.string/includes? % "Stderr:") lines)))))

(deftest copy-text-test
  (testing "messages and thoughts: their text"
    (is (= "hi there" (blocks/copy-text {:type :assistant-text :text "hi there\n"})))
    (is (= "fix it" (blocks/copy-text {:type :user :text "fix it"})))
    (is (= "hmm" (blocks/copy-text {:type :thinking :text "hmm"}))))
  (testing "an edit: its diff"
    (is (= "-a\n+b" (blocks/copy-text {:type :tool-call :edit {:path "/x" :diff "-a\n+b"}}))))
  (testing "a shell call: the command, then its output without the server's headers"
    (is (= "$ ls\nboom\na.txt"
           (blocks/copy-text (shell-item {:arguments {:command "ls"}
                                          :out-text "Exit code: 1\nStderr:\nboom\nStdout:\na.txt"}))))
    (is (= "$ ls" (blocks/copy-text (shell-item {:state :running :arguments {:command "ls"}})))))
  (testing "another tool call: its output, else its arguments"
    (is (= "content" (blocks/copy-text {:type :tool-call :out-text "content" :args-text "{}"})))
    (is (= "{\"path\":\"a\"}" (blocks/copy-text {:type :tool-call :args-text "{\"path\":\"a\"}"}))))
  (testing "nothing to copy"
    (is (nil? (blocks/copy-text {:type :thinking :text "  "})))
    (is (nil? (blocks/copy-text {:type :url :url "x"})))))

(deftest focused-message-highlight-test
  (testing "a focused user message highlights its text, not the blank line it opens with"
    (let [lines (blocks/render-item-lines {:type :user :text "hi" :focused? true} 40)]
      (is (= "" (first lines)))
      (is (= (str " " (theme/paint :user-bar "▍") " " (theme/paint :focus "hi")) (second lines))))))

(deftest display-path-test
  (let [cwd (System/getProperty "user.dir")]
    (is (= "src/a.clj" (blocks/display-path (str cwd "/src/a.clj"))))
    (is (= "/elsewhere/a.clj" (blocks/display-path "/elsewhere/a.clj")))))

(deftest image-lines-test
  (let [f    (doto (java.io.File/createTempFile "eca-cli-blocks-test" ".png") (.deleteOnExit))
        _    (with-open [out (java.io.FileOutputStream. f)]
               (.write out (byte-array (concat (map unchecked-byte [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A 0 0 0 13])
                                               (map byte "IHDR") [0 0 0 40] [0 0 0 40] [8 6 0 0 0]))))
        item {:type :image :media-type "image/png" :bytes 2048 :path (str f)}]
    (testing "where the terminal shows images: the image between its header and its path"
      (binding [graphics/*support* {:protocol :kitty :tmux? false}]
        (let [lines (blocks/render-item-lines item 80)
              p     (graphics/placement item 80)]
          (is (= [4 2] ((juxt :cols :rows) p)))
          (is (= (concat [(first lines)] (graphics/rows p) [(last lines)]) lines))
          (is (= "▣ image  png · 2 KB" (theme/strip-ansi (first lines))))
          (is (= (str "  " f) (theme/strip-ansi (last lines)))))))
    (testing "elsewhere, its header and path only"
      (is (= 2 (count (blocks/render-item-lines item 80)))))
    (testing "inside tmux keeping the protocol out, what would let it through"
      (binding [graphics/*support* {:hint "set -g allow-passthrough on in tmux to see images here"}]
        (is (= ["▣ image  png · 2 KB" (str "  " f) "  set -g allow-passthrough on in tmux to see images here"]
               (plain (blocks/render-item-lines item 80))))
        (is (= 2 (count (blocks/render-item-lines (assoc item :media-type "image/jpeg") 80)))
            "not for images it couldn't show anyway")))))
