(ns wagoe.admin.core.schema-introspection
  "Pure functions for database schema introspection and entity configuration.

   This namespace contains pure business logic for transforming raw database
   metadata into UI-friendly entity configurations. All functions are pure
   (no side effects) and testable without database connections.

   Key responsibilities:
   - Parse database column metadata into field configurations
   - Infer appropriate UI widgets from database types
   - Detect relationships and foreign keys
   - Merge auto-detected configuration with manual overrides
   - Generate sensible defaults for labels and field ordering"
  (:require
   [wagoe.core.utils.secret-keys :as secret-keys]
   [wagoe.core.utils.text :as text]
   [clojure.set :as set]
   [clojure.string :as str]
   [wagoe.admin.core.display :as display]
   [wagoe.admin.schema :as admin-schema]
   [wagoe.core.utils.case-conversion :as case-conversion]))

;; =============================================================================
;; Type Mapping - SQL Types to Logical Field Types
;; =============================================================================

(def sql-type->field-type
  "Mapping from SQL/database types to logical field types.

   Keys are lowercase type names: a full type where the width means something
   (`char(36)`, `tinyint(1)`), else the base type `normalize-sql-type` gives.
   Values are field type keywords used in entity configuration."
  {"uuid" :uuid
   "char(36)" :uuid           ; UUID as string in some databases
   "tinyint(1)" :boolean      ; MySQL's boolean
   "varchar" :string
   "character varying" :string
   "text" :text
   "longtext" :text
   "mediumtext" :text
   "integer" :int
   "int" :int
   "bigint" :int
   "smallint" :int
   "tinyint" :int
   "serial" :int
   "bigserial" :int
   "decimal" :decimal
   "numeric" :decimal
   "real" :decimal
   "double" :decimal
   "double precision" :decimal
   "float" :decimal
   "money" :decimal
   "boolean" :boolean
   "bool" :boolean
   "bit" :boolean
   "timestamp" :instant
   "timestamp without time zone" :instant
   "timestamp with time zone" :instant
   "timestamptz" :instant
   "datetime" :instant
   "date" :date
   "time" :time
   "json" :json
   "jsonb" :json
   "clob" :text
   "blob" :binary
   "tinyblob" :binary
   "mediumblob" :binary
   "longblob" :binary
   "bytea" :binary
   "binary" :binary
   "varbinary" :binary
   ;; H2 reports these for BYTEA/VARBINARY and BLOB
   "binary varying" :binary
   "binary large object" :binary})

(defn normalize-sql-type
  "Normalize SQL type string to lowercase without size/precision, or MySQL's
   unsigned/zerofill.

   Args:
     sql-type: String SQL type (e.g., 'VARCHAR(255)', 'DECIMAL(10,2)')

   Returns:
     Normalized lowercase type string without size

   Examples:
     (normalize-sql-type \"VARCHAR(255)\")      ;=> \"varchar\"
     (normalize-sql-type \"DECIMAL(10,2)\")    ;=> \"decimal\"
     (normalize-sql-type \"INTEGER\")          ;=> \"integer\"
     (normalize-sql-type \"TIMESTAMP\")        ;=> \"timestamp\""
  [sql-type]
  (when sql-type
    (-> sql-type
        text/lower-case
        (str/replace #"\(.*\)" "")  ; Remove size/precision
        (str/replace #"\s+(unsigned|zerofill)" "")  ; MySQL's column_type
        str/trim)))

(defn- native-array?
  "Whether `sql-type` is an array column, such as PostgreSQL's text[], which
   PostgreSQL and H2 both report as ARRAY (BOU-1196)."
  [sql-type]
  (boolean (some-> (normalize-sql-type sql-type) (str/ends-with? "array"))))

(defn infer-field-type
  "Infer logical field type from SQL/database type.

   Args:
     sql-type: String SQL type from database metadata
     field-name: (Optional) Keyword field name for heuristics

   Returns:
     Keyword field type (:uuid, :string, :int, etc.)
     Defaults to :string if type is not recognized

   Examples:
     (infer-field-type \"VARCHAR(255)\")      ;=> :string
     (infer-field-type \"INTEGER\")          ;=> :int
     (infer-field-type \"BOOLEAN\")          ;=> :boolean
     (infer-field-type \"TIMESTAMP\")        ;=> :instant
     (infer-field-type \"TEXT\" :created-at) ;=> :instant (heuristic)
     (infer-field-type \"TEXT\" :email)      ;=> :string (heuristic)
     (infer-field-type \"UNKNOWN_TYPE\")     ;=> :string"
  ([sql-type] (infer-field-type sql-type nil))
  ([sql-type field-name]
   ;; The full type first: char(36) and tinyint(1) mean something their base
   ;; type does not (BOU-649).
   (let [base-type (or (some->> sql-type text/lower-case str/trim (get sql-type->field-type))
                       (when (native-array? sql-type) :json)
                       (get sql-type->field-type (normalize-sql-type sql-type) :string))]
     ;; Apply heuristics if field is text type
     (if (and (= base-type :text) field-name)
       (let [name-str (name field-name)]
         (cond
           ;; Timestamp fields stored as text (ISO 8601 strings)
           (or (str/ends-with? name-str "-at")
               (str/ends-with? name-str "-until")
               (str/includes? name-str "login")
               (str/includes? name-str "timestamp"))
           :instant

           ;; Email fields
           (or (str/includes? name-str "email")
               (str/includes? name-str "mail"))
           :string

           ;; Role/status/enum-like fields
           (or (str/includes? name-str "role")
               (str/includes? name-str "status")
               (str/includes? name-str "type")
               (str/includes? name-str "format"))
           :string

           ;; Default: keep as text for very long content
           :else :text))
       base-type))))

;; =============================================================================
;; Widget Inference - Field Types to UI Widgets
;; =============================================================================

(defn infer-widget-for-field
  "Infer appropriate UI widget for a field based on its characteristics.

   Args:
     field-name: Keyword field name (used for heuristics)
     field-type: Keyword field type (:uuid, :string, :int, etc.)
     sql-type: Original SQL type string (for additional context)

   Returns:
     Keyword widget type (:text-input, :email-input, :checkbox, etc.)

   Examples:
     (infer-widget-for-field :email :string \"VARCHAR\")     ;=> :email-input
     (infer-widget-for-field :password :string \"VARCHAR\")  ;=> :password-input
     (infer-widget-for-field :active :boolean \"BOOLEAN\")   ;=> :checkbox
      (infer-widget-for-field :created-at :instant \"TIMESTAMP\") ;=> :datetime-input"
  [field-name field-type _sql-type]
  (if-not field-name
    :text-input
    (let [field-name-str (name field-name)
          field-name-lower (text/lower-case field-name-str)
          ;; A name hints at a widget only for text: SQLite stores a boolean as
          ;; INTEGER, and notifications_email became an email input holding "0"
          ;; that the browser would not submit
          hint?          (contains? #{:string :text} field-type)]
      (cond
        ;; Before the name heuristics: a `content` BYTEA is a file, not a textarea
        (= field-type :binary) :file-input

        ; Special field name heuristics
        (and hint? (str/includes? field-name-lower "email")) :email-input
        (and hint? (str/includes? field-name-lower "password")) :password-input
        (and hint? (or (str/includes? field-name-lower "url")
                       (str/includes? field-name-lower "website"))) :url-input
        (and hint? (str/includes? field-name-lower "color")) :color-input
        (and hint? (str/includes? field-name-lower "description")) :textarea
        (and hint? (str/includes? field-name-lower "bio")) :textarea
        (and hint? (str/includes? field-name-lower "notes")) :textarea
        (and hint? (str/includes? field-name-lower "content")) :textarea
        (and hint?
             (str/ends-with? field-name-lower "-date")
             (not (str/includes? field-name-lower "format"))) :date-input

        ; Type-based widget selection
        (= field-type :uuid) :text-input
        (= field-type :string) :text-input
        (= field-type :text) :textarea
        (= field-type :int) :number-input
        (= field-type :decimal) :number-input
        (= field-type :boolean) :checkbox
        (= field-type :instant) :datetime-input
        (= field-type :date) :date-input
        (= field-type :enum) :select
        (= field-type :json) :textarea

        ; Default fallback
        :else :text-input))))

;; =============================================================================
;; Field Classification - Readonly, Hidden, Required
;; =============================================================================

(def common-readonly-fields
  "Set of field names that are typically readonly (in kebab-case)."
  #{:id :created-at :updated-at :created-by :updated-by
    :deleted-at :deleted-by :version :revision})

(def common-hidden-fields
  "Fields hidden in the admin UI even when an app's admin config lists them
   (BOU-562). `should-be-hidden?` also hides what `secret-keys/secret-key?`
   names (BOU-981), whatever the config says too (BOU-1146)."
  #{:password-hash :password-encrypted :secret :token
    :api-key :private-key :salt :hash
    :search-vector :tsv :fts-vector})

(def settable-secrets
  "The `common-hidden-fields` a form may still set as `:write-only-fields`:
   values someone chooses, unlike a hash or a search vector (BOU-1195)."
  #{:secret :token :api-key :private-key})

(defn should-be-readonly?
  "Determine if field should be readonly based on characteristics.

   Args:
     field-name: Keyword field name
     is-primary-key?: Boolean indicating if field is primary key

   Returns:
     Boolean true if field should be readonly

   Examples:
     (should-be-readonly? :id true)          ;=> true
     (should-be-readonly? :created-at false) ;=> true
     (should-be-readonly? :name false)       ;=> false"
  [field-name is-primary-key?]
  (or is-primary-key?
      (contains? common-readonly-fields field-name)))

(defn should-be-hidden?
  "Determine if field should be hidden in admin UI.

   Args:
     field-name: Keyword field name

   Returns:
     Boolean true if field should be hidden

   Examples:
     (should-be-hidden? :password-hash) ;=> true
     (should-be-hidden? :email)         ;=> false"
  [field-name]
  (or (contains? common-hidden-fields field-name) (secret-keys/secret-key? field-name)))

(defn should-be-searchable?
  "Determine if field should be searchable.

   Args:
     field-type: Keyword field type
     field-name: Keyword field name

   Returns:
     Boolean true if field should be searchable

   Examples:
     (should-be-searchable? :string :email) ;=> true
     (should-be-searchable? :text :description) ;=> true
     (should-be-searchable? :binary :avatar) ;=> false"
  [field-type field-name]
  (and (contains? #{:string :text} field-type)
       (not (should-be-hidden? field-name))))

(defn should-be-sortable?
  "Determine if field should be sortable.

   Args:
     field-type: Keyword field type

   Returns:
     Boolean true if field should be sortable

   Examples:
     (should-be-sortable? :string) ;=> true
     (should-be-sortable? :int)    ;=> true
     (should-be-sortable? :json)   ;=> false"
  [field-type]
  (contains? #{:uuid :string :text :int :decimal :boolean :instant :date :enum} field-type))

(defn should-be-in-list-view?
  "Determine if field should be shown in table list view.
   
   Some fields are better shown only in detail/edit views, not in the
   compact table list view.
   
   Args:
     field-name: Keyword field name
     field-type: Keyword field type
     
   Returns:
     Boolean true if field should be in list view
     
   Examples:
     (should-be-in-list-view? :email :string)   ;=> true
     (should-be-in-list-view? :active :boolean) ;=> false
     (should-be-in-list-view? :notes :text)     ;=> false"
  [field-name field-type]
  (let [name-str (name field-name)]
    (not (or
          ;; Boolean flags that are better as badges or in detail view
          (and (= field-type :boolean)
               (or (= field-name :active)
                   (str/starts-with? name-str "is-")
                   (str/starts-with? name-str "has-")
                   (str/starts-with? name-str "send-")))

          ;; Very long text fields
          (and (= field-type :text)
               (or (str/includes? name-str "description")
                   (str/includes? name-str "content")
                   (str/includes? name-str "notes")
                   (str/includes? name-str "body")))

          ;; Technical fields
          (str/includes? name-str "hash")
          (str/includes? name-str "secret")
          (str/includes? name-str "token")
          (str/includes? name-str "backup-codes")))))

;; =============================================================================
;; Label Generation - Field Names to Display Labels
;; =============================================================================

(defn humanize-field-name
  "Convert field name to human-readable label.

   Converts kebab-case or snake_case to Title Case.

   Args:
     field-name: Keyword field name

   Returns:
     String display label

   Examples:
     (humanize-field-name :email)        ;=> \"Email\"
     (humanize-field-name :first-name)   ;=> \"First Name\"
     (humanize-field-name :created_at)   ;=> \"Created At\"
     (humanize-field-name :mfa-enabled)  ;=> \"Mfa Enabled\""
  [field-name]
  (-> (name field-name)
      (str/replace #"[-_]" " ")
      text/capitalize))

(defn humanize-entity-name
  "Convert entity name to human-readable label (pluralized).

   Args:
     entity-name: Keyword entity name

   Returns:
     String display label

   Examples:
     (humanize-entity-name :user)    ;=> \"Users\"
     (humanize-entity-name :item)    ;=> \"Items\"
     (humanize-entity-name :category) ;=> \"Categories\""
  [entity-name]
  (let [base-name (name entity-name)
        humanized (-> base-name
                      (str/replace #"[-_]" " ")
                      text/capitalize)]
    ; Simple pluralization (can be improved with inflection library)
    (cond
      (str/ends-with? humanized "y") (str (subs humanized 0 (dec (count humanized))) "ies")
      (str/ends-with? humanized "s") humanized
      :else (str humanized "s"))))

(defn- singularize
  "English plural -> singular on the last word: Categories -> Category,
   Addresses -> Address, Statuses -> Status, Houses -> House, Invoices ->
   Invoice. Irregular plurals (People) need :label-singular."
  [s]
  (cond
    (re-find #"(?i)[^aeiou]ies$" s)      (str (subs s 0 (- (count s) 3)) "y")
    ;; Statuses, Bonuses; not Houses or Causes, whose -u- follows a vowel.
    (re-find #"(?i)(ss|x|ch|sh|[^aeiou]us)es$" s) (subs s 0 (- (count s) 2))
    (re-find #"(?i)(ss|us|is)$" s)       s
    (re-find #"(?i)s$" s)                (subs s 0 (dec (count s)))
    :else                                s))

(defn singular-label
  "What to call one record of the entity: `:label-singular` when the config
   has it, else `:label` made singular, else the entity name (BOU-589). A
   `:label` that is not a string is returned as it is."
  [entity-config entity-name]
  (let [label (:label entity-config)]
    (or (:label-singular entity-config)
        (cond (string? label) (singularize label)
              (some? label)   label
              :else           (singularize (humanize-entity-name entity-name))))))

(defn plural-label
  "What to call the records of the entity: `:label`, else the entity name humanized."
  [entity-config entity-name]
  (or (:label entity-config) (humanize-entity-name entity-name)))

;; =============================================================================
;; Core Parsing - Database Metadata to Field Configurations
;; =============================================================================

(defn parse-column-metadata
  "Parse single database column into field configuration.

   Args:
     column-meta: Map with column metadata from database:
                  {:name \"email\"
                   :type \"varchar\"
                   :not-null true
                   :default nil
                   :primary-key false}

   Returns:
     Field configuration map:
     {:name :email
      :label \"Email\"
      :type :string
      :widget :email-input
      :required true
      :readonly false
      :hidden false
      :searchable true
      :sortable true
      :filterable true}

   Example:
     (parse-column-metadata {:name \"email\"
                            :type \"VARCHAR(255)\"
                            :not-null true
                            :primary-key false})"
  [column-meta]
  (let [;; Convert database column name (snake_case) to internal field name (kebab-case)
        field-name (-> (:name column-meta)
                       case-conversion/snake-case->kebab-case-string
                       keyword)
        sql-type (:type column-meta)
        field-type (infer-field-type sql-type field-name)  ; Pass field-name for heuristics
        widget (infer-widget-for-field field-name field-type sql-type)
        is-primary-key? (:primary-key column-meta false)
        is-not-null? (:not-null column-meta false)
        generated-always? (boolean (:generated-always column-meta))]
    {:name field-name
     :label (humanize-field-name field-name)
     :type field-type
     :widget widget
     :required (and is-not-null? (not is-primary-key?))
     :readonly (or (should-be-readonly? field-name is-primary-key?) generated-always?)
     ;; Edited as a JSON list, written as an SQL array (BOU-1196)
     :native-array (native-array? sql-type)
     :generated-always generated-always?
     :hidden (or (should-be-hidden? field-name)
                 (str/includes? (text/lower-case (str sql-type)) "tsvector"))
     :searchable (should-be-searchable? field-type field-name)
     :sortable (should-be-sortable? field-type)
     :filterable (should-be-sortable? field-type)
     :primary-key is-primary-key?
     :default-value (:default column-meta)}))

(defn parse-table-metadata
  "Parse database table metadata into entity configuration.

   Takes raw database column metadata and produces a complete entity
   configuration with sensible defaults for all fields.

   Args:
     table-name: Keyword table name
     columns-meta: Vector of column metadata maps from database

   Returns:
     Entity configuration map with:
     - Field configurations for all columns
     - Default field lists (list, detail, editable, etc.)
     - Primary key identification
     - Auto-generated entity label

   Example:
     (parse-table-metadata :users
       [{:name \"id\" :type \"UUID\" :primary-key true}
        {:name \"email\" :type \"VARCHAR(255)\" :not-null true}
        {:name \"created_at\" :type \"TIMESTAMP\" :not-null true}])"
  [table-name columns-meta]
  (let [fields (mapv parse-column-metadata columns-meta)
        fields-by-name (into {} (map (juxt :name identity) fields))
        primary-key (->> fields
                         (filter :primary-key)
                         first
                         :name
                         (or :id))
        visible-fields (->> fields
                            (remove :hidden)
                            (mapv :name))
        readonly-field-names (->> fields
                                  (filter :readonly)
                                  (map :name)
                                  set)
        hidden-field-names (->> fields
                                (filter :hidden)
                                (map :name)
                                set)
        editable-fields (->> visible-fields
                             (remove readonly-field-names)
                             vec)
        ;; Never a hidden column, such as a tsvector: searched, its value
        ;; could be guessed, and it would name the box (BOU-1146)
        search-fields (->> fields
                           (filter :searchable)
                           (remove :hidden)
                           (mapv :name))
        list-fields (->> visible-fields
                         (filter (fn [field-name]
                                   (let [field-config (get fields-by-name field-name)]
                                     (should-be-in-list-view? field-name (:type field-config)))))
                         (take 5)  ; Default to first 5 suitable fields
                         vec)]
    {:label (humanize-entity-name table-name)
     :table-name table-name
     :primary-key primary-key
     :fields fields-by-name
     ;; Every column, in table order: a read that must leave out a binary
     ;; column names the others instead of `*`.
     :table-columns (mapv :name fields)
     :list-fields list-fields
     :detail-fields visible-fields
     :search-fields search-fields
     :editable-fields editable-fields
     :hide-fields hidden-field-names
     :readonly-fields readonly-field-names
     :default-sort primary-key
     :default-sort-dir :asc
     ;; Hard delete unless the config says `:soft-delete true`, as the README
     ;; promises. A deleted_at column alone used to switch it on (BOU-563).
     :soft-delete false}))

;; =============================================================================
;; Configuration Merging - Auto-detected + Manual Overrides
;; =============================================================================

(defn- rederive-widget
  "The widget for a field whose type a manual config changed to `field-type`.

   For :string and :text the name heuristics apply, as they do during
   introspection — email, password, url and colour inputs are refinements of a
   text input, and :password {:type :text} must not become a visible textarea.
   For any other type the type's own default wins. The heuristics are not
   type-aware: they would send :issue-date {:type :instant} back to a date
   picker, which is the disagreement BOU-504 fixed."
  [field-name field-type]
  (if (#{:string :text} field-type)
    (infer-widget-for-field field-name field-type nil)
    (admin-schema/get-default-widget field-type)))

(defn merge-field-config
  "Merge auto-detected field config with manual overrides.

   Args:
     auto-config: Field configuration from schema introspection
     manual-config: Manual overrides map (can be nil)

   Returns:
     Merged field configuration with manual overrides applied

   Example:
     (merge-field-config {:name :email :widget :text-input}
                        {:widget :email-input :required true})"
  [auto-config manual-config]
  (if manual-config
    (let [;; Keys of a JSON object or records make the field JSON, whatever
          ;; the column reports: H2 has no JSON column type (BOU-1169).
          manual-config (cond-> manual-config
                          (or (:object manual-config) (:records manual-config)) (assoc :type :json))
          merged    (merge auto-config manual-config)
          new-type  (:type manual-config)]
      ;; :widget is inferred from the *column* during introspection, so a manual
      ;; :type that CHANGES the type has to re-derive it. Without this the
      ;; declared type and the rendered widget disagree — a field given :type
      ;; :instant kept the :date-input the column heuristics chose, and the form
      ;; rendered a date picker for a timestamp (BOU-504).
      ;;
      ;; Only when the type actually changes: repeating the detected type used
      ;; to replace a name-inferred widget with the bare type default, so
      ;; :email {:type :string} lost its email input and :password {:type
      ;; :string} rendered as visible text.
      (cond-> merged
        (and (contains? manual-config :type)
             (not (contains? manual-config :widget))
             (not= new-type (:type auto-config)))
        (assoc :widget (rederive-widget (:name auto-config) new-type))))
    auto-config))

(defn merge-fields-config
  "Merge all field configurations with manual overrides.

   Args:
     auto-fields: Map of field-name -> auto-detected field config
     manual-fields: Map of field-name -> manual field config (can be nil)

   Returns:
     Merged fields map

   Example:
     (merge-fields-config {:email {...} :name {...}}
                         {:email {:widget :email-input}})"
  [auto-fields manual-fields]
  (if manual-fields
    (let [;; Merge manual overrides into every auto-detected field
          merged-auto (into {}
                            (for [[field-name auto-config] auto-fields]
                              [field-name (merge-field-config auto-config (get manual-fields field-name))]))
          ;; Also include fields that only exist in the manual config (e.g. cross-table
          ;; fields from :query-overrides JOINs that aren't in the primary table).
          manual-only (into {}
                            (for [[field-name manual-config] manual-fields
                                  :when (not (contains? auto-fields field-name))]
                              [field-name manual-config]))]
      (merge merged-auto manual-only))
    auto-fields))

(defn derive-editable-fields
  "The fields of `merged` that can be edited, given the `auto-config` it was
   built from.

   Starts from the auto-detected :editable-fields and removes anything read-only
   by detection OR by the manual config, and anything hidden. Both inputs matter
   because `merge` replaces :readonly-fields rather than unioning it, and
   :detail-fields is a view setting, not an editability one. Deriving from the
   merged config alone made a manual `:readonly-fields #{:email}` un-hide :id
   and every timestamp column, and a narrowed :detail-fields empty the edit
   form. Kept separate from parse-table-metadata because it has to run again
   after a manual config is merged in (BOU-498)."
  [auto-config merged]
  (let [readonly (into (set (:readonly-fields auto-config)) (:readonly-fields merged))
        hidden   (set (:hide-fields merged))]
    (->> (or (:editable-fields auto-config) (keys (:fields merged)))
         (remove readonly)
         (remove hidden)
         vec)))

(defn- drop-keys
  "`xs` without the keys in `ks`, as a vector; nil stays nil."
  [ks xs]
  (some->> xs (remove ks) vec))

(defn- generated-always-readonly
  "`config` with every column the database refuses a value for (computed, or
   an identity GENERATED ALWAYS) read-only, whatever the manual config says:
   the admin writes every editable field, and such a column fails the write."
  [config]
  (let [generated (into #{} (keep (fn [[k f]] (when (:generated-always f) k))) (:fields config))]
    (cond-> config
      (seq generated) (-> (update :readonly-fields #(into (set %) generated))
                          (update :editable-fields (partial drop-keys generated))
                          (update :fields #(reduce (fn [fs k] (assoc-in fs [k :readonly] true)) % generated))))))

(defn- write-only-applied
  "`config` with its write-only fields on the form as a password input, even
   one detected as a secret and hidden, unless `manual-config` names the form's
   fields; off the list, the search and the drawer; never sorted or filtered on.
   A hash or a search vector stays hidden: no one sets those by hand."
  [config manual-config]
  (let [write-only (set (remove (set/difference common-hidden-fields settable-secrets)
                                (:write-only-fields config)))
        without    (partial drop-keys write-only)
        readonly   (set (:readonly-fields config))]
    (if (empty? write-only)
      config
      (-> config
          (update :hide-fields #(set (remove write-only %)))
          ;; Relation cells and pickers read the title column by SQL
          (cond-> (write-only (:title-field config)) (dissoc :title-field))
          ;; Back on the form when the manual form names it: the merge took
          ;; :secret and its kind off it, as always hidden
          (update :editable-fields #(vec (distinct (concat % (remove readonly
                                                                     (if (contains? manual-config :editable-fields)
                                                                       (filter (set (:editable-fields manual-config)) write-only)
                                                                       write-only))))))
          (update :list-fields without)
          (update :search-fields without)
          (update :detail-fields without)
          (update :fields #(reduce (fn [fs k]
                                     (cond-> fs
                                       (contains? fs k) (update k assoc :widget :password-input
                                                                :sortable false :filterable false)))
                                   % write-only))))))

(def ^:private not-secret-types
  "A counter, a flag or a date named like a secret is not one (:max-tokens,
   :has-password): hidden by default, shown when an app's config asks."
  #{:int :decimal :boolean :instant :date :time})

(defn- forced-hidden
  "Keys of `fields` no manual config may show: BOU-562 names, and any hidden
   or secret-named field whose type can hold a secret (BOU-1146)."
  [fields]
  (set (for [[k f] fields
             :when (or (contains? common-hidden-fields k)
                       (and (or (:hidden f) (should-be-hidden? k))
                            (not (not-secret-types (:type f)))))]
         k)))

(defn owned-config
  "What the app's `config` makes of its module's `owner` config: the app's
   keys win, map by map, but a set (:hide-fields, :readonly-fields) only
   grows, so an app cannot show by accident what the module hides."
  [owner config]
  (merge-with (fn [o c]
                (cond
                  (and (map? o) (map? c))                    (owned-config o c)
                  (and (set? o) (or (nil? c) (coll? c)))     (into o c)
                  :else                                      c))
              owner config))

(defn build-entity-config
  "Build complete entity configuration by merging auto-detected with manual.

   This is the main function that combines schema introspection results
   with user-provided configuration overrides.

   Args:
     auto-config: Entity configuration from parse-table-metadata
     manual-config: Manual configuration overrides (can be nil or partial)

   Returns:
     Complete merged entity configuration

   Example:
     (build-entity-config
       {:label \"Users\" :fields {...} :list-fields [...]}
       {:label \"System Users\" :list-fields [:email :name :role]})"
  [auto-config manual-config]
  (if manual-config
    (let [;; Secrets stay hidden whatever the manual config says (BOU-562, BOU-1146)
          fields  (merge-fields-config (:fields auto-config) (:fields manual-config))
          secrets (forced-hidden fields)
          hidden  (into secrets (:hide-fields manual-config (:hide-fields auto-config)))
          ;; A secret the form names stays settable, write-only (BOU-981)
          named   (set/difference (set/intersection secrets (set (:editable-fields manual-config)))
                                  common-hidden-fields (set (:hide-fields manual-config)))
          ;; Listed or searched, a hidden field's value shows or can be guessed
          visible (partial drop-keys hidden)
          merged (-> auto-config
                     (merge (dissoc manual-config :fields))  ; Merge all except :fields
                     (assoc :fields fields :hide-fields hidden)
                     (update :list-fields visible)
                     (update :search-fields visible)
                     (update :detail-fields visible)
                     (cond->
                      (seq named) (update :write-only-fields #(into (set %) named))
                      ;; A named secret keeps its place on the form
                      (:editable-fields manual-config) (update :editable-fields (partial drop-keys (set/difference hidden named)))))]
      ;; :editable-fields is derived from :readonly-fields, so it has to be
      ;; recomputed once the manual config has had its say. The merge above
      ;; left it at what parse-table-metadata computed from the auto-detected
      ;; read-only columns alone, so a field named only in a manual
      ;; :readonly-fields still rendered as a writable input and the form wrote
      ;; a column the config called read-only (BOU-498). An explicit manual
      ;; :editable-fields still wins.
      (write-only-applied
       (generated-always-readonly
        (cond-> merged
          (not (contains? manual-config :editable-fields))
          (assoc :editable-fields (derive-editable-fields auto-config merged))))
       manual-config))
    auto-config))

;; =============================================================================
;; Create-path Config Checks
;; =============================================================================

(def create-filled-fields
  "Fields the admin create path fills itself (see `create-entity` in
   wagoe.admin.shell.service)."
  #{:id :created-at :updated-at})

(defn for-create
  "`entity-config` as a create sees it: a field is not required when the
   database fills it (a column default) or the admin never writes it
   (:hide-fields, BOU-1151). An edit still requires both: the row has them
   (BOU-570)."
  [entity-config]
  (let [hidden (set (:hide-fields entity-config))]
    (update entity-config :fields
            (fn [fields]
              (reduce-kv (fn [acc field cfg]
                           (assoc acc field
                                  (cond-> cfg
                                    (or (contains? hidden field) (some? (:default-value cfg)))
                                    (assoc :required false))))
                         {}
                         fields)))))

(defn keeps-null?
  "Whether an edit shows the stored `value` as an unticked box that sends
   nothing, so a NULL nobody touched stays NULL (BOU-1222). A required
   boolean sends false: it must have a value."
  [field-config value]
  (and (nil? value) (not (:required field-config))))

(defn keep-nulls
  "`entity-config` with `:keep-null?` on each checkbox that may keep a NULL:
   an edit's, not a new record's, where every value is still nil."
  [entity-config]
  (update entity-config :fields update-vals
          #(cond-> % (and (= :checkbox (:widget %)) (not (:required %))) (assoc :keep-null? true))))

(defn for-edit
  "`entity-config` as an edit sees it: a write-only field is not required, as
   left blank it keeps its stored value (BOU-1195), and `keep-nulls` applies."
  [entity-config]
  (-> (reduce #(cond-> %1 (get-in %1 [:fields %2]) (assoc-in [:fields %2 :required] false))
              entity-config
              (:write-only-fields entity-config))
      keep-nulls))

(defn upload-field?
  "Whether `field-config` takes an uploaded file: a :binary field does, and
   nothing else. The form posts multipart for one, and reads its file."
  [field-config]
  (= :binary (:type field-config)))

(defn upload-errors
  "Fields of `entity-config` whose :widget and :type disagree on that: a
   :file-input on a field that is not :binary, or a :binary field with another
   widget. As [{:field :message}]; empty when they agree."
  [entity-name entity-config]
  (vec (for [[field cfg] (sort-by key (:fields entity-config))
             :let [binary? (upload-field? cfg)
                   widget  (:widget cfg :text-input)]
             :when (not= binary? (= :file-input widget))]
         {:field   field
          :message (str "Admin entity '" (name entity-name) "', field " field ": "
                        (if binary?
                          (str "a :binary field takes a file, so its :widget must be :file-input, not " widget
                               ". Leave it off the form with :hide-fields instead.")
                          (str ":widget :file-input needs a :binary field (a BLOB or BYTEA column), and this one is "
                               (or (:type cfg) :string) ". Use another widget, or a binary column.")))})))

(defn without-upload-errors
  "`entity-config` with the fields of `errors` (see `upload-errors`) off its
   form and read-only, so neither is written, and the errors as
   :upload-config-errors for the form to show."
  [entity-config errors]
  (if (empty? errors)
    entity-config
    (let [fields (set (map :field errors))]
      (-> entity-config
          (update :editable-fields #(vec (remove fields %)))
          (update :readonly-fields #(into (set %) fields))
          (assoc :upload-config-errors errors)))))

(defn- off-form-reason
  [field entity-config]
  (cond
    (contains? (set (:hide-fields entity-config)) field)     "it is in :hide-fields"
    (contains? (set (:readonly-fields entity-config)) field) "it is in :readonly-fields"
    :else                                                     "it is not in :editable-fields"))

(defn create-form-column-errors
  "The columns the admin can never create a record without.

   The admin insert writes the create form's fields, minus :readonly-fields
   and :hide-fields (BOU-1151), plus `create-filled-fields`. A NOT NULL column outside that, with no default
   and not filled by the database (identity, computed), fails every create
   (BOU-494). `columns-meta` is the raw column metadata of the entity's table.
   Returns a vector of {:field :column :message}; entities with their own
   create flow, or with create disabled, are skipped. A :split-table-update
   without a :create-redirect-url, which the insert would write half of, is
   one {:kind :split-table :message}."
  [entity-name entity-config columns-meta]
  (cond
    (or (:create-redirect-url entity-config)
        (false? (get-in entity-config [:permissions :create])))
    []

    (:split-table-update entity-config)
    [{:kind    :split-table
      :message (str "Entity '" (name entity-name) "' uses :split-table-update but has no"
                    " :create-redirect-url, and the admin create writes only the first table."
                    " Add :create-redirect-url to its config in :wagoe/admin :entities.")}]

    :else
    (let [written (into create-filled-fields
                        (remove (into (set (:readonly-fields entity-config)) (:hide-fields entity-config)))
                        (:editable-fields entity-config))]
      (vec (for [{column :name :keys [not-null default generated]} columns-meta
                 :let [field (keyword (case-conversion/snake-case->kebab-case-string column))]
                 :when (and not-null
                            (nil? default)
                            (not generated)
                            (not (contains? written field)))]
             {:field   field
              :column  column
              :message (str "Entity '" (name entity-name) "' cannot be created in the admin: column '"
                            column "' is NOT NULL with no default, and " field
                            " is not on the create form (" (off-form-reason field entity-config) ")."
                            (if (contains? (set (:hide-fields entity-config)) field)
                              (str " Add a column default, or take " field " out of :hide-fields.")
                              (str " Add a column default, or make " field " editable.")))})))))

;; =============================================================================
;; Field Ordering
;; =============================================================================

(defn apply-field-order
  "Kept for callers; see `display/apply-field-order`."
  [fields field-order]
  (display/apply-field-order fields field-order))

(defn apply-field-order-to-config
  "Apply :field-order to :editable-fields and :detail-fields in entity config.

   If :field-order is present in the config, reorders :editable-fields and
   :detail-fields accordingly. Does not modify :list-fields (those have their
   own explicit ordering).

   Args:
     entity-config: Entity configuration map

   Returns:
     Entity configuration with reordered field vectors

   Example:
     (apply-field-order-to-config
       {:editable-fields [:c :a :b]
        :detail-fields [:c :a :b :d]
        :field-order [:a :b :c]})"
  [entity-config]
  (if-let [field-order (:field-order entity-config)]
    (-> entity-config
        (update :editable-fields #(apply-field-order % field-order))
        (update :detail-fields #(apply-field-order % field-order)))
    entity-config))

(defn with-grouped-order
  "`entity-config` with its `:field-groups` leading `:field-order`, so the
   drawer and the summary follow the form. A config that names its
   `:detail-fields` has ordered the drawer itself."
  [entity-config manual-config]
  (let [grouped (mapcat :fields (:field-groups entity-config))]
    (cond-> entity-config
      (and (seq grouped) (not (contains? manual-config :detail-fields)))
      (assoc :field-order (vec (distinct (concat grouped (:field-order entity-config))))))))

;; =============================================================================
;; Fields From the Malli Schema
;; =============================================================================

(defn- unwrap
  "A Malli form without the :maybe and :and around it."
  [form]
  (if (and (vector? form) (#{:maybe :and} (first form)))
    (recur (first (remove map? (rest form))))
    form))

(defn schema-entries
  "{field form} of a [:map ...] form, each field's schema without its :maybe
   or :and; nil for any other form."
  [form]
  (when (and (vector? form) (= :map (first form)))
    (into {} (for [entry (rest form) :when (vector? entry)]
               [(first entry) (unwrap (last entry))]))))

(defn- enum-options
  "[[value label] ...] of an [:enum ...] form, or nil when a value is no
   string or keyword: a select posts text."
  [form]
  (when (and (vector? form) (= :enum (first form)))
    (let [values (remove #(or (map? %) (nil? %)) (rest form))]
      (when (every? #(or (string? %) (ident? %)) values)
        (mapv (fn [v] [v (text/capitalize (str/replace (name v) #"[-_]" " "))]) values)))))

(defn extract-enum-fields-from-malli-schema
  "Enum field configs of a Malli :map form: {field {:type :enum :widget
   :select :options [[value label] ...]}}, a label being the value humanised.
   nil when `schema` is not a :map form.

   Example:
     (extract-enum-fields-from-malli-schema
       [:map {} [:role [:enum :admin :user]]])
     ;=> {:role {:type :enum :widget :select
     ;           :options [[:admin \"Admin\"] [:user \"User\"]]}}"
  [schema]
  (when-let [entries (schema-entries schema)]
    (into {} (for [[field form] entries
                   :let [options (enum-options form)]
                   :when options]
               [field {:type :enum :widget :select :options options}]))))

(defn schema-type
  "The admin field type a Malli form says, or nil. A string without a :max
   says nothing: it may be one line or a long text."
  [form]
  (let [form  (unwrap form)
        props (when (and (vector? form) (map? (second form))) (second form))]
    (case (if (vector? form) (first form) form)
      (:string string?)          (when (<= (:max props 256) 255) :string)
      :re                        :string
      (:boolean boolean?)        :boolean
      (:int int? integer? pos-int? nat-int? neg-int?) :int
      (:double :float double? float? decimal? number?) :decimal
      (:uuid uuid?)              :uuid
      (inst? :inst :time/instant) :instant
      :time/local-date           :date
      :enum                      (when (enum-options form) :enum)
      nil)))

(defn types-from-malli-schema
  "{field {:type t}} for every field of a Malli :map form whose type it says."
  [schema]
  (into {} (for [[field form] (schema-entries schema)
                 :let [t (schema-type form)]
                 :when t]
             [field {:type t}])))

(def ^:private schema-refines
  "Column type -> the schema types it may stand for: a database without the
   type itself stores it so. Any other column keeps its own type, since a
   write must fit the column."
  {:string #{:uuid}
   :text   #{:string :uuid :instant :date}})

(defn refined-type
  "The type of a field whose column reads as `column-type` (nil: unknown) and
   whose schema says `schema-type`. An integer column holds a boolean only when
   the database stores booleans as numbers (`int-booleans?`): PostgreSQL and H2
   refuse one there."
  [column-type schema-type int-booleans?]
  (if (and schema-type
           (or (nil? column-type)
               (= :enum schema-type)
               (and int-booleans? (= [:int :boolean] [column-type schema-type]))
               (contains? (schema-refines column-type) schema-type)))
    schema-type
    column-type))

(defn applicable-schema-config
  "What `schema-config` ({field config}) says that holds for `fields`, the
   table's: nothing for a field the table lacks, and no :type the column does
   not hold. A hidden field keeps its column's type, which decides whether a
   config may show it (`forced-hidden`)."
  [fields schema-config int-booleans?]
  (into {} (for [[field {:keys [type] :as config}] schema-config
                 :let [column (get fields field)]
                 :when column]
             [field (cond-> config
                      (not= type (if (:hidden column) (:type column) (refined-type (:type column) type int-booleans?)))
                      (dissoc :type))])))

(defn constraints-from-input-attrs
  "Partial field configs from the HTML attributes a Malli schema implies
   (`wagoe.shared.ui.core.form/attrs-by-field`): length or value bounds as
   :min/:max, a regex as :pattern, and the email and url widgets. Whether a
   field is required stays the database's call.

   Example:
     (constraints-from-input-attrs {:email {:type \"email\" :maxlength 320}})
     ;=> {:email {:max 320 :widget :email-input}}"
  [attrs-by-field]
  (into {}
        (for [[field {:keys [type minlength maxlength min max pattern]}] attrs-by-field
              :let [cfg (cond-> {}
                          (or minlength min) (assoc :min (or minlength min))
                          (or maxlength max) (assoc :max (or maxlength max))
                          pattern            (assoc :pattern pattern)
                          (= "email" type)   (assoc :widget :email-input)
                          (= "url" type)     (assoc :widget :url-input))]
              :when (seq cfg)]
          [field cfg])))

;; =============================================================================
;; Relationship Detection (Week 2)
;; =============================================================================

(defn- pluralize
  "Simple pluralization for entity names.

   Args:
     word: Singular word string

   Returns:
     Pluralized word

   Example:
     (pluralize \"user\") => \"users\"
     (pluralize \"category\") => \"categories\""
  [word]
  (let [word-str (name word)]
    (cond
      ; Special cases
      (str/ends-with? word-str "y")
      (str (subs word-str 0 (dec (count word-str))) "ies")

      (str/ends-with? word-str "s")
      (str word-str "es")

      ; Default: add 's'
      :else
      (str word-str "s"))))

(defn detect-foreign-keys
  "Detect foreign key relationships from field names.

   Week 2: Heuristic based on field naming conventions.
   Week 3+: Could enhance with actual database foreign key constraints.

   Args:
     fields-by-name: Map of field-name -> field-config

   Returns:
     Vector of relationship maps:
     [{:field :user-id
       :references-entity :users
       :references-field :id
       :display-field :name}]

   Example:
      (detect-foreign-keys {:user-id {...} :category-id {...}})"
  [fields-by-name]
  (reduce-kv
   (fn [acc field-name _field-config]
     (let [field-str (name field-name)]
       (if (or (str/ends-with? field-str "-id")
               (str/ends-with? field-str "_id"))
         ; This is a foreign key field
         (let [; Extract the entity name (e.g., "user-id" -> "user")
               base-name (if (str/ends-with? field-str "-id")
                           (subs field-str 0 (- (count field-str) 3))
                           (subs field-str 0 (- (count field-str) 3)))
               ; Pluralize to get entity name (e.g., "user" -> "users")
               entity-name (keyword (pluralize base-name))
               ; Guess display field based on common naming conventions
               display-field (if (= base-name "user")
                               :email  ; Users typically display by email
                               :name)] ; Most entities have a name field
           (conj acc {:field field-name
                      :references-entity entity-name
                      :references-field :id
                      :display-field display-field}))
         ; Not a foreign key field
         acc)))
   []
   fields-by-name))

(defn detect-relationships
  "Detect all relationships for an entity configuration.

   Detects belongs-to relationships from foreign key fields. The inverse
   has-many needs every entity's config; see `with-inverse-relationships`.

   Args:
     entity-config: Entity configuration map

   Returns:
     Entity configuration with :relationships key added

   Example:
     (detect-relationships {:label \"Orders\" :fields {...}})"
  [entity-config]
  (let [fields (:fields entity-config)
        foreign-keys (detect-foreign-keys fields)
        ; Convert foreign keys to belongs-to relationships
        belongs-to (mapv (fn [fk]
                           {:type :belongs-to
                            :field (:field fk)
                            :entity (:references-entity fk)
                            :foreign-key (:field fk)
                            :display-field (:display-field fk)})
                         foreign-keys)]
    (assoc entity-config
           :relationships {:belongs-to belongs-to
                           :has-many []   ; filled by with-inverse-relationships
                           :has-one []})))  ; Week 3+: One-to-one relationships

(defn- declared-parent-index
  "{child {foreign-key-field parent}} from every `:has-many` in
   `entity-configs`. A key two parents declare (a polymorphic owner) names
   neither: picking one would label rows with the wrong parent."
  [entity-configs]
  (let [parents (reduce (fn [acc [parent cfg]]
                          (reduce (fn [acc {:keys [entity foreign-key]}]
                                    (if (and entity foreign-key)
                                      (update-in acc [entity (keyword (case-conversion/snake-case->kebab-case-string
                                                                       (name foreign-key)))]
                                                 (fnil conj #{}) parent)
                                      acc))
                                  acc (:has-many cfg)))
                        {} entity-configs)]
    (update-vals parents
                 #(into {} (keep (fn [[fk ps]] (when (= 1 (count ps)) [fk (first ps)]))) %))))

(defn declared-parents
  "{foreign-key-field parent} for each `:has-many` in `entity-configs` naming
   `entity-name`."
  [entity-name entity-configs]
  (get (declared-parent-index entity-configs) entity-name {}))

(defn with-declared-parents
  "`entity-configs` with each belongs-to pointed at the parent whose explicit
   `:has-many` names that entity under that key, added when detection missed
   the key. Detection guesses the parent from the key's name, so `customer-id`
   guessed `:customers` when the parent is `:shop-customers`, and `owner`
   guessed nothing."
  [entity-configs]
  (let [index (declared-parent-index entity-configs)]
    (into {}
          (map (fn [[entity cfg]]
                 (let [declared (get index entity {})
                       bts      (mapv #(if-let [parent (get declared (:field %))] (assoc % :entity parent) %)
                                      (get-in cfg [:relationships :belongs-to]))
                       detected (set (map :field bts))]
                   [entity (assoc-in cfg [:relationships :belongs-to]
                                     (into bts
                                           (for [[field parent] declared
                                                 :when (and (not (detected field))
                                                            (contains? (:fields cfg) field))]
                                             {:type :belongs-to :field field :entity parent
                                              :foreign-key field :display-field :name})))])))
          entity-configs)))

(def ^:private join-table-extras
  "Columns a join table may have besides its two keys and its primary key."
  #{:created-at :updated-at})

(defn join-keys
  "The two foreign keys of a join table, or nil when `entity-config` is not
   one. A join table has exactly two belongs-to, unique together (its
   `:unique-keys`, sets of fields), and no column but those, its primary key
   and timestamps: one with a role column stays a has-many. `:join-table`
   true in the config skips the checks but the two keys, false never."
  [entity-config]
  (let [flag (:join-table entity-config)
        fks  (vec (distinct (map :field (get-in entity-config [:relationships :belongs-to]))))]
    (when (and (not (false? flag)) (= 2 (count fks)))
      (if (true? flag)
        fks
        (let [pk     (:primary-key entity-config :id)
              others (remove (into join-table-extras fks) (keys (:fields entity-config)))]
          (when (and (every? #{pk} others)
                     (some #{(set fks)} (:unique-keys entity-config)))
            fks))))))

(defn- snake-table [cfg entity]
  (keyword (str/replace (name (:table-name cfg entity)) "-" "_")))

(defn- join-parents
  "{key parent} for the two keys of join table `cfg` when both parents are
   among `entity-configs`, else nil: a join to an entity the admin does not
   show stays an ordinary child."
  [cfg entity-configs]
  (when-let [ks (join-keys cfg)]
    (let [parent (into {} (map (juxt :field :entity)) (get-in cfg [:relationships :belongs-to]))]
      (when (every? #(contains? entity-configs (parent %)) ks)
        (select-keys parent ks)))))

(defn many-to-many
  "The many-to-many relations of `entity-name`: one per join table among
   `entity-configs` with a key to it, through to the entity its other key
   names. `:key` names the relation on a form, in a list and in a filter:
   the other entity, or `<join>-by-<other-key>` when that is ambiguous, a
   field's name or in `taken` (the has-many keys, which name list columns too)."
  [entity-name entity-configs & [taken]]
  (let [fields (into (set (keys (get-in entity-configs [entity-name :fields]))) taken)
        rels   (vec (for [[join cfg] entity-configs
                          :let  [parent (join-parents cfg entity-configs)
                                 ks     (join-keys cfg)]
                          :when parent
                          [fk other-key] [ks (vec (rseq ks))]
                          :when (= entity-name (parent fk))]
                      {:entity      (parent other-key)
                       :through     join
                       :table       (snake-table cfg join)
                       :foreign-key fk
                       :other-key   other-key
                       :label       (:label (get entity-configs (parent other-key)))}))
        shared (frequencies (map :entity rels))]
    (mapv (fn [{:keys [entity through other-key] :as rel}]
            (if (or (< 1 (shared entity)) (fields entity))
              (assoc rel
                     :key (keyword (str (name through) "-by-" (name other-key)))
                     :label (:label (get entity-configs through)))
              (assoc rel :key entity)))
          rels)))

(defn with-many-to-many
  "`entity-config` with its `:many-to-many` relations and, for a join table,
   its `:join-keys`, hidden from the sidebar unless the config says
   otherwise."
  [entity-name entity-config entity-configs]
  (cond-> (assoc entity-config :many-to-many
                 (many-to-many entity-name entity-configs (map :entity (:has-many entity-config))))
    (join-parents entity-config entity-configs)
    (-> (assoc :join-keys (join-keys entity-config))
        (update :sidebar-hidden #(if (nil? %) true %)))))

(defn inverse-has-many
  "The has-many entries on `entity-name` implied by other entities'
   belongs-to, in the shape an explicit `:has-many` config takes. Read-only:
   an explicit entry can set `:editable true`. A join table is no child: it
   is a many-to-many.

   Args:
     entity-name:    the parent entity
     entity-configs: map of entity name -> config, each run through
                     `detect-relationships`"
  [entity-name entity-configs]
  (if-not (contains? entity-configs entity-name)
    []
    (vec (for [[child cfg] entity-configs
               :when       (not (join-parents cfg entity-configs))
               bt          (get-in cfg [:relationships :belongs-to])
               :when       (= entity-name (:entity bt))
               :let        [fk (:foreign-key bt)]]
           {:entity      child
            :table       (snake-table cfg child)
            :foreign-key fk
            :label       (:label cfg)
            ;; The key and the parent are already on the page.
            ;; A set literal throws when the key is the primary key (a composite one)
            :fields      (vec (remove (set [fk (:primary-key cfg :id)]) (:list-fields cfg)))
            :editable    false}))))

(defn with-inverse-relationships
  "`entity-config` with detected has-many merged into `:has-many` (the key
   the admin renders) and `[:relationships :has-many]`. An explicit entry for
   a child entity replaces the detected one for that child."
  [entity-name entity-config entity-configs]
  (let [explicit (vec (:has-many entity-config))
        covered  (set (map :entity explicit))
        merged   (into explicit
                       (remove #(covered (:entity %)))
                       (inverse-has-many entity-name entity-configs))]
    (-> entity-config
        (assoc :has-many merged)
        (assoc-in [:relationships :has-many] merged))))

