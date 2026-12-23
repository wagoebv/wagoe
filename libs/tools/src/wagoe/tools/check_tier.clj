#!/usr/bin/env bb
;; libs/tools/src/wagoe/tools/check_tier.clj
;;
;; A library may be `:tier :stable` in the module catalogue only when it meets
;; a fixed checklist (BOU-888). Each rule is a static proxy: it sees that a
;; suite, a schema or a page section is there, not that it is good.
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
            [wagoe.tools.check-fcis :as check-fcis]
            [wagoe.tools.check-ports-diff :as ports-diff]))

(def config-path ".wagoe/check-tier.edn")

(def rules
  "Each rule, and what its missing items are."
  (array-map
   :no-sql     "SQL in core/ or a port"
   :deprecated "deprecated, with no removal in 2.0 announced"
   :contract   "port without a contract suite over every adapter"
   :schema     "no Malli schema.clj"
   :config     "config key without an example on the library page"
   :docs       "missing from the library page, or AGENTS.md itself"
   :stable-deps "depends on an incubating library"
   :used-by    "no :used-by in the module catalogue"))

;; =============================================================================
;; Reading a library
;; =============================================================================

(defn- slurp-if [f] (when (.isFile (io/file f)) (slurp f)))

(defn- clj-files
  "`[path content]` of every Clojure file under `dir` in library `lib`, the path
   relative to `root`."
  [root lib dir]
  (for [f (sort (file-seq (io/file root "libs" lib dir)))
        :when (and (.isFile ^java.io.File f) (re-find #"\.clj[cs]?$" (.getName ^java.io.File f)))]
    [(str (.relativize (.toPath (io/file root)) (.toPath ^java.io.File f))) (slurp f)]))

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
  [content]
  (boolean (some #(and (seq? %) (= 'ns (first %)) (:no-doc (meta (second %))))
                 (ports-diff/parse-forms content))))

(defn- symbols [form] (filter symbol? (tree-seq coll? seq form)))

(def ^:private implementing-heads
  '#{defrecord deftype reify extend extend-type extend-protocol})

(defn- implementations
  "`#{[protocol namespace]}` for every protocol `content` implements."
  [content]
  (let [forms          (ports-diff/parse-forms content)
        {:keys [full ns]} (resolver forms)]
    (set (for [form (tree-seq coll? seq forms)
               :when (and (seq? form) (implementing-heads (first form)))
               sym (filter symbol? form)]
           [(full sym) ns]))))

(defn- suite
  "What a test file calls and requires."
  [content]
  (let [forms (ports-diff/parse-forms content)
        {:keys [full requires]} (resolver forms)]
    {:calls (set (map full (symbols forms))) :requires requires}))

(defn- source-blocks [page]
  (map second (re-seq #"(?ms)^----\n(.*?)^----$" page)))

(defn- mentions? [text word]
  (boolean (re-find (re-pattern (str "(?<![\\w-])" (java.util.regex.Pattern/quote word) "(?![\\w-])")) text)))

;; =============================================================================
;; Rules: each returns the items a library misses
;; =============================================================================

(defn- sql-items
  "check:fcis' own findings, so an `:allow-sql` entry there counts here."
  [{:keys [root fcis]} lib]
  (let [under? #(str/starts-with? (str (.toPath (io/file %))) (str (.toPath (io/file root "libs" lib)) "/"))
        ports  (for [[path] (clj-files root lib "src") :when (ports-diff/port-file? path)] (io/file root path))]
    (->> (concat (mapcat #(check-fcis/check-file % fcis) (filter under? (check-fcis/core-source-paths root)))
                 (remove #(check-fcis/sql-allowed? fcis %) (mapcat check-fcis/sql-port-findings ports)))
         (filter #(and (not= :warning (:severity %))
                       (or (= :sql-signature (:kind %)) (check-fcis/sql-name? (:req %)))))
         (map #(str (:ns %) " " (:req %))))))

(defn- planned
  "The announcements that promise a removal in 2.0, as one `### Deprecated`
   section: changelog entries naming 2.0 and the stability page's table."
  [changelog stability]
  (str "### Deprecated\n"
       (second (re-find #"(?s)=== Deferred to 2\.0\n(.*?)(?=\n=== |\z)" stability))
       (str/join "\n" (for [[_ section] (re-seq check-changelog/deprecated-section-re changelog)
                            entry (str/split section #"(?m)^- ")
                            :when (str/includes? entry "2.0")]
                        entry))))

(defn- deprecated-items [{:keys [planned]} sources]
  (for [[_ content] sources
        v (check-changelog/deprecated-vars content)
        :when (not (check-changelog/announced-in planned v))]
    (str (:ns v) "/" (:name v))))

(defn- contract-items
  "A port needs a `*_contract_test`, `*_surface_test` or `*_conformance_test`
   that calls one of its methods. With several implementing namespaces, one
   such file must require them all."
  [{:keys [root]} lib ports sources]
  (let [impls  (reduce into #{} (map (comp implementations second) sources))
        suites (for [[path content] (clj-files root lib "test")
                     :when (re-find #"_(contract|surface|conformance)_test\.cljc?$" path)]
                 (suite content))]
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
             (not-any? (fn [[path content]]
                         (and (str/ends-with? path "/schema.clj")
                              (not (str/includes? path "/shell/"))
                              (re-find #"\[:map\b" content)))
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
  "What `lib` misses, as `{:lib :rule :item}`."
  [{:keys [root catalogue] :as ctx} lib]
  (let [sources (clj-files root lib "src")
        ports   (into (sorted-map) (mapcat (fn [[path content]] (ports-diff/protocols-in path content)))
                      (filter (fn [[path content]] (and (ports-diff/port-file? path) (not (no-doc? content))))
                              sources))
        module  (some #(when (= lib (:name %)) %) (:modules catalogue))
        page    (or (slurp-if (io/file root "docs/modules/libraries/pages" (str lib ".adoc"))) "")]
    (for [[rule items] {:no-sql      (sql-items ctx lib)
                        :deprecated  (deprecated-items ctx sources)
                        :contract    (contract-items ctx lib ports sources)
                        :schema      (schema-items ports sources)
                        :config      (config-items module page)
                        :docs        (docs-items ctx lib module ports page)
                        :stable-deps (incubating-deps ctx lib)
                        :used-by     (when (empty? (:used-by module)) [":used-by"])}
          item (distinct items)]
      {:lib lib :rule rule :item item})))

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
    {:root      root
     :catalogue catalogue
     :tiers     (ports-diff/tiers catalogue)
     :fcis      (check-fcis/read-config)
     :planned   (planned (fragments/changelog) (slurp check-changelog/stability-path))}))

(defn- libraries []
  (sort (for [d (.listFiles (io/file "libs")) :when (.isFile (io/file d "deps.edn"))] (.getName ^java.io.File d))))

(defn- print-findings [fs]
  (doseq [[lib lib-findings] (sort-by key (group-by :lib fs))]
    (println (str "  " (ansi/bold lib)))
    (doseq [[rule text] rules
            :let [items (map :item (filter #(= rule (:rule %)) lib-findings))]
            :when (seq items)]
      (println (str "    " rule " — " text ": " (str/join ", " items))))))

(defn -main [& _args]
  (let [ctx     (context)
        libs    (remove #(= :tooling (ports-diff/tier-of (:tiers ctx) %)) (libraries))
        allowed (exceptions (edn/read-string (or (slurp-if config-path) "{}")))
        {:keys [failing stale incubating]} (verdict (mapcat #(findings ctx %) libs) (:tiers ctx) allowed)]
    (when (seq incubating)
      (println (ansi/dim "Incubating libraries still miss, before they can be stable (not gated):"))
      (print-findings incubating)
      (println))
    (when (seq failing)
      (println (ansi/red "Stable libraries that miss a rule:"))
      (print-findings failing)
      (println (str "Fix it, or list the item in " config-path " with a :why.\n")))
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
