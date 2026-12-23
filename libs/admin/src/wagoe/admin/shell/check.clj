(ns ^:wagoe/allow-direct wagoe.admin.shell.check
  "`bb check:admin` (BOU-905): reads the app's config as it boots, migrates an
   in-memory H2 to learn every table's columns, and prints what
   `wagoe.admin.core.lint` finds. Exits 1 on a :fail finding.

   Run on the app's classpath: `clojure -M -m wagoe.admin.shell.check [profile]`.
   A CLI entry: it opens and migrates its own database and loads the i18n
   catalogues, so it names the platform's adapter factory, migrations and the
   catalogue loader directly."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [wagoe.admin.core.lint :as lint]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.config :as config]
            [wagoe.config.secrets :as secrets]
            [wagoe.core.utils.text :as text]
            [wagoe.i18n.shell.catalogue :as catalogue]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as factory]
            [wagoe.platform.shell.database.migrations :as mig]
            [wagoe.platform.shell.module-registry :as registry]))

(def ^:private settings-file ".wagoe/check-admin.edn")

(defn- admin-files
  "{file-name [entity-key config-with-meta]} for each admin/*.edn beside
   config.edn. Read here, not through Aero, to keep each file's own keys and
   the metadata an entity carries."
  [conf-dir]
  (into (sorted-map)
        (for [^java.io.File f (some-> (io/file conf-dir "admin") .listFiles)
              :when (str/ends-with? (.getName f) ".edn")]
          [(.getName f) (edn/read-string {:default (fn [_ v] v)} (slurp f))])))

(defn- included-files
  "The admin/ files config.edn names in an #include."
  [config-text]
  (let [code (str/replace config-text #"(?m);.*$" "")]
    (set (map second (re-seq #"#include\s+\"(?:\./)?admin/([^\"]+)\"" code)))))

(defn- table-keys
  "Every table the entities name, as the database spells it."
  [entities]
  (set (for [[k c] entities
             t (concat [(or (:table-name c) k)
                        (get-in c [:split-table-update :secondary-table])]
                       (map #(or (:table %) (get-in entities [(:entity %) :table-name]) (:entity %))
                            (:has-many c)))
             :when t]
         (str/replace (name t) "-" "_"))))

(defn- column-key [n]
  (keyword (str/replace (text/lower-case (name n)) "_" "-")))

(defn migrated-db
  "A fresh in-memory H2 with every migration of `enabled-libs`; close it with
   `factory/close-db-context!`."
  [enabled-libs]
  (let [ctx (factory/db-context
             (factory/h2-config (str "mem:check_admin_" (System/nanoTime) ";DB_CLOSE_DELAY=-1")))]
    (try
      (mig/migrate-datasource! (:datasource ctx) enabled-libs)
      ctx
      (catch Throwable t
        (factory/close-db-context! ctx)
        (throw t)))))

(defn- migrated-columns
  "{table-key {column-key {:type :required?}}} of `tables` on a fresh H2 with
   every migration the classpath holds, kebab-case. A table that does not
   exist is left out."
  [tables enabled-libs]
  (let [ctx (migrated-db enabled-libs)]
    (try
      (into {}
            (for [t tables
                  :let [cols (try (db/get-table-info ctx (keyword t)) (catch Exception _ nil))]
                  :when (seq cols)]
              [(keyword (str/replace t "_" "-"))
               (into {} (for [c cols]
                          [(column-key (:name c))
                           {:type      (:type c)
                            :required? (boolean (and (:not-null c) (nil? (:default c))
                                                     (not (:generated c)) (not (:primary-key c))))}]))]))
      (finally (factory/close-db-context! ctx)))))

(defn- resolving-symbols [entities]
  (set (for [config (vals entities)
             sym    ((juxt :detail-tabs :owner) config)
             :when (and (symbol? sym)
                        (try (requiring-resolve sym) (catch Exception _ nil)))]
         sym)))

(defn- owned
  "`entities` over their owners' configs. One whose :owner does not resolve
   stays as written, and ADM-008 says so."
  [entities]
  (update-vals entities #(try (schema-repo/with-owner %) (catch Exception _ %))))

(def ^:private framework-catalogue "wagoe/i18n/translations")

(defn- translations
  "{locale #{key}} of the app's i18n catalogues, or nil without i18n. Only the
   locales the app has a catalogue of its own for: the framework's Dutch does
   not make an English app owe Dutch."
  [{:keys [catalogue-path catalogue-paths]}]
  (when-let [paths (if (string? catalogue-paths)
                     [catalogue-paths]
                     (or (seq catalogue-paths) (some-> catalogue-path vector)))]
    (let [all (catalogue/load-catalogue (vec paths))
          own (keys (catalogue/load-catalogue (vec (remove #{framework-catalogue} paths))))]
      (update-vals (if own (select-keys all own) all) (comp set keys)))))

(defn file-facts
  "What the admin/ files beside config.edn say: each file's entities, which
   ones config.edn includes, and the `entities` as loaded with the metadata
   their file gave them (an ignore)."
  [conf-dir config-text entities]
  (let [files (admin-files conf-dir)
        metas (into {} (for [[_ m] files, [k v] m] [k (meta v)]))]
    {:entities     (into {} (for [[k c] entities] [k (vary-meta c merge (metas k))]))
     :files        (update-vals files (comp set keys))
     :included     (included-files config-text)
     :entity-files (into {} (for [[file ks] files, k (keys ks)] [k file]))}))

(defn read-profile
  "{:resource :active}: the config.edn of profile `profile` and the config it
   boots with. Secrets are not needed, and CI may not have them."
  [profile]
  (let [profile  (keyword (config/normalize-env (name profile)))
        resource (io/resource (str "conf/" (name profile) "/config.edn"))]
    (when-not resource
      (throw (ex-info (str "No conf/" (name profile) "/config.edn on the classpath")
                      {:type :configuration-error})))
    {:resource resource
     :active   (:active (config/read-config-resource resource profile {::secrets/optional? true}))}))

(defn settings
  "`.wagoe/check-admin.edn`, or nil."
  []
  (let [f (io/file settings-file)] (when (.exists f) (edn/read-string (slurp f)))))

(defn schemas
  "{entity-key malli-form} of the schemas `.wagoe/check-admin.edn` names, as
   the app hands them to the admin. One that does not resolve to a schema is
   left out."
  [names]
  (into {} (for [[k sym] names
                 :let [v (try (some-> (requiring-resolve sym) deref m/form) (catch Exception _ nil))]
                 :when v]
             [k v])))

(defn facts
  "What the rules read, for config profile `profile`."
  [profile]
  (let [{:keys [resource active]} (read-profile profile)
        admin    (:wagoe/admin active)
        from     (file-facts (.getParentFile (io/file resource)) (slurp resource) (owned (:entities admin)))
        opts     (settings)
        ;; Only the enabled modules' tables, as at boot
        info     (migrated-columns (table-keys (:entities from)) (registry/enabled-libraries active))]
    (assoc from
           :allowlist       (when (= :allowlist (get-in admin [:entity-discovery :mode]))
                              (set (get-in admin [:entity-discovery :allowlist])))
           :columns         (update-vals info (comp set keys))
           :column-info     info
           :resolves?       (resolving-symbols (:entities from))
           :schemas         (schemas (:schemas opts))
           :translations    (translations (:wagoe/i18n active))
           :secret-patterns (map re-pattern (:secret-patterns opts)))))

(defn line
  "A finding as printed: severity, rule, where, what, and the fix."
  [{:keys [entity-files]} {:keys [rule severity entity path message fix]}]
  (str (if (= :fail severity) "  FAIL " "  warn ")
       (name rule) "  "
       (when entity (str "admin/" (get entity-files entity "?") " " entity " " (pr-str path) "  "))
       message (when fix (str " — " fix))))

(defn exit-code
  "1 when a finding fails the check."
  [findings]
  (if (some #(= :fail (:severity %)) findings) 1 0))

(defn -main [& [profile]]
  (let [facts    (facts (keyword (or profile "dev")))
        findings (lint/lint facts)
        fails    (filter #(= :fail (:severity %)) findings)]
    (doseq [f findings] (println (line facts f)))
    (println (str (count (:entities facts)) " entities checked, "
                  (count fails) " failing, " (- (count findings) (count fails)) " warnings."))
    (shutdown-agents)
    (System/exit (exit-code findings))))
