(ns eca-cli.demo
  "Records demo.gif, the README's demo (`bb demo`): eca-cli against a
  scripted stand-in for the ECA server (build/demo/fake_eca.clj), in a demo
  project under a temporary HOME, so the recording shows nobody's account,
  models or code. tmux runs it and takes the keystrokes; frames are captured
  from the pane whenever it changes, drawn to PNG by headless Chrome and
  assembled by ffmpeg.

  Needs tmux, Chrome (or Chromium) and ffmpeg."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [eca-cli.dist :as dist]
            [eca-cli.term-html :as term-html]
            [eca-cli.theme :as theme]))

(def cols 100)
(def rows 30)

;; --- The demo project ---

(def ^:private project-files
  {"src/my_app/http.clj"
   (str "(ns my-app.http\n"
        "  (:require [babashka.http-client :as http]))\n"
        "\n"
        "(defn fetch\n"
        "  \"GETs `url`, returning the response body.\"\n"
        "  [url]\n"
        "  (:body (http/get url {:timeout 5000})))\n")
   "src/my_app/core.clj"
   (str "(ns my-app.core\n"
        "  (:require [my-app.http :as http]))\n"
        "\n"
        "(defn -main [& _]\n"
        "  (println (http/fetch \"https://example.com/status\")))\n")
   "test/my_app/http_test.clj"
   (str "(ns my-app.http-test\n"
        "  (:require [clojure.test :refer [deftest is]]\n"
        "            [my-app.http :as http]))\n")
   "deps.edn"  "{:paths [\"src\"]}\n"
   "README.md" "# my-app\n"
   "AGENTS.md" "# my-app\n\nA small Clojure service.\n"})

(defn- setup!
  "A temporary HOME holding the demo project, ~/dev/my-app; the stand-in
  server; eca-cli's version, as a release stamps it."
  []
  (let [root (str (fs/create-temp-dir {:prefix "eca-cli-demo"}))
        home (str root "/home")
        ws   (str home "/dev/my-app")
        res  (str root "/res")
        eca  (str root "/eca")]
    (doseq [[path content] project-files]
      (fs/create-dirs (fs/parent (fs/path ws path)))
      (spit (str ws "/" path) content))
    (fs/create-dirs res)
    (spit (str res "/ECA_CLI_VERSION") (dist/release-version))
    ;; Run from outside the repo: bb would pick up its bb.edn.
    (spit eca (str "#!/bin/sh\ncd \"" root "\" && exec bb \""
                   (fs/absolutize "build/demo/fake_eca.clj") "\" \"$@\"\n"))
    (fs/set-posix-file-permissions eca "rwxr-xr-x")
    {:root root :home home :workspace ws :res res :eca eca}))

;; --- tmux ---

(def ^:private socket "eca-cli-demo")

(defn- tmux [& args]
  (:out (p/sh (into ["tmux" "-L" socket "-f" "/dev/null"] args))))

;; -N keeps the cells at the end of rows: a user message's band fills them.
(defn- pane [] (tmux "capture-pane" "-p" "-e" "-N" "-t" "demo"))

(defn- screen-text [] (tmux "capture-pane" "-p" "-t" "demo"))

(defn- launch! [{:keys [root home workspace res eca]}]
  (tmux "kill-server")
  ;; eca-cli's files (chats, log) go under the demo's HOME, not the user's.
  (tmux "new-session" "-d" "-s" "demo" "-x" (str cols) "-y" (str rows) "-c" root
        (str "env HOME='" home "' XDG_STATE_HOME='" home "/.local/state' "
             "XDG_CACHE_HOME='" home "/.cache' XDG_CONFIG_HOME='" home "/.config' "
             "TERM=xterm-256color COLORTERM=truecolor "
             "bb -cp '" res ":" (classpath/get-classpath) "' -m eca-cli.core "
             "--workspace '" workspace "' --eca '" eca "'"))
  (tmux "set" "-t" "demo" "status" "off")
  ;; tmux answers eca-cli's colour queries with the pane's: the scheme the
  ;; frames are drawn in, its background and the palette's colours (the
  ;; user messages' bar's), which no terminal outside would answer.
  (doseq [opt ["window-style" "window-active-style"]]
    (tmux "set" "-t" "demo" opt (str "bg=" (:bg term-html/*scheme*))))
  (doseq [i theme/palette-indices]
    (tmux "set" "-p" "-t" "demo" (str "pane-colours[" i "]") (nth (:base term-html/*scheme*) i))))

(defn- wait-for
  "Until the screen shows `re` (a regex), or `ms` pass."
  ([re] (wait-for re 30000))
  ([re ms]
   (let [deadline (+ (System/currentTimeMillis) ms)]
     (loop []
       (cond
         (re-find re (screen-text))               true
         (> (System/currentTimeMillis) deadline)  (throw (ex-info (str "Timed out waiting for " re) {}))
         :else                                    (do (Thread/sleep 50) (recur)))))))

(defn- keys! [& ks] (apply tmux "send-keys" "-t" "demo" ks))

(defn- type!
  "`text` typed at `ms` per character."
  [text ms]
  (doseq [ch text]
    (keys! "-l" (str ch))
    (Thread/sleep ms)))

;; --- The storyboard ---

(defn- play!
  "What the demo shows: the welcome, a prompt with a file added as context,
  the agent reading it and asking to edit it, the diff approved, its summary."
  []
  (wait-for #"Tips for getting started" 60000)
  (Thread/sleep 2800)
  (type! "Add retries with backoff to fetch in " 45)
  (Thread/sleep 300)
  (keys! "@")
  (wait-for #"Add context")
  (Thread/sleep 900)
  (type! "http" 140)
  (Thread/sleep 1100)
  (keys! "Enter")
  (Thread/sleep 900)
  (keys! "Enter")
  (wait-for #"\[y\] approve")
  (Thread/sleep 3200)
  (keys! "y")
  (wait-for #"Want me to add a test")
  (Thread/sleep 4000))

(defn- record
  "Frames as [ms-since-start screen], a new one whenever the screen changes,
  while `play!` runs."
  []
  (let [frames (atom [])
        done   (promise)
        t0     (System/currentTimeMillis)
        ;; From the welcome on (not while connecting).
        grab   (future
                 (loop [last-screen nil]
                   (when-not (realized? done)
                     (let [s       (pane)
                           started (or last-screen (when (str/includes? s "Tips for getting started") ""))]
                       (when (and started (not= s last-screen))
                         (swap! frames conj [(- (System/currentTimeMillis) t0) s]))
                       (Thread/sleep 60)
                       (recur (when started s))))))]
    (try
      (play!)
      (finally
        (deliver done true)
        @grab))
    @frames))

;; --- Frames to GIF (in the README's dark scheme, `term-html/*scheme*`) ---

(def ^:private frame-w (+ 32 (long (Math/ceil (* cols 8.43)))))
(def ^:private frame-h (+ 28 (* rows 17)))

(defn- draw!
  "PNGs of `screens` in `dir`, a few Chrome processes at a time."
  [screens dir]
  (term-html/chrome)
  (doseq [batch (partition-all 4 (map-indexed vector screens))]
    (->> batch
         (mapv (fn [[i screen]]
                 (let [html (str dir "/" (format "f%04d" i) ".html")]
                   (spit html (term-html/screen->html screen))
                   (term-html/screenshot html (str dir "/" (format "f%04d" i) ".png") frame-w frame-h
                                         (str dir "/chrome-" (mod i 4))))))
         (run! deref))))

(defn- gif!
  "`frames` ([ms screen]) drawn and assembled into `out`, each frame shown
  until the next one; the last held a while."
  [frames out]
  (let [dir   (str (fs/create-temp-dir {:prefix "eca-cli-demo-frames"}))
        times (map first frames)
        holds (concat (map (fn [a b] (max 40 (- b a))) times (rest times)) [3000])
        list  (str dir "/frames.txt")]
    (draw! (map second frames) dir)
    (spit list (str (str/join (map-indexed (fn [i ms] (format "file 'f%04d.png'\nduration %.3f\n" i (/ ms 1000.0))) holds))
                    (format "file 'f%04d.png'\n" (dec (count frames)))))
    (let [{:keys [exit err]} (p/sh ["ffmpeg" "-y" "-loglevel" "error" "-f" "concat" "-safe" "0" "-i" list
                                    "-vf" "split[a][b];[a]palettegen=max_colors=96:stats_mode=diff[p];[b][p]paletteuse=dither=none:diff_mode=rectangle"
                                    "-loop" "0" out])]
      (when-not (zero? exit) (throw (ex-info (str "ffmpeg failed: " err) {}))))
    (fs/delete-tree dir)))

(defn record!
  "Record demo.gif (or the path given) from the storyboard in `play!`."
  [args]
  (let [out    (or (first args) "demo.gif")
        demo   (setup!)]
    (try
      (launch! demo)
      (let [frames (record)]
        (println (count frames) "frames, drawing them…")
        (gif! frames out)
        (println "Wrote" out (str "(" (quot (fs/size out) 1024) " KB)")))
      (finally
        (keys! "C-c")
        (Thread/sleep 300)
        (keys! "C-c")
        (Thread/sleep 1000)
        (tmux "kill-server")
        (fs/delete-tree (:root demo))))))
