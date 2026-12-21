(ns eca-cli.theme-preview
  "`bb theme`: eca-cli's colours on a sample chat (`eca-cli.theme-sample`).

  In this terminal, for what eca-cli detects of it (its colour level, its
  background colour as it answers OSC 11), unless told otherwise:

    bb theme                         as eca-cli would draw here
    bb theme --light                 as on a light background (--dark)
    bb theme --background '#fdf6e3'  as if the terminal answered that
    bb theme --colors 8              as on an 8-colour terminal (16, 256, truecolor)

  Or as a picture, the sample drawn in terminal colour schemes side by side
  (see `eca-cli.term-html/schemes`), each scheme's background as detected:

    bb theme --png colors.png --scheme dracula,one-half-light"
  (:require [charm.terminal :as term]
            [clojure.string :as str]
            [eca-cli.program]
            [eca-cli.term-html :as term-html]
            [eca-cli.terminal :as terminal]
            [eca-cli.theme :as theme]
            [eca-cli.theme-sample :as sample]))

(defn- parse-args [args]
  (loop [[a b & more :as args] args, opts {}]
    (case a
      nil            opts
      "--dark"       (recur (rest args) (assoc opts :polarity :dark))
      "--light"      (recur (rest args) (assoc opts :polarity :light))
      "--background" (recur more (assoc opts :background (or (theme/hex->rgb b)
                                                             (throw (ex-info (str "not a #rrggbb colour: " b) {})))))
      "--colors"     (recur more (assoc opts :colors (if (= "truecolor" b) theme/truecolor (parse-long b))))
      "--png"        (recur more (assoc opts :png b))
      "--scheme"     (recur more (assoc opts :schemes (mapv keyword (str/split b #","))))
      (throw (ex-info (str "unknown option: " a " (see bb tasks)") {})))))

(defn- detect!
  "What eca-cli's TUI makes of this terminal: `terminal/setup-colors!`, then
  its answers to the colour queries (background, palette), given half a
  second."
  []
  (let [t     (term/create-terminal)
        attrs (term/enter-raw-mode t)]
    (try
      (terminal/setup-colors! t)
      (let [km       (#'eca-cli.program/keymap t)
            deadline (+ (System/currentTimeMillis) 500)]
        (loop []
          (doseq [e (#'eca-cli.program/read-events t km)
                  :when (= :osc (:type e))]
            (terminal/colors-answered! (:text e)))
          (when (and (< (System/currentTimeMillis) deadline)
                     (not (and (:background theme/*profile*)
                               (every? (or (:palette theme/*profile*) {}) theme/palette-indices))))
            (recur))))
      (finally
        (term/set-attributes t attrs)
        (term/close t)))))

(defn- forced
  "The profile `opts` ask for, over `profile`."
  [profile {:keys [polarity background colors]}]
  (cond-> profile
    colors     (assoc :colors colors)
    background (terminal/with-background background)
    polarity   (-> (dissoc :background) (assoc :polarity polarity :source :override))))

(defn- scheme-profile
  "The profile of a terminal showing `scheme`: its background and palette
  answered."
  [scheme {:keys [colors]}]
  (reduce (fn [profile i] (terminal/with-palette profile i (term-html/hex->rgb (nth (:base scheme) i))))
          (terminal/with-background {:colors (or colors theme/truecolor)} (term-html/hex->rgb (:bg scheme)))
          theme/palette-indices))

(defn- png!
  "The sample in each of `schemes`, side by side, into `out`."
  [out schemes opts]
  (let [panels (for [k schemes
                     :let [scheme (or (term-html/schemes k)
                                      (throw (ex-info (str "unknown scheme: " (name k) "; one of "
                                                           (str/join ", " (map name (keys term-html/schemes)))) {})))]]
                 (binding [theme/*profile*      (scheme-profile scheme opts)
                           term-html/*scheme*   scheme
                           term-html/*columns*  sample/width]
                   (let [lines (sample/lines)]
                     {:rows (count lines)
                      :html (str "<div style='display:inline-block;vertical-align:top;margin:0 10px 12px'>"
                                 "<div style='font:600 17px DejaVu Sans,sans-serif;color:#eee;padding:10px 2px'>"
                                 (:name scheme) "</div>" (term-html/screen-pre lines) "</div>")})))
        w      (+ 20 (* (count panels) (+ 20 32 (long (Math/ceil (* sample/width 8.43))))))
        h      (+ 60 28 (* 17 (reduce max 0 (map :rows panels))))
        dir    (str (java.nio.file.Files/createTempDirectory "eca-cli-theme" (make-array java.nio.file.attribute.FileAttribute 0)))
        html   (str dir "/theme.html")]
    (spit html (term-html/page (str "<div style='white-space:nowrap;padding-top:4px'>" (apply str (map :html panels)) "</div>")
                               "#2b2b2b"))
    @(term-html/screenshot html (str (.getAbsolutePath (java.io.File. ^String out))) w h (str dir "/chrome"))
    (println "Wrote" out)))

(defn run
  "`bb theme`'s entry point (see the namespace doc)."
  [args]
  (let [opts (parse-args args)]
    (if-let [out (:png opts)]
      (png! out (or (:schemes opts) [:dracula :one-half-light]) opts)
      (do (detect!)
          (theme/set-profile! (forced theme/*profile* opts))
          (println (theme/paint :muted (str "profile: " (pr-str theme/*profile*))))
          (println)
          (run! println (sample/lines))))))
