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
           (terminal/color-profile (fake-terminal "screen") {"ECA_CLI_THEME" "light"}))))
  (testing "italics, unless TERM is a screen one (tmux draws them reversed there)"
    (is (not (contains? (terminal/color-profile (fake-terminal "xterm-256color") {"TERM" "xterm-256color"})
                        :italic?)))
    (is (not (contains? (terminal/color-profile (fake-terminal "tmux-256color") {"TERM" "tmux-256color"})
                        :italic?)))
    (is (false? (:italic? (terminal/color-profile (fake-terminal "screen-256color") {"TERM" "screen-256color"}))))))

(deftest italics?-test
  (is (terminal/italics? "xterm-kitty"))
  (is (terminal/italics? "tmux-256color"))
  (is (terminal/italics? nil) "unknown: the default profile's italics")
  (is (not (terminal/italics? "screen")))
  (is (not (terminal/italics? "screen-256color")))
  (is (not (terminal/italics? "screen.xterm-256color"))))

(deftest ask-colors-test
  (is (terminal/ask-colors? {:colors 256} {"TERM" "xterm-256color"}))
  (is (terminal/ask-colors? {:colors 256 :polarity :dark :source :colorfgbg} {"TERM" "xterm"})
      "COLORFGBG is a guess the terminal can correct")
  (is (not (terminal/ask-colors? {:colors 256 :polarity :dark :source :override} {"TERM" "xterm"})))
  (is (not (terminal/ask-colors? {:colors 256} {"TERM" "xterm" "NO_COLOR" "1"})))
  (is (not (terminal/ask-colors? {:colors 8} {"TERM" "dumb"})))
  (is (not (terminal/ask-colors? {:colors 8} {}))))

(deftest ask-colors!-test
  (testing "the background, then the colour of the user messages' bar (blue, index 4)"
    (let [out (ByteArrayOutputStream.)]
      (terminal/ask-colors! (fake-terminal "xterm-256color" out))
      (is (= #{4} theme/palette-indices))
      (is (= "\u001b]11;?\u001b\\\u001b]4;4;?\u001b\\" (.toString out "UTF-8")))))
  (is (= "\u001b]4;1;?\u001b\\\u001b]4;4;?\u001b\\" (terminal/palette-query [1 4]))))

(deftest palette-reply-test
  (is (= [4 [189 147 249]] (terminal/palette-reply "4;4;rgb:bdbd/9393/f9f9")))
  (is (= [12 [189 147 249]] (terminal/palette-reply "4;12;rgb:bd/93/f9")))
  (is (= [4 [1 132 188]] (terminal/palette-reply "4;4;#0184bc")))
  (is (nil? (terminal/palette-reply "4;4;?")))
  (is (nil? (terminal/palette-reply "11;rgb:1e1e/1e1e/1e1e")))
  (is (nil? (terminal/palette-reply "4;rgb:1e1e/1e1e/1e1e")))
  (is (nil? (terminal/palette-reply nil))))

(deftest colors-answered!-test
  (let [profile {:colors theme/truecolor :italic? false}]
    (binding [theme/*profile* profile]
      (with-redefs [theme/set-profile! (fn [p] (set! theme/*profile* p))]
        (testing "the background colour"
          (is (true? (terminal/colors-answered! "11;rgb:2828/2a2a/3636")))
          (is (= (assoc profile :background [40 42 54] :polarity :dark :source :terminal) theme/*profile*)))
        (testing "a palette colour, kept with the rest"
          (is (true? (terminal/colors-answered! "4;4;rgb:bdbd/9393/f9f9")))
          (is (= {4 [189 147 249]} (:palette theme/*profile*)))
          (is (= [40 42 54] (:background theme/*profile*))))
        (testing "told again, or anything else: nothing to draw again"
          (is (nil? (terminal/colors-answered! "4;4;rgb:bdbd/9393/f9f9")))
          (is (nil? (terminal/colors-answered! "52;c;aGk="))))))))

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
