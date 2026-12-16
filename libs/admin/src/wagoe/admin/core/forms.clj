(ns wagoe.admin.core.forms
  "What an entity form shows, which of a form's errors it cannot show next
   to a field, and the child rows a parent is created with (BOU-570)."
  (:require [wagoe.admin.core.schema-introspection :as introspection]
            [cheshire.core :as json]
            [clojure.string :as str]
            [wagoe.core.utils.text :as text]
            [malli.core :as m]
            [malli.error :as me]
            [malli.transform :as mt]))

(defn- first-message
  "One message from malli's humanized `explanation`, its first letter capital
   and the rest as the schema wrote it."
  [explanation]
  (let [m (if (sequential? explanation) (first (filter string? (flatten explanation))) nil)
        m (or m "is not valid")]
    (str (text/upper-case (subs m 0 1)) (subs m 1))))

(defn- text-field?
  "Whether the schema checks a field: free text, which no widget, parser or
   option list already constrains. Numbers, dates, ids, choices and JSON are
   read by the form's own parser, so a schema written for the domain (a
   :double read back as a decimal, a role enum narrower than the table) would
   refuse what the admin shows (BOU-1171)."
  [field-config]
  (and (contains? #{nil :string :text} (:type field-config))
       (empty? (:options field-config))))

(defn schema-errors
  "One message per text field of `data` that its entry in the malli map
   `schema` refuses, as {field [message]} (BOU-1171). `fields` is the entity's
   field config. A blank or absent value is left to the required check, a
   field the schema does not name is not checked, and a schema malli cannot
   read checks nothing."
  [schema data fields]
  (let [s (try (some-> schema m/schema m/deref-all) (catch Exception _ nil))]
    (if-not (and s (= :map (m/type s)))
      {}
      (into {}
            (keep (fn [[k _props child]]
                    (let [v (get data k)]
                      (when (and (string? v) (not (str/blank? v)) (text-field? (get fields k)))
                        (let [decoded (m/decode child v mt/string-transformer)]
                          (when-not (m/validate child decoded)
                            [k [(first-message (me/humanize (m/explain child decoded)))]]))))))
            (m/children s)))))

(defn shown-fields
  "The fields the entity form renders as a visible input, its many-to-many
   keys included."
  [entity-config]
  (-> #{}
      (into (remove #(= :hidden (get-in entity-config [:fields % :widget])))
            (:editable-fields entity-config))
      (into (map :key) (:many-to-many entity-config))))

(defn off-form-errors
  "The entries of `errors` ({field [message]}) on fields the form does not
   show, so no input can carry them."
  [entity-config errors]
  (let [shown (shown-fields entity-config)]
    (into {} (remove (fn [[field _]] (contains? shown field))) errors)))

(def remove-file-param
  "Names each file field whose stored file the form removes."
  "__remove")

(defn no-file?
  "A file input left empty: the browser still sends the part, with no name."
  [v]
  (if (map? v) (str/blank? (:filename v)) (and (string? v) (str/blank? v))))

;; =============================================================================
;; Creating a parent with its children
;; =============================================================================

(defn- kebab-keyword [k]
  (keyword (str/replace (name k) "_" "-")))

(defn nested-relationships
  "The has-many entries of `entity-config` whose children are created in the
   parent's create form: editable, with a :min, and a child the admin can
   create from a form. Each gets the child's config as :entity-config, its
   foreign key as :fk, and as :fields the child's editable fields without it.
   `entity-configs` maps entity name to config."
  [entity-config entity-configs]
  (vec (for [rel   (:has-many entity-config)
             :let  [child (get entity-configs (:entity rel))
                    fk    (some-> (:foreign-key rel) kebab-keyword)]
             :when (and (:editable rel) (pos-int? (:min rel)) child fk
                        (not (:create-redirect-url child))
                        (not (:split-table-update child))
                        (not (false? (get-in child [:permissions :create]))))]
         (assoc rel
                :entity-config child
                :fk fk
                :fields (vec (remove #{fk} (:editable-fields child)))))))

;; =============================================================================
;; Linking an existing child (BOU-1189)
;; =============================================================================

(defn linkable?
  "Whether children of has-many `rel` are linked and unlinked by hand: it is
   editable, the child has its own config, written here (no :writer or split
   table), and its foreign key may be empty, so an unlinked child still is."
  [rel child-cfg]
  (let [fk (some-> (:foreign-key rel) kebab-keyword)]
    (boolean (and (:editable rel) child-cfg fk
                  (not (:writer child-cfg))
                  (not (:split-table-update child-cfg))
                  (contains? (:fields child-cfg) fk)
                  (not (get-in child-cfg [:fields fk :required]))))))

;; Nine digits at most, so every index reads as a long.
(def ^:private child-param-pattern #"__child\.([^.]+)\.(\d{1,9})\.(.+)")

(defn child-param
  "The form parameter of `field` in child row `index` of `entity`."
  [entity index field]
  (str "__child." (name entity) "." index "." (name field)))

(defn split-child-params
  "`params` as [parent-params rows]: the parent's own fields, and
   {child-entity [[index {field value}] ...]} in index order, with field
   names as strings, as a form submits them. A `__child.` parameter whose
   index is not a small number is dropped."
  [params]
  (let [[parent rows] (reduce-kv
                       (fn [[parent rows] k v]
                         (if-let [[_ entity index field] (re-matches child-param-pattern (name k))]
                           [parent (update-in rows [(keyword entity) index] assoc field v)]
                           [(cond-> parent
                              (not (str/starts-with? (name k) "__child.")) (assoc k v))
                            rows]))
                       [{} {}]
                       params)]
    [parent
     ;; Numerically, not as strings: row 10 comes after row 2.
     (update-vals rows #(vec (sort-by (comp parse-long key) %)))]))

(defn- blank-row?
  "Nothing typed: a checkbox always submits a value, so it does not count. A
   file input left empty sends a part with no file name."
  [rel values]
  (every? (fn [[field v]]
            (let [v (if (vector? v) (last v) v)]
              (or (= :boolean (get-in rel [:entity-config :fields (keyword field) :type]))
                  (no-file? v) (str/blank? (str v)))))
          values))

(defn filled-rows
  "The rows of `rel` in `rows` with something typed in them."
  [rel rows]
  (vec (remove (fn [[_ values]] (blank-row? rel values)) (get rows (:entity rel)))))

(defn too-few
  "{child-entity {:min :count :label}} for each of `rels` given fewer filled
   rows than its :min."
  [rels rows]
  (into {}
        (for [rel   rels
              :let  [n (count (filled-rows rel rows))]
              :when (< n (:min rel))]
          [(:entity rel) {:min (:min rel) :count n :label (:label rel)}])))

(def max-child-rows
  "The most rows of one has-many a create takes."
  500)

(defn too-many
  "{child-entity {:max :count :label}} for each of `rels` given more rows
   than `max-child-rows`, blank ones included: each is parsed."
  [rels rows]
  (into {}
        (for [rel   rels
              :let  [n (count (get rows (:entity rel)))]
              :when (> n max-child-rows)]
          [(:entity rel) {:max max-child-rows :count n :label (:label rel)}])))

(defn duplicate-row?
  "Whether `values` hold two rows sent under one index: a field sent twice.
   A checkbox sends its hidden \"false\" and, when checked, \"true\"."
  [rel values]
  (boolean
   (some (fn [[field v]]
           (and (vector? v)
                (not (and (= :boolean (get-in rel [:entity-config :fields (keyword field) :type]))
                          (= 2 (count v))
                          (= #{"false" "true"} (set v))))))
         values)))

;; =============================================================================
;; Many-to-many links (BOU-778)
;; =============================================================================

(def links-param
  "Names each many-to-many key on the form, so one with nothing chosen,
   which submits nothing of its own, still empties its links."
  "__links")

(defn- param [params k]
  (if (contains? params k) (get params k) (get params (keyword k))))

(defn- as-values [v]
  (cond (nil? v) [] (sequential? v) (vec v) :else [v]))

(defn split-link-params
  "`params` as [params links]: the params without the many-to-many keys of
   `entity-config`, and {key [id ...]} for each key submitted or named in
   `links-param`, empty when nothing is chosen. The service cleans the ids."
  [entity-config params]
  (let [named (set (map str (as-values (param params links-param))))
        keys  (map (comp name :key) (:many-to-many entity-config))
        sent  (filter #(or (named %) (some? (param params %))) keys)]
    [(apply dissoc params links-param (keyword links-param) (mapcat (juxt identity keyword) keys))
     (into {} (map (fn [k] [(keyword k) (as-values (param params k))])) sent)]))

;; =============================================================================
;; Removing a stored file (BOU-811)
;; =============================================================================

(defn split-remove-params
  "`params` as [params removed]: without `remove-file-param`, and the file
   fields it names."
  [entity-config params]
  [(dissoc params remove-file-param (keyword remove-file-param))
   (filterv #(introspection/upload-field? (get-in entity-config [:fields %]))
            (map keyword (as-values (param params remove-file-param))))])

(defn clear-removed
  "`data` with each `removed` file cleared, unless the form chose a new one."
  [data removed]
  (reduce (fn [acc field] (cond-> acc (not (contains? acc field)) (assoc field nil))) data removed))

;; =============================================================================
;; JSON objects and records (BOU-1169)
;; =============================================================================

(defn json-keys
  "The keys an :object or :records field declares, or nil."
  [field-config]
  (or (:object field-config) (:records field-config)))

(defn sub-param
  "The form parameter of key `sub` of the JSON field `field`; with `index`,
   of that record."
  ([field sub] (str (name field) "." (name sub)))
  ([field index sub] (str (name field) "." index "." (name sub))))

(defn- sent-inputs
  "[[param path value] ...] for the inputs of `field` in `params`: path is
   [key] for an object, [index key] for records."
  [field cfg params]
  (let [prefix (str (name field) ".")
        known  (set (map (comp name :name) (json-keys cfg)))]
    (for [[k v] params
          :let  [n (name k)]
          :when (str/starts-with? n prefix)
          :let  [rest-name (subs n (count prefix))
                 path      (if (:object cfg)
                             [rest-name]
                             (next (re-matches #"(\d{1,18})\.(.+)" rest-name)))]
          :when (known (last path))]
      [k path v])))

(defn gather-json-params
  "`params` with the inputs of each :object and :records field of
   `entity-config` gathered under the field's name: {key value} for an
   object, [{key value}] for records in row order. A records field's own
   name sent empty marks it on the form, so removing every row empties it."
  [entity-config params]
  (reduce-kv
   (fn [acc field cfg]
     (let [k    (name field)
           sent (sent-inputs field cfg acc)]
       (cond
         (seq sent)
         (assoc (apply dissoc acc (map first sent)) k
                (if (:object cfg)
                  (into {} (map (fn [[_ [sub] v]] [sub v])) sent)
                  ;; Numerically, not as strings: row 10 comes after row 2.
                  (->> (reduce (fn [rows [_ path v]] (assoc-in rows path v)) {} sent)
                       (sort-by (comp parse-long key))
                       (mapv val))))

         (and (:records cfg) (= "" (get acc k))) (assoc acc k [])
         :else acc)))
   params
   (into {} (filter (comp json-keys val)) (:fields entity-config))))

(defn- parse-decimal [s]
  (try (bigdec s) (catch NumberFormatException _ nil)))

(defn- sub-value
  "`v` typed as key `sub` says, or ::invalid. A checkbox sends its hidden
   \"false\" before \"true\"."
  [sub v]
  (let [v (if (sequential? v) (last v) v)
        s (some-> v str str/trim)]
    (case (:type sub :string)
      :boolean (if (boolean? v) v (= "true" s))
      :string  (when-not (str/blank? s) (str v))
      :int     (cond (str/blank? s) nil (integer? v) v :else (or (parse-long s) ::invalid))
      :decimal (cond (str/blank? s) nil (number? v) (bigdec v) :else (or (parse-decimal s) ::invalid)))))

(defn- typed-object
  "[object error] for the object `m` sent: its declared keys, typed; nil
   when nothing was filled in and no box ticked."
  [ks m]
  (let [m     (update-keys m name)
        typed (into {} (map (fn [sub] [(name (:name sub)) (sub-value sub (get m (name (:name sub))))])) ks)
        value #(get typed (name (:name %)))
        bad   (some #(when (= ::invalid (value %)) %) ks)]
    (cond
      bad
      [nil [:t (if (= :int (:type bad)) :admin/json-key-not-int :admin/json-key-not-decimal)
            {:key (name (:name bad))}]]

      (some #(if (= :boolean (:type %)) (true? (value %)) (some? (value %))) ks) [typed]
      :else [nil])))

(defn json-value
  "[value error] for what a :json field was sent: JSON text, or data
   gathered by `gather-json-params` or sent as JSON. An :object or :records
   field keeps its declared keys, typed; a blank record is left out. Text
   is checked and kept as text, which the service writes as is."
  [field-config v]
  (let [{:keys [object records]} field-config]
    (cond
      (and (string? v) (str/blank? v))
      [nil]

      (and object (map? v))
      (typed-object object v)

      (and records (sequential? v) (every? map? v))
      (let [rows (map #(typed-object records %) v)]
        (if-let [error (some second rows)]
          [nil error]
          [(into [] (keep first) rows)]))

      (or object records)
      [nil [:t :admin/json-shape-invalid]]

      ;; An array column takes a list of plain values (BOU-1196)
      (:native-array field-config)
      (let [items (if (string? v) (try (json/parse-string v) (catch Exception _ ::invalid)) v)]
        (cond (= ::invalid items) [nil [:t :admin/json-invalid]]
              (and (sequential? items) (not-any? #(or (nil? %) (coll? %)) items)) [v]
              :else [nil [:t :admin/json-shape-invalid]]))

      (string? v)
      (if (try (json/parse-string v) true (catch Exception _ false))
        [v]
        [nil [:t :admin/json-invalid]])

      :else [v])))
