(ns eca-cli.markdown.highlight-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [eca-cli.markdown.highlight :as hl]))

(defn- styled
  "Line segments as [role text] pairs, plain text as strings."
  [info code]
  (mapv (fn [segs] (mapv (fn [{:keys [text style]}] (if style [style text] text)) segs))
        (hl/highlight info (str/split-lines code))))

(deftest families-test
  (is (some? (hl/family-of "clojure")))
  (is (some? (hl/family-of "TS title=\"x\"")) "first word, case-insensitive")
  (is (nil? (hl/family-of "brainfuck")))
  (is (nil? (hl/family-of nil))))

(deftest unknown-language-test
  (is (= [["plain"]] (styled "nope" "plain"))))

(deftest clojure-test
  (is (= [["(" [:syn-keyword "defn"] " " [:syn-def "f"] " [x] " [:syn-string "\"s\""] " "
           [:syn-constant ":k"] " " [:syn-number "1"] " " [:syn-comment "; c"]]]
         (styled "clojure" "(defn f [x] \"s\" :k 1 ; c")))
  (testing "the symbol called is a function, the one a def form names is a definition"
    (is (= [["(" [:syn-keyword "defn-"] " " [:syn-def "foo"] " [x] (" [:syn-fn "str/join"] " "
             [:syn-string "\", \""] " (" [:syn-fn "map"] " inc x)))"]]
           (styled "clojure" "(defn- foo [x] (str/join \", \" (map inc x)))")))
    (is (= [["(" [:syn-keyword "deftest"] " " [:syn-def "bar-test"] " (" [:syn-fn "is"] " "
             [:syn-constant "true"] "))"]]
           (styled "clojure" "(deftest bar-test (is true))"))
        "any def… form names something")
    (is (= [["(" [:syn-keyword "defn"] " ^" [:syn-constant ":private"] " " [:syn-def "baz"] " [])"]]
           (styled "clojure" "(defn ^:private baz [])"))
        "metadata doesn't take the name")
    (is (= [["(" [:syn-keyword "ns"] " " [:syn-def "my.app"] " (" [:syn-constant ":require"] "))"]]
           (styled "clojure" "(ns my.app (:require))")))
    (is (= [["(" [:syn-fn ".toString"] " o) (" [:syn-fn "Foo."] " " [:syn-number "1"] ")"]]
           (styled "clojure" "(.toString o) (Foo. 1)")))))

(deftest c-family-test
  (is (= [[[:syn-keyword "function"] " " [:syn-def "greet"] "(name) { " [:syn-keyword "return"] " "
           [:syn-fn "format"] "(name); }"]]
         (styled "js" "function greet(name) { return format(name); }")))
  (is (= [[[:syn-keyword "const"] " x = " [:syn-keyword "new"] " " [:syn-type "Foo"] "(" [:syn-number "1"] ");"]]
         (styled "ts" "const x = new Foo(1);"))
      "a constructor is a type")
  (is (= [[[:syn-keyword "func"] " " [:syn-def "NewServer"] "() *" [:syn-type "Server"] " {"]]
         (styled "go" "func NewServer() *Server {")))
  (is (= [["fmt." [:syn-fn "Println"] "(" [:syn-string "\"hi\""] ")"]]
         (styled "go" "fmt.Println(\"hi\")"))
      "a capitalised call is still a call")
  (is (= [[[:syn-fn "println"] "!(" [:syn-string "\"x\""] ")"]] (styled "rust" "println!(\"x\")")) "macros"))

(deftest python-test
  (is (= [[[:syn-keyword "def"] " " [:syn-def "greet"] "(name):"]] (styled "python" "def greet(name):")))
  (is (= [[[:syn-keyword "class"] " " [:syn-def "Foo"] "(" [:syn-type "Base"] "):"]]
         (styled "python" "class Foo(Base):")))
  (is (= [[[:syn-fn "print"] "(" [:syn-fn "greet"] "(" [:syn-string "\"x\""] "))"]]
         (styled "python" "print(greet(\"x\"))"))))

(deftest shell-commands-test
  (testing "the first word and the ones after | && ; are commands"
    (is (= [["FOO=1 " [:syn-fn "make"] " build && " [:syn-fn "./run.sh"] " --flag | " [:syn-fn "grep"] " -v x"]]
           (styled "bash" "FOO=1 make build && ./run.sh --flag | grep -v x"))))
  (testing "after then/do/else, not inside [ ]"
    (is (= [[[:syn-keyword "if"] " [ -f x ]; " [:syn-keyword "then"] " " [:syn-fn "echo"] " ok; "
             [:syn-keyword "fi"]]]
           (styled "bash" "if [ -f x ]; then echo ok; fi"))))
  (testing "a line continued with \\ goes on with arguments"
    (is (= [[[:syn-fn "docker"] " run \\"] ["  --rm img"]]
           (styled "bash" "docker run \\\n  --rm img"))))
  (testing "a variable as the command, a $ prompt, a quoted assignment"
    (is (= [[[:syn-constant "$EDITOR"] " file"]] (styled "bash" "$EDITOR file")))
    (is (= [["$ " [:syn-fn "npm"] " test"]] (styled "console" "$ npm test")))
    (is (= [["A=" [:syn-string "\"x y\""] " " [:syn-fn "run"]]] (styled "sh" "A=\"x y\" run")))))

(deftest sql-calls-test
  (is (= [[[:syn-keyword "select"] " " [:syn-fn "lower"] "(name) " [:syn-keyword "from"] " users"]]
         (styled "sql" "select lower(name) from users"))))

(deftest multi-line-state-test
  (testing "block comments carry over"
    (is (= [["a " [:syn-comment "/* x"]]
            [[:syn-comment "y */"] " b"]]
           (styled "js" "a /* x\ny */ b"))))
  (testing "triple-quoted strings carry over"
    (is (= [[[:syn-string "\"\"\"doc"]] [[:syn-string "end\"\"\""]]]
           (styled "python" "\"\"\"doc\nend\"\"\""))))
  (testing "escaped quotes do not end a string"
    (is (= [[[:syn-string "\"a\\\"b\""]]] (styled "js" "\"a\\\"b\"")))))

(deftest comment-detection-test
  (is (= [[[:syn-fn "echo"] " a#b"]] (styled "bash" "echo a#b")) "# mid-word is not a comment")
  (is (= [[[:syn-fn "x"] " " [:syn-comment "# c"]]] (styled "bash" "x # c"))))

(deftest config-keys-test
  (is (= [["- " [:syn-type "my-key"] ": " [:syn-constant "true"]]] (styled "yaml" "- my-key: true")))
  (is (= [[[:syn-type "title"] " = " [:syn-string "\"x\""]]] (styled "toml" "title = \"x\""))))

(deftest diff-test
  (is (= [[[:diff-hunk "@@ -1 +1 @@"]]
          [[[:diff-del :diff-del-mark] "-"] [:diff-del "a"]]
          [[[:diff-add :diff-add-mark] "+"] [:diff-add "b"]]
          [" c"]]
         (styled "diff" "@@ -1 +1 @@\n-a\n+b\n c")))
  (is (= [[[[:diff-add :diff-add-mark] "+"]]] (styled "diff" "+")) "an empty added line"))
