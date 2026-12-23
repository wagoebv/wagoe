#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/check_tier.clj
;;
;; A library may be `:tier :stable` in the module catalogue only when it meets
;; a fixed checklist (BOU-888). Each rule is a static proxy: it sees that a
;; suite, a schema or a page section is there, not that it is good. SQL in core
;; and ports is on the checklist too: check:fcis fails on that.
;;
;; What a stable library still misses is listed in .wagoe/check-tier.edn, item
;; by item, so a new gap fails and a closed one must leave the list.

(ns wagoe.tools.check-tier
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [wagoe.tools.ansi :as ansi]
            [wagoe.tools.changes :as fragments]
            [wagoe.tools.check-changelog :as check-changelog]
            [wagoe.tools.check-deps :as check-deps]
            [wagoe.tools.check-ports-diff :as ports-diff]))

(def config-path ".wagoe/check-tier.edn")

(def rules
  "Each rule: what an item it reports misses, and what the rule accepts."
  (array-map
   :deprecated  ["deprecated, with no removal in 2.0 announced"
                 "a row under \"Deferred to 2.0\" on the stability page, or a `### Deprecated` entry that says 2.0"]
   :contract    ["port without a contract suite over every adapter"
                 (str "a *_contract_test, *_surface_test or *_conformance_test in libs/<lib>/test or test/ that calls "
                      "a method of the port and requires every namespace in the library that implements it")]
   :schema      ["no Malli schema.clj"
                 "a schema.clj outside shell/ with a [:map ...]"]
   :config      ["config key without an example"
                 "the key in a code block of docs/modules/libraries/pages/<lib>.adoc"]
   :docs        ["not documented"
                 (str "libs/<lib>/AGENTS.md, and in docs/modules/libraries/pages/<lib>.adoc: `com.wagoe/wagoe-<lib>` or "
                      "`wagoe add <lib>`, a heading with \"config\" or \"enabling\", every port by name, a [source,clojure] block")]
   :stable-deps ["depends on an incubating library"
                 "no such library in :deps of libs/<lib>/deps.edn"]
   :used-by     ["not known to run in production"
                 "a non-empty :used-by in the module catalogue"]))

;; =============================================================================
;; Reading a library
;; =============================================================================

(defn- slurp-if [f] (when (.isFile (io/file f)) (slurp f)))

(def ^:private clj-file #"\.clj[cs]?$")
(def ^:private suite-file #"_(contract|surface|conformance)_test\.clj[cs]?$")

(defn- read-files
  "`{:path :content :forms}` of every file under `dir` whose name matches `re`,
   paths relative to `root`; `:error` for `:forms` when it does not parse."
  [root dir re]
  (vec (for [f (sort (file-seq (io/file root dir)))
             :when (and (.isFile ^java.io.File f) (re-find re (.getName ^java.io.File f)))
             :let [path    (str (.relativize (.toPath (io/file root)) (.toPath ^java.io.File f)))
                   content (slurp f)]]
         (merge {:path path :content content}
                (try {:forms (ports-diff/parse-forms content)}
                     (catch Exception ex {:error (str path " — " (.getMessage ex))}))))))

(defn root-suites
  "The contract suites in the repository's own test/, which count for any library."
  [root]
  (read-files root "test" suite-file))

(defn- unreadable
  "A finding for each of `files` that does not parse."
  [lib files]
  (for [e (keep :error files)] {:lib lib :rule :unreadable :item e}))

(defn- resolver
  "The namespaces `forms` requires, and a function giving the full name of a
   symbol in it as a string."
  [forms]
  (let [ns-form (some #(when (and (seq? %) (= 'ns (first %))) %) forms)
        specs   (for [clause ns-form
                      :when (and (seq? clause) (= :require (first clause)))
                      spec (rest clause)]
                  (if (symbol? spec) [spec] spec))
        aliases (into {} (for [[n & {:keys [as]}] specs :when as] [(str as) (str n)]))
        refers  (into {} (for [[n & {:keys [refer]}] specs :when (sequential? refer), r refer]
                           [r (str n)]))]
    {:ns       (str (second ns-form))
     :requires (set (map (comp str first) specs))
     :full     (fn [sym]
                 (let [n (or (some-> (namespace sym) (as-> a (get aliases a a)))
                             (get refers sym)
                             (str (second ns-form)))]
                   (str n "/" (name sym))))}))

(defn- no-doc?
  "Whether the namespace is marked `^:no-doc`: unfinished, so not public API."
  [forms]
  (boolean (some #(and (seq? %) (= 'ns (first %)) (:no-doc (meta (second %)))) forms)))

(defn- symbols [form] (filter symbol? (tree-seq coll? seq form)))

(def ^:private implementing-heads
  '#{defrecord deftype reify extend extend-type extend-protocol})

(defn- implementations
  "`#{[protocol namespace]}` for every protocol `forms` implements."
  [forms]
  (let [{:keys [full ns]} (resolver forms)]
    (set (for [form (tree-seq coll? seq forms)
               :when (and (seq? form) (implementing-heads (first form)))
               sym (filter symbol? form)]
           [(full sym) ns]))))

(defn- suite
  "What a test file calls and requires."
  [forms]
  (let [{:keys [full requires]} (resolver forms)]
    {:calls (set (map full (symbols forms))) :requires requires}))

(defn- source-blocks [page]
  (map second (re-seq #"(?ms)^----\n(.*?)^----$" page)))

(defn- mentions? [text word]
  (boolean (re-find (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote word) "(?![\\w-])")) text)))

;; =============================================================================
;; Rules: each returns the items a library misses
;; =============================================================================

(defn- planned
  "The announcements that promise a removal in 2.0, as one `### Deprecated`
   section: changelog entries naming 2.0 and the stability page's table."
  [changelog stability]
  (str "### Deprecated\n"
       (second (re-find #"(?s)=== Deferred to 2\.0\n(.*?)(?=\n=== |\z)" stability))
       (str/join "\n" (for [[_ section] (re-seq check-changelog/deprecated-section-re changelog)
                            entry (str/split section #"(?m)^- ")
                            :when (re-find #"(?<![\d.])2\.0(?!\d)" entry)]
                        entry))))

(defn- deprecated-items [{:keys [planned]} sources]
  (for [{:keys [content]} sources
        v (check-changelog/deprecated-vars content)
        :when (not (check-changelog/announced-in planned v))]
    (str (:ns v) "/" (:name v))))

(defn- contract-items
  "A port needs a suite that calls one of its methods. With several
   implementing namespaces, one suite must require them all."
  [ports sources suite-files]
  (let [impls  (reduce into #{} (map (comp implementations :forms) sources))
        suites (map (comp suite :forms) suite-files)]
    (mapcat (fn [[protocol {:keys [methods] port-name :name}]]
              (let [port-ns  (first (str/split protocol #"/"))
                    adapters (disj (set (for [[p n] impls :when (= p protocol)] n)) port-ns)
                    covering (filter (fn [{:keys [calls]}]
                                       (some #(calls (str port-ns "/" %)) (keys methods)))
                                     suites)]
                (cond (empty? covering)       [port-name]
                      (< 1 (count adapters)) (->> covering
                                                  (map #(set/difference adapters (:requires %)))
                                                  (apply min-key count)
                                                  (map #(str port-name " on " %))))))
            ports)))

(defn- schema-items [ports sources]
  (when (and (seq ports)
             (not-any? (fn [{:keys [path content]}]
                         (and (str/ends-with? path "/schema.clj")
                              (not (str/includes? path "/shell/"))
                              (re-find #"\[:map[\s\]]" content)))
                       sources))
    ["schema.clj"]))

(defn- config-keys
  "The keys `wagoe add` writes for a module."
  [module]
  (->> [:dev-config-snippet :config-snippet :test-config-snippet]
       (mapcat #(keys (edn/read-string {:default (fn [_ v] v)} (str "{" (get module %) "}"))))
       distinct sort))

(defn- config-items [module page]
  (let [examples (str/join "\n" (source-blocks page))]
    (map str (remove #(mentions? examples (str %)) (config-keys module)))))

(defn- docs-items [{:keys [root]} lib module ports page]
  (concat
   (when-not (.isFile (io/file root "libs" lib "AGENTS.md")) ["AGENTS.md"])
   (if (str/blank? page)
     ["page"]
     (concat
      (when-not (re-find (re-pattern (str "com\\.wagoe/wagoe-" lib "(?![\\w-])|wagoe add " lib "(?![\\w-])")) page)
        ["installation"])
      (when (and (seq (config-keys module)) (not (re-find #"(?mi)^==+ .*(config|enabling)" page)))
        ["configuration"])
      (when-not (re-find #"(?m)^\[source,clojure.*\]\n(?:\..*\n)?----$" page) ["example"])
      (for [[_ {port-name :name}] ports :when (not (mentions? page port-name))] port-name)))))

(defn- incubating-deps [{:keys [root tiers]} lib]
  (->> (get (check-deps/build-declared-graph [[lib (io/file root "libs" lib)]]) lib)
       (filter #(= :incubating (ports-diff/tier-of tiers %)))
       sort))

(defn findings
  "What `lib` misses, as `{:lib :rule :item}`; only its unreadable files when it
   has any, for the rest would be a guess."
  [{:keys [root catalogue] :as ctx} lib]
  (let [sources (read-files root (str "libs/" lib "/src") clj-file)
        suites  (read-files root (str "libs/" lib "/test") suite-file)
        ports   (into (sorted-map)
                      (mapcat (fn [{:keys [path content]}] (ports-diff/protocols-in path content)))
                      (filter #(and (ports-diff/port-file? (:path %)) (not (:error %)) (not (no-doc? (:forms %))))
                              sources))
        module  (some #(when (= lib (:name %)) %) (:modules catalogue))
        page    (or (slurp-if (io/file root "docs/modules/libraries/pages" (str lib ".adoc"))) "")]
    (or (seq (unreadable lib (concat sources suites)))
        (for [[rule items] {:deprecated  (deprecated-items ctx sources)
                            :contract    (contract-items ports sources (concat suites (:root-suites ctx)))
                            :schema      (schema-items ports sources)
                            :config      (config-items module page)
                            :docs        (docs-items ctx lib module ports page)
                            :stable-deps (incubating-deps ctx lib)
                            :used-by     (when (empty? (:used-by module)) [":used-by"])}
              item (distinct items)]
          {:lib lib :rule rule :item item}))))

;; =============================================================================
;; Exceptions and the verdict
;; =============================================================================

(defn exceptions
  "The entries of .wagoe/check-tier.edn as `#{{:lib :rule :item}}`. Throws on
   one without a known `:rule`, a `:lib`, `:items` or a `:why`."
  [config]
  (set (for [{:keys [lib rule items why] :as entry} (:allow config)
             :let [_ (when (or (str/blank? lib) (not (contains? rules rule)) (empty? items) (str/blank? why))
                       (throw (ex-info (str config-path " entry needs :lib, a known :rule, :items and a :why: " (pr-str entry))
                                       {:type :configuration-error :entry entry})))]
             item items]
         {:lib lib :rule rule :item item})))

(defn verdict
  "`{:failing :stale :incubating}`: gaps of stable libraries no exception
   covers, exceptions that cover nothing, and gaps of incubating libraries."
  [all-findings tiers allowed]
  (let [{:keys [stable incubating]} (group-by #(ports-diff/tier-of tiers (:lib %)) all-findings)]
    {:failing    (remove allowed stable)
     :stale      (remove (set stable) allowed)
     :incubating incubating}))

(defn context
  "What the rules read besides the library itself, for the current directory."
  []
  (let [root      (System/getProperty "user.dir")
        catalogue (edn/read-string (slurp ports-diff/catalogue-path))]
    {:root        root
     :catalogue   catalogue
     :tiers       (ports-diff/tiers catalogue)
     :root-suites (root-suites root)
     :planned     (planned (fragments/changelog) (slurp check-changelog/stability-path))}))

(defn- libraries []
  (sort (for [d (.listFiles (io/file "libs")) :when (.isFile (io/file d "deps.edn"))] (.getName ^java.io.File d))))

(defn- print-findings
  "`fs` by library and rule; with `:accepts?`, also what each rule accepts."
  [fs & {:keys [accepts?]}]
  (doseq [[lib lib-findings] (sort-by key (group-by :lib fs))]
    (println (str "  " (ansi/bold lib)))
    (doseq [[rule [text accepted]] rules
            :let [items (map :item (filter #(= rule (:rule %)) lib-findings))]
            :when (seq items)]
      (println (str "    " rule " — " text ": " (str/join ", " items)))
      (when accepts?
        (println (ansi/dim (str "      accepts: " (str/replace accepted "<lib>" lib))))))))

(defn -main [& _args]
  (let [ctx     (context)
        libs    (remove #(= :tooling (ports-diff/tier-of (:tiers ctx) %)) (libraries))
        allowed (exceptions (edn/read-string (or (slurp-if config-path) "{}")))
        found   (concat (unreadable "test" (:root-suites ctx)) (mapcat #(findings ctx %) libs))
        broken  (filter #(= :unreadable (:rule %)) found)
        {:keys [failing stale incubating]} (verdict found (:tiers ctx) allowed)]
    (when (seq broken)
      (println (ansi/red "Files this gate could not read:"))
      (doseq [b broken] (println (str "  " (:item b))))
      (System/exit 1))
    (when (seq incubating)
      (println (ansi/dim "Incubating libraries still miss, before they can be stable (not gated):"))
      (print-findings incubating)
      (println))
    (when (seq failing)
      (println (ansi/red "Stable libraries that miss a rule:"))
      (print-findings failing :accepts? true)
      (println "Fix it; a port that is not finished can wait in a ^:no-doc namespace.")
      (println (str config-path " is only for gaps older than this gate, such as a listed port that was"))
      (println "renamed: a new port, config key or library gets no entry.\n"))
    (when (seq stale)
      (println (ansi/red (str "Entries in " config-path " that exempt nothing — remove them:")))
      (print-findings stale)
      (println))
    (if (or (seq failing) (seq stale))
      (System/exit 1)
      (println (ansi/green "Tier check passed:")
               (str (count (filter #(= :stable (ports-diff/tier-of (:tiers ctx) %)) libs))
                    " stable libraries, " (count allowed) " excepted item(s).")))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
