(ns wagoe.admin.shell.service-test
  "Integration tests for admin service with real database.

   Tests cover:
   - CRUD operations with H2 database
   - Pagination (limit, offset, page-based)
   - Sorting (ascending, descending)
   - Search across multiple fields
   - Field filters
   - Validation
   - Soft vs hard delete
   - Bulk operations
   - Split-table query config resolution
   - Boolean required-field validation"
  (:require [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.service :as service]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [support.test-db :as test-db]
            [wagoe.platform.ports.database :as db-ports]
            [wagoe.platform.database :as db]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.platform.shell.adapters.database.h2.core :as h2]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]])
  (:import [java.util UUID]
           [java.time Instant]))

^{:kaocha.testable/meta {:integration true :admin true}}

;; =============================================================================
;; Test Database Setup
;; =============================================================================

(def admin-config
  "Admin configuration for testing"
  {:enabled? true
   :base-path "/web/admin"
   :require-role :admin
   :entity-discovery {:mode :allowlist
                      :allowlist #{:test-users :test-items}}
   :entities {:test-users {:label "Test Users"
                           :soft-delete true
                           :list-fields [:email :name :active]
                           :search-fields [:email :name]
                           :hide-fields #{:password-hash}
                           :readonly-fields #{:id :created-at}}
              :test-items {:label "Test Items"
                           :list-fields [:name :quantity :price]
                           :search-fields [:name :description]}}
   :pagination {:default-page-size 50
                :max-page-size 200}})

(defonce ^:dynamic *db-ctx* nil)
(defonce ^:dynamic *schema-provider* nil)
(defonce ^:dynamic *admin-service* nil)

(defn create-test-tables!
  "Create the test tables, with this engine's column types."
  [{:keys [adapter] :as db-ctx}]
  (let [t #(db-ports/column-type adapter %)]
    ;; Test users table with soft delete
    (db/execute-update!
     db-ctx
     {:raw (str "CREATE TABLE IF NOT EXISTS test_users (
                   id " (t :uuid) " PRIMARY KEY,
                   email VARCHAR(255) NOT NULL UNIQUE,
                   name VARCHAR(255) NOT NULL,
                   password_hash VARCHAR(255) DEFAULT '' NOT NULL,
                   active " (t :boolean) " NOT NULL DEFAULT true,
                   created_at " (t :instant) " NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                   updated_at " (t :instant) " NULL,
                   deleted_at " (t :instant) " NULL)")})

    ;; Test items table without soft delete (hard delete only)
    (db/execute-update!
     db-ctx
     {:raw (str "CREATE TABLE IF NOT EXISTS test_items (
                   id " (t :uuid) " PRIMARY KEY,
                   name VARCHAR(255) NOT NULL,
                   description TEXT,
                   quantity INTEGER NOT NULL DEFAULT 0,
                   price DECIMAL(10,2) NOT NULL,
                   created_at " (t :instant) " NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                   updated_at " (t :instant) " NULL)")})))

(defn with-clean-tables
  "Fixture to clean tables between tests"
  [f]
  (when *db-ctx*
    ;; Clean tables
    (db/execute-update! *db-ctx* {:raw "DELETE FROM test_users"})
    (db/execute-update! *db-ctx* {:raw "DELETE FROM test_items"}))
  (f))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_service"
      (fn [db-ctx]
        (let [logger          (logging-no-op/create-logging-component {})
              error-reporter  (error-reporting-no-op/create-error-reporting-component {})
              schema-provider (schema-repo/create-schema-repository db-ctx admin-config)
              admin-service   (service/create-admin-service db-ctx schema-provider logger error-reporter admin-config)]
          (create-test-tables! db-ctx)
          (alter-var-root #'*db-ctx* (constantly db-ctx))
          (alter-var-root #'*schema-provider* (constantly schema-provider))
          (alter-var-root #'*admin-service* (constantly admin-service))
          (try (f)
               (finally
                 (alter-var-root #'*db-ctx* (constantly nil))
                 (alter-var-root #'*schema-provider* (constantly nil))
                 (alter-var-root #'*admin-service* (constantly nil)))))))))

(use-fixtures :each with-clean-tables)

;; =============================================================================
;; Helper Functions
;; =============================================================================

(defn create-test-user!
  "Create a test user directly in database"
  ([email name]
   (create-test-user! email name true))
  ([email name active]
   (let [user-data {:id (UUID/randomUUID)
                    :email email
                    :name name
                    :password-hash "hash123"
                    :active active
                    :created-at (Instant/now)}]
      ;; Note: H2 doesn't support RETURNING clause, but execute-one! works fine without it
     (db/execute-one! *db-ctx*
                      {:insert-into :test-users
                       :values [user-data]})
     user-data)))

(defn create-test-item!
  "Create a test item directly in database"
  [name quantity price]
  (let [item-data {:id (UUID/randomUUID)
                   :name name
                   :description (str "Description for " name)
                   :quantity quantity
                   :price (bigdec price)
                   :created-at (Instant/now)}]
    ;; Note: H2 doesn't support RETURNING clause, but execute-one! works fine without it
    (db/execute-one! *db-ctx*
                     {:insert-into :test-items
                      :values [item-data]})
    item-data))

;; =============================================================================
;; Schema Provider Integration Tests
;; =============================================================================

(deftest ^:integration schema-provider-integration-test
  (testing "Schema provider with real H2 database"
    (testing "List available entities from allowlist"
      (let [entities (ports/list-available-entities *schema-provider*)]
        (is (= 2 (count entities)))
        (is (contains? (set entities) :test-users))
        (is (contains? (set entities) :test-items))))

    (testing "Get entity config for test-users"
      (let [config (ports/get-entity-config *schema-provider* :test-users)]
        (is (= :test-users (:table-name config)))
        (is (= "Test Users" (:label config)))
        (is (= :id (:primary-key config)))

        ;; Check fields parsed from database
        (let [fields (:fields config)]
          (is (contains? fields :id))
          (is (contains? fields :email))
          (is (contains? fields :name))
          (is (contains? fields :password-hash))
          (is (contains? fields :active))
          (is (contains? fields :created-at))
          (is (contains? fields :deleted-at)))

        ;; Check manual config applied
        (is (= [:email :name :active] (:list-fields config)))
        (is (= [:email :name] (:search-fields config)))
        (is (contains? (:hide-fields config) :password-hash))
        (is (contains? (:readonly-fields config) :id))
        (is (contains? (:readonly-fields config) :created-at))

        ;; Soft delete, as the config says
        (is (true? (:soft-delete config)))))

    (testing "Get entity config for test-items (no soft delete)"
      (let [config (ports/get-entity-config *schema-provider* :test-items)]
        (is (= :test-items (:table-name config)))
        (is (= "Test Items" (:label config)))

        ;; No deleted-at column = hard delete only
        (is (false? (:soft-delete config)))))

    (testing "Validate entity exists"
      (is (true? (ports/validate-entity-exists *schema-provider* :test-users)))
      (is (true? (ports/validate-entity-exists *schema-provider* :test-items)))
      (is (false? (ports/validate-entity-exists *schema-provider* :nonexistent))))

    (testing "Get entity label"
      (is (= "Test Users" (ports/get-entity-label *schema-provider* :test-users)))
      (is (= "Test Items" (ports/get-entity-label *schema-provider* :test-items))))))

;; =============================================================================
;; List Entities Tests (Pagination, Sorting, Search)
;; =============================================================================

(deftest ^:integration list-entities-basic-test
  (testing "List entities with basic options"
    ;; Create test data
    (create-test-user! "alice@example.com" "Alice Smith" true)
    (create-test-user! "bob@example.com" "Bob Jones" true)
    (create-test-user! "charlie@example.com" "Charlie Brown" false)

    (testing "List all users without pagination"
      (let [result (ports/list-entities *admin-service* :test-users {})]
        (is (= 3 (:total-count result)))
        (is (= 3 (count (:records result))))))

    (testing "List with default pagination"
      (let [result (ports/list-entities *admin-service* :test-users {:page 1 :page-size 2})]
        (is (= 3 (:total-count result)))
        (is (= 2 (count (:records result))))
        (is (= 1 (:page-number result)))
        (is (= 2 (:page-size result)))
        (is (= 2 (:total-pages result)))))

    (testing "List with limit/offset"
      (let [result (ports/list-entities *admin-service* :test-users {:limit 2 :offset 1})]
        (is (= 3 (:total-count result)))
        (is (= 2 (count (:records result))))))))

(deftest ^:integration list-entities-sorting-test
  (testing "List entities with sorting"
    ;; Create users in specific order
    (create-test-user! "charlie@example.com" "Charlie" true)
    (create-test-user! "alice@example.com" "Alice" true)
    (create-test-user! "bob@example.com" "Bob" true)

    (testing "Sort by email ascending"
      (let [result (ports/list-entities *admin-service* :test-users {:sort :email :sort-dir :asc})]
        (is (= 3 (count (:records result))))
        (let [emails (mapv :email (:records result))]
          (is (= "alice@example.com" (first emails)))
          (is (= "charlie@example.com" (last emails))))))

    (testing "Sort by email descending"
      (let [result (ports/list-entities *admin-service* :test-users {:sort :email :sort-dir :desc})]
        (is (= 3 (count (:records result))))
        (let [emails (mapv :email (:records result))]
          (is (= "charlie@example.com" (first emails)))
          (is (= "alice@example.com" (last emails))))))

    (testing "Sort by name ascending"
      (let [result (ports/list-entities *admin-service* :test-users {:sort :name :sort-dir :asc})
            names (mapv :name (:records result))]
        (is (= "Alice" (first names)))
        (is (= "Charlie" (last names)))))))

(deftest ^:integration list-entities-default-sort-test
  (testing "an entity with created_at lists newest first"
    (let [t0 (Instant/parse "2026-01-01T00:00:00Z")]
      (doseq [[i email] (map-indexed vector ["old@example.com" "mid@example.com" "new@example.com"])]
        (db/execute-one! *db-ctx*
                         {:insert-into :test-users
                          :values [{:id (UUID/randomUUID) :email email :name email
                                    :password-hash "h" :active true
                                    :created-at (.plusSeconds t0 (* 60 i))}]}))
      (is (= [:created-at :desc]
             ((juxt :default-sort :default-sort-dir) (ports/get-entity-config *schema-provider* :test-users))))
      (let [result (ports/list-entities *admin-service* :test-users {})]
        (is (= ["new@example.com" "mid@example.com" "old@example.com"] (mapv :email (:records result))))
        (is (= [:created-at :desc] ((juxt :sort :sort-dir) result)) "it says which sort it used"))
      (testing "a sort the caller picks without a direction is ascending"
        (is (= "mid@example.com"
               (:email (first (:records (ports/list-entities *admin-service* :test-users {:sort :email})))))))))
  (testing "an explicit :default-sort wins, ascending unless its direction is given"
    (let [provider (schema-repo/create-schema-repository
                    *db-ctx* (assoc-in admin-config [:entities :test-items :default-sort] :name))
          cfg      (ports/get-entity-config provider :test-items)]
      (is (= [:name :asc] ((juxt :default-sort :default-sort-dir) cfg)))))
  (testing "a direction configured alone goes with the derived field"
    (let [provider (schema-repo/create-schema-repository
                    *db-ctx* (assoc-in admin-config [:entities :test-items :default-sort-dir] :asc))]
      (is (= [:created-at :asc]
             ((juxt :default-sort :default-sort-dir) (ports/get-entity-config provider :test-items)))))))

(deftest ^:integration list-entities-search-test
  (testing "List entities with text search"
    ;; Create diverse test data
    (create-test-user! "alice@example.com" "Alice Smith" true)
    (create-test-user! "bob@gmail.com" "Bob Jones" true)
    (create-test-user! "charlie@example.com" "Charlie Brown" true)
    (create-test-user! "david@yahoo.com" "David Wilson" true)

    (testing "Search by email domain"
      (let [result (ports/list-entities *admin-service* :test-users {:search "example.com"})]
        (is (= 2 (:total-count result)))
        (is (= 2 (count (:records result))))))

    (testing "Search by name"
      (let [result (ports/list-entities *admin-service* :test-users {:search "Charlie"})]
        (is (= 1 (:total-count result)))
        (is (= "Charlie Brown" (-> result :records first :name)))))

    (testing "Search matches multiple fields"
      (let [result (ports/list-entities *admin-service* :test-users {:search "Smith"})]
        (is (= 1 (:total-count result)))
        (is (= "alice@example.com" (-> result :records first :email)))))

    (testing "Search with no matches"
      (let [result (ports/list-entities *admin-service* :test-users {:search "nonexistent"})]
        (is (= 0 (:total-count result)))
        (is (= 0 (count (:records result))))))))

(deftest ^:integration list-entities-filters-test
  (testing "List entities with field filters"
    (create-test-user! "alice@example.com" "Alice" true)
    (create-test-user! "bob@example.com" "Bob" false)
    (create-test-user! "charlie@example.com" "Charlie" true)

    (testing "Filter by active = true"
      (let [result (ports/list-entities *admin-service* :test-users {:filters {:active true}})]
        (is (= 2 (:total-count result)))
        (is (every? :active (:records result)))))

    (testing "Filter by active = false"
      (let [result (ports/list-entities *admin-service* :test-users {:filters {:active false}})]
        (is (= 1 (:total-count result)))
        (is (= "Bob" (-> result :records first :name)))))))

(deftest ^:integration list-entities-combined-test
  (testing "List entities with search + sort + pagination"
    ;; Create 10 users
    (doseq [i (range 10)]
      (create-test-user! (str "user" i "@example.com")
                         (str "User " i)
                         (even? i)))

    (testing "Search + sort + pagination"
      (let [result (ports/list-entities *admin-service* :test-users
                                        {:search "example.com"
                                         :sort :email
                                         :sort-dir :asc
                                         :page 1
                                         :page-size 5})]
        (is (= 10 (:total-count result)))
        (is (= 5 (count (:records result))))
        (is (= 1 (:page-number result)))
        (is (= 2 (:total-pages result)))))))

;; =============================================================================
;; Get Entity Tests
;; =============================================================================

(deftest ^:integration get-entity-test
  (testing "Get single entity by ID"
    (let [user (create-test-user! "alice@example.com" "Alice Smith" true)
          user-id (:id user)]

      (testing "Get existing entity"
        (let [retrieved (ports/get-entity *admin-service* :test-users user-id)]
          (is (some? retrieved))
          (is (= user-id (:id retrieved)))
          (is (= "alice@example.com" (:email retrieved)))
          (is (= "Alice Smith" (:name retrieved)))))

      (testing "Get non-existent entity returns nil"
        (let [fake-id (UUID/randomUUID)
              retrieved (ports/get-entity *admin-service* :test-users fake-id)]
          (is (nil? retrieved)))))))

;; =============================================================================
;; Create Entity Tests
;; =============================================================================

(deftest ^:integration create-entity-test
  (testing "Create new entity"
    (let [user-data {:email "newuser@example.com"
                     :name "New User"
                     :password-hash "hash123"
                     :active true}
          created (ports/create-entity *admin-service* :test-users user-data)]

      (testing "Entity created successfully"
        (is (some? created))
        (is (uuid? (:id created)))
        (is (= "newuser@example.com" (:email created)))
        (is (= "New User" (:name created)))
        (is (inst? (:created-at created))))

      (testing "Entity persisted to database"
        (let [retrieved (ports/get-entity *admin-service* :test-users (:id created))]
          (is (some? retrieved))
          (is (= (:id created) (:id retrieved)))))))

  (testing "Create entity removes readonly fields"
    (let [user-data {:id (UUID/randomUUID)  ; Should be ignored
                     :email "test@example.com"
                     :name "Test"
                     :password-hash "hash"
                     :created-at (Instant/now)  ; Should be ignored
                     :active true}
          created (ports/create-entity *admin-service* :test-users user-data)]

      ;; ID and created-at should be auto-generated, not from input
      (is (not= (:id user-data) (:id created)))
      (is (not= (:created-at user-data) (:created-at created)))))

  (testing "Create entity removes hidden fields"
    (let [user-data {:email "hidden-test@example.com"
                     :name "Hidden Test"
                     :password-hash "shouldbeignored"
                     :active true}
          created (ports/create-entity *admin-service* :test-users user-data)]

      (is (some? created)))))

(defn- stored-hash [id]
  (:password-hash (db/execute-one! *db-ctx* {:select [:password-hash] :from [:test-users]
                                             :where [:= :id (str id)]})))

(deftest ^:integration ^:security a-hidden-field-is-never-written
  ;; A crafted form or the JSON API cannot set a password hash (BOU-1151)
  (let [{:keys [id]} (ports/create-entity *admin-service* :test-users
                                          {:email "hidden-write@example.com" :name "Hidden" :active true
                                           :password-hash "attacker-hash"})]
    (testing "on create"
      (is (= "" (stored-hash id))))
    (testing "on update"
      (ports/update-entity *admin-service* :test-users id {:password-hash "attacker-hash" :name "Still"})
      (is (= "" (stored-hash id)))
      (is (= "Still" (:name (ports/get-entity *admin-service* :test-users id)))))
    (testing "on an inline edit, refused as a read-only field is"
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"readonly"
                            (ports/update-entity-field *admin-service* :test-users id :password-hash "attacker-hash")))
      (is (= "" (stored-hash id))))))

;; =============================================================================
;; Update Entity Tests
;; =============================================================================

(deftest ^:integration update-entity-test
  (testing "Update existing entity"
    (let [user (create-test-user! "original@example.com" "Original Name" true)
          user-id (:id user)
          update-data {:name "Updated Name"
                       :active false}
          updated (ports/update-entity *admin-service* :test-users user-id update-data)]

      (testing "Entity updated successfully"
        (is (some? updated))
        (is (= user-id (:id updated)))
        (is (= "Updated Name" (:name updated)))
        (is (false? (:active updated)))
        (is (inst? (:updated-at updated))))

      (testing "Email unchanged"
        (is (= "original@example.com" (:email updated))))

      (testing "Entity persisted to database"
        (let [retrieved (ports/get-entity *admin-service* :test-users user-id)]
          (is (= "Updated Name" (:name retrieved)))
          (is (false? (:active retrieved)))))))

  (testing "Update entity ignores readonly fields"
    (let [user (create-test-user! "readonly@example.com" "Readonly Test" true)
          user-id (:id user)
          original-created-at (:created-at user)
          update-data {:name "New Name"
                       :created-at (Instant/now)}  ; Should be ignored
          updated (ports/update-entity *admin-service* :test-users user-id update-data)]

      ;; created-at should not change (it's readonly)
      (is (= (inst-ms original-created-at) (inst-ms (:created-at updated)))))))

;; =============================================================================
;; Delete Entity Tests
;; =============================================================================

(deftest ^:integration delete-entity-soft-delete-test
  (testing "Soft delete entity (test-users sets :soft-delete true)"
    (let [user (create-test-user! "todelete@example.com" "To Delete" true)
          user-id (:id user)
          deleted? (ports/delete-entity *admin-service* :test-users user-id)]

      (testing "Delete operation successful"
        (is (true? deleted?)))

      (testing "Entity soft-deleted (deleted-at set)"
        (let [query {:select [:*]
                     :from [:test-users]
                     :where [:= :id user-id]}
              record (db/execute-one! *db-ctx* query)]
          (is (some? record))
          ;; Raw read: the type is the driver's, so only check it is set.
          (is (some? (:deleted-at record)))))

      (testing "Entity no longer appears in list"
        (let [result (ports/list-entities *admin-service* :test-users {})]
          (is (= 0 (:total-count result))))))))

(deftest ^:integration a-soft-deleted-record-is-found-and-restored
  ;; BOU-1187
  (let [user    (create-test-user! "restore@example.com" "Restore Me" true)
        id      (:id user)
        deleted #(ports/get-deleted-entity *admin-service* :test-users id)]
    (testing "a live record is not a deleted one"
      (is (nil? (deleted))))
    (ports/delete-entity *admin-service* :test-users id)
    (testing "once deleted: not live, found as deleted, with when"
      (is (nil? (ports/get-entity *admin-service* :test-users id)))
      (is (= "restore@example.com" (:email (deleted))))
      (is (some? (:deleted-at (deleted)))))
    (testing "restored: live again, back in the list, active as the delete left it"
      (let [restored (ports/restore-entity *admin-service* :test-users id)]
        (is (= "restore@example.com" (:email restored)))
        (is (nil? (:deleted-at restored)))
        (is (false? (:active restored))))
      (is (some? (ports/get-entity *admin-service* :test-users id)))
      (is (nil? (deleted)))
      (is (= 1 (:total-count (ports/list-entities *admin-service* :test-users {})))))
    (testing "a live record restores to nil"
      (is (nil? (ports/restore-entity *admin-service* :test-users id))))
    (testing "an entity without soft delete has no deleted records"
      (let [item (create-test-item! "Hard" 1 1.0)]
        (is (nil? (ports/get-deleted-entity *admin-service* :test-items (:id item))))
        (is (nil? (ports/restore-entity *admin-service* :test-items (:id item))))))))

(deftest ^:integration delete-entity-hard-delete-test
  (testing "Hard delete entity (test-items has no deleted-at column)"
    (let [item (create-test-item! "To Delete" 10 9.99)
          item-id (:id item)
          deleted? (ports/delete-entity *admin-service* :test-items item-id)]

      (testing "Delete operation successful"
        (is (true? deleted?)))

      (testing "Entity permanently removed from database"
        (let [query {:select [:*]
                     :from [:test-items]
                     :where [:= :id item-id]}
              record (db/execute-one! *db-ctx* query)]
          (is (nil? record)))))))

(deftest ^:integration delete-nonexistent-entity-test
  (testing "Delete non-existent entity"
    (let [fake-id (UUID/randomUUID)
          deleted? (ports/delete-entity *admin-service* :test-users fake-id)]
      (is (false? deleted?)))))

;; =============================================================================
;; Bulk Delete Tests
;; =============================================================================

(deftest ^:integration bulk-delete-entities-test
  (testing "Bulk delete multiple entities"
    (let [user1 (create-test-user! "bulk1@example.com" "Bulk 1" true)
          user2 (create-test-user! "bulk2@example.com" "Bulk 2" true)
          user3 (create-test-user! "bulk3@example.com" "Bulk 3" true)
          ids [(:id user1) (:id user2) (:id user3)]
          result (ports/bulk-delete-entities *admin-service* :test-users ids)]

      (testing "Bulk delete successful"
        (is (= 3 (:success-count result)))
        (is (= 0 (:failed-count result))))

      (testing "All entities soft-deleted"
        (let [list-result (ports/list-entities *admin-service* :test-users {})]
          (is (= 0 (:total-count list-result)))))))

  (testing "Bulk delete with some non-existent IDs"
    (let [user1 (create-test-user! "exists@example.com" "Exists" true)
          fake-id (UUID/randomUUID)
          ids [(:id user1) fake-id]
          result (ports/bulk-delete-entities *admin-service* :test-users ids)]

      ;; Should delete existing one, fail on non-existent
      (is (= 1 (:success-count result)))
      (is (= 1 (:failed-count result))))))

;; =============================================================================
;; Count Entities Tests
;; =============================================================================

(deftest ^:integration count-entities-test
  (testing "Count entities without filters"
    (create-test-user! "count1@example.com" "Count 1" true)
    (create-test-user! "count2@example.com" "Count 2" false)
    (create-test-user! "count3@example.com" "Count 3" true)

    (let [count (ports/count-entities *admin-service* :test-users {})]
      (is (= 3 count))))

  (testing "Count entities with filters"
    (let [count-active (ports/count-entities *admin-service* :test-users {:active true})]
      (is (= 2 count-active)))

    (let [count-inactive (ports/count-entities *admin-service* :test-users {:active false})]
      (is (= 1 count-inactive)))))

;; =============================================================================
;; Validation Tests
;; =============================================================================

(deftest ^:integration validate-entity-data-test
  (testing "Validation with valid data"
    (let [valid-data {:email "valid@example.com"
                      :name "Valid User"
                      :password-hash "hash123"
                      :active true}
          result (ports/validate-entity-data *admin-service* :test-users valid-data)]

      (is (true? (:valid? result)))
      (is (= valid-data (:data result)))))

  (testing "Validation with missing required fields"
    (let [invalid-data {:email "missing-name@example.com"}
          result (ports/validate-entity-data *admin-service* :test-users invalid-data)]

      (is (map? result))
      (is (contains? result :valid?))))

  (testing "the app's schema refuses a malformed field (BOU-1171)"
    (let [provider (schema-repo/create-schema-repository *db-ctx* admin-config
                                                         {:test-users [:map [:email [:re #".+@.+\..+"]]]})
          svc      (service/create-admin-service *db-ctx* provider nil nil admin-config)
          result   (ports/validate-entity-data svc :test-users {:email "nope" :name "N" :password-hash "h"})]
      (is (false? (:valid? result)))
      (is (= [:email] (keys (:errors result))))
      (is (re-find #"^Should match" (first (get-in result [:errors :email]))))
      (testing "and an inline edit of one field"
        (let [id (:id (ports/create-entity svc :test-users {:email "x@y.nl" :name "N" :password-hash "h" :active true}))]
          (is (= :validation-error (:type (ex-data (try (ports/update-entity-field svc :test-users id :email "nope")
                                                        (catch clojure.lang.ExceptionInfo e e))))))))
      (testing "a hidden field is not checked"
        (let [cfg (assoc-in admin-config [:entities :test-users :hide-fields] #{:email})
              p   (schema-repo/create-schema-repository *db-ctx* cfg {:test-users [:map [:email [:re #".+@.+"]]]})
              s   (service/create-admin-service *db-ctx* p nil nil cfg)]
          (is (not (contains? (:errors (ports/validate-entity-data s :test-users {:email "nope" :name "N"})) :email)))))
      (is (true? (:valid? (ports/validate-entity-data svc :test-users
                                                      {:email "a@b.nl" :name "N" :password-hash "h"}))))))

  (testing "Boolean fields pass validation when absent"
    ;; Unchecked checkbox submits no value — boolean fields default to false
    (let [data {:email "bool-test@example.com"
                :name "Bool Test"
                :password-hash "hash123"}
          result (ports/validate-entity-data *admin-service* :test-users data)]
      (is (true? (:valid? result))
          "active (boolean, required) should not cause validation error when absent"))))

;; The form posts "" for an unset select; values read back may be keywords.
(deftest ^:unit an-enum-value-is-checked-against-its-options
  (let [field {:type :enum :options [[:gold "Gold"] [:silver "Silver"]]}
        not-an-option? #'service/not-an-option?]
    (is (not-an-option? field "platinum"))
    (is (not (not-an-option? field "gold")))
    (is (not (not-an-option? field :gold)))
    (is (not (not-an-option? field nil)))
    (is (not (not-an-option? field "")))
    (is (not (not-an-option? {:type :enum} "anything")) "no options, nothing to check")
    (is (not (not-an-option? {:type :string :options [[:a "A"]]} "b")))))

;; =============================================================================
;; resolve-query-config Unit Tests (private fn)
;; =============================================================================

(def ^:private resolve-query-config #'service/resolve-query-config)

(deftest ^:unit resolve-query-config-no-overrides-test
  (testing "Without query-overrides, returns table-name as from and [:*] as select"
    (let [config {:table-name :products}
          result (resolve-query-config config)]
      (is (= [:products] (:from-clause result)))
      (is (= [:*] (:select-clause result)))
      (is (nil? (:join-clause result)))
      (is (= {} (:field-aliases result))))))

(deftest ^:unit resolve-query-config-simple-overrides-test
  (testing "With query-overrides but no split-table, uses overrides as-is"
    (let [config {:table-name :products
                  :query-overrides {:from [[:products :p]]
                                    :select [:p.id :p.name]}}
          result (resolve-query-config config)]
      (is (= [[:products :p]] (:from-clause result)))
      (is (= [:p.id :p.name] (:select-clause result))))))

(deftest ^:unit resolve-query-config-split-table-expands-select-test
  (testing "Split-table config auto-expands SELECT for missing fields"
    (let [config {:table-name :auth-users
                  :split-table-update {:secondary-table :user-profiles
                                       :secondary-fields #{:bio :avatar-url}
                                       :join-column :user-id}
                  :query-overrides {:from [[:auth-users :a]]
                                    :select [:a.id :a.email]
                                    :join [[:user-profiles :p] [:= :a.id :p.user-id]]}
                  :fields {:id {:type :uuid}
                           :email {:type :string}
                           :bio {:type :text}
                           :avatar-url {:type :string}}}
          result (resolve-query-config config)]
      ;; Original select columns preserved
      (is (some #{:a.id} (:select-clause result)))
      (is (some #{:a.email} (:select-clause result)))
      ;; Secondary fields use join table alias :p, primary fields use :from alias :a
      (is (some #{:p.bio} (:select-clause result))
          "Secondary field :bio should use join table alias :p")
      (is (some #{:p.avatar_url} (:select-clause result))
          "Secondary field :avatar-url should use join table alias :p (snake_case in SQL)"))))

(deftest ^:unit resolve-query-config-split-table-no-duplicate-test
  (testing "Fields already in explicit select are not duplicated"
    (let [config {:table-name :auth-users
                  :split-table-update {:secondary-table :user-profiles
                                       :secondary-fields #{:bio}
                                       :join-column :user-id}
                  :query-overrides {:from [[:auth-users :a]]
                                    :select [:a.id :a.email :p.bio]
                                    :join [[:user-profiles :p] [:= :a.id :p.user-id]]}
                  :fields {:id {:type :uuid}
                           :email {:type :string}
                           :bio {:type :text}}}
          result (resolve-query-config config)]
      ;; :bio already in select as :p.bio — should not appear twice
      (is (= 1 (count (filter #(= :bio (keyword (last (str/split (name %) #"\."))))
                              (:select-clause result))))
          "bio should appear exactly once in select"))))

(deftest ^:unit a-missing-reference-names-the-field-the-platform-found
  ;; PostgreSQL names the column only in a Detail its message no longer carries
  ;; (BOU-626); the platform still read it, and says so in :field.
  (let [driver (java.sql.SQLException. "ERROR: insert or update on table \"lines\" violates foreign key constraint \"lines_invoice_id_fkey\"" "23503")
        e      (ex-info "A referenced record does not exist" {:type :conflict :constraint :foreign-key :field :invoice-id} driver)]
    (is (= {:type :validation-error :field :invoice-id :errors {:invoice-id ["No such record"]}}
           (ex-data (#'service/foreign-key-violation e))))))

(deftest ^:unit a-not-null-names-the-field-the-platform-found
  ;; The driver's text may be redacted out of the chain (BOU-628); the
  ;; platform's :field is what names the field.
  (let [driver (java.sql.SQLException. "Integrity constraint violated (SQLState 23502, field number)" "23502")
        e      (ex-info "Database update failed" {:type :database-error :constraint :not-null :field :number} driver)]
    (is (= {:type :validation-error :field :number :errors {:number ["Field is required"]}}
           (ex-data (#'service/not-null-violation e))))))

(deftest ^:unit a-field-read-only-by-its-own-config-is-not-written
  ;; Its checkbox is disabled, but the hidden "false" beside it still posts.
  (is (= {:name "n"}
         (#'service/writable-data {:readonly-fields #{:created-at}
                                   :fields          {:verified {:type :boolean :readonly true}
                                                     :name     {:type :string}}}
                                  {:id 1 :name "n" :verified false :created-at "t"}))))

(deftest ^:integration ^:security the-search-never-runs-on-a-field-the-entity-does-not-show
  ;; A config changed after the build can name a hidden or write-only field
  ;; in :search-fields; searched, its value could be guessed (BOU-1146)
  (let [cfg   {:search-fields [:email :mfa-secret :signing-key]
               :hide-fields #{:mfa-secret}
               :write-only-fields #{:signing-key}
               :fields {:email {:type :string} :mfa-secret {:type :string} :signing-key {:type :string}}}
        where (str (#'service/list-where (h2/new-adapter) cfg {:field-aliases {}} {:search "x"}))]
    (is (str/includes? where "email"))
    (is (not (re-find #"mfa|signing" where)))))
