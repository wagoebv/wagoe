(ns wagoe.admin.core.schema-introspection-test
  "Unit tests for schema introspection pure functions.

   Tests cover:
   - SQL type normalization and inference
   - Field type detection and widget selection
   - Table metadata parsing and entity config generation
   - Relationship detection (Week 1 stub, Week 2+ full implementation)
   - Entity config merging (auto-detected + manual overrides)"
  (:require [wagoe.admin.core.display :as display]
            [wagoe.admin.core.schema-introspection :as introspection]
            [wagoe.admin.core.ui.drawer :as drawer]
            [wagoe.admin.core.ui.filters :as filters]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

^{:kaocha.testable/meta {:unit true :admin true}}

;; =============================================================================
;; SQL Type Normalization and Inference Tests
;; =============================================================================

(deftest ^:unit normalize-sql-type-test
  (testing "SQL type normalization handles various database type formats"
    (testing "PostgreSQL types"
      (is (= "varchar" (introspection/normalize-sql-type "VARCHAR")))
      (is (= "character varying" (introspection/normalize-sql-type "CHARACTER VARYING")))
      (is (= "text" (introspection/normalize-sql-type "TEXT")))
      (is (= "uuid" (introspection/normalize-sql-type "UUID")))
      (is (= "timestamp without time zone" (introspection/normalize-sql-type "TIMESTAMP WITHOUT TIME ZONE")))
      (is (= "timestamp with time zone" (introspection/normalize-sql-type "TIMESTAMP WITH TIME ZONE"))))

    (testing "SQLite types"
      (is (= "text" (introspection/normalize-sql-type "TEXT")))
      (is (= "integer" (introspection/normalize-sql-type "INTEGER")))
      (is (= "real" (introspection/normalize-sql-type "REAL")))
      (is (= "blob" (introspection/normalize-sql-type "BLOB"))))

    (testing "H2 types"
      (is (= "uuid" (introspection/normalize-sql-type "UUID()")))
      (is (= "varchar" (introspection/normalize-sql-type "VARCHAR(255)"))))

    (testing "Case insensitivity"
      (is (= "varchar" (introspection/normalize-sql-type "varchar")))
      (is (= "varchar" (introspection/normalize-sql-type "VarChar")))
      (is (= "text" (introspection/normalize-sql-type "text"))))))

(deftest ^:unit mysql-column-types-infer-their-meaning
  ;; MySQL's column_type, not data_type, which says tinyint and char (BOU-649).
  (is (= :boolean (introspection/infer-field-type "tinyint(1)")))
  (is (= :uuid (introspection/infer-field-type "char(36)")))
  (is (= :int (introspection/infer-field-type "tinyint(4)")) "a wider tinyint is a number")
  (is (= :int (introspection/infer-field-type "bigint unsigned")))
  (is (= :instant (introspection/infer-field-type "datetime(6)"))))

(deftest ^:unit infer-field-type-test
  (testing "Field type inference from SQL types"
    (testing "String types"
      (is (= :string (introspection/infer-field-type "VARCHAR")))
      (is (= :text (introspection/infer-field-type "TEXT")))  ; TEXT maps to :text
      (is (= :string (introspection/infer-field-type "CHAR"))))

    (testing "Numeric types"
      (is (= :int (introspection/infer-field-type "INTEGER")))
      (is (= :int (introspection/infer-field-type "BIGINT")))
      (is (= :int (introspection/infer-field-type "SMALLINT")))
      (is (= :decimal (introspection/infer-field-type "DECIMAL")))
      (is (= :decimal (introspection/infer-field-type "NUMERIC")))
      (is (= :decimal (introspection/infer-field-type "REAL"))))

    (testing "Boolean types"
      (is (= :boolean (introspection/infer-field-type "BOOLEAN")))
      (is (= :boolean (introspection/infer-field-type "BOOL"))))

    (testing "Temporal types"
      (is (= :instant (introspection/infer-field-type "TIMESTAMP")))
      (is (= :instant (introspection/infer-field-type "TIMESTAMPTZ")))
      (is (= :instant (introspection/infer-field-type "DATETIME")))
      (is (= :date (introspection/infer-field-type "DATE")))
      (is (= :time (introspection/infer-field-type "TIME"))))

    (testing "UUID types"
      (is (= :uuid (introspection/infer-field-type "UUID")))
      (is (= :uuid (introspection/infer-field-type "UUID()"))))

    (testing "Binary types"
      (is (= :binary (introspection/infer-field-type "BYTEA")))
      (is (= :binary (introspection/infer-field-type "BLOB")))
      (testing "as H2 and MySQL name them"
        (doseq [t ["BINARY VARYING" "BINARY LARGE OBJECT" "VARBINARY(255)" "LONGBLOB" "MEDIUMBLOB" "TINYBLOB"]]
          (is (= :binary (introspection/infer-field-type t)) t))))

    (testing "JSON/CLOB types"
      (is (= :json (introspection/infer-field-type "JSON")))
      (is (= :json (introspection/infer-field-type "JSONB")))
      ;; Character data, not JSON: a :json field refuses free text (BOU-1169)
      (is (= :text (introspection/infer-field-type "CLOB"))))

    (testing "Double precision types"
      (is (= :decimal (introspection/infer-field-type "DOUBLE PRECISION")))
      (is (= :decimal (introspection/infer-field-type "FLOAT")))
      (is (= :decimal (introspection/infer-field-type "MONEY"))))

    (testing "Unknown types default to string"
      (is (= :string (introspection/infer-field-type "UNKNOWN_TYPE")))
      (is (= :string (introspection/infer-field-type "CUSTOM_ENUM"))))))

;; =============================================================================
;; Widget Inference Tests
;; =============================================================================

(deftest ^:unit infer-widget-for-field-test
  (testing "Widget inference based on field names and types"
    (testing "Special field name patterns"
      (is (= :email-input (introspection/infer-widget-for-field :email :string "VARCHAR")))
      (is (= :email-input (introspection/infer-widget-for-field :user-email :string "VARCHAR")))
      (is (= :password-input (introspection/infer-widget-for-field :password :string "VARCHAR")))
      (is (= :password-input (introspection/infer-widget-for-field :password-hash :string "VARCHAR")))
      (is (= :url-input (introspection/infer-widget-for-field :website :string "VARCHAR")))
      (is (= :url-input (introspection/infer-widget-for-field :profile-url :string "VARCHAR"))))

    (testing "Type-based widget selection"
      (is (= :checkbox (introspection/infer-widget-for-field :active :boolean "BOOLEAN")))
      (is (= :checkbox (introspection/infer-widget-for-field :enabled :boolean "BOOLEAN")))
      (is (= :datetime-input (introspection/infer-widget-for-field :created-at :instant "TIMESTAMP")))
      (is (= :datetime-input (introspection/infer-widget-for-field :updated-at :instant "TIMESTAMP")))
      (is (= :date-input (introspection/infer-widget-for-field :birth-date :date "DATE")))
      (is (= :number-input (introspection/infer-widget-for-field :quantity :int "INTEGER")))
      (is (= :number-input (introspection/infer-widget-for-field :price :decimal "DECIMAL"))))

    (testing "Textarea for long text fields"
      (is (= :textarea (introspection/infer-widget-for-field :description :string "TEXT")))
      (is (= :textarea (introspection/infer-widget-for-field :bio :string "TEXT")))
      (is (= :textarea (introspection/infer-widget-for-field :notes :string "TEXT")))
      (is (= :textarea (introspection/infer-widget-for-field :content :string "TEXT"))))

    (testing "Default to text input for other string fields"
      (is (= :text-input (introspection/infer-widget-for-field :name :string "VARCHAR")))
      (is (= :text-input (introspection/infer-widget-for-field :title :string "VARCHAR"))))))

;; =============================================================================
;; Table Metadata Parsing Tests
;; =============================================================================

(def sample-users-table-metadata
  "Sample users table metadata from database adapter.
   
   This format matches what get-table-info actually returns from database adapters:
   {:name, :type, :not-null, :default, :primary-key}"
  [{:name "id"
    :type "UUID"
    :not-null true
    :default "gen_random_uuid()"
    :primary-key true}
   {:name "email"
    :type "VARCHAR"
    :not-null true
    :default nil
    :primary-key false}
   {:name "name"
    :type "VARCHAR"
    :not-null false
    :default nil
    :primary-key false}
   {:name "password_hash"
    :type "VARCHAR"
    :not-null true
    :default nil
    :primary-key false}
   {:name "role"
    :type "VARCHAR"
    :not-null true
    :default "'user'"
    :primary-key false}
   {:name "active"
    :type "BOOLEAN"
    :not-null true
    :default "true"
    :primary-key false}
   {:name "created_at"
    :type "TIMESTAMP"
    :not-null true
    :default "now()"
    :primary-key false}
   {:name "updated_at"
    :type "TIMESTAMP"
    :not-null false
    :default nil
    :primary-key false}
   {:name "deleted_at"
    :type "TIMESTAMP"
    :not-null false
    :default nil
    :primary-key false}])

(deftest ^:unit parse-table-metadata-test
  (testing "Parse users table metadata into entity config"
    (let [config (introspection/parse-table-metadata :users sample-users-table-metadata)]

      (testing "Basic entity info"
        (is (= :users (:table-name config)))
        (is (= "Users" (:label config)))
        (is (= :id (:primary-key config))))

      (testing "Fields parsed correctly"
        (let [fields (:fields config)]
          (is (= 9 (count fields)))

          ;; ID field
          (let [id-field (:id fields)]
            (is (= :uuid (:type id-field)))
            (is (true? (:readonly id-field)))
            (is (false? (:required id-field)))  ; ID is primary key, so required=false
            (is (= :text-input (:widget id-field))))

          ;; Email field
          (let [email-field (:email fields)]
            (is (= :string (:type email-field)))
            (is (true? (:required email-field)))  ; not-null and not PK
            (is (= :email-input (:widget email-field))))

          ;; Password hash field
          (let [password-field (:password-hash fields)]
            (is (= :string (:type password-field)))
            (is (= :password-input (:widget password-field))))

          ;; Active boolean field
          (let [active-field (:active fields)]
            (is (= :boolean (:type active-field)))
            (is (= :checkbox (:widget active-field))))

          ;; Timestamp fields
          (let [created-field (:created-at fields)]
            (is (= :instant (:type created-field)))
            (is (true? (:readonly created-field)))
            (is (= :datetime-input (:widget created-field))))))

      (testing "List fields exclude hidden and readonly"
        (let [list-fields (:list-fields config)]
          (is (vector? list-fields))
          (is (contains? (set list-fields) :email))
          (is (contains? (set list-fields) :name))
          (is (contains? (set list-fields) :role))
          ;; active is boolean - excluded from list view per should-be-in-list-view?
          (is (not (contains? (set list-fields) :active)))
          ;; Should not include hidden fields
          (is (not (contains? (set list-fields) :password-hash)))
          ;; deleted-at is readonly timestamp - may or may not be in list
          ))

      (testing "Search fields include text fields only"
        (let [search-fields (:search-fields config)]
          (is (contains? (set search-fields) :email))
          (is (contains? (set search-fields) :name))
          ;; Should not include non-text fields
          (is (not (contains? (set search-fields) :active)))
          (is (not (contains? (set search-fields) :created-at)))))

      (testing "Hidden fields identified correctly"
        (let [hidden-fields (:hide-fields config)]
          (is (contains? hidden-fields :password-hash))
          ;; deleted-at is readonly, not hidden (soft delete timestamp should be visible)
          (is (not (contains? hidden-fields :deleted-at)))))

      (testing "Readonly fields identified correctly"
        (let [readonly-fields (:readonly-fields config)]
          (is (contains? readonly-fields :id))
          (is (contains? readonly-fields :created-at))
          ;; updated-at is readonly but nullable
          (is (contains? readonly-fields :updated-at))))

      (testing "Soft delete is off until the config switches it on (BOU-563)"
        (is (false? (:soft-delete config))))

      (testing "Default sort by primary key descending"
        (is (= :id (:default-sort config)))
        (is (= :asc (:default-sort-dir config)))))))

;; =============================================================================
;; Entity Config Merging Tests
;; =============================================================================

(defn- table
  "`entity`'s detected config: an id key and `cols`, each a column name
   (VARCHAR) or [name sql-type]."
  [entity & cols]
  (introspection/parse-table-metadata
   entity (into [{:name "id" :type "UUID" :not-null true :primary-key true}]
                (map (fn [c] (let [[n t] (if (string? c) [c "VARCHAR"] c)] {:name n :type t})))
                cols)))

(deftest ^:unit ^:security a-manual-config-cannot-un-hide-a-secret
  ;; A manual :hide-fields replaced the detected set, so a scaffolded
  ;; #{:deleted-at} showed and edited password hashes and API keys (BOU-562).
  (let [cfg (introspection/build-entity-config
             (table :accounts "name" "api_key" "password_hash" "deleted_at")
             {:hide-fields #{:deleted-at}
              :list-fields [:name :api-key]
              :search-fields [:name :password-hash]})]
    (is (= #{:deleted-at :api-key :password-hash} (set (:hide-fields cfg))))
    (doseq [k [:list-fields :search-fields :detail-fields :editable-fields]]
      (is (not-any? #{:api-key :password-hash} (get cfg k)) (str k)))))

(deftest ^:unit ^:security a-secret-the-form-names-is-set-never-shown
  ;; BOU-981: an app that names :smtp-password in its own form keeps setting
  ;; it, as a write-only password input, never listed or shown (BOU-1146).
  (let [auto  (table :settings "host" "smtp_password")
        build #(introspection/build-entity-config auto %)]
    (is (introspection/should-be-hidden? :smtp-password))
    (testing "on the form, off the list and the record"
      (let [cfg (build {:editable-fields [:host :smtp-password]
                        :list-fields [:host :smtp-password]
                        :detail-fields [:host :smtp-password]})]
        (is (= [:host :smtp-password] (:editable-fields cfg)))
        (is (= :password-input (get-in cfg [:fields :smtp-password :widget])))
        (is (= [:host] (:list-fields cfg)))
        (is (= [:host] (:detail-fields cfg)))))
    (testing "first on the form, it stays first"
      (let [cfg (build {:editable-fields [:smtp-password :host] :write-only-fields #{:host}})]
        (is (= [:smtp-password :host] (:editable-fields cfg)))
        (is (set? (:write-only-fields cfg)))))
    (testing "hidden by the config as well, it is not on the form"
      (let [cfg (build {:hide-fields #{:smtp-password} :editable-fields [:host :smtp-password]})]
        (is (= [:host] (:editable-fields cfg)))
        (is (contains? (set (:hide-fields cfg)) :smtp-password))))))

(deftest ^:unit ^:security a-secret-the-shared-rule-names-stays-hidden-under-any-hide-fields
  ;; BOU-1146: with its own :hide-fields an entity showed what only
  ;; secret-key? names, and a hidden field named in a list was listed.
  (let [build #(introspection/build-entity-config
                (table :accounts "email" "api_keys" "mfa_secret" "nickname" "deleted_at") %)
        views [:list-fields :search-fields :detail-fields :editable-fields]]
    (testing "a column only secret-key? names"
      (let [cfg (build {:hide-fields #{:deleted-at}})]
        (is (every? (set (:hide-fields cfg)) [:api-keys :mfa-secret]))
        (doseq [k views]
          (is (not-any? #{:api-keys :mfa-secret} (get cfg k)) (str k)))))
    (testing "a field the entity hides itself, named in the list and the search"
      (let [cfg (build {:hide-fields #{:nickname}
                        :list-fields [:email :nickname :mfa-secret]
                        :search-fields [:email :nickname]})]
        (is (= [:email] (:list-fields cfg)))
        (is (= [:email] (:search-fields cfg)))))
    (testing "a field the entity hides itself, with the detected search fields"
      (let [cfg (build {:hide-fields #{:nickname}})]
        (doseq [k views]
          (is (not-any? #{:nickname} (get cfg k)) (str k)))))
    (testing "a secret only the manual config declares"
      (let [cfg (build {:hide-fields #{}
                        :fields {:recovery-token {:name :recovery-token :type :string :widget :text-input}}
                        :detail-fields [:email :recovery-token]})]
        (is (contains? (set (:hide-fields cfg)) :recovery-token))
        (is (= [:email] (:detail-fields cfg)))))))

(deftest ^:unit ^:security a-hidden-column-is-never-a-search-field
  ;; Detected hidden columns stayed searchable without a manual config: the
  ;; picker label, the search box and the API named them (BOU-1146)
  (let [auto (table :documents "title" ["doc_index" "tsvector"] "refresh_token")]
    (is (= [:title] (:search-fields auto)))))

(deftest ^:unit a-counter-named-like-a-secret-can-be-shown
  ;; :prompt-tokens and :has-password read as secrets but are a number and a
  ;; flag: hidden by default, listed and edited when the app says so (BOU-1146)
  (let [auto (table :usage "model" ["prompt_tokens" "INTEGER"] ["has_password" "BOOLEAN"])
        cfg  (introspection/build-entity-config auto {:hide-fields #{}
                                                      :list-fields [:model :prompt-tokens :has-password]
                                                      :editable-fields [:model :prompt-tokens]})]
    (is (contains? (set (:hide-fields auto)) :prompt-tokens) "hidden by default")
    (is (= [:model :prompt-tokens :has-password] (:list-fields cfg)))
    (is (= [:model :prompt-tokens] (:editable-fields cfg)))
    (is (not= :password-input (get-in cfg [:fields :prompt-tokens :widget])))))

(deftest ^:unit build-entity-config-test
  (testing "Merge auto-detected config with manual overrides"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          manual-config {:label "System Users"
                         :list-fields [:email :name :role]
                         :search-fields [:email]
                         :hide-fields #{:password-hash}}
          merged (introspection/build-entity-config auto-config manual-config)]

      (testing "Manual config overrides auto-detected values"
        (is (= "System Users" (:label merged)))
        (is (= [:email :name :role] (:list-fields merged)))
        (is (= [:email] (:search-fields merged))))

      (testing "Auto-detected values preserved when not overridden"
        (is (= :users (:table-name merged)))
        (is (= :id (:primary-key merged)))
        (is (false? (:soft-delete merged))))

      (testing "Fields merged correctly"
        (is (= 9 (count (:fields merged)))))

      (testing "Hide fields merged (union of auto + manual)"
        (let [hidden-fields (:hide-fields merged)]
          (is (contains? hidden-fields :password-hash))
          ;; deleted-at is readonly, not hidden
          (is (not (contains? hidden-fields :deleted-at)))))))

  (testing "Build config with no manual overrides"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          merged (introspection/build-entity-config auto-config nil)]

      (is (= auto-config merged))))

  (testing "a column the database refuses a value for stays read-only, whatever the config says"
    (let [auto (introspection/parse-table-metadata
                :tickets
                [{:name "id" :type "VARCHAR(36)" :primary-key true}
                 {:name "title" :type "VARCHAR(50)"}
                 {:name "seq" :type "BIGINT" :generated true :generated-always true}
                 {:name "ref" :type "BIGINT" :generated true :generated-always false}])]
      (is (contains? (:readonly-fields auto) :seq) "detected")
      (is (not (contains? (:readonly-fields auto) :ref)) "an identity BY DEFAULT takes a value")
      (doseq [manual [{:readonly-fields #{:id}}
                      {:readonly-fields #{:id} :editable-fields [:title :seq]}]]
        (let [cfg (introspection/build-entity-config auto manual)]
          (is (contains? (:readonly-fields cfg) :seq) (pr-str manual))
          (is (not-any? #{:seq} (:editable-fields cfg)) (pr-str manual))))))

  (testing "Build config with empty manual overrides"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          merged (introspection/build-entity-config auto-config {})]

      (is (= auto-config merged)))))

(deftest ^:unit manual-type-rederives-widget-test
  ;; :widget is inferred from the column during introspection, so a manual
  ;; :type has to re-derive it or the declared type and the rendered widget
  ;; disagree (BOU-504).
  (testing "a manual :type re-derives the widget"
    (is (= :datetime-input
           (:widget (introspection/merge-field-config
                     {:name :issue-date :type :date :widget :date-input}
                     {:type :instant}))))
    (is (= :select
           (:widget (introspection/merge-field-config
                     {:name :status :type :string :widget :text-input}
                     {:type :enum})))))

  (testing "an explicit manual :widget still wins"
    (is (= :textarea
           (:widget (introspection/merge-field-config
                     {:name :notes :type :string :widget :text-input}
                     {:type :instant :widget :textarea})))))

  (testing "a manual config that says nothing about :type leaves the widget alone"
    (is (= :date-input
           (:widget (introspection/merge-field-config
                     {:name :issue-date :type :date :widget :date-input}
                     {:label "Issue date"}))))))

(deftest ^:unit manual-readonly-fields-are-not-editable-test
  ;; Before BOU-498 :editable-fields was computed from the auto-detected
  ;; read-only columns and then carried through the merge unchanged, so the form
  ;; rendered a writable input for a field the config called read-only.
  (testing "a field named only in a manual :readonly-fields is not editable"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          merged      (introspection/build-entity-config
                       auto-config {:readonly-fields #{:id :email :created-at :updated-at}})]
      (is (contains? (set (:readonly-fields merged)) :email))
      (is (not (contains? (set (:editable-fields merged)) :email))
          ":email is read-only in the manual config, so it must not be editable")
      (is (contains? (set (:editable-fields merged)) :name)
          "fields the manual config says nothing about stay editable")))

  (testing "an explicit manual :editable-fields wins over the derived one"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          merged      (introspection/build-entity-config
                       auto-config {:readonly-fields #{:id}
                                    :editable-fields [:email]})]
      (is (= [:email] (:editable-fields merged)))))

  (testing "hidden fields are never editable"
    (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)
          merged      (introspection/build-entity-config
                       auto-config {:hide-fields #{:password-hash}})]
      (is (not (contains? (set (:editable-fields merged)) :password-hash))))))

(deftest ^:unit deriving-editability-keeps-what-the-auto-config-excluded-test
  ;; The first BOU-498 fix derived editability from the MERGED :readonly-fields
  ;; and :detail-fields. `merge` replaces those, it does not union them, so a
  ;; manual config that named one read-only field un-hid every auto-detected
  ;; one — :id included — and one that narrowed the detail view emptied the
  ;; edit form. Editability now starts from the auto-detected editable fields.
  (let [auto-config (introspection/parse-table-metadata :users sample-users-table-metadata)]
    (testing "a manual :readonly-fields does not make auto-detected read-only fields editable"
      (let [editable (set (:editable-fields
                           (introspection/build-entity-config
                            auto-config {:readonly-fields #{:email}})))]
        (is (not (contains? editable :email)))
        (doseq [f [:id :created-at :updated-at :deleted-at]]
          (is (not (contains? editable f))
              (str f " is read-only by detection and must stay out of the form")))))

    (testing ":detail-fields shapes the detail view, not which fields can be edited"
      (is (= (:editable-fields auto-config)
             (:editable-fields (introspection/build-entity-config
                                auto-config {:detail-fields [:email]})))))

    (testing "a manual config that says nothing about fields changes nothing"
      (is (= (:editable-fields auto-config)
             (:editable-fields (introspection/build-entity-config
                                auto-config {:label "People"})))))))

(deftest ^:unit manual-type-keeps-name-inferred-widgets-test
  ;; BOU-504 re-derived :widget from a manual :type with the type's default
  ;; widget, which ignores the name heuristics introspection used. Repeating
  ;; the detected type then turned an email input into plain text and a
  ;; password input into visible text; :password {:type :text} became a
  ;; textarea.
  (let [auto (fn [n] {:name n :type :string
                      :widget (introspection/infer-widget-for-field n :string "VARCHAR")})
        widget (fn [n manual] (:widget (introspection/merge-field-config (auto n) manual)))]
    (testing "repeating the detected type keeps the inferred widget"
      (is (= :email-input (widget :email {:type :string})))
      (is (= :password-input (widget :password {:type :string})))
      (is (= :url-input (widget :website {:type :string}))))

    (testing "a changed type is re-derived with the name heuristics, not the bare type default"
      (is (= :password-input (widget :password {:type :text}))
          "a password must never render as visible text"))

    (testing "a changed type still re-derives where the name says nothing (BOU-504)"
      (is (= :datetime-input (widget :due-at {:type :instant}))))

    (testing "an explicit manual :widget still wins"
      (is (= :textarea (widget :email {:type :string :widget :textarea}))))))

;; =============================================================================
;; Relationship Detection Tests (Week 1 Stub)
;; =============================================================================

(deftest ^:unit detect-relationships-test
  (testing "Week 1: Relationship detection is a stub"
    (let [config (introspection/parse-table-metadata :users sample-users-table-metadata)
          with-relationships (introspection/detect-relationships config)]

      (testing "Adds relationship keys with empty vectors"
        (is (= [] (:belongs-to (:relationships with-relationships))))
        (is (= [] (:has-many (:relationships with-relationships))))
        (is (= [] (:has-one (:relationships with-relationships)))))

      (testing "Week 2+: Will detect foreign keys and relationships"
        ;; Placeholder for future relationship detection tests
        ;; Should detect belongs-to, has-many based on foreign keys
        ;; Should infer relationship names from column names
        (is (map? (:relationships with-relationships)))))))

;; =============================================================================
;; Entity Name Humanization Tests
;; =============================================================================

(deftest ^:unit humanize-entity-name-test
  (testing "Humanize entity names for display"
    (is (= "Users" (introspection/humanize-entity-name :users)))
    (is (= "User profiles" (introspection/humanize-entity-name :user-profiles)))
    (is (= "Order items" (introspection/humanize-entity-name :order-items)))
    (is (= "Products" (introspection/humanize-entity-name :products)))))

(deftest ^:unit humanize-field-name-test
  (testing "Humanize field names for display"
    (is (= "Email" (introspection/humanize-field-name :email)))
    (is (= "Password hash" (introspection/humanize-field-name :password-hash)))
    (is (= "Created at" (introspection/humanize-field-name :created-at)))
    (is (= "User id" (introspection/humanize-field-name :user-id)))))

;; =============================================================================
;; Edge Cases and Error Handling
;; =============================================================================

(deftest ^:unit parse-table-metadata-edge-cases-test
  (testing "Empty table metadata"
    (let [config (introspection/parse-table-metadata :empty [])]
      (is (= :empty (:table-name config)))
      (is (= {} (:fields config)))
      (is (= [] (:list-fields config)))))

  (testing "Table with only ID column"
    (let [metadata [{:name "id"
                     :type "UUID"
                     :not-null true
                     :primary-key true}]
          config (introspection/parse-table-metadata :minimal metadata)]
      (is (= :id (:primary-key config)))
      (is (= 1 (count (:fields config))))))

  (testing "Table without primary key"
    (let [metadata [{:name "value"
                     :type "VARCHAR"
                     :not-null true
                     :primary-key false}]
          config (introspection/parse-table-metadata :no-pk metadata)]
      ;; Should default to :id or first column
      (is (keyword? (:primary-key config))))))

;; =============================================================================
;; Field Ordering Tests
;; =============================================================================

(deftest ^:unit apply-field-order-test
  (testing "Field ordering with :field-order"
    (testing "Reorders fields according to :field-order"
      (is (= [:a :b :c :d]
             (introspection/apply-field-order [:c :a :b :d] [:a :b]))))

    (testing "Fields not in :field-order are appended in original order"
      (is (= [:role :email :name :active]
             (introspection/apply-field-order [:email :name :role :active] [:role :email]))))

    (testing "Empty :field-order returns original fields"
      (is (= [:a :b :c]
             (introspection/apply-field-order [:a :b :c] []))))

    (testing "Nil :field-order returns original fields"
      (is (= [:a :b :c]
             (introspection/apply-field-order [:a :b :c] nil))))

    (testing "Fields in :field-order that don't exist are ignored"
      (is (= [:b :a :c]
             (introspection/apply-field-order [:a :b :c] [:x :b :y]))))

    (testing "All fields in :field-order produces exact order"
      (is (= [:c :b :a]
             (introspection/apply-field-order [:a :b :c] [:c :b :a]))))

    (testing "Empty fields vector returns empty"
      (is (= []
             (introspection/apply-field-order [] [:a :b :c]))))))

(deftest ^:unit apply-field-order-to-config-test
  (testing "Applying field order to entity config"
    (testing "Reorders :editable-fields and :detail-fields"
      (let [config {:editable-fields [:c :a :b]
                    :detail-fields [:c :a :b :d]
                    :field-order [:a :b :c]}
            result (introspection/apply-field-order-to-config config)]
        (is (= [:a :b :c] (:editable-fields result)))
        (is (= [:a :b :c :d] (:detail-fields result)))))

    (testing "No-op when :field-order is not present"
      (let [config {:editable-fields [:c :a :b]
                    :detail-fields [:c :a :b :d]}
            result (introspection/apply-field-order-to-config config)]
        (is (= [:c :a :b] (:editable-fields result)))
        (is (= [:c :a :b :d] (:detail-fields result)))))

    (testing "Handles nil :editable-fields gracefully"
      (let [config {:field-order [:a :b]}
            result (introspection/apply-field-order-to-config config)]
        (is (= [] (:editable-fields result)))))

    (testing "Preserves other config keys"
      (let [config {:editable-fields [:c :a :b]
                    :detail-fields [:c :a :b]
                    :field-order [:a :b :c]
                    :label "Test Entity"
                    :table-name :test}
            result (introspection/apply-field-order-to-config config)]
        (is (= "Test Entity" (:label result)))
        (is (= :test (:table-name result)))))))

;; =============================================================================
;; Malli Schema Enum Extraction Tests
;; =============================================================================

(deftest ^:unit constraints-from-input-attrs-test
  (is (= {:name  {:min 2 :max 40}
          :qty   {:min 1 :max 9}
          :code  {:pattern "^[A-Z]+$"}
          :email {:widget :email-input :max 320}
          :site  {:widget :url-input}}
         (introspection/constraints-from-input-attrs
          {:name   {:type "text" :required true :minlength 2 :maxlength 40}
           :qty    {:type "number" :min 1 :max 9}
           :code   {:type "text" :pattern "^[A-Z]+$"}
           :email  {:type "email" :maxlength 320}
           :site   {:type "url"}
           :status {:required true}}))))

(deftest ^:unit extract-enum-fields-from-malli-schema-test
  (testing "Extracts enum fields from a simple :map schema"
    (let [schema [:map {}
                  [:id :uuid]
                  [:role [:enum :admin :user :viewer]]
                  [:name :string]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (= 1 (count result)) "Only enum fields should be extracted")
      (is (contains? result :role))
      (is (= :enum (get-in result [:role :type])))
      (is (= :select (get-in result [:role :widget])))
      (is (= [[:admin "Admin"] [:user "User"] [:viewer "Viewer"]]
             (get-in result [:role :options])))))

  (testing "Extracts enum fields with optional properties"
    (let [schema [:map
                  [:theme {:optional true} [:enum :light :dark :auto]]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (contains? result :theme))
      (is (= :enum (get-in result [:theme :type])))
      (is (= [[:light "Light"] [:dark "Dark"] [:auto "Auto"]]
             (get-in result [:theme :options])))))

  (testing "Skips non-enum fields"
    (let [schema [:map
                  [:id :uuid]
                  [:email :string]
                  [:active :boolean]
                  [:status [:enum :pending :active :inactive]]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (= #{:status} (set (keys result))))))

  (testing "Handles multiple enum fields"
    (let [schema [:map
                  [:role [:enum :admin :user]]
                  [:status [:enum :pending :active]]
                  [:theme {:optional true} [:enum :light :dark]]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (= #{:role :status :theme} (set (keys result))))))

  (testing "Returns empty map for nil schema"
    (is (= {} (or (introspection/extract-enum-fields-from-malli-schema nil) {}))))

  (testing "Returns empty map for non-map schema"
    (is (nil? (introspection/extract-enum-fields-from-malli-schema :string)))
    (is (nil? (introspection/extract-enum-fields-from-malli-schema [:string]))))

  (testing "Returns empty map for schema with no enum fields"
    (let [schema [:map
                  [:id :uuid]
                  [:name :string]
                  [:active :boolean]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (= {} result))))

  (testing "Humanises enum option labels"
    (let [schema [:map
                  [:format [:enum :date-format :time-format]]]
          result (introspection/extract-enum-fields-from-malli-schema schema)]
      (is (= [[:date-format "Date format"] [:time-format "Time format"]]
             (get-in result [:format :options]))))))

;; =============================================================================
;; tsvector Column Hiding Tests
;; =============================================================================

(deftest ^:unit tsvector-hidden-by-common-hidden-fields-test
  (testing "Common tsvector field names are in hidden set"
    (is (introspection/should-be-hidden? :search-vector))
    (is (introspection/should-be-hidden? :tsv))
    (is (introspection/should-be-hidden? :fts-vector))))

(deftest ^:unit ^:security a-field-naming-a-secret-is-hidden
  ;; BOU-981: by the shared rule, not only the names in common-hidden-fields.
  (is (every? introspection/should-be-hidden? [:db-password :stripe-api-key :client-secret :reset-token]))
  (is (not-any? introspection/should-be-hidden? [:secret-name :token-ttl :title])))

(deftest ^:unit tsvector-hidden-by-sql-type-test
  (testing "Column with TSVECTOR SQL type is hidden regardless of name"
    (let [col-meta {:name "content_search"
                    :type "TSVECTOR"
                    :not-null false
                    :primary-key false}
          result (introspection/parse-column-metadata col-meta)]
      (is (true? (:hidden result)))))

  (testing "Column with tsvector mixed-case SQL type is hidden"
    (let [col-meta {:name "custom_fts"
                    :type "tsvector"
                    :not-null false
                    :primary-key false}
          result (introspection/parse-column-metadata col-meta)]
      (is (true? (:hidden result)))))

  (testing "Normal VARCHAR column is not hidden by type check"
    (let [col-meta {:name "description"
                    :type "VARCHAR(255)"
                    :not-null false
                    :primary-key false}
          result (introspection/parse-column-metadata col-meta)]
      (is (false? (:hidden result))))))

;; =============================================================================
;; Inverse (has-many) Relationships — BOU-481
;; =============================================================================

(defn- detected [entity-name columns]
  (introspection/detect-relationships
   (introspection/parse-table-metadata entity-name columns)))

(def ^:private order-configs
  {:orders      (detected :orders [{:name "id" :type "UUID" :primary-key true}
                                   {:name "number" :type "VARCHAR(50)" :not-null true}])
   :order-items (detected :order-items [{:name "id" :type "UUID" :primary-key true}
                                        {:name "order_id" :type "UUID" :not-null true}
                                        {:name "sku" :type "VARCHAR(50)" :not-null true}])})

(deftest ^:unit inverse-has-many-test
  (testing "a belongs-to registers the matching has-many on the parent, in config shape"
    (is (= [{:entity      :order-items
             :table       :order_items
             :foreign-key :order-id
             :label       "Order items"
             :fields      [:sku]
             :editable    false}]
           (introspection/inverse-has-many :orders order-configs))))

  (testing "an entity nothing points at has none"
    (is (= [] (introspection/inverse-has-many :order-items order-configs))))

  (testing "a belongs-to whose parent is not a known entity registers nothing"
    (is (= [] (introspection/inverse-has-many :orders (dissoc order-configs :orders))))))

(deftest ^:unit with-inverse-relationships-test
  (let [explicit {:entity :order-items :table :order_items :foreign-key :order-id
                  :label "Lines" :fields [:sku] :editable true}
        result   (fn [configs] (introspection/with-inverse-relationships
                                 :orders (:orders configs) configs))]
    (testing "detected has-many lands on the :has-many key the admin renders"
      (let [cfg (result order-configs)]
        (is (= [:order-items] (mapv :entity (:has-many cfg))))
        (is (= (:has-many cfg) (get-in cfg [:relationships :has-many])))))

    (testing "an explicit entry for the same child wins over the detected one"
      (let [cfg (result (assoc-in order-configs [:orders :has-many] [explicit]))]
        (is (= [explicit] (:has-many cfg)))
        (is (= [explicit] (get-in cfg [:relationships :has-many])))))

    (testing "explicit entries for other children are kept alongside detected ones"
      (let [other {:entity :notes :table :notes :foreign-key :order-id}
            cfg   (result (assoc-in order-configs [:orders :has-many] [other]))]
        (is (= [:notes :order-items] (mapv :entity (:has-many cfg))))))))

;; =============================================================================
;; Columns the create form cannot fill (BOU-494)
;; =============================================================================

(def ^:private invoices-columns
  [{:name "id" :type "UUID" :not-null true :default nil :primary-key true}
   {:name "number" :type "VARCHAR(50)" :not-null true :default nil :primary-key false}
   {:name "status" :type "VARCHAR(50)" :not-null true :default nil :primary-key false}
   {:name "created_at" :type "TIMESTAMP" :not-null true :default nil :primary-key false}
   {:name "updated_at" :type "TIMESTAMP" :not-null true :default nil :primary-key false}])

(defn- create-errors [config columns]
  (introspection/create-form-column-errors :invoices config columns))

(deftest ^:unit create-form-column-errors-test
  ;; The admin insert writes only what the create form holds, so a NOT NULL
  ;; column without a default that is not on the form fails every create.
  (let [config {:editable-fields [:number]
                :readonly-fields #{:id :status :created-at :updated-at}}]
    (testing "a NOT NULL column without a default, not on the form, is reported"
      (let [[error & more] (create-errors config invoices-columns)]
        (is (nil? more))
        (is (= :status (:field error)))
        (is (= "status" (:column error)))
        (is (str/includes? (:message error) "invoices") "names the entity")
        (is (str/includes? (:message error) "'status'") "names the column")
        (is (str/includes? (:message error) "create form"))
        (is (str/includes? (:message error) "default") "suggests a column default")
        (is (str/includes? (:message error) ":readonly-fields") "says why it is not on the form")))

    (testing ":id, :created-at and :updated-at are filled by the admin"
      (is (not-any? #{:id :created-at :updated-at}
                    (map :field (create-errors config invoices-columns)))))

    (testing "a column default makes it creatable"
      (is (empty? (create-errors config (assoc-in invoices-columns [2 :default] "'draft'")))))

    (testing "a nullable column is fine"
      (is (empty? (create-errors config (assoc-in invoices-columns [2 :not-null] false)))))

    (testing "a column the database fills is fine: identity, auto-increment, computed (PR #568 review)"
      (is (empty? (create-errors config (assoc-in invoices-columns [2 :generated] true)))))

    (testing "a column on the form is the database's to enforce, not a config error"
      (is (empty? (create-errors (-> config
                                     (update :editable-fields conj :status)
                                     (update :readonly-fields disj :status))
                                 invoices-columns))))

    (testing "a hidden field is a config error: the admin never writes one (BOU-1151)"
      (let [[error] (create-errors (-> config
                                       (assoc :hide-fields #{:status})
                                       (update :readonly-fields disj :status)
                                       (update :editable-fields conj :status))
                                   invoices-columns)]
        (is (= :status (:field error)))
        (is (str/includes? (:message error) ":hide-fields") "says why it is not written")))

    (testing "an entity with its own create flow is not the admin's to create"
      (is (empty? (create-errors (assoc config :create-redirect-url "/web/invoices/new")
                                 invoices-columns))))

    (testing "a split-table entity without one is a config error, which the insert would write half of"
      (let [split  (assoc config :split-table-update {:secondary-table :auth :secondary-fields #{:email}})
            [error & more] (create-errors split invoices-columns)]
        (is (nil? more))
        (is (= :split-table (:kind error)))
        (is (str/includes? (:message error) ":create-redirect-url"))
        (is (empty? (create-errors (assoc split :create-redirect-url "/web/invoices/new")
                                   invoices-columns))))))

  (testing "a column read-only by detection counts, though a manual :readonly-fields replaced that set (PR #568 review)"
    ;; merge keeps the manual list only, so :version is not in it, but
    ;; derive-editable-fields still keeps it off the form.
    (let [columns (conj invoices-columns
                        {:name "version" :type "INTEGER" :not-null true :default nil :primary-key false})
          errors  (create-errors {:editable-fields [:number :status]
                                  :readonly-fields #{:id :created-at :updated-at}}
                                 columns)]
      (is (= [:version] (mapv :field errors)))
      (is (not (str/includes? (:message (first errors)) "lists"))
          "does not claim the config lists it as read-only")
      (is (str/includes? (:message (first errors)) ":editable-fields")))))

;; =============================================================================
;; Required on create (BOU-570)
;; =============================================================================

(deftest ^:unit for-create-test
  (let [auto   (introspection/parse-table-metadata
                :invoices
                [{:name "id" :type "UUID" :not-null true :primary-key true}
                 {:name "number" :type "VARCHAR(20)" :not-null true}
                 {:name "status" :type "VARCHAR(20)" :not-null true :default "'entered'"}
                 {:name "owner" :type "VARCHAR(20)" :not-null true}])
        config (introspection/build-entity-config auto {:hide-fields #{:owner}})
        create (introspection/for-create config)]
    (testing "every NOT NULL column is required as introspected"
      (is (every? #(get-in config [:fields % :required]) [:number :status :owner])))
    (testing "on create, a column with a default is not"
      (is (false? (get-in create [:fields :status :required]))))
    (testing "nor is a hidden field, which the form does not show"
      (is (false? (get-in create [:fields :owner :required]))))
    (testing "a column the create must supply still is"
      (is (true? (get-in create [:fields :number :required]))))))

(deftest ^:unit one-record-is-named-in-the-singular
  ;; The toasts said "Invoices created successfully" for one (BOU-589).
  (testing ":label-singular wins"
    (is (= "Person" (introspection/singular-label {:label "People" :label-singular "Person"} :people))))
  (testing "else :label, made singular"
    (doseq [[plural one] [["Invoices" "Invoice"] ["Categories" "Category"] ["Addresses" "Address"]
                          ["Invoice Line Items" "Invoice Line Item"] ["Boxes" "Box"] ["Status" "Status"]
                          ["Statuses" "Status"] ["Bonuses" "Bonus"] ["Houses" "House"] ["Causes" "Cause"]
                          ["Facturen" "Facturen"]]]
      (is (= one (introspection/singular-label {:label plural} :x)) plural)))
  (testing "else the entity name"
    (is (= "Invoice" (introspection/singular-label {} :invoices))))
  (testing "the plural is :label, else the entity name"
    (is (= "Invoices" (introspection/plural-label {:label "Invoices"} :x)))
    (is (= "Line items" (introspection/plural-label {} :line-items)))))

(deftest ^:unit a-parents-has-many-names-the-parent-of-a-foreign-key
  (let [parents (fn [cfg] (into {} (map (juxt :field :entity)) (get-in cfg [:relationships :belongs-to])))
        tickets (introspection/detect-relationships {:fields {:customer-id {} :user-id {}}})
        configs {:shop-customers {:has-many [{:entity :tickets :foreign-key :customer_id}]}
                 :tickets        tickets}]
    (is (= {:customer-id :customers :user-id :users} (parents tickets)) "detection guesses from the key")
    (is (= {:customer-id :shop-customers :user-id :users}
           (parents (:tickets (introspection/with-declared-parents configs)))))
    (testing "a key detection does not guess is added"
      (let [notes (introspection/detect-relationships {:fields {:owner {}}})]
        (is (= {:owner :people}
               (parents (:notes (introspection/with-declared-parents
                                  {:people {:has-many [{:entity :notes :foreign-key :owner}]}
                                   :notes  notes})))))))
    (testing "a key two parents declare names neither"
      (let [notes (introspection/detect-relationships {:fields {:owner-id {}}})]
        (is (= {:owner-id :owners}
               (parents (:notes (introspection/with-declared-parents
                                  {:people    {:has-many [{:entity :notes :foreign-key :owner_id}]}
                                   :companies {:has-many [{:entity :notes :foreign-key :owner-id}]}
                                   :notes     notes})))))))))

(deftest ^:unit only-a-binary-field-takes-a-file
  (testing "a binary column is a file input whatever its name says"
    (is (= :file-input (introspection/infer-widget-for-field :content :binary "BYTEA")))
    (is (= :file-input (introspection/infer-widget-for-field :logo-url :binary "BLOB"))))
  (testing "a widget and a type that disagree are a config error"
    (is (= [] (introspection/upload-errors :p {:fields {:doc  {:type :binary :widget :file-input}
                                                        :name {:type :string :widget :text-input}}})))
    (is (= [:name] (map :field (introspection/upload-errors :p {:fields {:name {:type :string :widget :file-input}}}))))
    (is (= [:doc] (map :field (introspection/upload-errors :p {:fields {:doc {:type :binary :widget :hidden}}}))))
    (is (= [:doc] (map :field (introspection/upload-errors :p {:fields {:doc {:type :binary}}})))
        "with no widget a field renders as a text input")))

(deftest ^:unit a-name-hint-does-not-override-a-non-text-type
  ;; SQLite stores a boolean as INTEGER: notifications_email became an email
  ;; input holding "0", and the browser refused to submit the users form
  (is (= :number-input (introspection/infer-widget-for-field :notifications-email :int "INTEGER")))
  (is (= :checkbox (introspection/infer-widget-for-field :notifications-email :boolean "INTEGER")))
  (is (= :email-input (introspection/infer-widget-for-field :email :string "TEXT")))
  (is (= :url-input (introspection/infer-widget-for-field :avatar-url :text "TEXT")))
  (is (= :datetime-input (introspection/infer-widget-for-field :contact-email-sent-at :instant "TEXT"))))

(def ^:private hooks-auto
  {:fields          {:id             {:type :uuid :widget :text-input}
                     :name           {:type :string :widget :text-input :required true}
                     :signing-secret {:type :string :widget :text-input :required true}
                     :password-hash  {:type :string :widget :text-input}
                     :code           {:type :string :widget :text-input}}
   :list-fields     [:name :code]
   :search-fields   [:name :code]
   :editable-fields [:name :code]
   :hide-fields     #{:signing-secret :password-hash}
   :readonly-fields #{:id}})

(deftest ^:unit write-only-fields-are-on-the-form-and-nowhere-else
  ;; BOU-1195
  (let [cfg (introspection/build-entity-config
             hooks-auto {:write-only-fields #{:signing-secret :password-hash :code}
                         :list-fields [:name :code] :search-fields [:name :code]})]
    (testing "an auto-hidden secret declared write-only is on the form, as a password"
      (is (not (contains? (:hide-fields cfg) :signing-secret)))
      (is (some #{:signing-secret} (:editable-fields cfg)))
      (is (= :password-input (get-in cfg [:fields :signing-secret :widget]))))
    (testing "not required on the edit form: blank keeps it"
      (is (false? (get-in (introspection/for-edit cfg) [:fields :signing-secret :required]))))
    (testing "a known hash stays hidden and off the form"
      (is (contains? (:hide-fields cfg) :password-hash))
      (is (not (some #{:password-hash} (:editable-fields cfg)))))
    (testing "off the list, the search and the drawer, even when named there"
      (is (= [:name] (:list-fields cfg) (:search-fields cfg)))
      (is (not-any? #{:signing-secret :code} (drawer/fields cfg)))
      (is (not-any? #{:signing-secret :code} (display/default-list-fields cfg (keys (:fields cfg))))))
    (testing "never filtered or sorted on"
      (doseq [purpose [:filterable :sortable] field [:signing-secret :code]]
        (is (not (filters/queryable-field? cfg purpose field)) (str purpose " " field))))
    (testing "a manual form keeps it off; a read-only field is not made editable"
      (is (not (some #{:signing-secret}
                     (:editable-fields (introspection/build-entity-config
                                        hooks-auto {:write-only-fields #{:signing-secret}
                                                    :editable-fields [:name]})))))
      (is (not (some #{:id}
                     (:editable-fields (introspection/build-entity-config
                                        hooks-auto {:write-only-fields #{:id}}))))))))

(deftest ^:unit a-secret-named-column-can-be-write-only
  ;; :secret is always hidden, unless the form is to set it
  (let [cfg (introspection/build-entity-config
             (assoc-in hooks-auto [:fields :secret] {:type :string :widget :text-input})
             {:write-only-fields #{:secret}})]
    (is (not (contains? (:hide-fields cfg) :secret)))
    (is (nil? (:title-field (introspection/build-entity-config
                             hooks-auto {:write-only-fields #{:signing-secret} :title-field :signing-secret})))
        "never the title: other pages read that column")
    (is (some #{:secret} (:editable-fields cfg)))
    (is (some #{:secret} (:editable-fields (introspection/build-entity-config
                                            (assoc-in hooks-auto [:fields :secret] {:type :string :widget :text-input})
                                            {:write-only-fields #{:secret} :editable-fields [:name :secret]})))
        "also when a manual form names it")))
(deftest ^:unit an-array-column-is-a-json-list-written-as-an-array
  ;; BOU-1196: PostgreSQL and H2 report text[] as ARRAY, H2 also with its element type
  (doseq [t ["ARRAY" "CHARACTER VARYING ARRAY"]]
    (is (= :json (introspection/infer-field-type t)) t))
  (is (= :string (introspection/infer-field-type "text[]")) "only what an engine reports")
  (is (true? (:native-array (introspection/parse-column-metadata {:name "events" :type "ARRAY"}))))
  (is (false? (:native-array (introspection/parse-column-metadata {:name "topics" :type "JSON"})))))

;; =============================================================================
;; Types From the Malli Schema
;; =============================================================================

(deftest ^:unit schema-type-of-each-form
  (doseq [[form t] {[:string {:max 255}]                    :string
                    [:string {:max 256}]                    nil
                    :string                                 nil
                    [:and [:string {:max 80}] [:fn some?]]  :string
                    [:maybe [:and {:title "t"} :uuid]]      :uuid
                    [:re #"a+"]                             :string
                    :int                                    :int
                    [:int {:min 1}]                         :int
                    :double                                 :decimal
                    'decimal?                               :decimal
                    'inst?                                  :instant
                    :time/local-date                        :date
                    [:enum :a :b]                           :enum
                    [:enum 1 2]                             nil
                    [:or :int :string]                      nil}]
    (is (= t (introspection/schema-type form)) (pr-str form))))

(deftest ^:unit a-column-takes-a-schema-type-only-where-it-is-vague
  ;; A write has to fit the column
  (let [types [:string :text :int :decimal :boolean :instant :date :uuid]
        vague #{[:string :uuid] [:text :string] [:text :uuid] [:text :instant] [:text :date]}]
    (doseq [column types, schema types, ints? [true false]]
      (is (= (if (or (vague [column schema]) (and ints? (= [:int :boolean] [column schema]))) schema column)
             (introspection/refined-type column schema ints?))
          (pr-str column schema ints?)))
    (doseq [column types]
      (is (= :enum (introspection/refined-type column :enum false)))
      (is (= column (introspection/refined-type column nil true))))
    (is (= :uuid (introspection/refined-type nil :uuid false)) "a column nothing is known of")))
