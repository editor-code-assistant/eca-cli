(ns eca-cli.program-test
  (:require [clojure.test :refer [deftest is testing]]
            [eca-cli.program])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.jline.terminal TerminalBuilder]))

(defn- terminal-typing
  "A terminal whose input is `typed`."
  [^String typed]
  (-> (TerminalBuilder/builder)
      (.system false)
      (.type "xterm-256color")
      (.streams (ByteArrayInputStream. (.getBytes typed "UTF-8")) (ByteArrayOutputStream.))
      (.build)))

(defn- events
  "Every event `typed` reads as, through the input loop's reading."
  [typed]
  (let [terminal (terminal-typing typed)
        km       (#'eca-cli.program/keymap terminal)]
    (try
      (loop [out []]
        (if-let [evs (#'eca-cli.program/read-events terminal km)]
          (recur (into out evs))
          out))
      (finally (.close terminal)))))

(defn- msgs [typed] (vec (keep #'eca-cli.program/event->msg (events typed))))

(deftest osc-replies-test
  (testing "the background colour reply is one message, not typed text"
    (is (= [{:type :osc :text "11;rgb:1e1e/1e1e/1e1e"}]
           (msgs "\u001b]11;rgb:1e1e/1e1e/1e1e\u001b\\")))
    (is (= [{:type :osc :text "11;rgb:ffff/ffff/ffff"}]
           (msgs "\u001b]11;rgb:ffff/ffff/ffff\u0007"))
        "BEL ends it too"))
  (testing "keys around it still arrive, in order"
    (let [ms (msgs "a\u001b]11;rgb:0/0/0\u0007b")]
      (is (= 3 (count ms)))
      (is (= "a" (:key (first ms))))
      (is (= {:type :osc :text "11;rgb:0/0/0"} (second ms)))
      (is (= "b" (:key (last ms))))))
  (testing "a reply cut short is dropped, not typed"
    (is (= [] (msgs "\u001b]11;rgb:1e1e/1e")))))

(deftest graphics-replies-test
  (testing "a reply of kitty's graphics protocol is dropped, not typed"
    (is (= [] (msgs "\u001b_Gi=31;OK\u001b\\")))
    (let [ms (msgs "a\u001b_Gi=7;ENOENT:file not found\u001b\\b")]
      (is (= ["a" "b"] (mapv :key ms)))))
  (testing "Alt+_ is still a key, and the one after it too"
    (let [[alt x :as evs] (events "\u001b_x")]
      (is (= 2 (count evs)))
      (is (= {:type :runes :runes "_" :alt true} (select-keys alt [:type :runes :alt])))
      (is (= "x" (:runes x))))))

(deftest escape-keys-test
  (testing "Alt+] is still a key, and the one after it too"
    (let [[alt x :as evs] (events "\u001b]x")]
      (is (= 2 (count evs)))
      (is (= {:type :runes :runes "]" :alt true} (select-keys alt [:type :runes :alt])))
      (is (= "x" (:runes x)))))
  (testing "Alt+] then Esc"
    (is (= [:runes :escape] (mapv :type (events "\u001b]\u001b")))))
  (testing "other escape sequences are unchanged"
    (is (= :up (:type (first (events "\u001b[A")))))
    (is (= {:type :tab :shift true} (select-keys (first (events "\u001b[Z")) [:type :shift])))
    (is (= :escape (:type (first (events "\u001b")))))
    (is (= {:type :runes :runes "f" :alt true} (select-keys (first (events "\u001bf")) [:type :runes :alt])))
    (is (= {:type :runes :runes "j" :ctrl true} (first (events "\n"))) "LF is Ctrl+J")))
