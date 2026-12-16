(ns eca-cli.markdown.highlight
  "Lightweight syntax highlighting for fenced code blocks.

  Not a parser: a per-line scanner driven by a small table per language
  family (comment and string syntax, keywords, constants, how functions are
  called and defined). Block comments and multi-line strings carry over to
  the next line, and so does a shell line ending in a backslash. Unknown
  languages come back unstyled. Output is one vector of segments per line,
  `{:text s :style role-or-roles-or-nil}`, for the markdown renderer to wrap
  and paint."
  (:require [clojure.string :as str]))

(def ^:private lisp-keywords
  #{"def" "defn" "defn-" "defmacro" "defmulti" "defmethod" "defprotocol" "defrecord"
    "deftype" "defonce" "definterface" "fn" "fn*" "let" "letfn" "if" "if-let" "if-not"
    "if-some" "when" "when-let" "when-not" "when-some" "when-first" "cond" "condp" "case"
    "do" "loop" "recur" "ns" "require" "import" "use" "try" "catch" "finally" "throw"
    "quote" "var" "binding" "doseq" "dotimes" "for" "while" "->" "->>" "some->" "some->>"
    "cond->" "cond->>" "as->" "doto" "new" "set!" "and" "or" "not" "lambda" "define"
    "let*" "progn" "setq" "defun" "defvar" "defcustom" "reify" "proxy" "extend-protocol"
    "extend-type" "comment"})

(def ^:private c-keywords
  #{"if" "else" "for" "while" "do" "return" "function" "const" "let" "var" "class" "new"
    "delete" "import" "export" "from" "as" "async" "await" "try" "catch" "finally" "throw"
    "throws" "switch" "case" "default" "break" "continue" "extends" "implements"
    "interface" "type" "enum" "public" "private" "protected" "static" "final" "abstract"
    "void" "int" "long" "short" "byte" "boolean" "bool" "char" "float" "double" "struct"
    "impl" "fn" "pub" "use" "mod" "match" "loop" "where" "trait" "package" "func" "defer"
    "go" "chan" "select" "range" "map" "in" "of" "instanceof" "typeof" "yield" "super"
    "override" "virtual" "namespace" "using" "template" "typename" "unsafe" "mut" "ref"
    "dyn" "crate" "extern" "sizeof" "goto" "volatile" "signed" "unsigned" "auto" "inline"
    "constexpr" "readonly" "declare" "module" "val" "when" "object" "companion" "data"
    "sealed" "suspend" "string" "number" "any" "unknown" "never" "fun" "def"})

(def ^:private python-keywords
  #{"def" "class" "if" "elif" "else" "for" "while" "return" "import" "from" "as" "with"
    "try" "except" "finally" "raise" "lambda" "yield" "pass" "break" "continue" "in" "is"
    "not" "and" "or" "global" "nonlocal" "async" "await" "assert" "del" "match" "case"
    "defp"})

(def ^:private lisp-def-words
  "Forms whose next symbol is the name they define; any `def…` called counts
  too (`deftest`, `defstate`…)."
  #{"def" "defn" "defn-" "defmacro" "defmulti" "defmethod" "defprotocol" "defrecord"
    "deftype" "defonce" "definterface" "defun" "defvar" "defcustom" "define" "ns"})

(def ^:private shell-command-keywords
  "Shell keywords after which a command comes."
  #{"if" "then" "else" "elif" "do" "while" "until"})

(def ^:private shell-keywords
  #{"if" "then" "else" "elif" "fi" "for" "while" "until" "do" "done" "case" "esac"
    "function" "in" "select" "return" "export" "local" "readonly" "declare" "unset"
    "source" "alias" "set" "shift" "exit"})

(def ^:private sql-keywords
  #{"select" "from" "where" "and" "or" "not" "insert" "into" "values" "update" "set"
    "delete" "create" "table" "index" "view" "drop" "alter" "join" "left" "right" "inner"
    "outer" "full" "on" "as" "group" "by" "order" "having" "limit" "offset" "union" "all"
    "distinct" "case" "when" "then" "else" "end" "is" "null" "in" "exists" "between"
    "like" "primary" "key" "foreign" "references" "default" "begin" "commit" "rollback"
    "with" "returning" "asc" "desc" "count" "sum" "avg" "min" "max"})

(def ^:private families
  ;; :def-words   keywords whose next identifier is the name they define
  ;; :lisp-calls? the symbol right after `(` is the function called
  ;; :calls?      an identifier right before `(` (or `!(`) is the function called
  ;; :commands?   shell: the first word, and the one after | ; & ( etc., is a command
  {:lisp   {:line-comment ";" :strings "\"" :keyword-prefix \:
            :keywords lisp-keywords :constants #{"true" "false" "nil"}
            :ident-chars "-_*+!?<>=/.$%&'#" :def-words lisp-def-words :lisp-calls? true}
   :c      {:line-comment "//" :block-comment ["/*" "*/"] :strings "\"'`"
            :keywords c-keywords :types? true :calls? true
            :def-words #{"function" "func" "fn" "fun" "def"}
            :constants #{"true" "false" "null" "nil" "undefined" "NaN" "this" "self"
                         "None" "Some" "Ok" "Err" "iota"}}
   :python {:line-comment "#" :strings "\"'" :triple-quotes? true
            :keywords python-keywords :types? true :calls? true
            :def-words #{"def" "defp" "class"}
            :constants #{"True" "False" "None" "self" "cls"}}
   :shell  {:line-comment "#" :strings "\"'" :variables? true :commands? true
            :ident-chars "-_./~+:@%" :def-words #{"function"}
            :keywords shell-keywords :constants #{"true" "false"}}
   :conf   {:line-comment "#" :strings "\"'" :keys? true :ident-chars "-_$."
            :constants #{"true" "false" "null" "yes" "no" "on" "off" "~"}}
   :json   {:strings "\"" :keys? true :constants #{"true" "false" "null"}}
   :sql    {:line-comment "--" :strings "'\"" :keywords sql-keywords :calls? true
            :case-insensitive? true :constants #{"true" "false"}}
   :diff   {:diff? true}})

(def ^:private lang->family
  (into {}
        (for [[family langs] {:lisp   ["clojure" "clj" "cljs" "cljc" "edn" "bb" "babashka"
                                       "lisp" "elisp" "emacs-lisp" "scheme" "racket" "fennel"
                                       "janet" "hy"]
                              :c      ["javascript" "js" "jsx" "mjs" "cjs" "typescript" "ts"
                                       "tsx" "java" "kotlin" "kt" "go" "golang" "rust" "rs"
                                       "c" "h" "cpp" "c++" "cc" "hpp" "cs" "csharp" "swift"
                                       "scala" "dart" "php" "groovy" "zig" "solidity"]
                              :python ["python" "py" "python3" "ruby" "rb" "elixir" "ex"
                                       "exs" "r" "julia" "nim" "crystal"]
                              :shell  ["sh" "bash" "zsh" "shell" "console" "fish" "ksh"
                                       "powershell" "ps1" "dockerfile" "docker" "make"
                                       "makefile"]
                              :conf   ["yaml" "yml" "toml" "ini" "conf" "cfg" "properties"
                                       "env" "dotenv" "nix" "hcl" "terraform" "tf"]
                              :json   ["json" "jsonc" "json5" "geojson"]
                              :sql    ["sql" "psql" "postgres" "postgresql" "mysql" "sqlite"
                                       "plsql"]
                              :diff   ["diff" "patch" "udiff"]}
              lang langs]
          [lang family])))

(defn family-of
  "The family table for a fence's info string (`clojure`, `ts title=x`, …)."
  [info]
  (some-> info str/trim (str/split #"[\s,{]" 2) first str/lower-case lang->family families))

(defn- ident-char? [fam ^Character c]
  (or (Character/isLetterOrDigit c) (= \_ c)
      (some? (str/index-of (or (:ident-chars fam) "$") c))))

(defn- string-end
  "Index just past the closing `delim` starting the scan at `i`, honouring
  backslash escapes, or nil when the string runs past the end of the line."
  [^String line i ^String delim]
  (loop [j i]
    (cond
      (>= j (count line)) nil
      (= \\ (.charAt line j)) (recur (+ j 2))
      (.startsWith line delim j) (+ j (count delim))
      :else (recur (inc j)))))

(defn- word-role
  "[role pending cmd?] for the identifier `word`, `line`'s `i`..`end`: its
  role or nil, then what the scan knows after it. `pending`: a defining
  keyword came before, so this word is the name defined. `cmd?`: shell, a
  command comes here."
  [fam ^String line i end word pending cmd?]
  (let [w        (if (:case-insensitive? fam) (str/lower-case word) word)
        fixed    (cond (contains? (:constants fam) word) :syn-constant
                       (contains? (:keywords fam) w)     :syn-keyword)
        ;; config keys start the line (after indentation or `- `), a `:`/`=` after
        key?     (and (:keys? fam)
                      (re-matches #"[\s-]*" (subs line 0 i))
                      (re-find #"^\s*[:=]" (subs line end)))
        before   (when (pos? i) (.charAt line (dec i)))
        called?  (and (:lisp-calls? fam) (= \( before))
        meta?    (and (:lisp-calls? fam) (= \^ before))     ; ^String, ^:private
        defines? (or (contains? (:def-words fam) word)
                     (and called? (str/starts-with? word "def")))
        calls?   (and (:calls? fam) (re-find #"^!?\(" (subs line end))
                      (not (re-find #"\bnew\s+$" (subs line 0 i))))
        type?    (and (:types? fam)
                      (Character/isUpperCase (.charAt ^String word 0))
                      (some #(Character/isLowerCase ^Character %) word))
        role     (cond
                   fixed                     fixed
                   defines?                  :syn-keyword
                   (and pending (not meta?)) :syn-def
                   key?                      :syn-type
                   (or called? calls?)       :syn-fn
                   type?                     :syn-type
                   cmd?                      :syn-fn)]
    [role
     (cond defines? true, meta? pending, :else false)
     (and (= :syn-keyword role) (contains? shell-command-keywords word))]))

(defn- scan-line
  "[segments next-state] for one line. State is nil, or what carries over
  from the previous line: an open construct {:in :comment|:string :delim
  s}, or {:continued? true} after a shell line ending in a backslash (its
  next line goes on with arguments, no command)."
  [fam ^String line carried]
  (let [n      (count line)
        shell? (boolean (:commands? fam))
        segs   (java.util.ArrayList.)
        emit   (fn [style from to]
                 (when (< from to) (.add segs {:text (subs line from to) :style style})))]
    (loop [i 0, plain 0, state (when (:in carried) carried)
           pending false
           cmd?    (and shell? (not (:continued? carried)))]
      (if (>= i n)
        (do (emit nil plain n)
            [(vec segs) (or state (when (and shell? (str/ends-with? line "\\")) {:continued? true}))])
        (let [c (.charAt line i)
              bc (:block-comment fam)]
          (cond
            ;; inside a block comment / string: `plain` marks where it opened
            ;; (its delimiter, or the line start when carried over)
            (= :comment (:in state))
            (let [end (str/index-of line (:delim state) i)
                  to  (if end (+ end (count (:delim state))) n)]
              (emit :syn-comment plain to)
              (recur to to (when-not end state) false cmd?))

            (= :string (:in state))
            (let [end (string-end line i (:delim state))
                  to  (or end n)]
              (emit :syn-string plain to)
              (recur to to (when-not end state) false cmd?))

            (and (:line-comment fam) (.startsWith line ^String (:line-comment fam) i)
                 (or (not= "#" (:line-comment fam)) (zero? i)
                     (Character/isWhitespace (.charAt line (dec i)))))
            (do (emit nil plain i) (emit :syn-comment i n) (recur n n state false cmd?))

            (and bc (.startsWith line ^String (first bc) i))
            (do (emit nil plain i)
                (recur (+ i (count (first bc))) i {:in :comment :delim (second bc)} false cmd?))

            (and (:triple-quotes? fam) (or (.startsWith line "\"\"\"" i) (.startsWith line "'''" i)))
            (do (emit nil plain i)
                (recur (+ i 3) i {:in :string :delim (subs line i (+ i 3))} false cmd?))

            (some? (str/index-of (or (:strings fam) "") c))
            (do (emit nil plain i)
                (recur (inc i) i {:in :string :delim (str c)} false cmd?))

            ;; $VAR, ${VAR}: as the first word, it's the command
            (and (:variables? fam) (= \$ c) (< (inc i) n)
                 (let [d (.charAt line (inc i))] (or (ident-char? fam d) (= \{ d))))
            (let [end (if (= \{ (.charAt line (inc i)))
                        (or (some-> (str/index-of line "}" i) inc) n)
                        (loop [j (inc i)] (if (and (< j n) (ident-char? fam (.charAt line j))) (recur (inc j)) j)))]
              (emit nil plain i) (emit :syn-constant i end) (recur end end state false false))

            (and (Character/isDigit c)
                 (or (zero? i) (not (ident-char? fam (.charAt line (dec i))))))
            (let [end (loop [j i] (if (and (< j n) (let [d (.charAt line j)]
                                                     (or (Character/isLetterOrDigit d) (#{\. \_} d))))
                                    (recur (inc j)) j))]
              (emit nil plain i) (emit :syn-number i end) (recur end end state false cmd?))

            ;; Clojure :keywords; ^:private metadata doesn't end a pending def
            (and (:keyword-prefix fam) (= (:keyword-prefix fam) c) (< (inc i) n)
                 (ident-char? fam (.charAt line (inc i)))
                 (or (zero? i) (not (ident-char? fam (.charAt line (dec i))))))
            (let [end   (loop [j (inc i)] (if (and (< j n) (ident-char? fam (.charAt line j))) (recur (inc j)) j))
                  meta? (and (pos? i) (= \^ (.charAt line (dec i))))]
              (emit nil plain i) (emit :syn-constant i end) (recur end end state (and pending meta?) cmd?))

            (and (ident-char? fam c) (or (zero? i) (not (ident-char? fam (.charAt line (dec i))))))
            (let [end (loop [j i] (if (and (< j n) (ident-char? fam (.charAt line j))) (recur (inc j)) j))]
              (if (and cmd? (< end n) (= \= (.charAt line end)))
                ;; FOO=bar cmd: the assignment, its unquoted value skipped, then the command
                (let [v     (inc end)
                      v-end (if (and (< v n) (str/index-of "\"'" (.charAt line v)))
                              v
                              (or (first (filter #(Character/isWhitespace (.charAt line %)) (range v n))) n))]
                  (recur v-end plain state false true))
                (let [[role pending' cmd?'] (word-role fam line i end (subs line i end) pending cmd?)]
                  (if role
                    (do (emit nil plain i) (emit role i end) (recur end end state pending' cmd?'))
                    (recur end plain state pending' cmd?')))))

            :else (recur (inc i) plain state
                         (and pending (or (Character/isWhitespace c) (and (:lisp-calls? fam) (= \^ c))))
                         (cond (not shell?)                  false
                               (str/index-of "|;&(`{!" c)    true
                               (str/index-of "[<>" c)        false
                               :else                         cmd?))))))))

(defn- diff-line
  "A diff line's segments: the `+`/`-` of a changed line takes its own
  colour (the line may be on a tinted background)."
  [^String line]
  (let [changed (fn [line-role mark-role]
                  (cond-> [{:text (subs line 0 1) :style [line-role mark-role]}]
                    (> (count line) 1) (conj {:text (subs line 1) :style line-role})))]
    (cond
      (str/starts-with? line "@@")  [{:text line :style :diff-hunk}]
      (str/starts-with? line "+++") [{:text line :style :bold}]
      (str/starts-with? line "---") [{:text line :style :bold}]
      (str/starts-with? line "+")   (changed :diff-add :diff-add-mark)
      (str/starts-with? line "-")   (changed :diff-del :diff-del-mark)
      :else                         [{:text line :style nil}])))

(defn highlight
  "Segments per line for `lines` of code in the language named by `info`."
  [info lines]
  (let [fam (family-of info)]
    (cond
      (nil? fam)    (mapv (fn [l] [{:text l :style nil}]) lines)
      (:diff? fam)  (mapv diff-line lines)
      :else
      (loop [[line & more] lines, state nil, out []]
        (if (nil? line)
          out
          (let [[segs state'] (scan-line fam line state)]
            (recur more state' (conj out segs))))))))
