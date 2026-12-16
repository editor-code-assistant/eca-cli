(ns eca-cli.picker
  "Picker overlay state + key dispatch (model / agent / chat / command).
  Pure transformations on a :picker map under state."
  (:require [clojure.string :as str]
            [charm.components.list :as cl]
            [charm.components.text-input :as ti]
            [charm.message :as msg]
            [eca-cli.chats :as chats]
            [eca-cli.selection :as selection]
            [eca-cli.theme :as theme]
            [eca-cli.transcript :as transcript]
            [eca-cli.view :as view]
            [eca-cli.welcome :as welcome])
  (:import [java.time Instant LocalDateTime ZoneId]
           [java.time.format DateTimeFormatter]))

(defn printable-char?
  "True when msg is a keypress carrying a single printable character (no
  Ctrl / Alt modifiers). Lives here because picker, commands, and state
  all share this guard."
  [m]
  (and (msg/key-press? m)
       (string? (:key m))
       (= 1 (count (:key m)))
       (not (:ctrl m))
       (not (:alt m))))

(defn- relative-to
  "`path` relative to the directory `root` when it's inside it, else as is."
  [path root]
  (let [prefix (when root (if (str/ends-with? root "/") root (str root "/")))]
    (if (and prefix (str/starts-with? path prefix) (< (count prefix) (count path)))
      (subs path (count prefix))
      path)))

(defn at-label
  "How a context reads in the prompt after `@` (or `#`), and is matched
  there when sending (see `eca-cli.chat`): a file's path, relative to the
  workspace `root` when it's in it, as eca-emacs shows them; a directory's
  with a `/`; an MCP resource's `server:name`. A plain string is a file path."
  ([ctx] (at-label ctx nil))
  ([ctx root]
   (if (string? ctx)
     ctx
     (case (:type ctx)
       "file"        (relative-to (str (:path ctx)) root)
       "directory"   (let [p (relative-to (str (:path ctx)) root)]
                       (if (str/ends-with? p "/") p (str p "/")))
       "mcpResource" (str (:server ctx) ":" (str/replace (str (:name ctx)) #"\s+" "-"))
       "web"         (str (:url ctx))
       (str (:type ctx))))))

(defn item-display [kind item]
  (case kind
    (:chat :rollback :rollback-type :flags :flag-action :timeline
     :providers :provider-action :mcp-action) (first item)
    :command (str (first item) "  —  " (second item))
    ;; A path, or a server context labelled when it arrived: [label context].
    :at-file (if (vector? item) (first item) (at-label item))
    :mcp (:name item)
    ;; A prompt, on one line.
    :history (str/trim (str/replace (str item) #"\s+" " "))
    item))

(defn- match-text
  "What typing filters `item` by: its label, but a chat's title alone, not
  what the chat picker tells after it (see `chat-items`)."
  [kind item]
  (if (= :chat kind)
    (nth item 2 (first item))
    (item-display kind item)))

(defn filter-items
  "Items whose label contains `query` (case-insensitive), the earliest match
  first: typing `context` puts `/context` before a command that only
  mentions context in its description. Ties keep their order."
  [kind items query]
  (let [q (str/lower-case (str query))]
    (if (= "" q)
      (vec items)
      (->> items
           (keep (fn [item]
                   (when-let [i (str/index-of (str/lower-case (match-text kind item)) q)]
                     [i item])))
           (sort-by first)
           (mapv second)))))

(def no-variant
  "The variant picker's entry for none (the model's defaults), as in eca-emacs."
  "-")

(defn open-picker
  "The model, agent or variant picker. What's typed stays in the input for
  afterwards: it opens mid-sentence too (Alt+P), even while the agent works."
  [state kind]
  (let [items (case kind
                :model   (:available-models state)
                :agent   (:available-agents state)
                :variant (into [no-variant] (sort (:available-variants state))))]
    (if (empty? items)
      state
      (assoc state
             :mode :picking
             :picker {:kind     kind
                      :list     (cl/item-list items :height 8)
                      :all      items
                      :filtered items
                      :query    ""}))))

;; --- The chat picker: /chats and /resume ---

(defn- chat-title
  "A chat/list entry's title, `Untitled` without one."
  [{:keys [title]}]
  (if (str/blank? title) "Untitled" title))

(defn- local-date-time
  "Epoch ms `t` as a local date and time: `2026-12-16 11:03`."
  [t]
  (.format (LocalDateTime/ofInstant (Instant/ofEpochMilli (long t)) (ZoneId/systemDefault))
           (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")))

(defn- chat-titles
  "The chats' titles, unique, as the picker tells its items apart by them:
  one several chats share gets the date its chat started (or was last
  active), then a number if that's not enough. Never the chat's id."
  [chats]
  (let [shared (frequencies (map chat-title chats))]
    (first
      (reduce (fn [[titles used] chat]
                (let [title (chat-title chat)
                      t     (or (:createdAt chat) (:updatedAt chat))
                      base  (if (and t (< 1 (shared title)))
                              (str title " (" (local-date-time t) ")")
                              title)
                      label (->> (iterate inc 2)
                                 (map #(str base " (" % ")"))
                                 (cons base)
                                 (remove used)
                                 first)]
                  [(conj titles label) (conj used label)]))
              [[] #{}]
              chats))))

(defn- quantity
  "`n noun`, the noun plural unless `n` is 1."
  [n noun]
  (str n " " noun (when (not= 1 n) "s")))

(defn- chat-cells
  "What the chat picker tells about a chat/list entry, in columns: when it
  was last active, its prompts (its messages, tool calls included, from
  servers not telling them), its agent and model, then its notes: whether it
  runs, whether it's an inline chat, and its flags. Nil for what it lacks."
  [{:keys [updatedAt createdAt userMessageCount messageCount agent model status kind flags]} now]
  (let [flags (seq (filter string? flags))
        notes (cond-> []
                (#{"running" "stopping"} status) (conj "running")
                (= "inline" kind)                (conj "inline")
                flags                            (conj (str "⚑ " (str/join ", " flags))))]
    [(when-let [t (or updatedAt createdAt)] (welcome/ago (long t) now))
     (cond
       userMessageCount (quantity userMessageCount "prompt")
       messageCount     (quantity messageCount "message"))
     (not-empty agent)
     (not-empty model)
     (not-empty (str/join " " notes))]))

(def ^:private chat-columns
  "How the columns of `chat-cells` line up: right, as numbers do, or left."
  [:right :right :left :left :left])

(defn- line-up
  "`rows` of cells (nil for none) as strings, their columns lined up across
  the rows by `aligns`; a column no row fills is left out."
  [rows aligns]
  (let [widths (apply map (fn [& cells] (reduce max 0 (map #(theme/width (str %)) cells))) rows)]
    (for [row rows]
      (->> (map (fn [cell w align]
                  (when (pos? w)
                    (let [cell (str cell)
                          pad  (apply str (repeat (- w (theme/width cell)) " "))]
                      (if (= :right align) (str pad cell) (str cell pad)))))
                row widths aligns)
           (remove nil?)
           (str/join "  ")
           str/trimr))))

(defn chat-items
  "The chat picker's items for a chat/list answer, in its order (latest
  first): `[label chat-id title]`, the label being the title then, after
  `  •  `, what the picker tells about the chat, in columns lined up across
  the chats (see `eca-cli.view/render-list`). The chat on screen
  (`current-id`) is left out, as are entries without an id, which
  chat/open can't find."
  [chats current-id now]
  (let [chats (filterv #(and (:id %) (not= current-id (:id %))) chats)]
    (if (empty? chats)
      []
      (mapv (fn [chat title details]
              [(if (str/blank? details) title (str title "  •  " details)) (:id chat) title])
            chats
            (chat-titles chats)
            (line-up (map #(chat-cells % now) chats) chat-columns)))))

(defn open-chat-picker
  "The chat picker on `items` (see `chat-items`), filtered by `query`."
  ([state items] (open-chat-picker state items nil))
  ([state items query]
   (let [query    (str/trim (str query))
         filtered (filter-items :chat items query)]
     (-> state
         (assoc :mode :picking
                :picker {:kind     :chat
                         :list     (cl/item-list (mapv first filtered) :height 8)
                         :all      items
                         :filtered filtered
                         :query    query})
         (update :input ti/reset)))))

(defn- resume-chat
  "Open `chat-id` in place of the chat on screen: the server replays it."
  [state chat-id]
  (chats/save-chat-id! (get-in state [:opts :workspace]) chat-id)
  [(-> state
       (transcript/reset-items [])
       (assoc :mode :ready :chat-lines [] :scroll-offset 0 :chat-id chat-id)
       (dissoc :picker)
       (update :input ti/focus))
   (chats/open-chat-cmd (:server state) chat-id)])

(defn chat-list-loaded
  "The chats listed for /chats or /resume arrived: the picker opens on them,
  filtered by the text typed after /resume, `latest` resuming the most
  recent one right away; with none to resume, a note says so. Returns
  [state cmd]."
  [state {:keys [chats error? query]}]
  (let [items (chat-items chats (:chat-id state) (System/currentTimeMillis))
        note  (fn [note]
                [(-> state (update :items conj (merge {:type :system} note)) view/rebuild-lines)
                 nil])]
    (cond
      error?        (note {:text "⚠ Could not load chats"})
      (empty? items) (note {:level :info
                            :text  (if (seq chats)
                                     "No previous chats to resume: this is the only one."
                                     "No previous chats to resume.")})
      (= "latest" (some-> query str/trim str/lower-case))
      (resume-chat state (second (first items)))
      :else         [(open-chat-picker state items query) nil])))

(defn open-at-file-picker
  "Opens the context picker with an empty list: `@` adds a context (files,
  directories, MCP resources; `chat/queryContext`), `hash?` the `#` picker,
  which inserts a file's path for the LLM to read (`chat/queryFiles`), as in
  eca-emacs. Items arrive asynchronously and are spliced in by
  update-at-file-results."
  ([state] (open-at-file-picker state false))
  ([state hash?]
   (assoc state
          :mode :picking
          :picker {:kind     :at-file
                   :hash?    hash?
                   :list     (cl/item-list [] :height 8)
                   :all      []
                   :filtered []
                   :query    ""})))

(defn update-at-file-results
  "Splice the server's items into the open picker, keeping the query typed
  since: file paths, or contexts (labelled here, relative to the
  workspace). `from`, the query and picker the items answer, drops a late
  answer to an older query (the user typed on)."
  ([state items] (update-at-file-results state items nil))
  ([state items from]
   (let [picker (:picker state)]
     (if (and (= :at-file (:kind picker))
              (or (nil? from)
                  (and (= (:query from) (:query picker))
                       (= (boolean (:hash? from)) (boolean (:hash? picker))))))
       (let [root     (get-in state [:opts :workspace])
             items    (mapv #(if (map? %) [(at-label % root) %] %) items)
             filtered (filter-items :at-file items (:query picker))]
         (-> state
             (assoc-in [:picker :all] items)
             (assoc-in [:picker :filtered] filtered)
             (update-in [:picker :list] cl/set-items (mapv #(item-display :at-file %) filtered))))
       state))))

(defn filter-picker [state ch]
  (let [query    (str (get-in state [:picker :query]) ch)
        kind     (get-in state [:picker :kind])
        filtered (filter-items kind (get-in state [:picker :all]) query)
        labels   (mapv #(item-display kind %) filtered)]
    (-> state
        (assoc-in [:picker :query] query)
        (assoc-in [:picker :filtered] filtered)
        (update-in [:picker :list] cl/set-items labels))))

(defn unfilter-picker [state]
  (let [query    (get-in state [:picker :query])
        new-q    (if (seq query) (subs query 0 (dec (count query))) "")
        kind     (get-in state [:picker :kind])
        filtered (filter-items kind (get-in state [:picker :all]) new-q)
        labels   (mapv #(item-display kind %) filtered)]
    (-> state
        (assoc-in [:picker :query] new-q)
        (assoc-in [:picker :filtered] filtered)
        (update-in [:picker :list] cl/set-items labels))))

;; --- Selection handlers (model / agent / chat) ---
;;
;; The :command kind is dispatched by state.clj's update-state directly,
;; because picker cannot depend on commands without creating a cycle.

(defn- select-model-or-agent
  "Enter in the model, agent or variant picker. `:mode :ready` hands over
  to `eca-cli.chat/after-picker` (the turn may still run)."
  [state kind]
  (let [list-comp (get-in state [:picker :list])
        selected  (cl/selected-item list-comp)
        value     (when-not (and (= :variant kind) (= no-variant selected)) selected)]
    (if selected
      [(-> state
           (selection/choose kind value)
           (cond-> (= :model kind) (selection/remember-model value (selection/current-model state)))
           (assoc :mode :ready)
           (dissoc :picker)
           (update :input ti/focus))
       nil]
      [state nil])))

(defn open-history-picker
  "Ctrl+R: the prompts sent before, newest first, to search by typing."
  [state]
  (let [items (vec (distinct (rseq (vec (:input-history state)))))]
    (if (empty? items)
      state
      (assoc state
             :mode :picking
             :picker {:kind     :history
                      :list     (cl/item-list (mapv #(item-display :history %) items) :height 8)
                      :all      items
                      :filtered items
                      :query    ""}))))

(defn- select-history
  "Enter in the history picker: the prompt back in the input, to edit or send."
  [state]
  (let [{:keys [list filtered]} (:picker state)
        idx                     (cl/selected-index list)
        text                    (when (and (some? idx) (< idx (count filtered))) (nth filtered idx))]
    [(-> state
         (cond-> text (update :input #(-> % (ti/set-value text) (assoc :pos (count text)))))
         (assoc :mode :ready)
         (dissoc :picker)
         (update :input ti/focus))
     nil]))

(defn- select-chat
  "Enter in the chat picker resumes the chat picked. With none, nothing
  matching what was typed, the picker closes, the chat on screen untouched."
  [state]
  (let [{:keys [list filtered]} (:picker state)
        idx                     (cl/selected-index list)
        [_display chat-id]      (when (and (some? idx) (< idx (count filtered)))
                                  (nth filtered idx))]
    (if chat-id
      (resume-chat state chat-id)
      [(-> state (assoc :mode :ready) (dissoc :picker) (update :input ti/focus)) nil])))

(defn- whitespace? [ch]
  (or (= \space ch) (= \newline ch) (= \tab ch)))

(defn- insert-at-tag
  "Insert `<prefix><path>` (`@` or `#`) into the text-input at the current
  cursor position, always leaving exactly one space after the tag (and a
  leading space when the char before the cursor is non-whitespace). Cursor
  ends past that trailing space, so text typed next never extends the token —
  keeping it matchable by `contexts-for-text` at send time."
  [input prefix path]
  (let [value    (ti/value input)
        pos      (min (count value) (max 0 (or (ti/position input) (count value))))
        before   (subs value 0 pos)
        after    (subs value pos)
        prev-ch  (when (pos? (count before)) (.charAt ^String before (dec (count before))))
        next-ch  (when (pos? (count after))  (.charAt ^String after 0))
        lead-sp? (and prev-ch (not (whitespace? prev-ch)))
        next-ws? (and next-ch (whitespace? next-ch))
        insert   (str (when lead-sp? " ") prefix path (when-not next-ws? " "))
        cursor   (+ pos (count insert) (if next-ws? 1 0))]
    (-> input
        (ti/set-value (str before insert after))
        (assoc :pos cursor))))

(defn- select-at-file
  "`@`: the context is added to the next prompt, `@label` marks it in the
  text. `#`: just `#label` in the text, sent as the file's full path (see
  `eca-cli.chat/expand-refs`)."
  [state]
  (let [{:keys [list filtered hash?]} (:picker state)
        idx                           (cl/selected-index list)
        item                          (when (and (some? idx) (< idx (count filtered)))
                                        (nth filtered idx))
        [label ctx]                   (cond
                                        (string? item) [item {:type "file" :path item}]
                                        (vector? item) item
                                        :else          [(at-label item) item])]
    (if item
      [(-> state
           (update :input #(-> % (insert-at-tag (if hash? "#" "@") label) ti/focus))
           (cond-> (not hash?) (update :pending-contexts (fnil conj []) ctx))
           (assoc :mode :ready)
           (dissoc :picker))
       nil]
      [(-> state (assoc :mode :ready) (dissoc :picker) (update :input ti/focus)) nil])))

(defn- space? [msg]
  (and (msg/key-press? msg) (not (:ctrl msg)) (not (:alt msg))
       (contains? #{" " :space} (:key msg))))

(defn leave-command-picker
  "The `/` picker gives way to the input, holding `/` and what was typed to
  filter it, then `rest`: a command is typed with its arguments (`/rename My
  chat`), the picker only helping to find its name."
  [state rest]
  (let [text (str "/" (get-in state [:picker :query]) rest)]
    (-> state
        (assoc :mode :ready)
        (dissoc :picker)
        (update :input #(-> % (ti/set-value text) (assoc :pos (count text)) ti/focus)))))

(defn handle-key
  "Dispatch keypresses while :mode is :picking. Returns [new-state cmd-or-nil].
  Returns the original state unchanged for command-picker Enter — caller
  (state.clj) handles that selection to avoid a picker → commands cycle."
  [state msg]
  (let [kind (get-in state [:picker :kind])]
    (cond
      ;; A space after a command's name: its arguments follow, in the input.
      (and (= :command kind) (space? msg))
      [(leave-command-picker state " ") nil]

      (and (msg/key-press? msg) (msg/key-match? msg :enter))
      (case kind
        (:model :agent :variant) (select-model-or-agent state kind)
        :history        (select-history state)
        :chat           (select-chat state)
        :at-file        (select-at-file state)
        :command        [state nil] ; caller handles
        [state nil])

      (and (msg/key-press? msg) (msg/key-match? msg :escape))
      [(-> state (assoc :mode :ready) (dissoc :picker) (update :input ti/focus)) nil]

      (and (msg/key-press? msg) (msg/key-match? msg :backspace))
      (if (and (= :command kind) (= "" (get-in state [:picker :query])))
        [(-> state (assoc :mode :ready) (dissoc :picker) (update :input ti/focus)) nil]
        [(unfilter-picker state) nil])

      (printable-char? msg)
      [(filter-picker state (:key msg)) nil]

      :else
      (let [[new-list _] (cl/list-update (get-in state [:picker :list]) msg)]
        [(assoc-in state [:picker :list] new-list) nil]))))
