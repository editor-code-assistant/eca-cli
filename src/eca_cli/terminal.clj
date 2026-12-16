(ns eca-cli.terminal
  "Terminal setup that charm.clj / JLine don't do for us."
  (:require [babashka.process :as proc]
            [clojure.string :as str]
            [eca-cli.theme :as theme])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.jline.terminal Terminal TerminalBuilder]
           [org.jline.utils InfoCmp$Capability]))

(defn tty?
  "Whether eca-cli's file descriptor `fd` (0 stdin, 1 stdout, 2 stderr) is a
  terminal, asked of `test -t` sharing it: the JVM can't tell for stdin."
  [fd]
  (try
    (zero? (:exit @(proc/process ["test" "-t" (str fd)] {:in :inherit :out :inherit :err :inherit})))
    (catch Exception _ false)))

(defn read-stdin
  "Piped stdin's text, read to its end, or nil when nothing came within
  `first-char-ms`: a program running eca-cli may leave its stdin open with
  nothing to say (an agent's shell tool, some CI), and eca-cli mustn't wait
  on it forever. Once it starts, it's read however long it takes."
  [first-char-ms]
  (let [rdr   *in*
        first (future (.read ^java.io.Reader rdr))
        c     (deref first first-char-ms ::timeout)]
    (cond
      (= ::timeout c) nil
      (neg? c)        ""
      :else           (str (char c) (slurp rdr)))))

(defn ena-acs
  "The terminfo `enacs` (enable alternate character set) string for
  `term-type`, or nil when the terminal has none, is dumb or is unknown.

  Resolved through JLine's own terminfo handling (bundled caps, falling back
  to `infocmp`) so it matches exactly what the renderer will assume."
  [term-type]
  (when (and (seq term-type) (not= "dumb" term-type))
    (try
      (let [out  (ByteArrayOutputStream.)
            term (-> (TerminalBuilder/builder)
                     (.system false)
                     (.type ^String term-type)
                     (.streams (ByteArrayInputStream. (byte-array 0)) out)
                     (.build))]
        (try
          (.puts term InfoCmp$Capability/ena_acs (object-array 0))
          (.flush term)
          (not-empty (.toString out "UTF-8"))
          (finally (.close term))))
      (catch Exception _ nil))))

(defn enable-alt-charset!
  "Send the terminal's `enacs` sequence, if it has one.

  JLine draws the light box-drawing glyphs (─ │ ┌ ┐ └ ┘ ├ ┤ ┬ ┴ ┼) with the
  terminal's alternate character set: it swaps them for their ACS letters
  (`─` → `q`, `│` → `x`, …) wrapped in the terminfo `smacs`/`rmacs` pair. In
  screen/tmux terminfo (`screen-256color`, `tmux-256color`) that pair is
  SO/SI, which only selects line drawing once `enacs` (`ESC ( B ESC ) 0`) has
  designated G1 as the DEC graphics set. ncurses sends `enacs` on startup;
  JLine never does, so inside tmux every divider rendered as `qqqq…`.
  Terminals whose `smacs` is `ESC ( 0` (xterm, kitty, …) have no `enacs`, so
  this is a no-op there."
  []
  (when-let [s (ena-acs (System/getenv "TERM"))]
    (print s)
    (flush)))

;; --- Colours: what the terminal shows, on what background ---

(defn color-level
  "How many colours `terminal` shows, as JLine counts them when it encodes
  output: terminfo's `max_colors`, or `theme/truecolor` when `COLORTERM`
  says truecolor/24bit. 8 when it doesn't tell."
  [^Terminal terminal]
  (or (some-> (.getNumericCapability terminal InfoCmp$Capability/max_colors) long) 8))

(defn env-polarity
  "The background's polarity as the environment `env` tells it, as
  [polarity source]: `ECA_CLI_THEME` (`dark` or `light`) is the user's say
  (`:override`); else `COLORFGBG` (`fg;bg` as ANSI indices, set by rxvt,
  Konsole and a few others), where a bg of 0-6 or 8 is dark, as vim reads
  it. Nil when neither tells."
  [env]
  (let [theme (some-> (get env "ECA_CLI_THEME") str/trim str/lower-case)
        bg    (some-> (get env "COLORFGBG") (str/split #";") last str/trim parse-long)]
    (cond
      (#{"dark" "light"} theme) [(keyword theme) :override]
      bg                        [(if (or (<= 0 bg 6) (= 8 bg)) :dark :light) :colorfgbg])))

(defn color-profile
  "What's known of `terminal`'s colours without asking it (see
  `eca-cli.theme/*profile*`): how many it shows, and its background's
  polarity when `env` tells it, with where that came from (`:source`)."
  [terminal env]
  (let [[polarity source] (env-polarity env)]
    (cond-> {:colors (color-level terminal)}
      polarity (assoc :polarity polarity :source source))))

(def background-query
  "OSC 11 with `?`: the terminal answers with its background colour, as
  input (`ESC ] 11 ; rgb:RRRR/GGGG/BBBB` and BEL or ST). Terminals that
  don't know it stay quiet."
  "\u001b]11;?\u001b\\")

(defn ask-background?
  "Whether to ask the terminal for its background colour: not when the
  user said what it is, nor with colours off (`NO_COLOR`), nor on a dumb
  terminal."
  [profile env]
  (and (not= :override (:source profile))
       (str/blank? (get env "NO_COLOR"))
       (not (contains? #{nil "" "dumb"} (get env "TERM")))))

(defn ask-background!
  "Send `background-query`. The answer arrives later among the keys: see
  `eca-cli.program`'s OSC events and `with-background`."
  [^Terminal terminal]
  (doto (.writer terminal)
    (.write ^String background-query)
    (.flush)))

(defn- scale
  "A colour component of 1 to 4 hex digits, as XParseColor reads it, to 0-255."
  [hex]
  (let [top (dec (bit-shift-left 1 (* 4 (count hex))))]
    (int (Math/round (/ (* 255.0 (Long/parseLong hex 16)) top)))))

(defn background-reply
  "The background colour `[r g b]` an OSC 11 reply carries (its text between
  `ESC ]` and the terminator, like `11;rgb:1e1e/1e1e/1e1e`), or nil when it
  isn't one."
  [s]
  (let [s (str s)]
    (if-let [[_ r g b] (re-matches #"(?i)11;rgba?:([0-9a-f]{1,4})/([0-9a-f]{1,4})/([0-9a-f]{1,4})(?:/[0-9a-f]{1,4})?" s)]
      (mapv scale [r g b])
      (some-> (re-matches #"(?i)11;(#[0-9a-f]{6})" s) second theme/hex->rgb))))

(defn with-background
  "`profile` once the terminal told its background colour `rgb`: the
  polarity follows it, unless the user set it (`ECA_CLI_THEME`)."
  [profile rgb]
  (if (= :override (:source profile))
    profile
    (assoc profile :background rgb :polarity (theme/polarity-of rgb) :source :terminal)))

(defn setup-colors!
  "`eca-cli.program/run`'s `:setup`: the theme draws for what `terminal`
  shows from the first frame on, and the terminal is asked for its
  background colour. Its answer arrives as an `:osc` message, later: not
  waiting for it keeps keys typed early, and an answer slower than any
  timeout would be (over SSH) still counts. See `background-answered!`."
  [terminal]
  (let [env     (System/getenv)
        profile (color-profile terminal env)]
    (theme/set-profile! profile)
    (when (ask-background? profile env)
      (ask-background! terminal))))

(defn background-answered!
  "Take an OSC reply's `text` into the theme's profile when it's the
  terminal's background colour. True when the profile changed, and what's
  drawn needs drawing again."
  [text]
  (when-let [rgb (background-reply text)]
    (let [before theme/*profile*
          after  (with-background before rgb)]
      (when (not= before after)
        (theme/set-profile! after)
        true))))
