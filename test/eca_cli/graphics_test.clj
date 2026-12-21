(ns eca-cli.graphics-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [eca-cli.graphics :as graphics]
            [eca-cli.theme :as theme])
  (:import [java.io File]
           [java.util Base64]))

(defn- png-bytes
  "The start of a PNG `w` × `h` pixels big (signature, IHDR), then `extra`
  bytes: enough for eca-cli, which only reads its size and sends it."
  ([w h] (png-bytes w h 0))
  ([w h extra]
   (let [be (fn [n] (map #(unchecked-byte (bit-and (bit-shift-right n %) 0xff)) [24 16 8 0]))]
     (byte-array (concat (map unchecked-byte [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A])
                         (be 13) (map byte "IHDR") (be w) (be h)
                         (map unchecked-byte [8 6 0 0 0])
                         (repeat extra (byte 7)))))))

(defn- png-file
  "A temp file holding `bytes`."
  [^bytes bytes]
  (let [f (File/createTempFile "eca-cli-graphics-test" ".png")]
    (.deleteOnExit f)
    (with-open [out (java.io.FileOutputStream. f)] (.write out bytes))
    (str f)))

(def ^:private kitty {:protocol :kitty :tmux? false})

(deftest detect-test
  (testing "kitty and Ghostty, by what they tell"
    (is (= kitty (graphics/detect {"TERM" "xterm-kitty"} nil)))
    (is (= kitty (graphics/detect {"TERM" "xterm-ghostty"} nil)))
    (is (= kitty (graphics/detect {"TERM" "xterm-256color" "TERM_PROGRAM" "ghostty"} nil)))
    (is (= kitty (graphics/detect {"TERM" "xterm-256color" "KITTY_WINDOW_ID" "1"} nil))
        "kitty with TERM set to something else"))
  (testing "other terminals: no images"
    (is (nil? (graphics/detect {"TERM" "xterm-256color"} nil)))
    (is (nil? (graphics/detect {"TERM" "screen-256color" "KITTY_WINDOW_ID" "1"} nil))
        "GNU screen inside kitty")
    (is (nil? (graphics/detect {"TERM" "xterm-kitty" "ZELLIJ" "0"} nil))
        "Zellij inside kitty")
    (is (nil? (graphics/detect {} nil))))
  (testing "inside tmux, the terminal tmux runs in, if tmux lets the protocol through"
    (let [env {"TMUX" "/tmp/tmux-1000/default,1,0" "TERM" "screen-256color" "KITTY_WINDOW_ID" "1"}]
      (is (= {:protocol :kitty :tmux? true}
             (graphics/detect env {:term-name "xterm-kitty" :term-type "kitty(0.49.2)" :passthrough "on"})))
      (is (= {:protocol :kitty :tmux? true}
             (graphics/detect env {:term-name "xterm-256color" :term-type "kitty(0.49.2)" :passthrough "all"})))
      (is (= {:hint "set -g allow-passthrough on in tmux to see images here"}
             (graphics/detect env {:term-name "xterm-kitty" :term-type "kitty(0.49.2)" :passthrough "off"})))
      (is (nil? (graphics/detect env {:term-name "xterm-256color" :term-type "XTerm(390)" :passthrough "on"})))
      (is (nil? (graphics/detect env nil)) "tmux couldn't tell")))
  (testing "ECA_CLI_IMAGES: off, or kitty for terminals that don't tell"
    (is (nil? (graphics/detect {"TERM" "xterm-kitty" "ECA_CLI_IMAGES" "off"} nil)))
    (is (nil? (graphics/detect {"TERM" "xterm-kitty" "ECA_CLI_IMAGES" " 0 "} nil)))
    (is (= kitty (graphics/detect {"TERM" "xterm-256color" "ECA_CLI_IMAGES" "kitty"} nil)))
    (is (= {:protocol :kitty :tmux? true}
           (graphics/detect {"TMUX" "x" "ECA_CLI_IMAGES" "Kitty"} nil)))))

(deftest png-size-test
  (is (= [1024 768] (graphics/png-size (png-bytes 1024 768))))
  (is (= [70000 1] (graphics/png-size (png-bytes 70000 1))) "four bytes, unsigned")
  (is (nil? (graphics/png-size (.getBytes "GIF89a, not a PNG at all"))))
  (is (nil? (graphics/png-size (byte-array 10))))
  (is (nil? (graphics/png-size nil))))

(deftest grid-test
  (testing "its own size in cells (10×20 pixels each)"
    (is (= [7 4] (graphics/grid [64 64] 60 20)))
    (is (= [1 1] (graphics/grid [1 1] 60 20))))
  (testing "shrunk to fit, its shape kept"
    (is (= [40 20] (graphics/grid [1024 1024] 60 20)))
    (is (= [60 17] (graphics/grid [1920 1080] 60 20)))
    (is (= [10 5] (graphics/grid [1024 1024] 10 20)) "a narrow terminal")))

(deftest image-id-test
  (let [a (graphics/image-id ["/tmp/a.png" 40 20])
        b (graphics/image-id ["/tmp/b.png" 40 20])
        c (graphics/image-id ["/tmp/a.png" 10 5])]
    (is (= a (graphics/image-id ["/tmp/a.png" 40 20])) "the same each time")
    (is (= 3 (count (distinct [a b c]))) "one per image and size")
    (doseq [id [a b c]]
      (is (<= 16 (bit-and id 0xff) 255) "a 256-colour index tmux passes as it is")
      (is (zero? (bit-and id 0xffff00)) "nothing between the index and the top byte")
      (is (<= 1 (bit-shift-right id 24) 255)))))

(deftest placement-test
  (let [path (png-file (png-bytes 1024 1024))
        item {:type :image :media-type "image/png" :path path}]
    (binding [graphics/*support* kitty]
      (let [p (graphics/placement item 100)]
        (is (= {:path path :cols 40 :rows 20} (dissoc p :id)))
        (is (= (:id p) (:id (graphics/placement item 100))) "the same id each time"))
      (is (= [17 9] ((juxt :cols :rows) (graphics/placement item 20))) "fit to the width, 3 columns left")
      (is (nil? (graphics/placement item 3)))
      (is (nil? (graphics/placement (assoc item :media-type "image/jpeg") 100)) "kitty only reads PNGs")
      (is (nil? (graphics/placement (assoc item :path "/nonexistent/x.png") 100)))
      (is (nil? (graphics/placement {:type :image :media-type "image/png" :error "boom"} 100))))
    (testing "no images where the terminal can't show them"
      (is (nil? (graphics/placement item 100)))
      (binding [graphics/*support* {:hint "…"}]
        (is (nil? (graphics/placement item 100)))))))

(deftest rows-test
  (let [p     {:id (+ 42 (bit-shift-left 2 24)) :cols 3 :rows 2}
        lines (graphics/rows p)
        ph    (String. (Character/toChars 0x10EEEE))
        d     #(String. (Character/toChars (int (nth graphics/diacritics %))))]
    (is (= 2 (count lines)))
    (is (every? #(= 6 (theme/width %)) lines) "2 columns in, a cell per column, a space after")
    (testing "each cell tells its row, its column and the id's top byte, in the id's colour"
      (is (str/includes? (first lines)
                         (str "\u001b[38;5;42m" ph (d 0) (d 0) (d 2) ph (d 0) (d 1) (d 2) ph (d 0) (d 2) (d 2))))
      (is (str/includes? (second lines) (str ph (d 1) (d 2) (d 2)))))
    (testing "rows start and end apart, so JLine redraws them whole"
      (let [guard #(second (re-find #"^(\u001b\[38;5;\d+m)  " %))]
        (is (guard (first lines)))
        (is (not= (guard (first lines)) (guard (second lines))))
        (is (str/ends-with? (first lines) (str (guard (first lines)) " " theme/reset)))))
    (is (= 297 (count graphics/diacritics)))
    (is (= [0x0305 0x030D 0x030E] (take 3 graphics/diacritics)))))

(deftest transmission-test
  (let [small (png-bytes 4 4)
        path  (png-file small)
        b64   (.encodeToString (Base64/getEncoder) small)
        p     {:id 99 :path path :cols 2 :rows 1}]
    (binding [graphics/*support* kitty]
      (testing "sent and placed virtually at once, quietly, the cursor left alone"
        (is (= (str "\u001b_Ga=T,U=1,f=100,t=d,i=99,c=2,r=1,q=2,C=1,m=0;" b64 "\u001b\\")
               (graphics/transmission p))))
      (testing "in 4096-byte chunks, the later ones with just m and q"
        (let [big   (png-bytes 4 4 9000)
              s     (graphics/transmission (assoc p :path (png-file big)))
              codes (re-seq #"\u001b_G([^;]*);([^\u001b]*)\u001b\\" s)]
          (is (= 3 (count codes)))
          (is (= ["a=T,U=1,f=100,t=d,i=99,c=2,r=1,q=2,C=1,m=1" "m=1,q=2" "m=0,q=2"] (mapv second codes)))
          (is (= [4096 4096] (mapv (comp count #(nth % 2)) (take 2 codes))))
          (is (= (.encodeToString (Base64/getEncoder) big) (apply str (map #(nth % 2) codes))))))
      (is (nil? (graphics/transmission (assoc p :path "/nonexistent/x.png")))))
    (binding [graphics/*support* {:protocol :kitty :tmux? true}]
      (testing "through tmux's passthrough: each code in a DCS, its escapes doubled"
        (is (= (str "\u001bPtmux;\u001b\u001b_Ga=T,U=1,f=100,t=d,i=99,c=2,r=1,q=2,C=1,m=0;" b64
                    "\u001b\u001b\\\u001b\\")
               (graphics/transmission p)))))))
