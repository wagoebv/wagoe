(ns ^:wagoe/allow-direct wagoe.admin.shell.explain
  "`bb admin:explain <entity> [profile]` (BOU-903): prints an entity's
   effective config and where each field's type, label and options come from.
   A CLI entry like `bb check:admin`: it migrates its own in-memory H2."
  (:require [wagoe.admin.core.explain :as explain]
            [wagoe.admin.core.schema-introspection :as introspection]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.check :as check]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.platform.shell.adapters.database.factory :as factory]
            [wagoe.platform.shell.module-registry :as registry]))

(defn- table-fields
  "The fields the table, and a :split-table-update's second table, describe."
  [repo entity manual]
  (let [fields #(:fields (introspection/parse-table-metadata entity (ports/fetch-table-metadata repo %)))
        {:keys [secondary-table secondary-fields]} (:split-table-update manual)]
    (cond-> (fields (:table-name manual entity))
      secondary-table (merge (select-keys (fields secondary-table) secondary-fields)))))

(defn- explained
  "The lines for `entity`, read from the migrated database `ctx`, which it closes."
  [admin entity ctx]
  (let [malli  (check/schemas (:schemas (check/settings)))
        manual (get-in admin [:entities entity])]
    (try
      (let [repo      (schema-repo/create-schema-repository ctx admin malli)
            effective (ports/get-entity-config repo entity)]
        (vec (explain/text entity
                           (explain/entity-rows effective manual)
                           (explain/field-rows {:config    (:fields manual)
                                                :schema    (schema-repo/schema-field-config entity (get malli entity))
                                                :database  (table-fields repo entity manual)
                                                :effective (:fields effective)})
                           (explain/schema-forms (get malli entity)))))
      (finally (factory/close-db-context! ctx)))))

(defn explanation
  "The lines `bb admin:explain` prints for `entity` under `profile`."
  [entity profile]
  (let [{:keys [active]} (check/read-profile profile)
        admin   (:wagoe/admin active)
        known   (into (set (keys (:entities admin))) (get-in admin [:entity-discovery :allowlist]))]
    (if-not (contains? known entity)
      [(str "No admin entity " entity " in profile " (name profile) "; known: "
            (pr-str (vec (sort known))))]
      (explained admin entity (check/migrated-db (registry/enabled-libraries active))))))

(defn -main [& [entity profile]]
  (if-not entity
    (println "Usage: bb admin:explain <entity> [profile]")
    (doseq [l (explanation (keyword entity) (keyword (or profile "dev")))]
      (println l)))
  (shutdown-agents))
