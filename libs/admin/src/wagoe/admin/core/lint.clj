(ns wagoe.admin.core.lint
  "What `bb check:admin` finds in the admin's entity configs: their meaning,
   where `wagoe.admin.schema` checks only their shape (BOU-905).

   Each rule is data: an id, a severity and a fn from the facts to findings,
   so `wagoe upgrade` can reuse them. The facts are plain data the shell
   gathers:

     :entities  {entity-key config}, as the app loads them, over their :owner's
     :files     {file-name #{entity-key}}, each admin/*.edn by what it defines
     :included  #{file-name}, the files config.edn includes
     :allowlist #{entity-key}, or nil without an allowlist; an entity it
              names needs no file
     :columns   {table-key #{column-key}}, kebab-case, of a migrated database
     :resolves? #{symbol}, the :detail-tabs and :owner symbols that resolve
     :column-info {table-key {column-key {:type \"VARCHAR\" :required? bool}}},
              :required? when an INSERT must name it (not null, no default)
     :schemas   {entity-key malli-form}, the schemas the app names
     :translations {locale #{key}}, or nil without i18n

   A finding is {:rule :entity :path :message :fix}. An entity whose file
   puts ^{:wagoe/lint-ignore {:ADM-005 \"reason\"}} on its config skips
   that rule."
  (:require [clojure.string :as str]
            [wagoe.admin.core.schema-introspection :as introspection]
            [wagoe.admin.core.ui.filters :as filters]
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
         :let  [hidden (into (set (:hide-fields config)) (:write-only-fields config))]
         column (sort (entity-columns facts entity config))
         :when (and (not (hidden column)) (secret-column? secret-patterns column))]
     (finding :ADM-001 entity [:hide-fields]
              (str "column " column " looks secret and is not hidden")
              (str "add " column " to :hide-fields, or to :write-only-fields if the form sets it")))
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

(defn- unresolved-symbols [{:keys [entities resolves?]}]
  (for [[entity config] entities
        k     [:detail-tabs :owner]
        :let  [sym (get config k)]
        :when (and (symbol? sym) (not (contains? resolves? sym)))]
    (finding :ADM-008 entity [k]
             (str sym " does not resolve")
             "fix the symbol, or put its namespace on the classpath")))

(defn- column-info
  "The database's view of `field`: primary table first, then the split one."
  [{:keys [column-info]} entity config field]
  (or (get-in column-info [(table-of entity config) field])
      (some-> (get-in config [:split-table-update :secondary-table]) kebab
              (#(get-in column-info [% field])))))

(defn- written-twice?
  "Whether dropping `k` from a field's config changes nothing: the admin
   derives the same from schema form `s` and the column. Own labels on the
   options say more than the schema, so they are no repeat."
  [k field column-type s]
  (case k
    :type    (let [t (introspection/schema-type s)]
               ;; The columns are H2's, where an integer is no boolean
               (and t (= (:type field) t (introspection/refined-type column-type t false))))
    :options (let [derived (get-in (introspection/extract-enum-fields-from-malli-schema [:map [:f s]]) [:f :options])
                   options (:options field)]
               (and derived
                    (= (count derived) (count options))
                    (every? true? (map (fn [o [v :as d]] (= o (if (vector? o) d v))) options derived))))))

(defn- schema-repeats
  "A :type or :options the admin takes from the entity's Malli schema."
  [{:keys [entities schemas] :as facts}]
  (for [[entity config] entities
        :let  [entries (introspection/schema-entries (get schemas entity))]
        :when entries
        [f field] (sort-by key (:fields config))
        :let  [s      (get entries f)
               column (some-> (:type (column-info facts entity config f)) (introspection/infer-field-type f))]
        ;; A secret-looking field keeps its column's type, so there a :type says more
        :when (and s (not (introspection/should-be-hidden? f)))
        k     [:type :options]
        :when (and (contains? field k) (written-twice? k field column s))]
    (finding :ADM-009 entity [:fields f k]
             (str f " " k " repeats the schema's " (pr-str s))
             (str "drop " k ": the admin reads the schema"))))

(defn- creatable? [config]
  (not (or (:create-redirect-url config) (false? (get-in config [:permissions :create])))))

(defn- field-order-clash
  "What :field-order says about the grouped fields that :field-groups says too."
  [config]
  (let [grouped (vec (mapcat :fields (:field-groups config)))
        ordered (filterv (set grouped) (:field-order config))]
    (cond
      ;; :detail-fields orders the drawer itself, and :field-order then applies
      (or (empty? grouped) (empty? ordered) (contains? config :detail-fields)) nil
      (= ordered grouped)
      ["orders the grouped fields as :field-groups does"
       "drop them from :field-order: the form and the drawer follow :field-groups"]
      (not= ordered (filterv (set ordered) grouped))
      ["orders the grouped fields unlike :field-groups, which the form and the drawer follow"
       "drop them from :field-order, and order them in :field-groups"])))

(defn- contradictions
  "Config that says two things: grouped yet hidden, readonly yet needed on
   create, searched yet no text, or a :field-order beside :field-groups."
  [{:keys [entities] :as facts}]
  (concat
   (for [[entity config] entities
         :let  [hidden (set (:hide-fields config))]
         [i group] (map-indexed vector (:field-groups config))
         f     (:fields group)
         :when (hidden f)]
     (finding :ADM-010 entity [:field-groups i :fields]
              (str f " is grouped and hidden")
              (str "remove " f " from the group or from :hide-fields")))
   (for [[entity config] entities
         :when (creatable? config)
         f     (sort (:readonly-fields config))
         ;; The admin fills :id and the timestamps itself
         :when (and (not (introspection/create-filled-fields f))
                    (:required? (column-info facts entity config f)))]
     (finding :ADM-010 entity [:readonly-fields]
              (str f " is readonly, yet a create must set it: the column is not null without a default")
              (str "give the column a default, or take " f " out of :readonly-fields")))
   (for [[entity config] entities
         f     (:search-fields config)
         :let  [t (:type (column-info facts entity config f))]
         :when (and t (not (re-find #"(?i)char|text|clob|string" t)))]
     (finding :ADM-010 entity [:search-fields]
              (str f " is searched as text, but its column is " t)
              (str "remove " f " from :search-fields, or filter on it")))
   (for [[entity config] entities
         :let  [[message fix] (field-order-clash config)]
         :when message]
     (finding :ADM-010 entity [:field-order] message fix))))

(defn- marker? [v] (and (vector? v) (= :t (first v)) (keyword? (second v))))

(defn- leaves
  "[path value] for every value in `x`, descending maps and vectors; a
   [:t key] marker is one value."
  ([x] (leaves [] x))
  ([path x]
   (cond
     (marker? x)     [[path x]]
     (map? x)        (mapcat (fn [[k v]] (leaves (conj path k) v)) x)
     (sequential? x) (mapcat (fn [i v] (leaves (conj path i) v)) (range) x)
     :else           [[path x]])))

(defn- untranslated
  "A [:t key] no catalogue has in some locale, and a string :label beside
   translated ones."
  [{:keys [entities translations]}]
  (concat
   (when (seq translations)
     (for [[entity config] entities
           [path [_ k]] (filter (comp marker? second) (leaves config))
           locale (sort (keys translations))
           :when (not (contains? (get translations locale) k))]
       (finding :ADM-011 entity path
                (str k " has no " (name locale) " translation")
                (str "add " k " to the " (name locale) " catalogue"))))
   (for [[entity config] entities
         :let  [ls (leaves config)]
         :when (some (comp marker? second) ls)
         [path v] ls
         :when (and (= :label (peek path)) (string? v))]
     (finding :ADM-011 entity path
              (str "label " (pr-str v) " is not translated, where the others are")
              (if (and (= [:label] path) (not (:label-singular config)))
                "use a [:t key] marker, and set :label-singular"
                "use a [:t key] marker")))))

(defn- legacy
  "Storage overrides the app writes on an entity a module writes: that module
   can own them. Beside an :owner they extend the module's on purpose."
  [{:keys [entities]}]
  (for [[entity config] entities
        :when (and (:writer config) (not (:owner config)))
        k     [:query-overrides :split-table-update]
        :when (some? (get config k))]
    (finding :ADM-012 entity [k]
             (str k " beside :writer " (:writer config) ": the module owns this entity's storage")
             (if (= :user (:writer config))
               (str "set :owner wagoe.user.shell.admin-entity/users and drop " k)
               "move it to a var in the module, and name that as :owner"))))

(defn- loaded-fields
  "The fields the admin loads for an entity: the table's columns, the split
   table's :secondary-fields, and the config's own :fields (BOU-1199)."
  [{:keys [columns]} entity config]
  (let [{:keys [secondary-table secondary-fields]} (:split-table-update config)
        secondary (filter (set secondary-fields) (some->> secondary-table kebab (get columns)))]
    (some-> (get columns (table-of entity config))
            (into secondary)
            (zipmap (repeat {}))
            (merge (:fields config)))))

(defn- unfilterable-badges
  "`:nav-badge :where` keys the list cannot filter on, so the admin shows no
   badge: the badge's own test over the fields as loaded. A key named like a
   relation is left alone: the admin derives many-to-many from the join
   tables, which the lint cannot tell from a has-many."
  [{:keys [entities] :as facts}]
  (for [[entity config] entities
        :let  [where (get-in config [:nav-badge :where])]
        :when (seq where)
        :let  [fields (loaded-fields facts entity config)]
        :when fields
        field (sort (keys where))
        :when (not (if (contains? fields field)
                     (filters/queryable-field? (assoc config :fields fields) :filterable field)
                     (relation-column? facts field)))]
    (finding :ADM-013 entity [:nav-badge :where field]
             (str field " is no field the list can filter on, so the nav badge never shows")
             (str "fix " field ", or make it a shown, filterable column"))))

(def rules
  "Every rule, in id order. :fail rules fail `bb check:admin`; :warn rules
   only print."
  [{:id :ADM-001 :severity :fail :doc "A secret-looking column is not hidden" :check secrets-shown}
   {:id :ADM-002 :severity :fail :doc "An admin/*.edn nothing includes" :check dead-files}
   {:id :ADM-004 :severity :fail :doc "An entity defined in two files" :check defined-twice}
   {:id :ADM-005 :severity :fail :doc "A field that is no column" :check dangling-fields}
   {:id :ADM-006 :severity :fail :doc "An entity whose table does not exist" :check unknown-tables}
   {:id :ADM-007 :severity :fail :doc ":has-many to no entity or no column" :check has-many-gaps}
   {:id :ADM-008 :severity :fail :doc ":detail-tabs or :owner that does not resolve" :check unresolved-symbols}
   {:id :ADM-009 :severity :fail :doc ":type or :options the schema says" :check schema-repeats}
   {:id :ADM-010 :severity :fail :doc "Config that contradicts itself" :check contradictions}
   {:id :ADM-011 :severity :fail :doc "A label without a translation" :check untranslated}
   {:id :ADM-012 :severity :fail :doc "Storage overrides beside a :writer, without its :owner" :check legacy}
   {:id :ADM-013 :severity :fail :doc "A :nav-badge :where the list cannot filter on" :check unfilterable-badges}])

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
