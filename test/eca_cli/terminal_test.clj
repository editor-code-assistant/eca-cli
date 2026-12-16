(ns eca-cli.terminal-test
  (:require [clojure.test :refer [deftest is testing]]
            [eca-cli.terminal :as terminal]
            [eca-cli.theme :as theme])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.jline.terminal TerminalBuilder]))

(defn- fake-terminal
  "A JLine terminal of `type` writing to `out`, as `ena-acs` builds them."
  ([type] (fake-terminal type (ByteArrayOutputStream.)))
  ([type out]
   (-> (TerminalBuilder/builder)
       (.system false)
       (.type ^String type)
       (.streams (ByteArrayInputStream. (byte-array 0)) out)
       (.build))))

(deftest color-level-test
  ;; COLORTERM would make every type truecolor: these hold without it.
  (when-not (System/getenv "COLORTERM")
    (testing "terminfo's max_colors"
      (is (= 256 (terminal/color-level (fake-terminal "xterm-256color"))))
      (is (= 8 (terminal/color-level (fake-terminal "screen"))))
      (is (= 16 (terminal/color-level (fake-terminal "xterm-16color")))))))

(deftest env-polarity-test
  (testing "ECA_CLI_THEME is the user's say, whatever COLORFGBG says"
    (is (= [:light :override] (terminal/env-polarity {"ECA_CLI_THEME" "light" "COLORFGBG" "15;0"})))
    (is (= [:dark :override] (terminal/env-polarity {"ECA_CLI_THEME" " Dark "}))))
  (testing "COLORFGBG: the last field is the background"
    (is (= [:dark :colorfgbg] (terminal/env-polarity {"COLORFGBG" "15;0"})))
    (is (= [:dark :colorfgbg] (terminal/env-polarity {"COLORFGBG" "7;default;8"})))
    (is (= [:light :colorfgbg] (terminal/env-polarity {"COLORFGBG" "0;15"})))
    (is (= [:light :colorfgbg] (terminal/env-polarity {"COLORFGBG" "0;7"}))))
  (testing "nothing usable"
    (is (nil? (terminal/env-polarity {})))
    (is (nil? (terminal/env-polarity {"ECA_CLI_THEME" "auto"})))
    (is (nil? (terminal/env-polarity {"COLORFGBG" "15;default"})))))

(deftest color-profile-test
  (when-not (System/getenv "COLORTERM")
    (is (= {:colors 256} (terminal/color-profile (fake-terminal "xterm-256color") {})))
    (is (= {:colors 8 :polarity :light :source :override}
           (terminal/color-profile (fake-terminal "screen") {"ECA_CLI_THEME" "light"})))))

(deftest ask-background-test
  (is (terminal/ask-background? {:colors 256} {"TERM" "xterm-256color"}))
  (is (terminal/ask-background? {:colors 256 :polarity :dark :source :colorfgbg} {"TERM" "xterm"})
      "COLORFGBG is a guess the terminal can correct")
  (is (not (terminal/ask-background? {:colors 256 :polarity :dark :source :override} {"TERM" "xterm"})))
  (is (not (terminal/ask-background? {:colors 256} {"TERM" "xterm" "NO_COLOR" "1"})))
  (is (not (terminal/ask-background? {:colors 8} {"TERM" "dumb"})))
  (is (not (terminal/ask-background? {:colors 8} {}))))

(deftest ask-background!-test
  (let [out (ByteArrayOutputStream.)]
    (terminal/ask-background! (fake-terminal "xterm-256color" out))
    (is (= "\u001b]11;?\u001b\\" (.toString out "UTF-8")))))

(deftest background-reply-test
  (testing "rgb: with 4, 2 and 1 hex digits per component"
    (is (= [30 30 30] (terminal/background-reply "11;rgb:1e1e/1e1e/1e1e")))
    (is (= [40 42 54] (terminal/background-reply "11;rgb:28/2a/36")))
    (is (= [255 0 136] (terminal/background-reply "11;rgb:f/0/8"))))
  (testing "rgba: (alpha ignored) and #rrggbb"
    (is (= [255 255 255] (terminal/background-reply "11;rgba:ffff/ffff/ffff/ffff")))
    (is (= [253 246 227] (terminal/background-reply "11;#fdf6e3"))))
  (testing "anything else"
    (is (nil? (terminal/background-reply "10;rgb:ffff/ffff/ffff")) "the foreground")
    (is (nil? (terminal/background-reply "11;?")))
    (is (nil? (terminal/background-reply "52;c;aGk=")))
    (is (nil? (terminal/background-reply nil)))))

(deftest with-background-test
  (is (= {:colors theme/truecolor :background [253 246 227] :polarity :light :source :terminal}
         (terminal/with-background {:colors theme/truecolor} [253 246 227])))
  (is (= :dark (:polarity (terminal/with-background {:colors 256 :polarity :light :source :colorfgbg}
                                                    [30 30 30])))
      "the terminal's answer beats COLORFGBG")
  (let [mine {:colors 256 :polarity :light :source :override}]
    (is (= mine (terminal/with-background mine [30 30 30])) "the user's say beats both")))

(deftest ena-acs-test
  (testing "screen/tmux terminfo draw lines via SO/SI and need G1 designated as DEC graphics"
    (is (= "\u001b(B\u001b)0" (terminal/ena-acs "screen-256color")))
    (is (= "\u001b(B\u001b)0" (terminal/ena-acs "tmux-256color"))))

  (testing "xterm-style terminfo switches G0 directly (ESC ( 0), nothing to enable"
    (is (nil? (terminal/ena-acs "xterm-256color"))))

  (testing "missing or dumb terminal types yield nil"
    (is (nil? (terminal/ena-acs nil)))
    (is (nil? (terminal/ena-acs "")))
    (is (nil? (terminal/ena-acs "dumb")))))
