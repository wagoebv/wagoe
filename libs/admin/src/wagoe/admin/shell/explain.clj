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
  "The lines for `entity`, read from a migrated in-memory H2."
  [active admin entity]
  (let [admin  (schema-repo/with-owners admin)
        malli  (check/schemas (:schemas (check/settings)))
        manual (get-in admin [:entities entity])
        ctx    (check/migrated-db (registry/enabled-libraries active))]
    (try
      (let [repo      (schema-repo/create-schema-repository ctx admin malli)
            effective (ports/get-entity-config repo entity)
            database  (table-fields repo entity manual)]
        (vec (explain/text entity
                           (explain/entity-rows effective manual)
                           (explain/field-rows
                            {:config    (:fields manual)
                             :schema    (introspection/applicable-schema-config
                                         database (schema-repo/schema-field-config entity (get malli entity))
                                         (schema-repo/int-booleans? ctx))
                             :database  database
                             :effective (:fields effective)})
                           (explain/schema-forms (get malli entity)))))
      (finally (factory/close-db-context! ctx)))))

(defn explanation
  "{:lines [...] :ok? bool}: what `bb admin:explain` prints for `entity`
   under `profile`."
  [entity profile]
  (let [{:keys [active]} (check/read-profile profile)
        admin (:wagoe/admin active)
        known (into (set (keys (:entities admin))) (get-in admin [:entity-discovery :allowlist]))]
    (if (contains? known entity)
      {:ok? true :lines (explained active admin entity)}
      {:ok? false :lines [(str "No admin entity " entity " in profile " (name profile) "; known: "
                               (pr-str (vec (sort known))))]})))

(defn -main [& [entity profile]]
  (let [{:keys [ok? lines]} (if entity
                              (explanation (keyword entity) (keyword (or profile "dev")))
                              {:ok? false :lines ["Usage: bb admin:explain <entity> [profile]"]})]
    (doseq [l lines] (println l))
    (shutdown-agents)
    (System/exit (if ok? 0 1))))
