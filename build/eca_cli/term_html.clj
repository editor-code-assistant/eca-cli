(ns eca-cli.term-html
  "Terminal screens to pictures: lines with ANSI SGR codes (and tmux's
  alternate charset) to HTML in a terminal colour scheme, and HTML to PNG
  with headless Chrome. How `bb demo` draws its frames and `bb theme` its
  previews."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str])
  (:import [org.jline.utils AttributedString]))

(def schemes
  "Terminal colour schemes: text, background, the 16 ANSI colours, and how
  far DIM fades text (`:faint`, an opacity, as the terminal's own setting:
  kitty's `dim_opacity` is 0.4)."
  {;; The README's demo.
   :catppuccin-mocha {:name "Catppuccin Mocha" :fg "#cdd6f4" :bg "#1e1e2e" :faint 0.6
                      :base ["#45475a" "#f38ba8" "#a6e3a1" "#f9e2af" "#89b4fa" "#f5c2e7" "#94e2d5" "#bac2de"
                             "#585b70" "#f38ba8" "#a6e3a1" "#f9e2af" "#89b4fa" "#f5c2e7" "#94e2d5" "#a6adc8"]}
   :dracula          {:name "Dracula (kitty)" :fg "#f8f8f2" :bg "#282a36" :faint 0.4
                      :base ["#21222c" "#ff5555" "#50fa7b" "#f1fa8c" "#bd93f9" "#ff79c6" "#8be9fd" "#f8f8f2"
                             "#6272a4" "#ff6e6e" "#69ff94" "#ffffa5" "#d6acff" "#ff92df" "#a4ffff" "#ffffff"]}
   :one-half-light   {:name "One Half Light" :fg "#383a42" :bg "#fafafa" :faint 0.5
                      :base ["#383a42" "#e45649" "#50a14f" "#c18301" "#0184bc" "#a626a4" "#0997b3" "#fafafa"
                             "#4f525d" "#df6c75" "#98c379" "#e4c07a" "#61afef" "#c577dd" "#56b5c1" "#ffffff"]}
   :solarized-dark   {:name "Solarized Dark" :fg "#839496" :bg "#002b36" :faint 0.5
                      :base ["#073642" "#dc322f" "#859900" "#b58900" "#268bd2" "#d33682" "#2aa198" "#eee8d5"
                             "#002b36" "#cb4b16" "#586e75" "#657b83" "#839496" "#6c71c4" "#93a1a1" "#fdf6e3"]}})

(def ^:dynamic *scheme* (:catppuccin-mocha schemes))

(def ^:dynamic *columns*
  "The screen's width, which an erase (EL) in a background colour fills up
  to, as a terminal does (`eca-cli.theme/band`). Nil: erases fill nothing."
  nil)

(defn hex->rgb [s] (mapv #(Integer/parseInt (subs s % (+ % 2)) 16) [1 3 5]))

(defn- xterm256 [n]
  (cond
    (< n 16)  (nth (:base *scheme*) n)
    (< n 232) (let [n  (- n 16)
                    lv [0 95 135 175 215 255]]
                (format "#%02x%02x%02x" (nth lv (quot n 36)) (nth lv (mod (quot n 6) 6)) (nth lv (mod n 6))))
    :else     (let [v (+ 8 (* 10 (- n 232)))] (format "#%02x%02x%02x" v v v))))

(def ^:private acs
  ;; tmux hands back box lines in the DEC special graphics charset.
  {\q "─" \x "│" \l "┌" \k "┐" \m "└" \j "┘" \t "├" \u "┤" \w "┬" \v "┴" \n "┼" \a "▒" \0 "█" \h "░"})

(defn- sgr [st params]
  (loop [st st ps (if (empty? params) [0] params)]
    (if-let [[p & more] (seq ps)]
      (cond
        (= p 0)          (recur {} more)
        (= p 1)          (recur (assoc st :bold true) more)
        (= p 2)          (recur (assoc st :faint true) more)
        (= p 3)          (recur (assoc st :italic true) more)
        (= p 4)          (recur (assoc st :underline true) more)
        (= p 7)          (recur (assoc st :reverse true) more)
        (= p 9)          (recur (assoc st :strike true) more)
        (= p 22)         (recur (dissoc st :bold :faint) more)
        (= p 23)         (recur (dissoc st :italic) more)
        (= p 24)         (recur (dissoc st :underline) more)
        (= p 27)         (recur (dissoc st :reverse) more)
        (= p 29)         (recur (dissoc st :strike) more)
        (<= 30 p 37)     (recur (assoc st :fg (xterm256 (- p 30))) more)
        (<= 90 p 97)     (recur (assoc st :fg (xterm256 (+ 8 (- p 90)))) more)
        (<= 40 p 47)     (recur (assoc st :bg (xterm256 (- p 40))) more)
        (<= 100 p 107)   (recur (assoc st :bg (xterm256 (+ 8 (- p 100)))) more)
        (= p 39)         (recur (dissoc st :fg) more)
        (= p 49)         (recur (dissoc st :bg) more)
        (and (#{38 48} p) (= 5 (first more)))
        (recur (assoc st (if (= 38 p) :fg :bg) (xterm256 (second more))) (drop 2 more))
        (and (#{38 48} p) (= 2 (first more)))
        (let [[_ r g b] more]
          (recur (assoc st (if (= 38 p) :fg :bg) (format "#%02x%02x%02x" r g b)) (drop 4 more)))
        :else            (recur st more))
      st)))

(defn- css [{:keys [fg bg bold faint italic underline reverse strike]}]
  (let [[fg bg] (if reverse [(or bg (:bg *scheme*)) (or fg (:fg *scheme*))] [fg bg])]
    (str (when fg (str "color:" fg ";"))
         (when bg (str "background:" bg ";"))
         (when bold "font-weight:bold;")
         (when faint (str "opacity:" (:faint *scheme* 0.6) ";"))
         (when italic "font-style:italic;")
         (when (or underline strike)
           (str "text-decoration:" (str/join " " (remove nil? [(when underline "underline") (when strike "line-through")])) ";")))))

(defn- esc [s] (-> s (str/replace "&" "&amp;") (str/replace "<" "&lt;") (str/replace ">" "&gt;")))

(defn line->html
  "One terminal line as cells of their width; [html state] (tmux carries
  styles and the charset over lines). An erase (EL) in a background colour
  fills the row with it up to `*columns*`."
  [line [st0 acs0]]
  (let [sb (StringBuilder.) n (count line)]
    (loop [i 0 st st0 acs? acs0 col 0 fill nil]
      (if (>= i n)
        (do (when (and fill *columns* (< col *columns*))
              ;; A space in it, or the empty span has no height.
              (.append sb (str "<span style=\"display:inline-block;width:" (- *columns* col) "ch;"
                               "background:" fill ";\"> </span>")))
            [(str sb) [st acs?]])
        (let [c (.charAt ^String line i)]
          (cond
            (and (= \u001b c) (< (inc i) n) (= \[ (.charAt ^String line (inc i))))
            (let [end    (loop [j (+ i 2)] (if (or (>= j n) (Character/isLetter (.charAt ^String line j))) j (recur (inc j))))
                  params (->> (str/split (subs line (+ i 2) (min end n)) #";") (remove str/blank?) (mapv parse-long))
                  final  (when (< end n) (.charAt ^String line end))]
              (recur (inc end) (if (= \m final) (sgr st params) st) acs? col
                     (if (and (= \K final) (empty? params)) (:bg st) fill)))

            (and (= \u001b c) (< (+ i 2) n) (#{\( \)} (.charAt ^String line (inc i))))
            (recur (+ i 3) st (if (= \( (.charAt ^String line (inc i))) (= \0 (.charAt ^String line (+ i 2))) acs?) col fill)

            (= \u000e c) (recur (inc i) st true col fill)
            (= \u000f c) (recur (inc i) st false col fill)
            (= \u001b c) (recur (+ i 2) st acs? col fill)

            :else
            (let [cp-end (+ i (Character/charCount (.codePointAt ^String line (int i))))
                  raw    (subs line i cp-end)
                  ch     (if acs? (get acs c raw) raw)
                  w      (max 1 (.columnLength (AttributedString. ^String ch)))]
              (.append sb (str "<span style=\"display:inline-block;width:" w "ch;" (css st) "\">" (esc ch) "</span>"))
              (recur cp-end st acs? (+ col w) fill))))))))

(defn screen-pre
  "A screen (its lines) as a `<pre>` in `*scheme*`'s colours."
  [lines]
  (str "<pre style=\"margin:0;padding:14px 16px;font-family:'DejaVu Sans Mono',monospace;font-size:14px;"
       "line-height:17px;white-space:pre;color:" (:fg *scheme*) ";background:" (:bg *scheme*) ";\">"
       (str/join "\n" (first (reduce (fn [[out state] line]
                                       (let [[html state'] (line->html line state)]
                                         [(conj out html) state']))
                                     [[] [{} false]]
                                     lines)))
       "</pre>"))

(defn page
  "A whole HTML page around `body`, on `bg`."
  [body bg]
  (str "<!doctype html><html><head><meta charset='utf-8'><style>body{margin:0;background:" bg ";}</style>"
       "</head><body>" body "</body></html>"))

(defn screen->html
  "A whole page showing a captured screen (one string) in `*scheme*`."
  [screen]
  (page (screen-pre (str/split-lines screen)) (:bg *scheme*)))

(defn chrome []
  (or (some fs/which ["google-chrome" "chromium" "chromium-browser"])
      (throw (ex-info "Chrome or Chromium is needed to draw the pictures." {}))))

(defn screenshot
  "A headless Chrome process drawing `html-file` into `png` at `w`×`h`;
  `profile-dir` keeps concurrent ones apart."
  [html-file png w h profile-dir]
  (p/process [(str (chrome)) "--headless=new" "--disable-gpu" "--no-sandbox" "--hide-scrollbars"
              (str "--user-data-dir=" profile-dir)
              (str "--window-size=" w "," h)
              (str "--screenshot=" png)
              (str "file://" html-file)]
             {:out :string :err :string}))
