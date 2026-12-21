(ns eca-cli.theme
  "Colours and text attributes for the whole UI, by role.

  A style is a map of `:fg`/`:bg` colours plus `:bold` `:dim` `:italic`
  `:underline` `:reverse` `:strike`, a role keyword, or a vector of roles
  merged in order. A colour is an ANSI index (0-15 follow the terminal's own
  palette, 16-255 the fixed 256-colour cube and greys), a `\"#rrggbb\"`
  string (server-provided colours) or an `[r g b]` vector.

  Roles favour the ANSI 16 palette, so eca-cli takes on the colours of the
  user's terminal theme. The rest depends on the terminal's colour profile,
  `*profile*`, set once the TUI knows it (`set-profile!`):

  - `:colors`, how many colours the terminal shows: 8, 16, 256 or
    `truecolor`. Every colour is brought down to that here, at the source,
    so what's printed into the terminal's history and what JLine redraws
    in the live region get the same codes (JLine only re-encodes the live
    region, and on an 8-colour terminal turns mid greys into cyan or
    white). Below 256 colours, greys are `dim` instead.
  - `:polarity`, `:dark` or `:light` (nil while unknown), and
    `:background`, its colour as `[r g b]` when the terminal told it.
    Greys get lighter on a dark background and darker on a light one, so
    secondary text stays readable and rules stay discreet on both; diff
    lines and inline code get backgrounds tinted from it. While unknown,
    greys are mid-tones that read on both, and nothing is tinted.
  - `:palette`, the terminal's own colours it told, `{index [r g b]}`:
    user messages are tinted with their bar's.
  - `:italic?`, false where italics show as reverse video (`screen`
    terminals, tmux's included): no italics then.

  `NO_COLOR` (no-color.org) turns colours off and keeps the attributes."
  (:require [clojure.string :as str]
            [charm.ansi.width :as aw]))

(def ^:dynamic *color?*
  "False when colours are disabled (`NO_COLOR` set). Attributes still apply."
  (str/blank? (System/getenv "NO_COLOR")))

(def reset "\033[0m")

;; --- Colour maths ---

(def truecolor
  "`:colors` of a truecolor terminal, as JLine counts it (`max_colors`)."
  16777216)

(defn hex->rgb
  "[r g b] for a `#rrggbb` (or `rrggbb`) string, nil when it isn't one."
  [s]
  (when-let [[_ hex] (and (string? s) (re-matches #"#?([0-9a-fA-F]{6})" s))]
    (mapv #(Integer/parseInt (subs hex % (+ % 2)) 16) [0 2 4])))

(def ^:private cube-levels [0 95 135 175 215 255])

(defn- index->rgb
  "[r g b] of a 256-colour index from 16 up: the 6×6×6 cube, then greys."
  [n]
  (if (< n 232)
    (let [n (- n 16)]
      [(cube-levels (quot n 36)) (cube-levels (mod (quot n 6) 6)) (cube-levels (mod n 6))])
    (let [v (+ 8 (* 10 (- n 232)))] [v v v])))

(defn- distance [a b]
  (reduce + (map (fn [x y] (let [d (- x y)] (* d d))) a b)))

(defn rgb->256
  "The 256-colour index nearest to `[r g b]`, from the cube or the greys."
  [[r g b :as rgb]]
  (let [level (fn [v] (cond (< v 48) 0 (< v 115) 1 :else (quot (- v 35) 40)))
        cube  (+ 16 (* 36 (level r)) (* 6 (level g)) (level b))
        grey  (+ 232 (min 23 (max 0 (quot (- (quot (+ r g b) 3) 3) 10))))]
    (if (< (distance rgb (index->rgb grey)) (distance rgb (index->rgb cube))) grey cube)))

(defn ->16
  "The one of the terminal's 16 colours nearest to 256-colour index `n`, as
  ansi-styles picks it: the channels that dominate, bright when one is full."
  [n]
  (if (< n 16)
    n
    (let [[r g b] (if (>= n 232)
                    (repeat 3 (/ (+ 8 (* 10 (- n 232))) 255.0))
                    (let [n (- n 16)]
                      [(/ (quot n 36) 5.0) (/ (quot (mod n 36) 6) 5.0) (/ (mod n 6) 5.0)]))
          value   (* 2 (max r g b))]
      (if (zero? value)
        0
        (+ (bit-or (bit-shift-left (Math/round (double b)) 2)
                   (bit-shift-left (Math/round (double g)) 1)
                   (Math/round (double r)))
           (if (== value 2) 8 0))))))

(defn fit-color
  "`color` (an index or `[r g b]`) as the nearest one a terminal showing
  `colors` colours has: `[r g b]` at truecolor, otherwise an index."
  [color colors]
  (let [rgb? (vector? color)]
    (cond
      (and rgb? (>= colors truecolor)) color
      rgb?                             (fit-color (rgb->256 color) colors)
      (>= colors 256)                  color
      (>= colors 16)                   (->16 color)
      :else                            (let [c (->16 color)] (if (>= c 8) (- c 8) c)))))

(defn- channel [v]
  (let [c (/ v 255.0)]
    (if (<= c 0.04045) (/ c 12.92) (Math/pow (/ (+ c 0.055) 1.055) 2.4))))

(defn luminance
  "Relative luminance (WCAG) of `[r g b]`, from 0 (black) to 1 (white)."
  [[r g b]]
  (+ (* 0.2126 (channel r)) (* 0.7152 (channel g)) (* 0.0722 (channel b))))

(defn polarity-of
  "`:dark` or `:light`, for a background `[r g b]`: darker than a mid grey
  (L* 50) is dark."
  [rgb]
  (if (< (luminance rgb) 0.18) :dark :light))

(defn- blend
  "`over` laid on `under` at `alpha` (0 to 1)."
  [over under alpha]
  (mapv (fn [o u] (int (Math/round (double (+ (* alpha o) (* (- 1 alpha) u)))))) over under))

;; --- The terminal's colour profile ---

(def default-profile
  "Until the terminal says otherwise: colours go out as given (JLine
  re-encodes them for the live region), the background is unknown."
  {:colors truecolor})

(def ^:dynamic *profile*
  "What the terminal can show: `{:colors n :polarity :dark|:light|nil
  :background [r g b]|nil :palette {index [r g b]} :italic? bool}` (see
  the namespace doc)."
  default-profile)

(defn set-profile!
  "Draw everything from now on for the terminal's `profile`."
  [profile]
  (alter-var-root #'*profile* (constantly profile)))

(def ^:private tints
  "Background tints: a hue (or the terminal's colour of that `:palette`
  index, when it told it), how much of it goes over a dark or a light
  background, and the 256-colour stand-ins [dark light] for when only the
  polarity is known."
  {:green {:rgb [46 160 67]   :dark 0.25 :light 0.18 :x256 [22 194]}
   :red   {:rgb [248 81 73]   :dark 0.25 :light 0.15 :x256 [52 224]}
   :chip  {:rgb [128 128 128] :dark 0.20 :light 0.12 :x256 [237 254]}
   ;; User messages, from the colour of their bar (`:user-bar`), as
   ;; eca-emacs tints them; a blue-violet until the terminal tells it.
   :user  {:rgb [140 130 240] :palette 4 :dark 0.20 :light 0.14 :x256 [236 189]}})

(def palette-indices
  "The colours of the terminal's palette tints come from (`:palette`),
  which eca-cli asks it for (`eca-cli.terminal/ask-colors!`)."
  (into (sorted-set) (keep :palette) (vals tints)))

(defn tint
  "A background colour for `profile` tinted toward `hue` (`:green`, `:red`,
  `:chip`, a neutral one, or `:user`, the colour of user messages' bar):
  blended into the terminal's own background at truecolor, a fixed
  256-colour one when only the polarity is known. Nil below 256 colours or
  while the polarity is unknown: a tint chosen blind could be darker than
  a light background or lighter than a dark one."
  [{:keys [colors polarity background palette]} hue]
  (let [{:keys [x256] :as t} (tints hue)
        rgb (or (get palette (:palette t)) (:rgb t))]
    (cond
      (or (nil? polarity) (< colors 256))   nil
      (and background (>= colors truecolor)) (blend rgb background (t polarity))
      :else                                  (x256 (if (= :dark polarity) 0 1)))))

;; --- Roles ---

(defn- greys
  "Styles for [secondary tertiary rule] text: lighter on dark backgrounds,
  darker on light ones, mid-tones that read on both while unknown, and
  `dim` when the terminal has too few colours for greys (an 8-colour one
  would show a mid grey as cyan or white)."
  [{:keys [colors polarity]}]
  (cond
    (< colors 256)      [{:dim true} {:dim true} {:dim true}]
    (= :dark polarity)  [{:fg 246} {:fg 244} {:fg 240}]
    (= :light polarity) [{:fg 242} {:fg 245} {:fg 249}]
    :else               [{:fg 245} {:fg 242} {:fg 240}]))

(defn roles
  "The role table for a terminal `profile`."
  [profile]
  (let [[muted subtle border] (greys profile)
        few?   (< (:colors profile) 256)
        light? (= :light (:polarity profile))
        green  (tint profile :green)
        red    (tint profile :red)
        chip   (tint profile :chip)
        user   (tint profile :user)]
    {;; --- chrome ---
     :muted         muted                         ; secondary text
     :subtle        subtle                        ; tertiary text, hints
     :border        border                        ; dividers, box and table rules
     :accent        {:fg 6}                       ; ECA teal/cyan
     :accent-bold   {:fg 6 :bold true}
     :success       {:fg 2}
     :warning       {:fg 3}
     :error         {:fg 1}
     :info          {:fg 4}
     :bold          {:bold true}
     :prompt        {:fg 2 :bold true}            ; `> `, as eca-emacs
     :user-bar      {:fg 4}                       ; bar left of user messages
     :user-band     (if user {:bg user} {})       ; their rows' background, tinted from the bar (`band`)
     :server-note   {:fg 5}                       ; server system messages, as eca-emacs' system face
     :at-ref        {:fg 6 :bold true}            ; @path tokens
     :thinking      (assoc muted :italic true)
     :focus         (if few? {:reverse true} (assoc muted :reverse true)) ; focused block (fg becomes the bar)
     :task-done     (assoc muted :strike true)    ; task panel: finished tasks
     :key           {:bold true}                  ; key hints: the key
     :key-desc      muted                         ; key hints: what it does
     ;; --- blocks: the bar along tool calls, reasoning and hooks, coloured
     ;; as eca-emacs and the webview colour them ---
     :tool-label    {:fg 2}                       ; tool calls' labels, as eca-emacs' (function names' face)
     :chevron       muted                         ; › / ⌄ before the bar of blocks that expand
     :bar-running   {:fg 6}                       ; tool calls being prepared or running
     :bar-pending   {:fg 3}                       ; waiting for approval
     :bar-success   {:fg 2}
     :bar-error     {:fg 1}                       ; failed or rejected
     :bar-subagent  {:fg 5}                       ; sub-agents, whatever their tool calls do
     :bar-reason    muted                         ; reasoning: the colour of its label
     :bar-hook      {:fg 4}
     ;; --- diffs: tinted lines when the background is known, else coloured text ---
     :diff-add      (if green {:bg green} {:fg 2})
     :diff-del      (if red {:bg red} {:fg 1})
     :diff-add-mark {:fg 2}                       ; the + of a line, +N counts
     :diff-del-mark {:fg 1}                       ; the - of a line, −N counts
     :diff-hunk     {:fg 6}                       ; @@ headers, cyan as in git
     :diff-ctx      muted
     ;; --- markdown ---
     :md-h1         {:fg 6 :bold true :underline true}
     :md-h2         {:fg 4 :bold true}
     :md-h3         {:fg 2 :bold true}
     :md-h4         {:bold true :italic true}
     :md-strong     {:fg 5 :bold true}            ; **bold**, unless inside something coloured
     :md-code       (cond (nil? chip) {:fg 3}     ; inline code, on a chip when known
                          light?      {:bg chip}  ; yellow reads poorly on light chips
                          :else       {:fg 3 :bg chip})
     :md-link       {:fg 4 :underline true}
     :md-url        muted
     :md-bullet     {:fg 6}
     :md-quote-bar  border
     :md-quote      {:italic true}
     :md-fence      border
     :md-hr         border
     :md-table      border                        ; table rules
     :md-th         {:bold true}
     :md-checked    {:fg 2}
     :md-unchecked  muted
     :md-html       muted
     ;; --- code blocks ---
     :syn-comment   (assoc muted :italic true)
     :syn-string    {:fg 2}
     :syn-number    {:fg 3}
     :syn-keyword   {:fg 5}
     :syn-constant  {:fg 6}                       ; true/false/nil, Clojure :keywords
     :syn-type      {:fg 3}
     :syn-fn        {:fg 4}                       ; called functions, shell commands
     :syn-def       {:fg 4 :bold true}}))         ; names being defined

(def ^:private roles-of (memoize roles))

(declare merge-styles)

(defn style-of
  "The style map for a role keyword or a vector of roles (merged in order),
  for the current profile; `style` itself when it's a map."
  [style]
  (cond
    (keyword? style) (get (roles-of *profile*) style)
    (vector? style)  (apply merge-styles style)
    :else            style))

;; --- Escapes ---

(defn- rgb-of
  "`[r g b]` of a colour, nil for the terminal's own 16 (and invalid ones)."
  [color]
  (cond
    (int? color)    (when (<= 16 color 255) (index->rgb color))
    (vector? color) color
    :else           (hex->rgb color)))

(defn- grey?
  "A grey, or nearly (the server's `#5c6370`), neither black nor white.
  With fewer than 256 colours the nearest is black or white, invisible on
  one background or the other: dimmed text it is, as for the roles."
  [color]
  (when-let [[r g b] (rgb-of color)]
    (and (< (- (max r g b) (min r g b)) 40)
         (< 40 (quot (+ r g b) 3) 215))))

(defn- color-params [color base]
  (let [c (cond
            (int? color)    (when (<= 0 color 255) color)
            (vector? color) color
            :else           (hex->rgb color))
        c (some-> c (fit-color (:colors *profile*)))]
    (cond
      (nil? c)    nil
      (vector? c) (into [(+ base 8) 2] c)
      (<= c 7)    [(+ base c)]
      (<= c 15)   [(+ base 60 (- c 8))]
      :else       [(+ base 8) 5 c])))

(defn sgr
  "SGR escape for a style (map, role or roles), \"\" when it sets nothing.
  Colours are brought down to what the profile's terminal shows; below 256
  colours a grey text colour is dim text, a grey background none. Italic
  is left out where the terminal shows it reversed (`:italic?` false)."
  [style]
  (let [{:keys [fg bg bold dim italic underline reverse strike]} (style-of style)
        few?   (< (:colors *profile*) 256)
        dim-fg (and *color?* few? fg (grey? fg))
        params (cond-> []
                 bold                (conj 1)
                 (or dim dim-fg)     (conj 2)
                 (and italic (not (false? (:italic? *profile*)))) (conj 3)
                 underline           (conj 4)
                 reverse             (conj 7)
                 strike              (conj 9)
                 (and *color?* fg (not dim-fg))               (into (color-params fg 30))
                 (and *color?* bg (not (and few? (grey? bg)))) (into (color-params bg 40)))]
    (if (seq params)
      (str "\033[" (str/join ";" params) "m")
      "")))

(defn paint
  "`text` wrapped in `style` (a map, role or roles) and a reset."
  [style text]
  (let [text (str text)
        on   (sgr style)]
    (if (or (= "" on) (= "" text))
      text
      (str on text reset))))

(def erase-line
  "EL (erase in line): clears the row from the cursor on, in the
  background colour on (as xterm and tmux do, `bce`)."
  "\033[K")

(defn band
  "`line` on `style`'s background across its whole row, as eca-emacs
  tints user messages: an erase (EL) in that colour fills the row first,
  then `line` follows with its colours reset back to it. That's how the
  terminal's history gets it: on a narrower terminal, an erased row
  reflows without spilling into the next one, as spaces would (tmux).
  JLine drops the erase: `eca-cli.render` turns it into spaces for the
  live region and the full screen. `line` as it is when the style has no
  background for this terminal."
  [style line]
  (let [on (sgr style)]
    (if (= "" on)
      line
      (let [line (cond-> line (str/ends-with? line reset) (subs 0 (- (count line) (count reset))))]
        (str on erase-line (str/replace line reset (str reset on)) reset)))))

(defn merge-styles
  "Combine styles (maps, roles or vectors of roles); later ones win per
  attribute."
  [& styles]
  (apply merge (map style-of styles)))

(def strip-ansi aw/strip-ansi)

(def width
  "Display width in terminal cells, escape codes excluded."
  aw/string-width)

(defn pad-right
  "`s` padded with spaces to `w` display cells."
  [s w]
  (let [n (- w (width s))]
    (if (pos? n) (str s (apply str (repeat n " "))) s)))

;; --- Agents ---

(def ^:private agent-colors
  "Badge colours for agents without a fixed one, picked by name."
  [4 5 3 2 6])

(defn agent-color
  "A stable colour per agent: `code` gets the accent, `plan` magenta."
  [agent]
  (case agent
    "code" 6
    "plan" 5
    (nth agent-colors (mod (hash (str agent)) (count agent-colors)))))
