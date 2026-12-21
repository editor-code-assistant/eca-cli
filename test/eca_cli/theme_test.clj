(ns eca-cli.theme-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [eca-cli.theme :as theme]))

(defmacro ^:private with-profile [profile & body]
  `(binding [theme/*profile* ~profile] ~@body))

(deftest sgr-test
  (testing "ANSI 16 colours map to 30-37 / 90-97 so they follow the terminal palette"
    (is (= "\033[31m" (theme/sgr {:fg 1})))
    (is (= "\033[92m" (theme/sgr {:fg 10})))
    (is (= "\033[44m" (theme/sgr {:bg 4}))))
  (testing "256-colour indices, hex and rgb colours"
    (is (= "\033[38;5;245m" (theme/sgr {:fg 245})))
    (is (= "\033[38;2;97;175;239m" (theme/sgr {:fg "#61afef"})))
    (is (= "\033[48;2;97;175;239m" (theme/sgr {:bg "61afef"})))
    (is (= "\033[48;2;1;2;3m" (theme/sgr {:bg [1 2 3]}))))
  (testing "attributes come first, then colours"
    (is (= "\033[2;38;5;245m" (theme/sgr {:fg 245 :dim true})))
    (is (= "\033[1;3;4;7;9;36m" (theme/sgr {:bold true :italic true :underline true
                                            :reverse true :strike true :fg 6}))))
  (testing "roles resolve through the role table, vectors of roles merge"
    (is (= (theme/sgr (theme/style-of :error)) (theme/sgr :error)))
    (is (= "\033[1;31m" (theme/sgr [:error :bold]))))
  (testing "nothing to set -> empty string; invalid colours are ignored"
    (is (= "" (theme/sgr {})))
    (is (= "" (theme/sgr nil)))
    (is (= "" (theme/sgr {:fg "not-a-colour"})))
    (is (= "" (theme/sgr {:fg 300})))))

(deftest no-color-test
  (binding [theme/*color?* false]
    (is (= "" (theme/sgr {:fg 1 :bg 2})) "colours dropped")
    (is (= "\033[1m" (theme/sgr {:fg 1 :bold true})) "attributes kept")))

(deftest italic-test
  (testing "italic where the terminal shows it"
    (is (= "\033[3m" (theme/sgr {:italic true})))
    (with-profile {:colors theme/truecolor :polarity :dark :italic? true}
      (is (= "\033[3;38;5;246m" (theme/sgr :thinking)))))
  (testing "not where it shows reversed (tmux with a screen TERM): reasoning is just grey"
    (with-profile {:colors theme/truecolor :polarity :dark :background [40 42 54] :italic? false}
      (is (= "\033[38;5;246m" (theme/sgr :thinking)))
      (is (= "\033[1m" (theme/sgr {:bold true :italic true})) "the rest stays")
      (is (= "" (theme/sgr {:italic true}))))))

(deftest paint-test
  (is (= "\033[31mx\033[0m" (theme/paint {:fg 1} "x")))
  (is (= "x" (theme/paint {} "x")) "no style, no escapes")
  (is (= "" (theme/paint :error "")) "nothing to paint")
  (is (= "42" (theme/strip-ansi (theme/paint :accent 42)))))

(deftest width-and-pad-test
  (is (= 2 (theme/width (theme/paint :accent "ab"))) "escapes have no width")
  (is (= 4 (theme/width "你好")) "wide characters count double")
  (is (= "ab  " (theme/pad-right "ab" 4)))
  (is (= "abcdef" (theme/pad-right "abcdef" 4)) "never truncates"))

(deftest merge-styles-test
  (is (= {:fg 1 :bold true} (theme/merge-styles {:fg 2 :bold true} {:fg 1})))
  (is (= (assoc (theme/style-of :md-h2) :underline true)
         (theme/merge-styles :md-h2 {:underline true}))))

(deftest agent-color-test
  (is (= 6 (theme/agent-color "code")))
  (is (= 5 (theme/agent-color "plan")))
  (is (= (theme/agent-color "reviewer") (theme/agent-color "reviewer")) "stable")
  (is (int? (theme/agent-color nil))))

(deftest hex->rgb-test
  (is (= [255 0 16] (theme/hex->rgb "#ff0010")))
  (is (nil? (theme/hex->rgb "#fff")))
  (is (nil? (theme/hex->rgb nil))))

;; --- Profiles ---

(def ^:private profiles
  "A profile per colour level and background."
  (for [colors [8 16 256 theme/truecolor]
        [polarity background] [[nil nil] [:dark [40 42 54]] [:light [250 250 250]]]]
    (cond-> {:colors colors}
      polarity   (assoc :polarity polarity)
      background (assoc :background background))))

(defn- all-roles-sgr
  "Every role's escape for `profile`, plus the colours handed in from outside
  (the server's hex colours, agent badges, 256-colour indices)."
  [profile]
  (with-profile profile
    (into (mapv theme/sgr (keys (theme/roles profile)))
          (map #(theme/sgr {:fg %}))
          ["#61afef" "#e5c07b" "#5c6370" 245 196 12 (theme/agent-color "x")])))

(deftest default-profile-test
  (testing "until the terminal is known, the look is the one eca-cli always had"
    (let [r (theme/roles theme/default-profile)]
      (is (= {:fg 245} (:muted r)))
      (is (= {:fg 242} (:subtle r)))
      (is (= {:fg 240} (:border r)))
      (is (= {:fg 245 :reverse true} (:focus r)))
      (is (= {:fg 2} (:diff-add r)) "no tint without a known background")
      (is (= {:fg 3} (:md-code r)))))
  (is (= theme/default-profile theme/*profile*)))

(deftest colour-levels-test
  (doseq [profile profiles
          :let [codes (str/join (all-roles-sgr profile))]]
    (testing (pr-str profile)
      (when (< (:colors profile) 256)
        (is (not (str/includes? codes "38;5;")) "no 256-colour codes")
        (is (not (str/includes? codes "48;5;")))
        (is (not (re-find #"[34]8;2;" codes)) "no truecolor codes"))
      (when (< (:colors profile) 16)
        (is (not (re-find #"\[(?:\d+;)*(9[0-7]|10[0-7])m" codes)) "no bright colours at 8"))
      (when (< (:colors profile) theme/truecolor)
        (is (not (re-find #"[34]8;2;" codes)) "no truecolor codes below truecolor")))))

(deftest few-colours-test
  (testing "below 256 colours greys turn dim instead of becoming cyan or white"
    (with-profile {:colors 8}
      (is (= "\033[2m" (theme/sgr :muted)))
      (is (= "\033[2m" (theme/sgr :border)))
      (is (= "\033[7m" (theme/sgr :focus)) "the focus bar is the text colour"))))

(deftest downsampling-test
  (testing "hex to the nearest 256-colour"
    (with-profile {:colors 256}
      (is (= "\033[38;5;75m" (theme/sgr {:fg "#61afef"})))
      (is (= "\033[48;5;238m" (theme/sgr {:bg "#444444"})) "greys from the grey ramp")))
  (testing "256-colour and hex to the terminal's 16"
    (with-profile {:colors 16}
      (is (= "\033[96m" (theme/sgr {:fg "#61afef"})) "a full channel is bright")
      (is (= "\033[31m" (theme/sgr {:fg 124})))
      (is (= "\033[91m" (theme/sgr {:fg 196})))
      (is (= "\033[37m" (theme/sgr {:fg 254})) "near white stays white")))
  (testing "8 colours: bright ones become normal ones"
    (with-profile {:colors 8}
      (is (= "\033[31m" (theme/sgr {:fg 9})))
      (is (= "\033[36m" (theme/sgr {:fg "#61afef"})))))
  (testing "below 256 colours, a grey from anywhere is dim text, as the roles' greys"
    (doseq [colors [8 16]]
      (with-profile {:colors colors}
        (is (= "\033[2m" (theme/sgr {:fg "#5c6370"})) "the server's free context colour")
        (is (= "\033[2m" (theme/sgr {:fg 245})))
        (is (= "\033[1;2m" (theme/sgr {:fg 240 :bold true})))
        (is (= "" (theme/sgr {:bg 237})) "no grey background")
        (is (= "\033[31m" (theme/sgr {:fg "#e06c75"})) "colours stay colours")
        (is (= "\033[30m" (theme/sgr {:fg "#101010"})) "near black stays black"))))
  (testing "greys stay greys at 256"
    (with-profile {:colors 256}
      (is (= "\033[38;5;241m" (theme/sgr {:fg "#5c6370"})))))
  (testing "NO_COLOR keeps greys out entirely"
    (binding [theme/*color?* false]
      (with-profile {:colors 8}
        (is (= "" (theme/sgr {:fg "#5c6370"}))))))
  (testing "ANSI colours are never remapped"
    (doseq [colors [8 16 256 theme/truecolor]]
      (with-profile {:colors colors}
        (is (= "\033[36m" (theme/sgr {:fg 6})))))))

(deftest polarity-test
  (testing "greys lighter on dark, darker on light"
    (is (= {:fg 246} (:muted (theme/roles {:colors 256 :polarity :dark}))))
    (is (= {:fg 242} (:muted (theme/roles {:colors 256 :polarity :light}))))
    (is (= {:fg 249} (:border (theme/roles {:colors 256 :polarity :light})))))
  (testing "secondary text keeps its contrast on both (WCAG ratio)"
    (let [ratio (fn [fg bg] (let [[hi lo] (sort > [(theme/luminance fg) (theme/luminance bg)])]
                              (/ (+ hi 0.05) (+ lo 0.05))))
          grey  (fn [n] (let [v (+ 8 (* 10 (- n 232)))] [v v v]))
          idx   {246 (grey 246) 244 (grey 244) 242 (grey 242) 245 (grey 245)}]
      (is (> (ratio (idx 246) [40 44 52]) 4.5) "muted on One Dark")
      (is (> (ratio (idx 244) [40 44 52]) 3.4) "subtle on One Dark")
      (is (> (ratio (idx 242) [253 246 227]) 4.5) "muted on Solarized light")
      (is (> (ratio (idx 245) [253 246 227]) 3.0) "subtle on Solarized light")))
  (testing "polarity of a background colour"
    (is (= :dark (theme/polarity-of [40 42 54])))
    (is (= :dark (theme/polarity-of [0 43 54])))
    (is (= :light (theme/polarity-of [253 246 227])))
    (is (= :light (theme/polarity-of [255 255 255])))))

(deftest tint-test
  (testing "no tint while the background is unknown or colours are few"
    (is (nil? (theme/tint {:colors theme/truecolor} :green)))
    (is (nil? (theme/tint {:colors 16 :polarity :dark} :green))))
  (testing "fixed 256-colour tints when only the polarity is known"
    (is (= 22 (theme/tint {:colors 256 :polarity :dark} :green)))
    (is (= 224 (theme/tint {:colors 256 :polarity :light} :red)))
    (is (= 237 (theme/tint {:colors theme/truecolor :polarity :dark} :chip)) "no background colour"))
  (testing "blended into the actual background at truecolor"
    (let [bg    [40 42 54]
          green (theme/tint {:colors theme/truecolor :polarity :dark :background bg} :green)]
      (is (vector? green))
      (is (> (second green) (second bg)) "greener than the background")
      (is (< (theme/luminance green) 0.1) "still a dark colour")))
  (testing "tinted roles: diff lines and inline code"
    (let [r (theme/roles {:colors 256 :polarity :dark})]
      (is (= {:bg 22} (:diff-add r)))
      (is (= {:fg 3 :bg 237} (:md-code r))))
    (let [r (theme/roles {:colors 256 :polarity :light})]
      (is (= {:bg 254} (:md-code r)) "the terminal's text colour on light chips")))
  (testing "user messages: tinted from their bar's colour as the terminal told it, as eca-emacs"
    (let [dracula {:colors theme/truecolor :polarity :dark :background [40 42 54]}]
      (is (= [70 63 93] (theme/tint (assoc dracula :palette {4 [189 147 249]}) :user))
          "20% of Dracula's purple")
      (is (= {:bg [70 63 93]} (:user-band (theme/roles (assoc dracula :palette {4 [189 147 249]}))))))
    (is (= [215 233 241] (theme/tint {:colors theme/truecolor :polarity :light :background [250 250 250]
                                      :palette {4 [1 132 188]}} :user))
        "14% of One Half Light's blue")
    (is (= [60 60 91] (theme/tint {:colors theme/truecolor :polarity :dark :background [40 42 54]} :user))
        "a blue-violet until the terminal tells its colour")
    (is (= 236 (theme/tint {:colors 256 :polarity :dark :palette {4 [189 147 249]}} :user)))
    (is (= 189 (theme/tint {:colors 256 :polarity :light} :user)))
    (is (= {} (:user-band (theme/roles {:colors theme/truecolor}))) "no band while the background is unknown")))

(deftest band-test
  (with-profile {:colors theme/truecolor :polarity :dark :background [40 42 54] :palette {4 [189 147 249]}}
    (let [on (theme/sgr :user-band)]
      (testing "an erase in the band's colour fills the row, then the line, its resets back to the band"
        (is (= "\033[48;2;70;63;93m" on))
        (is (= (str on "\033[K" " " (theme/sgr :user-bar) "▍" theme/reset on " hi" theme/reset)
               (theme/band :user-band (str " " (theme/paint :user-bar "▍") " hi"))))
        (is (= (str on "\033[K" (theme/sgr :bold) "x" theme/reset on "y" theme/reset)
               (theme/band :user-band (str (theme/paint :bold "x") "y")))
            "the line's own styles keep their place")
        (is (= " ▍ hi" (theme/strip-ansi (theme/band :user-band " ▍ hi"))))
        (is (= 5 (theme/width (theme/band :user-band " ▍ hi"))) "the erase has no width"))))
  (testing "no band colour (unknown background, NO_COLOR): the line as it is"
    (with-profile {:colors theme/truecolor}
      (is (= " ▍ hi" (theme/band :user-band " ▍ hi"))))
    (binding [theme/*color?* false]
      (with-profile {:colors theme/truecolor :polarity :dark :background [40 42 54]}
        (is (= " ▍ hi" (theme/band :user-band " ▍ hi")))))))

(deftest set-profile-test
  (let [before theme/*profile*]
    (try
      (theme/set-profile! {:colors 8})
      (is (= "\033[2m" (theme/sgr :muted)))
      (finally
        (theme/set-profile! before)))
    (is (= "\033[38;5;245m" (theme/sgr :muted)))))
