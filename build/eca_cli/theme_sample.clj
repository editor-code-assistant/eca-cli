(ns eca-cli.theme-sample
  "A sample chat screen drawn with eca-cli's real renderers, every colour
  role in it: a prompt with a file reference, a thought, tool calls in every
  state their bar tells (a read, a failed fetch, an expanded edit, a shell
  command, a sub-agent; in a turn still running, a search running and a
  file waiting for approval), an answer in markdown (headings, bold, inline
  code, a link, lists, code blocks, a quote, a table), what the turn used,
  then the prompt and the status line. For `bb theme`
  (`eca-cli.theme-preview`).

  Only long-standing public renderers are used, so the same sample draws
  with any version of eca-cli: before/after comparisons."
  (:require [eca-cli.theme :as theme]
            [eca-cli.view :as view]
            [eca-cli.view.status :as status]))

(def width 100)

(def ^:private answer
  (str "## Retries with backoff\n\n"
       "`fetch` now retries **transient failures** up to 3 times, waiting longer each time, "
       "as [the http-client docs](https://github.com/babashka/http-client) suggest.\n\n"
       "- **Retried:** timeouts and `5xx` responses\n"
       "- **Not retried:** `4xx`, which a second try won't change\n\n"
       "### How it works\n\n"
       "```clojure\n"
       "(defn fetch\n"
       "  \"GETs `url`, retrying transient failures.\"\n"
       "  [url & {:keys [retries] :or {retries 3}}]\n"
       "  (loop [attempt 1]\n"
       "    (let [res (http/get url {:timeout 5000 :throw false})]\n"
       "      (if (and (retry? res) (< attempt retries))\n"
       "        (do (Thread/sleep (* 200 attempt)) ; back off\n"
       "            (recur (inc attempt)))\n"
       "        (:body res)))))\n"
       "```\n\n"
       "> The tests stub `http/get`, so they never hit the network.\n\n"
       "| Failure | Retried |\n|---|---|\n| timeout | yes |\n| 503 | yes |\n| 404 | no |\n\n"
       "Run them with:\n\n"
       "```bash\n"
       "bb test --focus my-app.http-test | tee test.log\n"
       "```"))

(def ^:private diff
  (str "@@ -4,4 +4,10 @@\n"
       " (defn fetch\n"
       "-  \"GETs `url`, returning the response body.\"\n"
       "-  [url]\n"
       "-  (:body (http/get url {:timeout 5000})))\n"
       "+  \"GETs `url`, retrying transient failures.\"\n"
       "+  [url & {:keys [retries] :or {retries 3}}]\n"
       "+  (loop [attempt 1]\n"
       "+    (let [res (http/get url {:timeout 5000 :throw false})]\n"
       "+      (if (and (retry? res) (< attempt retries))\n"
       "+        (recur (inc attempt))\n"
       "+        (:body res)))))"))

(def items
  [{:type :user :text "Add retries with backoff to fetch in @src/my_app/http.clj"}
   {:type :thinking :status :thought :total-ms 3200 :text "The client throws on timeouts…"}
   {:type :tool-call :state :called :name "read_file" :summary "Reading http.clj" :total-ms 40
    :args-text "{\"path\":\"src/my_app/http.clj\"}" :out-text "(ns my-app.http …)"}
   {:type :tool-call :state :called :error? true :name "fetch" :summary "Fetching example.com/status"
    :args-text "{\"url\":\"https://example.com/status\"}" :out-text "Connection refused"}
   {:type :tool-call :state :called :name "edit_file" :summary "Editing" :expanded? true
    :edit {:path "src/my_app/http.clj" :diff diff :lines-added 7 :lines-removed 3}}
   {:type :tool-call :state :called :name "shell_command" :summary "bb test" :total-ms 4100
    :arguments {:command "bb test"}
    :shell {:commands [{:command "bb" :args ["test"]}]}
    :out-text (str "Exit code: 0\nStdout:\n"
                   "Testing my-app.http-test\n"
                   "Ran 4 tests containing 9 assertions.\n"
                   "0 failures, 0 errors.\n")}
   {:type :tool-call :state :called :name "spawn_agent" :summary "explorer: who calls fetch"
    :subagent-chat-id "sub-1" :total-ms 9100 :args-text "{\"agent\":\"explorer\"}"
    :sub-items [{:type :tool-call :state :called :name "grep" :summary "Searching: fetch"}
                {:type :assistant-text :text "Only `my-app.core/-main` calls it."}]}
   {:type :assistant-text :text answer}
   {:type :turn-usage :model "anthropic/claude-sonnet-4-5" :total-ms 14200
    :output-tokens 1300 :tps 87 :cost "0.04"}
   {:type :user :text "Now add a test for the retry path"}
   {:type :thinking :status :thinking}
   {:type :tool-call :state :running :name "grep" :summary "Searching: retry?"
    :args-text "{\"pattern\":\"retry?\"}"}
   {:type :tool-call :state :run :name "write_file" :summary "Creating test/my_app/http_test.clj"
    :args-text "{\"path\":\"test/my_app/http_test.clj\"}"}])

(def state
  "What the status line reads."
  {:width            width
   :selected-agent   "code"
   :selected-model   "anthropic/claude-sonnet-4-5"
   :selected-variant "high"
   :chat-title       "Retries with backoff"
   :trust            false
   :opts             {:workspace "/home/me/dev/my-app"}
   :usage            {:sessionTokens 52900
                      :sessionCost   "0.21"
                      :autoCompactPercentage 75
                      :contextBreakdown
                      {:usedTokens 52900 :contextLimit 200000 :freeColor "#5c6370"
                       :categories [{:name "System prompt" :tokens 9000 :color "#61afef"}
                                    {:name "Rules" :tokens 2500 :color "#c678dd"}
                                    {:name "Tool definitions" :tokens 12000 :color "#e8924a"}
                                    {:name "Tool calls" :tokens 14000 :color "#e06c75"}
                                    {:name "Conversation" :tokens 15400 :color "#98c379"}]}}})

(defn lines
  "The sample screen's lines, drawn for the current colour profile."
  []
  (vec (concat (:lines (view/rebuild-chat-lines items "" width))
               [(view/divider width)
                (str (theme/paint :prompt "> ") (theme/paint {:reverse true} " "))
                (view/divider width)
                (status/render state 1700000000)])))
