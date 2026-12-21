(ns eca-cli.graphics
  "Images shown in the terminal: kitty's graphics protocol with its Unicode
  placeholders (kitty 0.28+, Ghostty), inside tmux too when it lets the
  protocol through (`allow-passthrough on`).

  An image is sent to the terminal once, quietly (`q=2`: no replies to read
  among the keys), with a virtual placement `cols` × `rows` cells big. It
  shows wherever text made of placeholders is: U+10EEEE in a foreground
  colour that tells the image, with diacritics that tell each cell's row and
  column. That text is just text, so the image goes everywhere eca-cli's
  lines go: the terminal's history, JLine's live region, the full screen,
  tmux's panes and scrollback.

  `*support*` says what this terminal can do (`setup!`, once at startup),
  `placement` how an `:image` item shows at a width, `rows` its lines,
  `transmission` what sends it (`eca-cli.render` sends each image once per
  screen)."
  (:require [babashka.process :as proc]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.io FileInputStream]
           [java.nio.file Files]
           [java.util Base64]))

;; --- What the terminal can do ---

(def ^:dynamic *support*
  "How this terminal shows images: `{:protocol :kitty :tmux? bool}` (inside
  tmux, what's sent goes through its passthrough), `{:hint text}` when it
  could with a setting, or nil."
  nil)

(defn set-support!
  "Draw images from now on as `support` says (see `*support*`)."
  [support]
  (alter-var-root #'*support* (constantly support)))

(defn- kitty-like?
  "A terminal that shows images through Unicode placeholders, by its name
  (`TERM`) or the type tmux tells of it: kitty, Ghostty."
  [s]
  (boolean (re-find #"(?i)kitty|ghostty" (str s))))

(defn tmux-info
  "What tmux tells of the terminal it runs in, for the pane eca-cli is in:
  `{:term-name :term-type :passthrough}` (its `client_termname`,
  `client_termtype` and `allow-passthrough`), nil when tmux can't say,
  soon enough not to hold eca-cli's start up."
  []
  (try
    (let [run (fn [& args]
                (let [p (proc/process (into ["tmux"] args) {:out :string :err :string})
                      {:keys [exit out]} (deref p 2000 nil)]
                  (when (nil? exit) (proc/destroy-tree p))
                  (when (= 0 exit) (str/trim out))))
          [term-name term-type] (some-> (run "display-message" "-p" "#{client_termname}\t#{client_termtype}")
                                        (str/split #"\t" 2))]
      (when term-name
        {:term-name   term-name
         :term-type   term-type
         :passthrough (run "show-options" "-Apv" "allow-passthrough")}))
    (catch Exception _ nil)))

(defn detect
  "How a terminal shows images (see `*support*`), from the environment
  `env` and, inside tmux, what tmux tells of the terminal it runs in
  (`tmux`, see `tmux-info`). `ECA_CLI_IMAGES` is the user's say: `off`, or
  `kitty` for terminals that speak kitty's protocol but don't tell. Not in
  Zellij, which keeps the protocol from the terminal it runs in."
  [env tmux]
  (let [setting (some-> (get env "ECA_CLI_IMAGES") str/trim str/lower-case)
        forced? (= "kitty" setting)]
    (cond
      (#{"0" "off" "no" "false" "none"} setting)
      nil

      (and (not forced?) (not (str/blank? (get env "ZELLIJ"))))
      nil

      (not (str/blank? (get env "TMUX")))
      (let [{:keys [term-name term-type passthrough]} tmux]
        (cond
          (not (or forced? (kitty-like? term-name) (kitty-like? term-type))) nil
          (or (#{"on" "all"} passthrough) (and forced? (nil? tmux)))     {:protocol :kitty :tmux? true}
          :else                                                           {:hint "set -g allow-passthrough on in tmux to see images here"}))

      (or forced?
          (kitty-like? (get env "TERM"))
          (kitty-like? (get env "TERM_PROGRAM"))
          (and (not (str/blank? (get env "KITTY_WINDOW_ID")))
               (not (str/starts-with? (str (get env "TERM")) "screen"))))
      {:protocol :kitty :tmux? false})))

(defn setup!
  "Find out how this terminal shows images (`detect`), once at startup."
  []
  (let [env (System/getenv)]
    (set-support! (detect env (when-not (str/blank? (get env "TMUX")) (tmux-info))))))

;; --- Images ---

(defn png-size
  "`[width height]` in pixels of the PNG `bytes` start with (its IHDR
  chunk), nil when they aren't a PNG's."
  [^bytes bytes]
  (when (and bytes (>= (alength bytes) 24)
             (= [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A] (mapv #(bit-and (aget bytes %) 0xff) (range 8)))
             (= "IHDR" (String. bytes 12 4 "ISO-8859-1")))
    (let [int-at (fn [i] (reduce #(bit-or (bit-shift-left %1 8) (bit-and (aget bytes (+ i %2)) 0xff)) 0 (range 4)))
          w      (int-at 16)
          h      (int-at 20)]
      (when (and (pos? w) (pos? h)) [w h]))))

(defonce ^:private file-infos (atom {}))

(defn- file-info
  "What eca-cli needs of an image file: its size in bytes and, for a PNG, in
  pixels. Nil while it isn't there. Images are saved once, named after
  their content, so what's found is kept."
  [path]
  (or (@file-infos path)
      (let [f (io/file (str path))]
        (when (.isFile f)
          (let [info {:bytes (.length f)
                      :px    (with-open [in (FileInputStream. f)]
                               (let [head (byte-array 24)]
                                 (when (= 24 (.read in head)) (png-size head))))}]
            (swap! file-infos assoc path info)
            info)))))

(def ^:private cell-px
  "A cell's size in pixels, [width height], as a guess: the image keeps its
  shape anyway, kitty fits it to the cells it gets."
  [10 20])

(def max-cols 60)
(def max-rows 20)

(def ^:private max-bytes
  "Bigger images aren't sent: it'd hold the screen up."
  (* 8 1024 1024))

(defn grid
  "`[cols rows]` an image `[w h]` pixels big takes: its own size in cells
  (`cell-px`), shrunk to fit `cols-max` × `rows-max`, its shape kept."
  [[w h] cols-max rows-max]
  (let [[cw ch] cell-px
        cols    (max 1 (long (Math/ceil (/ (double w) cw))))
        rows    (max 1 (long (Math/ceil (/ (double h) ch))))
        scale   (min 1.0 (/ (double cols-max) cols) (/ (double rows-max) rows))]
    [(max 1 (long (Math/round (* cols scale)))) (max 1 (long (Math/round (* rows scale))))]))

;; --- Image ids ---
;;
;; An image's id is in its placeholders' foreground colour, a 256-colour
;; index (16 to 255: tmux sends the first 16 as plain SGR codes, and
;; truecolor may not get through tmux and JLine as it is), and a third
;; diacritic, its most significant byte. Ids are kitty's for the whole
;; window, every tmux pane's alike: each eca-cli starts its most
;; significant byte somewhere at random.

(def ^:private id-base (rand-int 255))

(defonce ^:private ids (atom {:next 0 :by-key {}}))

(defn- id-of [n]
  (+ 16 (mod n 240)
     (bit-shift-left (inc (mod (+ id-base (quot n 240)) 255)) 24)))

(defn image-id
  "The id of an image shown as `key` (its file and size: one id per size,
  as each size has its own placement), the same each time."
  [key]
  (let [{:keys [by-key]} (swap! ids (fn [{:keys [next by-key] :as s}]
                                      (if (contains? by-key key)
                                        s
                                        {:next (inc next) :by-key (assoc by-key key next)})))]
    (id-of (by-key key))))

(defn placement
  "How an `:image` item shows inline in `width` columns: `{:id :path :cols
  :rows}`, or nil when it can't (no support, not a PNG, its file gone or
  too big, too narrow). Its rows go 2 columns in, a column left after them."
  [item width]
  (when (and (= :kitty (:protocol *support*))
             (= "image/png" (:media-type item))
             (:path item))
    (let [path (str (:path item))
          {:keys [bytes px]} (file-info path)
          cols-max (min max-cols (- width 3))]
      (when (and px (<= bytes max-bytes) (pos? cols-max))
        (let [[cols rows] (grid px cols-max max-rows)]
          {:id (image-id [path cols rows]) :path path :cols cols :rows rows})))))

;; --- Placeholders ---

(def diacritics
  "The combining characters telling a placeholder's row, column and the id's
  most significant byte: the nth one is n. kitty's rowcolumn-diacritics.txt."
  [0x0305 0x030D 0x030E 0x0310 0x0312 0x033D 0x033E 0x033F 0x0346 0x034A 0x034B 0x034C
   0x0350 0x0351 0x0352 0x0357 0x035B 0x0363 0x0364 0x0365 0x0366 0x0367 0x0368 0x0369
   0x036A 0x036B 0x036C 0x036D 0x036E 0x036F 0x0483 0x0484 0x0485 0x0486 0x0487 0x0592
   0x0593 0x0594 0x0595 0x0597 0x0598 0x0599 0x059C 0x059D 0x059E 0x059F 0x05A0 0x05A1
   0x05A8 0x05A9 0x05AB 0x05AC 0x05AF 0x05C4 0x0610 0x0611 0x0612 0x0613 0x0614 0x0615
   0x0616 0x0617 0x0657 0x0658 0x0659 0x065A 0x065B 0x065D 0x065E 0x06D6 0x06D7 0x06D8
   0x06D9 0x06DA 0x06DB 0x06DC 0x06DF 0x06E0 0x06E1 0x06E2 0x06E4 0x06E7 0x06E8 0x06EB
   0x06EC 0x0730 0x0732 0x0733 0x0735 0x0736 0x073A 0x073D 0x073F 0x0740 0x0741 0x0743
   0x0745 0x0747 0x0749 0x074A 0x07EB 0x07EC 0x07ED 0x07EE 0x07EF 0x07F0 0x07F1 0x07F3
   0x0816 0x0817 0x0818 0x0819 0x081B 0x081C 0x081D 0x081E 0x081F 0x0820 0x0821 0x0822
   0x0823 0x0825 0x0826 0x0827 0x0829 0x082A 0x082B 0x082C 0x082D 0x0951 0x0953 0x0954
   0x0F82 0x0F83 0x0F86 0x0F87 0x135D 0x135E 0x135F 0x17DD 0x193A 0x1A17 0x1A75 0x1A76
   0x1A77 0x1A78 0x1A79 0x1A7A 0x1A7B 0x1A7C 0x1B6B 0x1B6D 0x1B6E 0x1B6F 0x1B70 0x1B71
   0x1B72 0x1B73 0x1CD0 0x1CD1 0x1CD2 0x1CDA 0x1CDB 0x1CE0 0x1DC0 0x1DC1 0x1DC3 0x1DC4
   0x1DC5 0x1DC6 0x1DC7 0x1DC8 0x1DC9 0x1DCB 0x1DCC 0x1DD1 0x1DD2 0x1DD3 0x1DD4 0x1DD5
   0x1DD6 0x1DD7 0x1DD8 0x1DD9 0x1DDA 0x1DDB 0x1DDC 0x1DDD 0x1DDE 0x1DDF 0x1DE0 0x1DE1
   0x1DE2 0x1DE3 0x1DE4 0x1DE5 0x1DE6 0x1DFE 0x20D0 0x20D1 0x20D4 0x20D5 0x20D6 0x20D7
   0x20DB 0x20DC 0x20E1 0x20E7 0x20E9 0x20F0 0x2CEF 0x2CF0 0x2CF1 0x2DE0 0x2DE1 0x2DE2
   0x2DE3 0x2DE4 0x2DE5 0x2DE6 0x2DE7 0x2DE8 0x2DE9 0x2DEA 0x2DEB 0x2DEC 0x2DED 0x2DEE
   0x2DEF 0x2DF0 0x2DF1 0x2DF2 0x2DF3 0x2DF4 0x2DF5 0x2DF6 0x2DF7 0x2DF8 0x2DF9 0x2DFA
   0x2DFB 0x2DFC 0x2DFD 0x2DFE 0x2DFF 0xA66F 0xA67C 0xA67D 0xA6F0 0xA6F1 0xA8E0 0xA8E1
   0xA8E2 0xA8E3 0xA8E4 0xA8E5 0xA8E6 0xA8E7 0xA8E8 0xA8E9 0xA8EA 0xA8EB 0xA8EC 0xA8ED
   0xA8EE 0xA8EF 0xA8F0 0xA8F1 0xAAB0 0xAAB2 0xAAB3 0xAAB7 0xAAB8 0xAABE 0xAABF 0xAAC1
   0xFE20 0xFE21 0xFE22 0xFE23 0xFE24 0xFE25 0xFE26 0x10A0F 0x10A38 0x1D185 0x1D186 0x1D187
   0x1D188 0x1D189 0x1D1AA 0x1D1AB 0x1D1AC 0x1D1AD 0x1D242 0x1D243 0x1D244])

(def ^:private placeholder (String. (Character/toChars 0x10EEEE)))

(defn- diacritic [n] (String. (Character/toChars (int (nth diacritics n)))))

(defn- fg [index] (str "\u001b[38;5;" index "m"))

(def ^:private reset "\u001b[0m")

(defn rows
  "The lines showing image `p` (a `placement`), 2 columns in: placeholders
  in the colour of its id, each with its row, column and the id's most
  significant byte, so every cell says all of it.

  JLine redraws a line from where it starts to differ from what it drew
  there to where they end alike, character by character: two rows of an
  image differ only in diacritics, and redrawing from inside a cell would
  stack a new diacritic on the old ones (the full screen scrolling, the
  live region moving). So each row starts and ends with spaces in a colour
  of its own, which shows nothing but makes JLine redraw it whole."
  [{:keys [id cols rows]}]
  (let [index (bit-and id 0xff)
        msb   (bit-shift-right id 24)
        guard (fn [r] (fg (+ 16 (mod (+ index (* 31 msb) r) 240))))]
    (mapv (fn [r]
            (str (guard r) "  " reset
                 (fg index)
                 (apply str (for [c (range cols)]
                              (str placeholder (diacritic r) (diacritic c) (diacritic msb))))
                 reset
                 (guard r) " " reset))
          (range rows))))

;; --- Sending ---

(def ^:private chunk-size
  "Base64 bytes per escape code, as kitty's protocol asks at most."
  4096)

(defn- apc [s] (str "\u001b_G" s "\u001b\\"))

(defn- through-tmux
  "`s` wrapped for tmux to pass on to the terminal it runs in: its escapes
  doubled, in a DCS addressed to tmux."
  [s]
  (str "\u001bPtmux;" (str/replace s "\u001b" "\u001b\u001b") "\u001b\\"))

(defn transmission
  "What sends image `p` (a `placement`) to the terminal and places it
  virtually, its size in cells, for placeholders to show: its PNG in
  base64 chunks, quietly (no replies), the cursor left where it is.
  Through tmux's passthrough when `*support*` says so. Nil when its file
  can't be read."
  [{:keys [id path cols rows]}]
  (try
    (let [data   (.encodeToString (Base64/getEncoder) (Files/readAllBytes (.toPath (io/file path))))
          n      (count data)
          chunks (mapv #(subs data % (min n (+ % chunk-size))) (range 0 n chunk-size))
          last-i (dec (count chunks))
          codes  (map-indexed
                   (fn [i chunk]
                     (let [more (if (< i last-i) 1 0)]
                       (apc (str (if (zero? i)
                                   (str "a=T,U=1,f=100,t=d,i=" id ",c=" cols ",r=" rows ",q=2,C=1,m=" more)
                                   (str "m=" more ",q=2"))
                                 ";" chunk))))
                   chunks)]
      (apply str (if (:tmux? *support*) (map through-tmux codes) codes)))
    (catch Exception _ nil)))
