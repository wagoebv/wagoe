(ns ^:wagoe/allow-direct wagoe.admin.shell.check
  "`bb check:admin` (BOU-905): reads the app's config as it boots, migrates an
   in-memory H2 to learn every table's columns, and prints what
   `wagoe.admin.core.lint` finds. Exits 1 on a :fail finding.

   Run on the app's classpath: `clojure -M -m wagoe.admin.shell.check [profile]`.
   A CLI entry: it opens and migrates its own database, so it names the
   platform's adapter factory and migrations directly."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [wagoe.admin.core.lint :as lint]
            [wagoe.config :as config]
            [wagoe.config.secrets :as secrets]
            [wagoe.core.utils.text :as text]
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

(defn- migrated-columns
  "{table-key #{column-key}} of `tables` on a fresh H2 with every migration
   the classpath holds, kebab-case. A table that does not exist is left out."
  [tables enabled-libs]
  (let [ctx (factory/db-context
             (factory/h2-config (str "mem:check_admin_" (System/nanoTime) ";DB_CLOSE_DELAY=-1")))]
    (try
      (mig/migrate-datasource! (:datasource ctx) enabled-libs)
      (into {}
            (for [t tables
                  :let [cols (try (db/get-table-info ctx (keyword t)) (catch Exception _ nil))]
                  :when (seq cols)]
              [(keyword (str/replace t "_" "-"))
               (set (map #(keyword (str/replace (text/lower-case (name (:name %))) "_" "-")) cols))]))
      (finally (factory/close-db-context! ctx)))))

(defn- resolving-tabs [entities]
  (set (for [{tabs :detail-tabs} (vals entities)
             :when (and (symbol? tabs)
                        (try (requiring-resolve tabs) (catch Exception _ nil)))]
         tabs)))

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

(defn facts
  "What the rules read, for config profile `profile`."
  [profile]
  (let [profile  (keyword (config/normalize-env (name profile)))
        resource (io/resource (str "conf/" (name profile) "/config.edn"))
        _        (when-not resource
                   (throw (ex-info (str "No conf/" (name profile) "/config.edn on the classpath")
                                   {:type :configuration-error})))
        ;; Secrets are not needed, and CI may not have them
        active   (:active (config/read-config-resource resource profile {::secrets/optional? true}))
        admin    (:wagoe/admin active)
        from     (file-facts (.getParentFile (io/file resource)) (slurp resource) (:entities admin))
        settings (let [f (io/file settings-file)] (when (.exists f) (edn/read-string (slurp f))))]
    (assoc from
           :allowlist       (when (= :allowlist (get-in admin [:entity-discovery :mode]))
                              (set (get-in admin [:entity-discovery :allowlist])))
           ;; Only the enabled modules' tables, as at boot
           :columns         (migrated-columns (table-keys (:entities from))
                                              (registry/enabled-libraries active))
           :resolves?       (resolving-tabs (:entities from))
           :secret-patterns (map re-pattern (:secret-patterns settings)))))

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
