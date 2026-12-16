(ns eca-cli.resume-test
  "/resume and /chats: picking a previous chat to resume, as in eca-emacs.
  eca-cli runs /resume itself, the server's own /resume listing the chats as
  text; the chat picker tells about each chat in columns lined up across
  them, and never shows ids."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [charm.components.text-input :as ti]
            [charm.message :as msg]
            [eca-cli.chats :as chats]
            [eca-cli.commands :as commands]
            [eca-cli.picker :as picker]
            [eca-cli.protocol :as protocol]
            [eca-cli.state :as state]
            [eca-cli.test-support :as support]
            [eca-cli.theme :as theme]
            [eca-cli.view :as view]))

(def ^:private listed
  "The queries the chats were listed for, in order."
  (atom []))

(def ^:private opened
  "The chats opened (`chat/open`), in order."
  (atom []))

(defn- capture [t]
  (reset! listed [])
  (reset! opened [])
  (with-redefs [chats/list-chats-cmd (fn [_srv & [query]] (swap! listed conj query) :list-chats)
                chats/open-chat-cmd  (fn [_srv chat-id] (swap! opened conj chat-id) :open-chat)]
    (t)))

(use-fixtures :each support/isolated-chats-file capture)

(def ^:private server-commands
  "The server's commands as it lists them, its own /resume included."
  [{:name "resume" :type "native"
    :description "Resume the specified chat-id. Blank to list chats or 'latest'."
    :arguments [{:name "chat-id"}]}
   {:name "compact" :type "native" :description "Summarize the chat"
    :arguments [{:name "additional-input"}]}])

(defn- base []
  (-> {:mode :ready :chat-id "current" :items [{:type :user :text "fix it" :content-id "u1"}]
       :current-text "" :tool-calls {} :questions [] :approval-queue []
       :input (ti/focus (ti/text-input)) :input-history [] :width 140 :height 30
       :chat-lines [] :scroll-offset 0 :opts {:workspace "/tmp/ws"} :mcps {} :init-tasks {}}
      (commands/apply-server-commands server-commands)))

(defn- press [s & keys]
  (reduce (fn [s k] (first (state/update-state s (if (map? k) k (msg/key-press k))))) s keys))

(defn- press-cmd
  "Press `key` on `s`: [state cmd]."
  [s key]
  (state/update-state s (if (map? key) key (msg/key-press key))))

(defn- type-keys [s text] (apply press s (map str text)))

(def ^:private now
  "The chats' times are relative to it: `chat-list-loaded` reads the clock,
  a test running seconds later still tells `5m ago`."
  (System/currentTimeMillis))

(defn- ago [ms] (- now ms))

(def ^:private minute 60000)
(def ^:private hour (* 60 minute))
(def ^:private day (* 24 hour))

(def ^:private chats
  "A chat/list answer, latest first, the chat on screen among them."
  [{:id "current" :title "The chat on screen" :updatedAt now :status "idle" :messageCount 3}
   {:id "c1" :title "Fix the login bug" :updatedAt (ago (* 5 minute)) :status "idle"
    :messageCount 84 :userMessageCount 6 :agent "code" :model "anthropic/claude-sonnet-4-5"
    :flags ["before refactor"]}
   {:id "c2" :title "Plan the tab-line rework" :updatedAt (ago (* 2 hour)) :status "running"
    :kind "inline" :messageCount 12 :userMessageCount 1 :agent "plan" :model "openai/gpt-5"
    :flags ["wip" "needs review"]}])

(defn- loaded
  "`s` once the chats arrived, for the text typed after /resume: [state cmd]."
  ([s] (loaded s chats nil))
  ([s chats query]
   (picker/chat-list-loaded s (cond-> {:type :chat-list-loaded :chats chats}
                                query (assoc :query query)))))

(defn- spaces [n] (apply str (repeat n " ")))

;; ---------------------------------------------------------------------------
;; /resume, run by eca-cli
;; ---------------------------------------------------------------------------

(deftest resume-command-test
  (testing "/resume typed and sent lists the chats for the picker, not the server's text listing"
    (let [s (type-keys (base) "/resume ")
          [s cmd] (press-cmd s :enter)]
      (is (= [nil] @listed))
      (is (= :list-chats cmd))
      (is (= "" (ti/value (:input s))) "the command is used up")))
  (testing "the text after it filters the chats"
    (reset! listed [])
    (let [[_ cmd] (press-cmd (type-keys (base) "/resume fix login") :enter)]
      (is (= ["fix login"] @listed))
      (is (= :list-chats cmd))))
  (testing "latest"
    (reset! listed [])
    (press-cmd (type-keys (base) "/resume latest") :enter)
    (is (= ["latest"] @listed)))
  (testing "picked in the / picker, it runs right away, without asking for arguments"
    (reset! listed [])
    (let [s (type-keys (base) "/resum")
          _ (is (= "/resume" (ffirst (get-in s [:picker :filtered]))))
          [s cmd] (press-cmd s :enter)]
      (is (= [nil] @listed))
      (is (= :list-chats cmd))
      (is (= "" (ti/value (:input s))))))
  (testing "/chats does the same"
    (reset! listed [])
    (press-cmd (assoc (base) :input (ti/set-value (ti/text-input) "/chats")) :enter)
    (is (= [nil] @listed)))
  (testing "while the agent works, it steers like /chats, never switching chats mid-turn"
    (reset! listed [])
    (let [steered (atom [])]
      (with-redefs [protocol/steer-prompt! (fn [_ _ message] (swap! steered conj message))]
        (press-cmd (assoc (base) :mode :chatting :turn-started-at 1
                          :input (ti/set-value (ti/text-input) "/resume"))
                   :enter))
      (is (= ["/resume"] @steered))
      (is (= [] @listed)))))

(deftest server-resume-left-out-test
  (let [s (base)]
    (testing "the server's /resume is left out, the others kept"
      (is (= ["compact"] (map :name (:server-commands s)))))
    (testing "the / picker offers eca-cli's"
      (is (= [["/resume" "Resume a previous chat: /resume [text to filter by | latest]"]]
             (filter #(= "/resume" (first %)) (commands/command-items s)))))
    (testing "no server signature shows above the prompt while typing it"
      (is (nil? (view/command-hint (assoc s :input (ti/set-value (ti/text-input) "/resume "))))))
    (testing "listed by the server or not, /resume <text> is eca-cli's"
      (reset! listed [])
      (commands/dispatch-command (assoc s :server-commands server-commands) "/resume latest")
      (is (= ["latest"] @listed)))))

;; ---------------------------------------------------------------------------
;; The chat picker
;; ---------------------------------------------------------------------------

(deftest chat-items-test
  (let [items (picker/chat-items chats "current" now)]
    (testing "the chat on screen is left out, the others keep their order"
      (is (= ["c1" "c2"] (map second items))))
    (testing "the titles, then what the picker tells in columns lined up across the chats"
      (is (= [["Fix the login bug"
               "Fix the login bug  •  5m ago  6 prompts  code  anthropic/claude-sonnet-4-5  ⚑ before refactor"]
              ["Plan the tab-line rework"
               (str "Plan the tab-line rework  •  2h ago   1 prompt  plan  openai/gpt-5"
                    (spaces 17) "running inline ⚑ wip, needs review")]]
             (map (fn [[label _ title]] [title label]) items)))))
  (testing "a server not telling prompts, agent nor flags: messages, and no empty columns"
    ;; The count right-aligned under the first one, past an empty time.
    (is (= ["Old  •  3d ago  12 messages  openai/gpt-5"
            (str "Older  •  " (spaces 10) "1 message")]
           (map first (picker/chat-items [{:id "a" :title "Old" :updatedAt (ago (* 3 day))
                                           :status "idle" :messageCount 12 :model "openai/gpt-5"}
                                          {:id "b" :title "Older" :status "idle" :messageCount 1}]
                                         nil now)))))
  (testing "untitled chats, and entries without an id, which chat/open can't find"
    (is (= [["Untitled" "a"]]
           (map (juxt #(nth % 2) second)
                (picker/chat-items [{:id "a" :title "  " :status "idle" :messageCount 0}
                                    {:id nil :title "Legacy" :status "idle" :messageCount 2}]
                                   nil now))))))

(deftest chat-titles-test
  (let [date (fn [t] (.format (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli t)
                                                                 (java.time.ZoneId/systemDefault))
                              (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm")))]
    (testing "titles several chats share get the date their chat started, never their id"
      (let [titles (map #(nth % 2)
                        (picker/chat-items [{:id "id-1" :title "Fix bug" :createdAt (ago day) :updatedAt (ago hour)}
                                            {:id "id-2" :title "Other" :updatedAt (ago day)}
                                            {:id "id-3" :title "Fix bug" :updatedAt (ago (* 2 day))}]
                                           nil now))]
        (is (= [(str "Fix bug (" (date (ago day)) ")") "Other" (str "Fix bug (" (date (ago (* 2 day))) ")")]
               titles))
        (is (not-any? #(str/includes? % "id-") titles))))
    (testing "then a number, when their dates don't tell them apart"
      (is (= ["Same" "Same (2)" "Untitled" "Untitled (2)"]
             (map #(nth % 2)
                  (picker/chat-items [{:id "1" :title "Same"} {:id "2" :title "Same"}
                                      {:id "3"} {:id "4" :title ""}]
                                     nil now)))))))

(deftest chat-picker-test
  (testing "the picker opens on the chats to resume, with what it tells about each"
    (let [[s cmd] (loaded (base))
          screen  (theme/strip-ansi (view/view (assoc s :width 140)))]
      (is (nil? cmd))
      (is (= :picking (:mode s)))
      (is (= :chat (get-in s [:picker :kind])))
      (is (str/includes? screen "Select chat"))
      (is (re-find #"Fix the login bug\s+5m ago  6 prompts  code  anthropic/claude-sonnet-4-5  ⚑ before refactor" screen))
      (is (not (str/includes? screen "The chat on screen")))))
  (testing "filtered by the text after /resume, which matches titles, not the columns"
    (let [[s _] (loaded (base) chats "login")]
      (is (= "login" (get-in s [:picker :query])))
      (is (= ["c1"] (map second (get-in s [:picker :filtered])))))
    (is (empty? (get-in (first (loaded (base) chats "openai")) [:picker :filtered]))))
  (testing "Enter resumes the chat picked, in place of the one on screen"
    (let [[s _]   (loaded (base))
          [s cmd] (press-cmd (press s :down) :enter)]
      (is (= ["c2"] @opened))
      (is (= :open-chat cmd))
      (is (= "c2" (:chat-id s)))
      (is (= [] (:items s)))
      (is (= :ready (:mode s)))))
  (testing "Enter with nothing matching what was typed leaves the chat on screen alone"
    (reset! opened [])
    (let [[s _]   (loaded (base))
          s       (type-keys s "zzz")
          [s cmd] (press-cmd s :enter)]
      (is (nil? cmd))
      (is (= [] @opened))
      (is (= "current" (:chat-id s)))
      (is (= 1 (count (:items s))))
      (is (nil? (:picker s))))))

(deftest resume-latest-test
  (testing "latest resumes the most recent chat but the one on screen, without the picker"
    (let [[s cmd] (loaded (base) chats " Latest ")]
      (is (= ["c1"] @opened))
      (is (= :open-chat cmd))
      (is (= "c1" (:chat-id s)))
      (is (nil? (:picker s)))))
  (testing "with nothing to resume, it says so"
    (reset! opened [])
    (let [[s cmd] (loaded (base) [(first chats)] "latest")]
      (is (nil? cmd))
      (is (= [] @opened))
      (is (= "current" (:chat-id s))))))

(deftest nothing-to-resume-test
  (let [note (fn [[s _]] (:text (peek (:items s))))]
    (testing "a note instead of an empty picker"
      (is (= "No previous chats to resume." (note (loaded (base) [] nil))))
      (is (nil? (:picker (first (loaded (base) [] nil))))))
    (testing "when the chat on screen is the only one"
      (is (= "No previous chats to resume: this is the only one." (note (loaded (base) [(first chats)] nil)))))
    (testing "when the chats couldn't be listed"
      (let [[s _] (picker/chat-list-loaded (base) {:type :chat-list-loaded :chats [] :error? true})]
        (is (= "⚠ Could not load chats" (:text (peek (:items s)))))
        (is (nil? (:picker s)))))))
