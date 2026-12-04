(ns wagoe.admin.core.lint
  "What `bb check:admin` finds in the admin's entity configs: their meaning,
   where `wagoe.admin.schema` checks only their shape (BOU-905).

   Each rule is data: an id, a severity and a fn from the facts to findings,
   so `wagoe upgrade` can reuse them. The facts are plain data the shell
   gathers:

     :entities  {entity-key config}, as the app loads them
     :files     {file-name #{entity-key}}, each admin/*.edn by what it defines
     :included  #{file-name}, the files config.edn includes
     :allowlist #{entity-key}, or nil without an allowlist; an entity it
              names needs no file
     :columns   {table-key #{column-key}}, kebab-case, of a migrated database
     :resolves? #{symbol}, the :detail-tabs symbols that resolve

   A finding is {:rule :entity :path :message :fix}. An entity whose file
   puts ^{:wagoe/lint-ignore {:ADM-005 \"reason\"}} on its config skips
   that rule."
  (:require [clojure.string :as str]
            [wagoe.core.utils.secret-keys :as secret-keys]))

(def ^:private secret-name
  "Secrets `secret-keys/secret-key?` does not name: a stored hash of a token,
   secret, password or key, which lets whoever reads it check a guess, backup
   codes, and the secrets the admin always hides."
  #"(?:.*-)?(?:token|secret|password|key)s?-(?:hash|digest)|.*backup-codes.*|salt|hash|password-encrypted")

(defn- secret-column?
  "Whether `column` names a secret: what `secret-keys/secret-key?` names,
   `secret-name`, or an app's own pattern."
  [patterns column]
  (boolean (or (secret-keys/secret-key? column)
               (re-matches secret-name (name column))
               (some #(re-matches % (name column)) patterns))))

(defn- table-of [entity-key config]
  (keyword (str/replace (name (or (:table-name config) entity-key)) "_" "-")))

(defn- kebab [k] (keyword (str/replace (name k) "_" "-")))

(defn- entity-columns
  "The columns of the entity's table, with the secondary table's when its
   updates are split over two; nil when the table is unknown."
  [{:keys [columns]} entity-key config]
  (let [primary   (get columns (table-of entity-key config))
        secondary (some->> (get-in config [:split-table-update :secondary-table]) kebab (get columns))]
    (when primary (into primary secondary))))

(defn- referenced-fields
  "[path field] for every field the config names."
  [config]
  (concat
   (for [k [:list-fields :search-fields :field-order :hide-fields :readonly-fields]
         f (get config k)]
     [[k] f])
   (for [f (keys (:fields config))] [[:fields] f])
   (for [[i group] (map-indexed vector (:field-groups config))
         f (:fields group)]
     [[:field-groups i :fields] f])))

(defn- finding [rule entity path message fix]
  {:rule rule :entity entity :path path :message message :fix fix})

(defn- secrets-shown
  "A secret column not hidden, or a hidden one a list or search still names:
   the admin lists and searches what those keys say (BOU-905)."
  [{:keys [entities secret-patterns] :as facts}]
  (concat
   (for [[entity config] entities
         :let  [hidden (set (:hide-fields config))]
         column (sort (entity-columns facts entity config))
         :when (and (not (hidden column)) (secret-column? secret-patterns column))]
     (finding :ADM-001 entity [:hide-fields]
              (str "column " column " looks secret and is not hidden")
              (str "add " column " to :hide-fields")))
   (for [[entity config] entities
         :let  [hidden (set (:hide-fields config))]
         k     [:list-fields :search-fields]
         field (get config k)
         :when (or (hidden field) (secret-column? secret-patterns field))]
     (finding :ADM-001 entity [k]
              (str field " is hidden or secret, and " k " still shows or searches it")
              (str "remove " field " from " k)))))

(defn- dead-files [{:keys [files included]}]
  (for [file (sort (keys files)) :when (not (contains? included file))]
    (finding :ADM-002 nil [] (str file " is not included by config.edn")
             (str "add #include \"admin/" file "\" to :entities, or delete it"))))

(defn- defined-twice [{:keys [files]}]
  (for [[entity in] (group-by first (for [[file ks] files, k ks] [k file]))
        :when (< 1 (count in))]
    (finding :ADM-004 entity []
             (str entity " is defined in " (str/join " and " (sort (map second in))))
             "keep one definition")))

(defn- relation-column?
  "Whether `field` is a column the admin derives from a relation rather than
   reads from the table: a has-many's count or a many-to-many's links, named
   after the related entity or `<entity>-by-<foreign-key>`. The admin detects
   both from allowlisted entities, so any registered one may be named."
  [{:keys [entities allowlist]} field]
  (let [known (into (set (keys entities)) allowlist)
        n     (name field)
        by    (str/index-of n "-by-")]
    (boolean (or (known field) (and by (known (keyword (subs n 0 by))))))))

(defn- aliases
  "The :query-overrides aliases: fields read from a joined table."
  [config]
  (set (keys (get-in config [:query-overrides :field-aliases]))))

(defn- dangling-fields [{:keys [entities] :as facts}]
  (for [[entity config] entities
        :let [cols (some-> (entity-columns facts entity config) (into (aliases config)))]
        :when cols
        [path field] (distinct (referenced-fields config))
        :when (not (or (contains? cols field) (relation-column? facts field)))]
    (finding :ADM-005 entity path
             (str field " is not a column of " (name (table-of entity config)))
             (str "remove " field ", or fix its name"))))

(defn- unknown-tables [{:keys [entities] :as facts}]
  (for [[entity config] entities
        :when (nil? (entity-columns facts entity config))]
    (finding :ADM-006 entity [:table-name]
             (str "table " (name (table-of entity config)) " does not exist after every migration")
             "fix :table-name, or add the migration that creates it")))

(defn- has-many-gaps [{:keys [entities columns allowlist]}]
  (for [[entity config] entities
        [i {child :entity fk :foreign-key table :table}] (map-indexed vector (:has-many config))
        :let [child-table (some-> (or table (get-in entities [child :table-name]) child) kebab)
              cols        (get columns child-table)
              problem     (cond
                            (and child (not (contains? entities child)) (not (contains? allowlist child)))
                            (str child " is not a registered entity")
                            (and child-table (nil? cols) (not (contains? entities child)))
                            (str "table " (name child-table) " does not exist")
                            (and fk cols (not (contains? cols (kebab fk))))
                            (str fk " is not a column of " (name child-table)))]
        :when problem]
    (finding :ADM-007 entity [:has-many i] problem "fix :entity, :table or :foreign-key")))

(defn- unresolved-tabs [{:keys [entities resolves?]}]
  (for [[entity {tabs :detail-tabs}] entities
        :when (and (symbol? tabs) (not (contains? resolves? tabs)))]
    (finding :ADM-008 entity [:detail-tabs]
             (str tabs " does not resolve")
             "fix the symbol, or put its namespace on the classpath")))

(def rules
  "Every rule, in id order. :fail rules fail `bb check:admin`."
  [{:id :ADM-001 :severity :fail :doc "A secret-looking column is not hidden" :check secrets-shown}
   {:id :ADM-002 :severity :fail :doc "An admin/*.edn nothing includes" :check dead-files}
   {:id :ADM-004 :severity :fail :doc "An entity defined in two files" :check defined-twice}
   {:id :ADM-005 :severity :fail :doc "A field that is no column" :check dangling-fields}
   {:id :ADM-006 :severity :fail :doc "An entity whose table does not exist" :check unknown-tables}
   {:id :ADM-007 :severity :fail :doc ":has-many to no entity or no column" :check has-many-gaps}
   {:id :ADM-008 :severity :fail :doc ":detail-tabs that does not resolve" :check unresolved-tabs}])

(defn- ignored?
  "Whether the entity skips the rule, with a reason: an ignore without one
   does not count."
  [entities {:keys [rule entity]}]
  (let [why (get (:wagoe/lint-ignore (meta (get entities entity))) rule)]
    (and (string? why) (not (str/blank? why)))))

(defn lint
  "Findings of every rule over `facts`, each with its :severity, minus those
   the entity ignores."
  [facts]
  (for [{:keys [id severity check]} rules
        f (check facts)
        :when (not (ignored? (:entities facts) f))]
    (assoc f :rule id :severity severity)))
