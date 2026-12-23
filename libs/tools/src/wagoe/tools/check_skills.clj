#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/check_skills.clj
;;
;; Agents follow the skills and agent files in ai/.apm to the letter, so a
;; renamed bb task or a moved file there sends them the wrong way (BOU-1240).

(ns wagoe.tools.check-skills
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [babashka.process :as process]
            [wagoe.tools.ansi :as ansi]))

(defn- code-spans
  "The fenced blocks and inline code of `text`; prose is not checked. What
   `git show origin/main:<path>` names is a path like any other."
  [text]
  (map #(str/replace % "origin/main:" " ")
       (re-seq #"(?s)```.*?```|`[^`\n]+`" text)))

(defn- bb-tasks
  "The tasks `code` runs; bb check:<gate> and a script such as bb scripts/x.clj
   are none."
  [code]
  (map second (re-seq #"(?<![\w:./-])bb +([a-z][\w:-]*+)(?![/.]\w|[<*…{$])" code)))

(defn- repo-paths
  "The tokens in `code` that start with one of the `top` directories, without
   a line number. One with a placeholder, such as libs/<lib>/src, is left out."
  [top code]
  (->> (re-seq #"(?<![^\s`'\"(=])[\w.-]+/[^\s`'\"(),;|]*" code)
       (filter #(top (first (str/split % #"/"))))
       (remove #(re-find #"[<>…{}$]" %))
       (map #(str/replace % #"(#.*|(:\d+(-\d+)?)*[.:]?)$" ""))))

(defn- glob->regex [glob]
  (re-pattern (str/replace (str/replace glob "." "\\.") #"\*\*|\*" {"**" ".*" "*" "[^/]*"})))

(defn- path-exists? [paths path]
  (let [path (str/replace path #"/$" "")]
    (if (str/includes? path "*")
      (some #(re-matches (glob->regex path) %) paths)
      (contains? paths path))))

(defn- vars-named [code]
  (re-seq #"(?<![\w:./-])(wagoe(?:\.[\w-]+)+)/([\w*!?<>=+-]+)" code))

(defn- public-var?
  "Whether the source file of `ns-name` defines `var-name` for others to call:
   a public def, a record's constructor or a protocol's method."
  [paths read-file ns-name var-name]
  (let [file    (re-pattern (str ".*/src/" (-> ns-name (str/replace "-" "_") (str/replace "." "/"))
                                 "\\.cljc?"))
        quoted  #(java.util.regex.Pattern/quote %)
        record  (second (re-matches #"(?:map)?->(.+)" var-name))
        defs    (re-pattern (str "\\((?:[\\w.-]+/)?(?:def[\\w-]*\\s+(?:\\^(?:\\{[^}]*\\}|\\S+)\\s+)*"
                                 (quoted var-name)
                                 (when record (str "|def(?:record|type)\\s+" (quoted record)))
                                 ")(?=[\\s)])"))
        method  (re-pattern (str "(?m)^\\s+\\(" (quoted var-name) "\\s+\\["))
        private #"defn-|:private"]
    (boolean
     (some (fn [source]
             (if-let [found (seq (re-seq defs source))]
               (not-any? #(re-find private %) found)
               (and (str/includes? source "(defprotocol ") (re-find method source))))
           (map read-file (filter #(re-matches file %) paths))))))

(defn findings
  "What the `docs` ({path text}) name that is not there: [doc what name], given
   the bb `tasks`, the `files` of the repository and `read-file` for a source."
  [{:keys [docs tasks files read-file]}]
  (let [paths (into (set files)
                    (mapcat #(rest (take-while some? (iterate (fn [p] (second (re-matches #"(.*)/[^/]*" p))) %))))
                    files)
        top   (into #{} (comp (filter #(str/includes? % "/"))
                              (map #(first (str/split % #"/"))))
                    files)]
    (distinct
     (for [[doc text] (sort docs)
           code       (code-spans text)
           finding    (concat
                       (for [t (bb-tasks code) :when (not (contains? tasks t))]
                         [doc "no such bb task" (str "bb " t)])
                       (for [p (repo-paths top code) :when (not (path-exists? paths p))]
                         [doc "no such file or directory" p])
                       (for [[whole ns-name var-name] (vars-named code)
                             :when (not (public-var? paths read-file ns-name var-name))]
                         [doc "no such public var" whole]))]
       finding))))

(defn repo-input
  "The input of `findings` for the repository in the working directory. Throws
   when git fails or nothing is there to check: that is no pass (BOU-250)."
  []
  (let [files (->> (process/shell {:out :string} "git" "ls-files" "-co" "--exclude-standard")
                   :out str/split-lines (remove str/blank?))
        docs  (filter #(re-matches #"ai/\.apm/.*\.md" %) files)]
    (when (empty? docs)
      (throw (ex-info "No skills or agents found in ai/.apm" {:type :internal-error})))
    {:docs      (into {} (map (juxt identity slurp)) docs)
     :tasks     (into #{} (map str) (keys (:tasks (edn/read-string (slurp "bb.edn")))))
     :files     files
     :read-file slurp}))

(defn -main [& _args]
  (let [input (repo-input)
        found (findings input)]
    (if (seq found)
      (do
        (println (ansi/red "Skills or agents name what does not exist:"))
        (doseq [[doc what named] found]
          (println (str "  " doc ": " what ": " named)))
        (println "Correct the name in ai/.apm, then run `apm install`.")
        (System/exit 1))
      (println (str (ansi/green "Skills check passed.") " " (count (:docs input)) " file(s) checked.")))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
