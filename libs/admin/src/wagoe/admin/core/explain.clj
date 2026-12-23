(ns wagoe.admin.core.explain
  "`bb admin:explain` (BOU-903): an entity's effective config, and where each
   field's type, label and options come from: the config, the module's Malli
   schema, or the table.")

(def entity-keys
  "The entity-level keys shown, in order."
  [:label :label-singular :owner :table-name :primary-key :list-fields :search-fields
   :detail-fields :editable-fields :readonly-fields :hide-fields :write-only-fields :field-order
   :default-sort :default-sort-dir :soft-delete])

(def field-keys
  "The field keys whose origin is shown, in order."
  [:type :label :widget :options :required])

(def ^:private precedence
  "Who wins when more than one says: the config over the schema over the table."
  [:config :schema :database])

(defn field-rows
  "A row per field key the effective config sets: {:field :key :value :from
   :over}. :from is the first of the config, the schema and the table that
   sets the key, or :derived when none does or the admin changed its value
   (a widget that follows a configured :type). :over holds what a source
   below it, or every source for :derived, says when that differs.
   `sources` is {:config :schema :database :effective}, each {field {key value}}."
  [{:keys [effective] :as sources}]
  (for [[field config] (sort-by key effective)
        k field-keys
        :when (contains? config k)
        :let [value  (get config k)
              says   (fn [s] (get-in sources [s field k] ::none))
              winner (some #(when (not= ::none (says %)) %) precedence)
              from   (if (and winner (= value (says winner))) winner :derived)
              lower  (if (= :derived from) precedence (rest (drop-while #(not= from %) precedence)))]]
    {:field field :key k :value value :from from
     :over  (into {} (for [s lower
                           :let [v (says s)]
                           :when (and (not= ::none v) (not= v value))]
                       [s v]))}))

(defn schema-forms
  "{field form} of a Malli :map form, each field's own schema as written."
  [malli-form]
  (when (and (vector? malli-form) (= :map (first malli-form)))
    (into {} (for [entry (rest malli-form)
                   :when (vector? entry)]
               [(first entry) (last entry)]))))

(defn entity-rows
  "A row per entity key the effective config sets: {:key :value :from :over}.
   :from is :config when the config sets that value, else :derived; :over
   holds what the config says when the admin changed it (a detected secret
   added to :hide-fields)."
  [effective manual]
  (for [k entity-keys
        :when (contains? effective k)
        :let [value (get effective k)
              set?  (contains? manual k)
              same? (and set? (= value (get manual k)))]]
    {:key k :value value :from (if same? :config :derived)
     :over (if (and set? (not same?)) {:config (get manual k)} {})}))

(defn- origin [from over]
  (str "  (" (name from)
       (apply str (for [[s v] over] (str "; " (name s) " says " (pr-str v))))
       ")"))

(defn text
  "The explanation as lines of text. `forms` is {field schema-form}, nil when
   no schema is named for the entity."
  [entity-name entity-rows field-rows forms]
  (concat
   [(str entity-name)
    (str "  Columns from the migrations on an in-memory H2; "
         (if forms
           "schema from .wagoe/check-admin.edn :schemas."
           "no schema: none named in .wagoe/check-admin.edn :schemas."))]
   (for [{:keys [key value from over]} entity-rows]
     (str "  " key " " (pr-str value) (origin from over)))
   ["" "Fields: each key, its value, and where it comes from"]
   (mapcat (fn [rows]
             (cons (str "  " (:field (first rows)) (when-let [f (get forms (:field (first rows)))] (str "  schema: " (pr-str f))))
                   (for [{:keys [key value from over]} rows]
                     (str "    " key " " (pr-str value) (origin from over)))))
           (partition-by :field field-rows))))
