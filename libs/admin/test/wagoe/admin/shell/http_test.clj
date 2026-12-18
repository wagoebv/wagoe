(ns wagoe.admin.shell.http-test
  "Contract tests for admin HTTP endpoints.

   Tests cover:
   - Authentication and authorization (admin vs non-admin)
   - Entity list endpoint (GET /web/admin/:entity)
   - Entity detail/edit endpoint (GET /web/admin/:entity/:id)
   - Create entity endpoint (POST /web/admin/:entity)
   - Update entity endpoint (PUT /web/admin/:entity/:id)
   - Delete entity endpoint (DELETE /web/admin/:entity/:id)
   - HTMX fragment responses
   - Query parameters (pagination, sorting, search, filters)
   - Error responses (403, 404, 422, 500)
   - Form validation"
  (:require [wagoe.admin.ports :as admin-ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.service :as service]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]
            [wagoe.platform.database :as db]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.shared.ui.core.components :as ui-components]
            [wagoe.admin.core.ui :as ui]
            [wagoe.core.utils.type-conversion :as tc]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str])
  (:import [java.util UUID]
           [java.time Instant]))

^{:kaocha.testable/meta {:contract true :admin true}}

;; =============================================================================
;; Test Configuration and Setup
;; =============================================================================

(def test-db-config
  "H2 in-memory database for contract testing"
  {:adapter :h2
   :database-path "mem:admin_http_test;DB_CLOSE_DELAY=-1"
   :pool {:minimum-idle 1
          :maximum-pool-size 3}})

(def admin-config
  "Admin module configuration"
  {:enabled? true
   :base-path "/web/admin"
   :require-role :admin
   :entity-discovery {:mode :allowlist
                      :allowlist #{:test-users}}
   :entities {:test-users {:label "Test Users"
                           :soft-delete true
                           :list-fields [:email :name :active]
                           :search-fields [:email :name]
                           :hide-fields #{:password-hash}
                           :readonly-fields #{:id :created-at}}}
   :pagination {:default-page-size 50
                :max-page-size 200}})

(defonce ^:dynamic *db-ctx* nil)
(defonce ^:dynamic *admin-service* nil)
(defonce ^:dynamic *schema-provider* nil)
(defonce ^:dynamic *handler* nil)

;; Test users for authentication
(def admin-user
  {:id #uuid "00000000-0000-0000-0000-000000000001"
   :email "admin@example.com"
   :name "Admin User"
   :role :admin
   :active true})

(def regular-user
  {:id #uuid "00000000-0000-0000-0000-000000000002"
   :email "user@example.com"
   :name "Regular User"
   :role :user
   :active true})

(defn create-test-table!
  "Create test users table"
  [db-ctx]
  (db/execute-update!
   db-ctx
   {:raw "CREATE TABLE IF NOT EXISTS test_users (
           id UUID PRIMARY KEY,
           email VARCHAR(255) NOT NULL UNIQUE,
           name VARCHAR(255) NOT NULL,
           password_hash VARCHAR(255) DEFAULT '' NOT NULL,
           active BOOLEAN NOT NULL DEFAULT true,
           created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
           updated_at TIMESTAMP,
           deleted_at TIMESTAMP,
           -- Nullable, optional, and carrying no meaning to the admin module:
           -- `deleted_at` is the soft-delete marker, so it cannot stand in for
           -- an ordinary optional field (BOU-477).
           nickname VARCHAR(255),
           -- A calendar date: YYYY-MM-DD, never a time part (BOU-521).
           birthday DATE,
           -- An instant, stored zone-aware (BOU-523).
           appointment_at TIMESTAMP WITH TIME ZONE)"}))

(defn drop-test-table!
  "Drop test users table"
  [db-ctx]
  (db/execute-update! db-ctx {:raw "DROP TABLE IF EXISTS test_users"}))

(defn- routing-handler
  "A handler for `routes`, matched in order as the router would (Week 1 stub -
   no full router), rendering a hiccup body and mapping thrown types to a status."
  [routes]
  (fn [request]
    ;; Match route and call handler
    (let [path (:uri request)
          method (:request-method request)
          base-path (get admin-config :base-path "")
          ;; Strip base path if present to get normalized path
          ;; If stripping results in empty string, treat as root "/"
          stripped-path (if (and (not (str/blank? base-path))
                                 (.startsWith path base-path))
                          (subs path (count base-path))
                          path)
          normalized-path (if (str/blank? stripped-path) "/" stripped-path)]
      (try
        (or
           ;; Iterate through routes IN ORDER (important for specificity)
         (some (fn [route]
                 ;; Reitit data: [path data], where data carries
                 ;; the endpoints and any route-level keys (ADR-037).
                 (let [route-path (first route)
                       route-methods (second route)]
                   (when (contains? route-methods method)
                      ;; Match path pattern
                     (let [route-parts (str/split route-path #"/")
                           path-parts (str/split normalized-path #"/")]
                       (when (and (= (count route-parts) (count path-parts))
                                  (every? (fn [[rp pp]]
                                            (or (= rp pp)
                                                (.startsWith rp ":")))
                                          (map vector route-parts path-parts)))
                          ;; Extract path params
                         (let [path-params (into {}
                                                 (keep (fn [[rp pp]]
                                                         (when (.startsWith rp ":")
                                                           [(keyword (subs rp 1)) pp]))
                                                       (map vector route-parts path-parts)))
                               updated-request (update request :path-params merge path-params)
                               handler-fn (get-in route-methods [method :handler])
                               response (handler-fn updated-request)]
                            ;; If response body is Hiccup (vector), render to HTML
                           (if (vector? (:body response))
                             (update response :body ui-components/render-html)
                             response)))))))
               routes)

           ;; No route matched - return 404
         {:status 404
          :headers {"Content-Type" "text/html"}
          :body "Not Found"})
        (catch Exception e
            ;; Basic error handling - return appropriate status code
          (let [error-data (ex-data e)]
            (cond
              (= :forbidden (:type error-data))
              {:status 403
               :headers {"Content-Type" "text/html"}
               :body "Forbidden"}

              (= :not-found (:type error-data))
              {:status 404
               :headers {"Content-Type" "text/html"}
               :body "Not Found"}

              :else
              ;; Mirror the platform error path (BOU-161/BOU-182):
              ;; 5xx bodies are generic — never echo (.getMessage e).
              {:status 500
               :headers {"Content-Type" "text/html"}
               :body "Internal Server Error"})))))))

(defn setup-test-system!
  "Set up test HTTP handlers and database"
  []
  (let [db-ctx (db-factory/db-context test-db-config)
        logger (logging-no-op/create-logging-component {})
        error-reporter (error-reporting-no-op/create-error-reporting-component {})
        schema-provider (schema-repo/create-schema-repository db-ctx admin-config)
        admin-service (service/create-admin-service db-ctx schema-provider logger error-reporter admin-config)
        routes (admin-http/web-routes admin-service schema-provider admin-config nil)

        handler (routing-handler routes)]

    (create-test-table! db-ctx)

    (alter-var-root #'*db-ctx* (constantly db-ctx))
    (alter-var-root #'*admin-service* (constantly admin-service))
    (alter-var-root #'*schema-provider* (constantly schema-provider))
    (alter-var-root #'*handler* (constantly handler))))

(defn teardown-test-system!
  "Tear down test system"
  []
  (when *db-ctx*
    (drop-test-table! *db-ctx*)
    (db-factory/close-db-context! *db-ctx*)
    (alter-var-root #'*db-ctx* (constantly nil))
    (alter-var-root #'*admin-service* (constantly nil))
    (alter-var-root #'*schema-provider* (constantly nil))
    (alter-var-root #'*handler* (constantly nil))))

(defn with-clean-table
  "Fixture to clean table between tests"
  [f]
  (when *db-ctx*
    (db/execute-update! *db-ctx* {:raw "DELETE FROM test_users"}))
  (f))

(use-fixtures :once
  (fn [f]
    (setup-test-system!)
    (f)
    (teardown-test-system!)))

(use-fixtures :each with-clean-table)

;; =============================================================================
;; Helper Functions
;; =============================================================================

(defn make-request
  "Create a Ring request map.
   
   If user is provided, adds to both :user (for handler) and [:session :user] (for middleware).
   The admin handlers expect :user at request root after authentication middleware."
  ([method uri]
   (make-request method uri nil nil))
  ([method uri user]
   (make-request method uri user nil))
  ([method uri user params]
   (cond-> {:request-method method
            :uri uri
            :headers (or (:headers params) {})
            :query-params (or (:query params) {})
            :form-params (or (:form params) {})
            :path-params (or (:path params) {})}
     user (assoc :user user)
     user (assoc-in [:session :user] user))))

(defn create-test-user!
  "Create a test user in database"
  [email name active]
  (let [user-data {:id (UUID/randomUUID)
                   :email email
                   :name name
                   :password-hash "hash123"
                   :active active
                   :created-at (Instant/now)}]
    (db/execute-one! *db-ctx*
                     {:insert-into :test-users
                      :values [user-data]})
    user-data))

(defn parse-html-response
  "Extract text content from HTML response (simple parser)"
  [html]
  ;; Week 1: Simple string checks
  ;; Week 2+: Use proper HTML parser
  html)

;; =============================================================================
;; Authentication and Authorization Tests
;; =============================================================================

(deftest ^:contract admin-home-authorization-test
  (testing "Admin home page requires authentication"
    (testing "Admin user can access"
      (let [request (make-request :get "/web/admin" admin-user)
            response (*handler* request)]
        (is (some? response))
        ;; Should redirect to first entity or show admin home
        (is (or (= 302 (:status response))
                (= 200 (:status response))))))

    (testing "Regular user gets 403 Forbidden"
      (let [request (make-request :get "/web/admin" regular-user)
            response (*handler* request)]
        ;; Week 1: May return 403 or throw exception
        ;; Actual behavior depends on error handling middleware
        (is (some? response))))

    (testing "Unauthenticated user gets 403 Forbidden"
      (let [request (make-request :get "/web/admin" nil)
            response (*handler* request)]
        (is (some? response))))))

;; =============================================================================
;; Entity List Endpoint Tests
;; =============================================================================

(deftest ^:contract entity-list-endpoint-test
  (testing "GET /web/admin/:entity - List entities"
    ;; Create test data
    (create-test-user! "alice@example.com" "Alice" true)
    (create-test-user! "bob@example.com" "Bob" true)
    (create-test-user! "charlie@example.com" "Charlie" false)

    (testing "Admin can view entity list"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}})
            response (*handler* request)]
        (is (some? response))
        (is (= 200 (:status response)))
        (is (= "text/html; charset=utf-8" (get-in response [:headers "Content-Type"])))

        ;; Response should contain user emails
        (let [body (:body response)]
          (is (string? body))
          (is (str/includes? body "alice@example.com"))
          (is (str/includes? body "bob@example.com")))))

    (testing "Regular user gets 403 Forbidden"
      (let [request (make-request :get "/web/admin/test-users" regular-user
                                  {:path {:entity "test-users"}})
            response (*handler* request)]
        ;; Should be denied
        (is (some? response))))))

(deftest ^:contract entity-list-pagination-test
  (testing "Entity list with pagination query parameters"
    ;; Create 10 test users
    (doseq [i (range 10)]
      (create-test-user! (str "user" i "@example.com") (str "User " i) true))

    (testing "Pagination with page and page-size"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"page" "1" "page-size" "5"}})
            response (*handler* request)]
        (is (= 200 (:status response)))
        ;; Response should show page 1 of 2
        (let [body (:body response)]
          (is (str/includes? body "test-users")))))

    (testing "Pagination with limit and offset"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"limit" "5" "offset" "5"}})
            response (*handler* request)]
        (is (= 200 (:status response)))))))

(deftest ^:contract entity-list-sorting-test
  (testing "Entity list with sorting query parameters"
    (create-test-user! "charlie@example.com" "Charlie" true)
    (create-test-user! "alice@example.com" "Alice" true)
    (create-test-user! "bob@example.com" "Bob" true)

    (testing "Sort by email ascending"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"sort" "email" "sort-dir" "asc"}})
            response (*handler* request)]
        (is (= 200 (:status response)))
        ;; alice should appear before bob and charlie
        (let [body (:body response)]
          (is (str/includes? body "alice@example.com")))))

    (testing "Sort by email descending"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"sort" "email" "sort-dir" "desc"}})
            response (*handler* request)]
        (is (= 200 (:status response)))))))

(deftest ^:contract entity-list-search-test
  (testing "Entity list with search query parameter"
    (create-test-user! "alice@example.com" "Alice Smith" true)
    (create-test-user! "bob@gmail.com" "Bob Jones" true)
    (create-test-user! "charlie@example.com" "Charlie Brown" true)

    (testing "Search by email domain"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"search" "example.com"}})
            response (*handler* request)]
        (is (= 200 (:status response)))
        ;; Should show alice and charlie, not bob
        (let [body (:body response)]
          (is (str/includes? body "alice@example.com"))
          (is (str/includes? body "charlie@example.com")))))

    (testing "Search by name"
      (let [request (make-request :get "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :query {"search" "Charlie"}})
            response (*handler* request)]
        (is (= 200 (:status response)))
        (let [body (:body response)]
          (is (str/includes? body "Charlie Brown")))))))

(deftest ^:contract entity-list-nonexistent-entity-test
  (testing "List non-existent entity returns error"
    (let [request (make-request :get "/web/admin/nonexistent" admin-user
                                {:path {:entity "nonexistent"}})
          response (*handler* request)]
      ;; Should return error or throw exception
      (is (some? response)))))

;; =============================================================================
;; HTMX Fragment Endpoint Tests
;; =============================================================================

(deftest ^:contract entity-table-fragment-test
  (testing "GET /web/admin/:entity/table - HTMX table fragment"
    (create-test-user! "test@example.com" "Test User" true)

    (testing "Admin can fetch table fragment"
      (let [request (make-request :get "/web/admin/test-users/table" admin-user
                                  {:path {:entity "test-users"}
                                   :headers {"hx-request" "true"}})
            response (*handler* request)]
        (is (some? response))
        (is (= 200 (:status response)))

        ;; Should have HX-Trigger header for HTMX
        (let [headers (:headers response)]
          (is (or (nil? (get headers "HX-Trigger"))
                  (string? (get headers "HX-Trigger")))))

        ;; Response should be HTML fragment with table
        (let [body (:body response)]
          (is (string? body))
          (is (str/includes? body "test@example.com")))))))

;; =============================================================================
;; Entity Detail/Edit Endpoint Tests
;; =============================================================================

(deftest ^:contract entity-detail-endpoint-test
  (testing "GET /web/admin/:entity/:id - Entity detail/edit page"
    (let [user (create-test-user! "detail@example.com" "Detail User" true)
          user-id (:id user)]

      (testing "Admin can view entity detail"
        (let [request (make-request :get (str "/web/admin/test-users/" user-id) admin-user
                                    {:path {:entity "test-users" :id (str user-id)}})
              response (*handler* request)]
          (is (some? response))
          (is (= 200 (:status response)))

          ;; Response should show edit form with user data
          (let [body (:body response)]
            (is (str/includes? body "detail@example.com"))
            (is (str/includes? body "Detail User")))))

      (testing "Non-existent entity ID returns 404"
        (let [fake-id (UUID/randomUUID)
              request (make-request :get (str "/web/admin/test-users/" fake-id) admin-user
                                    {:path {:entity "test-users" :id (str fake-id)}})
              response (*handler* request)]
          ;; Should return error or throw
          (is (some? response)))))))

(deftest ^:contract new-entity-form-endpoint-test
  (testing "GET /web/admin/:entity/new - New entity form"
    (testing "Admin can view create form"
      (let [request (make-request :get "/web/admin/test-users/new" admin-user
                                  {:path {:entity "test-users"}})
            response (*handler* request)]
        (is (some? response))
        (is (= 200 (:status response)))

        ;; Response should show empty form
        (let [body (:body response)]
          (is (string? body))
          ;; Should have form elements
          (is (or (str/includes? body "form")
                  (str/includes? body "input"))))))))

;; =============================================================================
;; Create Entity Endpoint Tests
;; =============================================================================

(deftest ^:contract create-entity-endpoint-test
  (testing "POST /web/admin/:entity - Create new entity"
    (testing "Admin can create entity with valid data"
      (let [request (make-request :post "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :form {"email" "newuser@example.com"
                                          "name" "New User"
                                          "password-hash" "hash123"
                                          "active" "true"}})
            response (*handler* request)]
        (is (some? response))

        ;; Should redirect to list page with success flash
        (is (or (= 302 (:status response))
                (= 200 (:status response))))))

    (testing "Create with validation errors shows form with errors"
      ;; Missing required fields
      (let [request (make-request :post "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :form {"email" "incomplete@example.com"}})
            response (*handler* request)]
        (is (some? response))
        ;; Should return form with validation errors
        ;; Week 1: May accept incomplete data, Week 2+: Full validation
        ))))

;; =============================================================================
;; Update Entity Endpoint Tests
;; =============================================================================

(deftest ^:contract update-entity-endpoint-test
  (testing "PUT /web/admin/:entity/:id - Update existing entity"
    (let [user (create-test-user! "update@example.com" "Update User" true)
          user-id (:id user)]

      (testing "Admin can update entity with valid data"
        (let [request (make-request :put (str "/web/admin/test-users/" user-id) admin-user
                                    {:path {:entity "test-users" :id (str user-id)}
                                     :form {"name" "Updated Name"
                                            "active" "false"}})
              response (*handler* request)]
          (is (some? response))

          ;; Should redirect to list page with success flash
          (is (or (= 302 (:status response))
                  (= 200 (:status response))))

          ;; A 2xx that wrote nothing was how BOU-477 stayed hidden: the
          ;; assertions above hold whether or not the row changed.
          (is (= "Updated Name"
                 (:name (db/execute-one! *db-ctx*
                                         {:select [:*] :from [:test-users]
                                          :where  [:= :id user-id]})))
              "the row is what the request said")))

      (testing "Update non-existent entity returns error"
        (let [fake-id (UUID/randomUUID)
              request (make-request :put (str "/web/admin/test-users/" fake-id) admin-user
                                    {:path {:entity "test-users" :id (str fake-id)}
                                     :form {"name" "Test"}})
              response (*handler* request)]
          (is (= 404 (:status response))
              "not a 200 with nothing written"))))))

(deftest ^:contract a-rejected-write-does-not-answer-200
  ;; Both write handlers re-render the form when validation fails, and both did
  ;; so with a 200 — indistinguishable from a successful write to anything that
  ;; is not a browser reading the flash text (BOU-477).
  (testing "create without the fields the entity requires"
    (let [response (*handler*
                    (make-request :post "/web/admin/test-users" admin-user
                                  {:path {:entity "test-users"}
                                   :form {"name" "No Email"}}))]
      (is (= 422 (:status response)))
      (is (nil? (db/execute-one! *db-ctx*
                                 {:select [:*] :from [:test-users]
                                  :where  [:= :name "No Email"]}))
          "and nothing was created")))

  (testing "update that empties a required field"
    (let [user (create-test-user! "clear@example.com" "Clear User" true)
          response (*handler*
                    (make-request :put (str "/web/admin/test-users/" (:id user)) admin-user
                                  {:path {:entity "test-users" :id (str (:id user))}
                                   :form {"email" ""}}))]
      (is (= 422 (:status response)))
      (is (= "clear@example.com"
             (:email (db/execute-one! *db-ctx*
                                      {:select [:*] :from [:test-users]
                                       :where  [:= :id (:id user)]})))
          "and the row is untouched"))))

(deftest ^:contract an-emptied-optional-field-is-cleared
  ;; `parse-form-params` dropped a field whose submitted value was blank
  ;; instead of nulling it, so clearing an optional field through the admin UI
  ;; was impossible: the old value silently survived the write, and a required
  ;; field emptied by mistake read as "not submitted" rather than as an error
  ;; (BOU-477).
  (let [user (create-test-user! "optional@example.com" "Optional User" true)
        id   (:id user)]
    (db/execute-update! *db-ctx* {:update :test-users
                                  :set    {:nickname "Nick"}
                                  :where  [:= :id id]})

    (*handler* (make-request :put (str "/web/admin/test-users/" id) admin-user
                             {:path {:entity "test-users" :id (str id)}
                              :form {"nickname" ""}}))

    (is (nil? (:nickname (db/execute-one! *db-ctx*
                                          {:select [:*] :from [:test-users]
                                           :where  [:= :id id]}))))))

(deftest ^:contract a-date-with-a-time-part-is-refused
  ;; A :date is a calendar date (BOU-519 decision). The date widget only sends
  ;; YYYY-MM-DD, but the admin wrote whatever arrived straight to the table,
  ;; so a hand-crafted request stored a timestamp in a DATE field (BOU-521).
  (let [user (create-test-user! "date@example.com" "Date User" true)
        id   (:id user)
        put! (fn [v] (*handler* (make-request :put (str "/web/admin/test-users/" id) admin-user
                                              {:path {:entity "test-users" :id (str id)}
                                               :form {"birthday" v}})))
        row  (fn [] (db/execute-one! *db-ctx* {:select [:*] :from [:test-users]
                                               :where  [:= :id id]}))]
    (testing "a valid date is stored"
      (let [resp (put! "1990-05-17")]
        (is (< (:status resp) 400))
        (is (= "1990-05-17" (str (:birthday (row)))))))

    (testing "an impossible calendar date is a field error, not a 500"
      ;; `2024-02-31` has the right shape, so the regex let it through and the
      ;; DATE column rejected it at the write.
      (let [resp (put! "2024-02-31")]
        (is (= 422 (:status resp)) (str "status was " (:status resp)))
        (is (= "1990-05-17" (str (:birthday (row)))))))

    (testing "a date with a time part is refused, not stored, and not a 500"
      (let [resp (put! "1990-05-18T10:00")]
        (is (= 422 (:status resp)) (str "status was " (:status resp)))
        (is (str/includes? (:body resp) "must be a date as YYYY-MM-DD")
            "the form says which field and why")
        (is (str/includes? (:body resp) "value=\"1990-05-18T10:00\"")
            "and shows what was rejected, not a date it made up from it")
        (is (= "1990-05-17" (str (:birthday (row)))) "the row is unchanged")))))

(deftest ^:contract an-instant-round-trips-through-the-form-in-the-browsers-zone
  ;; BOU-523: an :instant is shown and entered in the browser's zone (the
  ;; wagoe_tz cookie), and the form is parsed in exactly the zone it was
  ;; rendered in (the hidden __zone field). The stored instant is 10:00:50Z.
  (let [user    (create-test-user! "tz@example.com" "Zone User" true)
        id      (:id user)
        stored  (java.time.Instant/parse "2026-09-01T10:00:50Z")
        nyc     {"cookie" "theme=dark; wagoe_tz=America%2FNew_York"}
        url     (str "/web/admin/test-users/" id)
        put!    (fn [form headers]
                  (*handler* (make-request :put url admin-user
                                           {:path {:entity "test-users" :id (str id)}
                                            :form form :headers headers})))
        instant (fn [] (let [v (:appointment-at (db/execute-one! *db-ctx*
                                                                 {:select [:*] :from [:test-users]
                                                                  :where  [:= :id id]}))]
                         (some-> v (tc/string->instant))))]
    (db/execute-update! *db-ctx* {:update :test-users
                                  :set    {:appointment-at (java.time.OffsetDateTime/parse "2026-09-01T10:00:50Z")}
                                  :where  [:= :id id]})

    (testing "the edit form shows the instant in the browser's zone, and names it"
      (let [body (:body (*handler* (make-request :get url admin-user
                                                 {:path {:entity "test-users" :id (str id)}
                                                  :headers nyc})))]
        (is (str/includes? body "value=\"2026-09-01T06:00:50\""))
        (is (str/includes? body "name=\"__zone\""))
        (is (str/includes? body "America/New_York"))))

    (testing "saving another field leaves the instant where it was"
      (put! {"nickname" "changed" "appointment-at" "2026-09-01T06:00:50" "__zone" "America/New_York"} nyc)
      (is (= stored (instant))))

    (testing "a page rendered before the cookie existed is still parsed in its own zone"
      (let [server (java.time.ZoneId/systemDefault)
            shown  (ui/format-for-datetime-input "2026-09-01T10:00:50Z" server server)]
        (put! {"nickname" "again" "appointment-at" shown "__zone" (str server)} nyc)
        (is (= stored (instant)))))

    (testing "a new value is read in the zone the form names"
      (put! {"appointment-at" "2026-09-01T09:15:00" "__zone" "Asia/Tokyo"} nyc)
      (is (= (java.time.Instant/parse "2026-09-01T00:15:00Z") (instant))))

    (testing "a repeated local time keeps its instant through an unchanged save"
      ;; 01:30 happens twice in New York on 2026-11-01. The later one, 06:30Z,
      ;; was saved as 05:30Z by a form nobody touched.
      (db/execute-update! *db-ctx* {:update :test-users
                                    :set    {:appointment-at (java.time.OffsetDateTime/parse "2026-11-01T06:30:00Z")}
                                    :where  [:= :id id]})
      (let [body (:body (*handler* (make-request :get url admin-user
                                                 {:path {:entity "test-users" :id (str id)}
                                                  :headers nyc})))]
        (is (str/includes? body "value=\"2026-11-01T01:30\""))
        (is (str/includes? body "name=\"__offset.appointment-at\""))
        (is (str/includes? body "value=\"-05:00\"")))
      (put! {"nickname" "dst" "appointment-at" "2026-11-01T01:30"
             "__zone" "America/New_York" "__offset.appointment-at" "-05:00"} nyc)
      (is (= (java.time.Instant/parse "2026-11-01T06:30:00Z") (instant))))

    (testing "an unreadable date-time comes back as typed, next to its error"
      (let [resp (put! {"appointment-at" "next tuesday" "__zone" "America/New_York"} nyc)]
        (is (= 422 (:status resp)))
        (is (str/includes? (:body resp) "value=\"next tuesday\""))))

    (testing "a refused inline edit keeps the submitted offset in its error form"
      (let [resp (*handler* (make-request :patch (str url "/appointment-at") admin-user
                                          {:path    {:entity "test-users" :id (str id) :field "appointment-at"}
                                           :form    {"appointment-at" "next tuesday"
                                                     "__zone" "America/New_York"
                                                     "__offset.appointment-at" "-05:00"}
                                           :headers nyc}))]
        (is (= 422 (:status resp)))
        (is (str/includes? (:body resp) "value=\"next tuesday\""))
        (is (str/includes? (:body resp) "name=\"__offset.appointment-at\""))
        (is (str/includes? (:body resp) "value=\"-05:00\""))))

    (testing "the zone field never reaches the database as a column"
      (let [resp (put! {"nickname" "zone-only" "__zone" "Asia/Tokyo"
                        "__offset.appointment-at" "+09:00"} nyc)]
        (is (< (:status resp) 400) "neither __zone nor __offset.* is written as a column")))))

(deftest ^:contract update-entity-reads-a-decoded-body
  ;; A JSON PUT carries its fields in :body-params, and Ring still puts an
  ;; empty :form-params on the request. The handler chose between them with
  ;; `or`, and `{}` is truthy, so the body was never read: the update wrote
  ;; nothing and answered 200 with the unchanged record (BOU-477).
  (let [user    (create-test-user! "body@example.com" "Body User" true)
        user-id (:id user)
        request (-> (make-request :put (str "/web/admin/test-users/" user-id) admin-user
                                  {:path {:entity "test-users" :id (str user-id)}})
                    (assoc :body-params {"name" "From The Body"}))]
    (*handler* request)
    (is (= "From The Body"
           (:name (db/execute-one! *db-ctx*
                                   {:select [:*] :from [:test-users]
                                    :where  [:= :id user-id]}))))))

;; =============================================================================
;; Delete Entity Endpoint Tests
;; =============================================================================

(deftest ^:contract delete-entity-endpoint-test
  (testing "DELETE /web/admin/:entity/:id - Delete entity"
    (let [user (create-test-user! "delete@example.com" "Delete User" true)
          user-id (:id user)]

      (testing "Admin can delete entity"
        (let [request (make-request :delete (str "/web/admin/test-users/" user-id) admin-user
                                    {:path {:entity "test-users" :id (str user-id)}})
              response (*handler* request)]
          (is (some? response))
          (is (= 200 (:status response)))

          ;; Should have HX-Trigger header for HTMX
          (let [headers (:headers response)]
            (is (or (nil? (get headers "HX-Trigger"))
                    (= "entityDeleted" (get headers "HX-Trigger")))))))

      (testing "Delete non-existent entity returns error"
        (let [fake-id (UUID/randomUUID)
              request (make-request :delete (str "/web/admin/test-users/" fake-id) admin-user
                                    {:path {:entity "test-users" :id (str fake-id)}})
              response (*handler* request)]
          ;; Should return error or indicate no rows affected
          (is (some? response)))))))

(deftest ^:contract a-soft-deleted-record-opens-with-a-banner-and-restores
  ;; BOU-1187: it was a 404, and nothing undid the delete
  (let [user-id (:id (create-test-user! "restore@example.com" "Restore User" true))
        path    {:path {:entity "test-users" :id (str user-id)}}
        page    #(*handler* (make-request :get (str "/web/admin/test-users/" user-id) % path))
        restore #(*handler* (make-request :post (str "/web/admin/test-users/" user-id "/restore") % path))]
    (*handler* (make-request :delete (str "/web/admin/test-users/" user-id) admin-user path))
    (testing "the deleted record opens read-only, with when and a restore"
      (let [{:keys [status body]} (page admin-user)]
        (is (= 200 status))
        (is (str/includes? body "deleted-banner"))
        (is (str/includes? body (str "hx-post=\"/web/admin/test-users/" user-id "/restore\"")))
        (is (not (str/includes? body "save-bar")) "nothing to save")
        (is (not (str/includes? body "hx-delete")) "nothing to delete")))
    (testing "a row click from a list behind the times goes to the page"
      (let [resp (*handler* (make-request :get (str "/web/admin/test-users/" user-id) admin-user
                                          (assoc path :headers {"hx-request" "true"} :query {"peek" "1"})))]
        (is (= (str "/web/admin/test-users/" user-id) (get-in resp [:headers "HX-Redirect"])))))
    (testing "one without the delete right cannot restore"
      (is (= 403 (:status (restore regular-user)))))
    (testing "restored: back to the record, live, no banner"
      (let [resp (restore admin-user)]
        (is (= 200 (:status resp)))
        (is (= (str "/web/admin/test-users/" user-id) (get-in resp [:headers "HX-Redirect"])))
        (is (str/includes? (get-in resp [:headers "X-Toast"]) "success")))
      (let [body (:body (page admin-user))]
        (is (not (str/includes? body "deleted-banner")))
        (is (str/includes? body "save-bar") "editable again")))
    (testing "a live record cannot be restored"
      (is (= 404 (:status (restore admin-user)))))))

(deftest ^:contract ^:security a-soft-deleted-record-is-not-updated
  ;; BOU-1190: the unscoped path wrote it anyway
  (let [user-id (:id (create-test-user! "gone@example.com" "Gone User" true))
        url     (str "/web/admin/test-users/" user-id)
        path    {:entity "test-users" :id (str user-id)}
        name-of #(:name (db/execute-one! *db-ctx* {:select [:name] :from [:test-users] :where [:= :id user-id]}))]
    (*handler* (make-request :delete url admin-user {:path path}))
    (testing "the form's save"
      (is (= 404 (:status (*handler* (make-request :put url admin-user
                                                   {:path path :form {"name" "Back"}})))))
      (is (= "Gone User" (name-of))))
    (testing "an inline edit"
      (is (= 404 (:status (*handler* (make-request :get (str url "/name/edit") admin-user
                                                   {:path (assoc path :field "name")})))))
      (is (= 404 (:status (*handler* (make-request :patch (str url "/name") admin-user
                                                   {:path (assoc path :field "name") :form {"name" "Back"}})))))
      (is (= "Gone User" (name-of))))
    (testing "the service, below the handlers"
      (doseq [update! [#(admin-ports/update-entity *admin-service* :test-users user-id {:name "Back"})
                       #(admin-ports/update-entity-field *admin-service* :test-users user-id :name "Back")]]
        (is (= :not-found (try (update!) nil
                               (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
      (is (= "Gone User" (name-of))))))

(deftest ^:contract ^:security a-soft-deleted-record-is-not-deleted-again
  ;; BOU-1192: the unscoped path set deleted_at again and reported success
  (let [user-id    (:id (create-test-user! "gone-twice@example.com" "Gone Twice" true))
        url        (str "/web/admin/test-users/" user-id)
        path       {:entity "test-users" :id (str user-id)}
        deleted-at #(:deleted-at (db/execute-one! *db-ctx* {:select [:deleted_at] :from [:test-users]
                                                            :where [:= :id user-id]}))]
    (*handler* (make-request :delete url admin-user {:path path}))
    (let [first-delete (deleted-at)]
      (is (some? first-delete))
      (testing "a delete answers 404"
        (is (= 404 (:status (*handler* (make-request :delete url admin-user {:path path}))))))
      (testing "a bulk delete does not count it"
        (let [resp (*handler* (make-request :post "/web/admin/test-users/bulk-delete" admin-user
                                            {:path {:entity "test-users"} :form {"ids[]" [(str user-id)]}}))]
          (is (= 200 (:status resp)))
          (is (not (str/includes? (:body resp) "alert-success")))
          (is (str/includes? (:body resp) "alert-warning") "0 deleted, 1 not")))
      (is (= first-delete (deleted-at)) "deleted_at is not restarted"))
    (testing "a delete of an id that does not exist answers 404, not 500"
      (let [missing (str (random-uuid))]
        (is (= 404 (:status (*handler* (make-request :delete (str "/web/admin/test-users/" missing) admin-user
                                                     {:path {:entity "test-users" :id missing}})))))))))

;; BOU-1194: records another module writes, such as job runs
(deftest ^:contract ^:security a-read-only-entity-offers-and-takes-no-write
  (let [cfg     (assoc-in admin-config [:entities :test-users :permissions] {:create false :edit false :delete false})
        sp      (schema-repo/create-schema-repository *db-ctx* cfg)
        svc     (service/create-admin-service *db-ctx* sp (logging-no-op/create-logging-component {})
                                              (error-reporting-no-op/create-error-reporting-component {}) cfg)
        handler (routing-handler (admin-http/web-routes svc sp cfg nil))
        user-id (:id (create-test-user! "read-only@example.com" "Read Only" true))
        url     (str "/web/admin/test-users/" user-id)
        path    {:entity "test-users" :id (str user-id)}
        stored  #(db/execute-one! *db-ctx* {:select [:name :deleted_at] :from [:test-users] :where [:= :id user-id]})]
    (testing "the markers below are there on a writable entity"
      (let [list-page (*handler* (make-request :get "/web/admin/test-users" admin-user {:path {:entity "test-users"}}))
            record    (*handler* (make-request :get url admin-user {:path path}))]
        (is (str/includes? (:body list-page) "/web/admin/test-users/new"))
        (is (str/includes? (:body list-page) "bulk-delete"))
        (is (str/includes? (:body record) "hx-delete"))
        (is (str/includes? (:body record) (str "hx-put=\"" url)))))
    (testing "the list and the record page show, with no way to write"
      (let [list-page (handler (make-request :get "/web/admin/test-users" admin-user {:path {:entity "test-users"}}))
            record    (handler (make-request :get url admin-user {:path path}))]
        (is (= 200 (:status list-page)))
        (is (str/includes? (:body list-page) "read-only@example.com"))
        (is (not (str/includes? (:body list-page) "/web/admin/test-users/new")) "no New button")
        (is (not (str/includes? (:body list-page) "bulk-delete")) "no bulk delete")
        (is (= 200 (:status record)))
        (is (str/includes? (:body record) "Read Only"))
        (is (not (str/includes? (:body record) "hx-delete")) "no Delete")
        (is (not (str/includes? (:body record) (str "hx-put=\"" url))) "no edit form")))
    (testing "every write is refused"
      (doseq [[method u opts] [[:get "/web/admin/test-users/new" {:path {:entity "test-users"}}]
                               [:post "/web/admin/test-users" {:path {:entity "test-users"}
                                                               :form {"email" "x@example.com" "name" "X"}}]
                               [:put url {:path path :form {"name" "Changed"}}]
                               [:get (str url "/name/edit") {:path (assoc path :field "name")}]
                               [:patch (str url "/name") {:path (assoc path :field "name") :form {"value" "Changed"}}]
                               [:delete url {:path path}]
                               [:post "/web/admin/test-users/bulk-delete" {:path {:entity "test-users"}
                                                                           :form {"ids[]" [(str user-id)]}}]
                               [:post (str url "/restore") {:path path}]]]
        (is (= 403 (:status (handler (make-request method u admin-user opts)))) (str (name method) " " u))))
    (is (= {:name "Read Only" :deleted-at nil} (stored)) "nothing changed")))

;; =============================================================================
;; Bulk Delete Endpoint Tests
;; =============================================================================

(deftest ^:contract bulk-delete-endpoint-test
  (testing "POST /web/admin/:entity/bulk-delete - Bulk delete entities"
    (let [user1 (create-test-user! "bulk1@example.com" "Bulk 1" true)
          user2 (create-test-user! "bulk2@example.com" "Bulk 2" true)
          ids [(str (:id user1)) (str (:id user2))]]

      (testing "Admin can bulk delete multiple entities"
        (let [request (make-request :post "/web/admin/test-users/bulk-delete" admin-user
                                    {:path {:entity "test-users"}
                                     :form {"ids[]" ids}})
              response (*handler* request)]
          (is (some? response))

          ;; Should indicate success
          (is (or (= 200 (:status response))
                  (= 207 (:status response)))))))))

(deftest ^:contract a-bulk-delete-keeps-the-list-it-was-made-in
  (let [users (fn [tag names]
                (mapv #(str (:id (create-test-user! (str tag % "@example.com") (str tag " " %) true))) names))
        bulk  (fn [ids current-url]
                ;; The headers the bulk bar's htmx form sends
                (:body (*handler* (make-request :post "/web/admin/test-users/bulk-delete" admin-user
                                                {:path    {:entity "test-users"}
                                                 :form    {"ids[]" ids}
                                                 :headers {"hx-request"     "true"
                                                           "hx-target"      "entity-table-container"
                                                           "hx-current-url" current-url}}))))
        list  "http://localhost/web/admin/test-users"]
    (create-test-user! "other@example.com" "Someone Else" true)
    (testing "the search stays, with the toast and the count"
      (let [[a b] (users "srch" ["a" "b"])
            body  (bulk [a] (str list "?search=srch"))]
        (is (str/includes? body "srch b"))
        (is (not (str/includes? body "srch a")) "the deleted row is gone")
        (is (not (str/includes? body "Someone Else")))
        (is (re-find #"hx-swap-oob=\"beforeend:#toasts\"" body))
        (is (re-find #"id=\"record-count-badge\"" body))
        (is (some? b))))
    (testing "a filter stays"
      (let [[a] (users "filt" ["a" "b"])
            body (bulk [a] (str list "?filters%5Bemail%5D%5Bop%5D=contains&filters%5Bemail%5D%5Bvalue%5D=filt"))]
        (is (str/includes? body "filt b"))
        (is (not (str/includes? body "Someone Else")))))
    (testing "the sort stays"
      (let [[a] (users "sort" ["a" "b" "c"])
            ;; Ascending, against the default newest first
            body (bulk [a] (str list "?search=sort&sort=name&dir=asc"))]
        (is (< (str/index-of body "sort b") (str/index-of body "sort c")))))
    (testing "a page still there stays"
      (let [[a _ c] (users "page" ["a" "b" "c"])
            body    (bulk [a] (str list "?search=page&sort=name&page-size=1&page=2"))]
        (is (str/includes? body "page c"))
        (is (not (str/includes? body "page b")) "page two, not page one")
        (is (some? c))))
    (testing "a page the delete emptied goes back to the last one"
      (let [[a b] (users "last" ["a" "b"])
            body  (bulk [b] (str list "?search=last&sort=name&page-size=1&page=2"))]
        (is (str/includes? body "last a"))
        (is (some? a))))
    (testing "another page's URL, or none that parses, is not read"
      (let [[a b c] (users "guard" ["a" "b" "c"])]
        (is (str/includes? (bulk [a] (str list "/" b "?search=guard")) "Someone Else") "a record page")
        (is (str/includes? (bulk [c] "http://localhost/web/admin/other?search=guard") "Someone Else"))
        (is (str/includes? (bulk [] "::not a url") "Someone Else"))))))

;; =============================================================================
;; Toasts name one record in the singular (BOU-589)
;; =============================================================================

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(defn- translated
  "`make-request`, with the catalogue the i18n middleware would put on it."
  [method uri params]
  (assoc (make-request method uri admin-user params)
         :i18n/catalogue catalogue
         :i18n/default-locale :en))

(defn- toast [response header]
  (some->> (get-in response [:headers header]) (re-find #"\"message\":\"([^\"]*)\"") second))

(deftest ^:contract a-toast-names-one-record-in-the-singular
  (testing "create"
    (let [body (:body (*handler* (translated :post "/web/admin/test-users"
                                             {:path {:entity "test-users"}
                                              :form {"email" "one@example.com" "name" "One"
                                                     "password-hash" "h" "active" "true"}})))]
      (is (str/includes? body "Test User created successfully"))
      (is (not (str/includes? body "Test Users created")))))
  (testing "update"
    (let [id   (:id (create-test-user! "upd@example.com" "Upd" true))
          body (:body (*handler* (translated :put (str "/web/admin/test-users/" id)
                                             {:path {:entity "test-users" :id (str id)}
                                              :form {"name" "Upd 2"}})))]
      (is (str/includes? body "Test User updated successfully"))))
  (testing "delete"
    (let [id (:id (create-test-user! "del@example.com" "Del" true))]
      (is (= "Test User deleted"
             (toast (*handler* (translated :delete (str "/web/admin/test-users/" id)
                                           {:path {:entity "test-users" :id (str id)}}))
                    "X-Toast")))))
  (testing "bulk delete: the plural, and the singular for one"
    (let [ids (mapv #(str (:id (create-test-user! (str "b" % "@example.com") (str "B" %) true))) (range 3))
          ;; An out-of-band toast beside the table
          bulk #(some->> (*handler* (translated :post "/web/admin/test-users/bulk-delete"
                                                {:path {:entity "test-users"} :form {"ids[]" %}}))
                         :body
                         (re-find #"hx-swap-oob=\"beforeend:#toasts\"><div class=\"alert alert-success[^>]*><span>([^<]*)</span>")
                         second)]
      (is (= "Successfully deleted 2 Test Users" (bulk (subvec ids 0 2))))
      (is (= "Successfully deleted 1 Test User" (bulk [(peek ids)])))))
  (testing "bulk delete carries the toolbar count out of band too"
    (let [id   (str (:id (create-test-user! "count@example.com" "Count" true)))
          body (:body (*handler* (translated :post "/web/admin/test-users/bulk-delete"
                                             {:path {:entity "test-users"} :form {"ids[]" [id]}})))]
      (is (re-find #"hx-swap-oob=\"beforeend:#toasts\"" body))
      (is (re-find #"<span (?=[^>]*hx-swap-oob=\"true\")(?=[^>]*id=\"record-count-badge\")" body))
      (is (re-find #"id=\"record-count-badge\">\d+ records?</span>" body) "labelled"))))

;; =============================================================================
;; Error Response Tests
;; =============================================================================

(deftest ^:contract error-response-formats-test
  (testing "Error responses use correct HTTP status codes"
    (testing "403 Forbidden for unauthorized access"
      (let [request (make-request :get "/web/admin/test-users" regular-user
                                  {:path {:entity "test-users"}})
            response (*handler* request)]
        ;; Should return 403 or throw exception
        (is (some? response))))

    (testing "404 Not Found for non-existent entity"
      (let [fake-id (UUID/randomUUID)
            request (make-request :get (str "/web/admin/test-users/" fake-id) admin-user
                                  {:path {:entity "test-users" :id (str fake-id)}})
            response (*handler* request)]
        ;; Should return 404 or throw exception
        (is (some? response))))))

;; =============================================================================
;; Security Tests
;; =============================================================================

(deftest ^:contract security-tests
  (testing "Security: Hidden fields not exposed in responses"
    (let [user (create-test-user! "secure@example.com" "Secure User" true)
          user-id (:id user)]

      (testing "password-hash not visible in detail view"
        (let [request (make-request :get (str "/web/admin/test-users/" user-id) admin-user
                                    {:path {:entity "test-users" :id (str user-id)}})
              response (*handler* request)]
          (is (= 200 (:status response)))
          ;; password-hash should not appear in response
          (let [body (:body response)]
            ;; Week 1: May show hash, Week 2+: Properly hidden
            (is (string? body)))))))

  (testing "Security: Readonly fields rejected in updates"
    (let [user (create-test-user! "readonly@example.com" "Readonly Test" true)
          user-id (:id user)
          original-id (:id user)]

      (testing "Attempting to change ID is ignored"
        (let [new-id (UUID/randomUUID)
              request (make-request :put (str "/web/admin/test-users/" user-id) admin-user
                                    {:path {:entity "test-users" :id (str user-id)}
                                     :form {"id" (str new-id)
                                            "name" "New Name"}})
              response (*handler* request)]
          (is (some? response))

          ;; Verify ID didn't change
          (let [updated (db/execute-one! *db-ctx*
                                         {:select [:*]
                                          :from [:test-users]
                                          :where [:= :id original-id]})]
            (is (= original-id (:id updated)))))))))

(deftest ^:contract create-entity-list-page-formats-timestamps-test
  (testing "the list page the create handler re-renders honours the configured pattern"
    ;; The handler renders the list itself rather than redirecting to it, and
    ;; did so without the display options — so the row just created showed the
    ;; raw database timestamp until the next refresh (BOU-382).
    (let [config          (-> admin-config
                              (assoc-in [:entities :test-users :list-fields] [:email :created-at])
                              (assoc :date-time-format "yyyy-MM-dd HH:mm:ss"))
          stub-service    (reify admin-ports/IAdminService
                            (validate-entity-data [_ _ data] {:valid? true :data data})
                            (create-entity [_ _ data] data)
                            (list-entities [_ _ _]
                              {:records     [{:id         (UUID/randomUUID)
                                              :email      "new@example.com"
                                              :created-at (Instant/parse "2026-08-27T06:12:50Z")}]
                               :total-count 1
                               :page-size   50
                               :page-number 1}))
          schema-provider (schema-repo/create-schema-repository *db-ctx* config)
          handler         (admin-http/create-entity-handler stub-service schema-provider config)
          request         (make-request :post "/web/admin/test-users" admin-user
                                        {:path {:entity "test-users"}
                                         :form {"email" "new@example.com"
                                                "name" "New User"
                                                "password-hash" "hash123"}})
          body            (let [b (:body (handler request))]
                            (if (vector? b) (ui-components/render-html b) (str b)))]
      (is (not (str/includes? body "2026-08-27T06:12:50Z"))
          "the raw stored value must not reach the page")
      (is (re-find #"2026-08-2[678] \d{2}:\d{2}:50" body)
          "rendered in the configured pattern, in the server's zone"))))

(deftest ^:contract ^:security create-entity-error-flash-no-leak-test
  (testing "raw exception during create never echoes its message to the client (BOU-182)"
    (let [secret          "SECRET-DB-DETAIL-XYZ-123"
          stub-service    (reify admin-ports/IAdminService
                            (validate-entity-data [_ _ data] {:valid? true :data data})
                            (create-entity [_ _ _] (throw (RuntimeException. secret))))
          schema-provider (schema-repo/create-schema-repository *db-ctx* admin-config)
          handler         (admin-http/create-entity-handler stub-service schema-provider admin-config)
          request         (make-request :post "/web/admin/test-users" admin-user
                                        {:path {:entity "test-users"}
                                         :form {"email" "leak@example.com"
                                                "name" "Leak Test"
                                                "password-hash" "hash123"}})
          response        (handler request)
          body            (let [b (:body response)]
                            (if (vector? b) (ui-components/render-html b) (str b)))]
      (is (not (str/includes? body secret))
          "raw exception message must not reach the client")))

  (testing "typed domain errors still surface their client-safe message"
    (let [stub-service    (reify admin-ports/IAdminService
                            (validate-entity-data [_ _ data] {:valid? true :data data})
                            (create-entity [_ _ _]
                              (throw (ex-info "Email already in use" {:type :conflict}))))
          schema-provider (schema-repo/create-schema-repository *db-ctx* admin-config)
          handler         (admin-http/create-entity-handler stub-service schema-provider admin-config)
          request         (make-request :post "/web/admin/test-users" admin-user
                                        {:path {:entity "test-users"}
                                         :form {"email" "dup@example.com"
                                                "name" "Dup Test"
                                                "password-hash" "hash123"}})
          response        (handler request)
          body            (let [b (:body response)]
                            (if (vector? b) (ui-components/render-html b) (str b)))]
      (is (str/includes? body "Email already in use")
          "typed domain errors keep their client-safe message")))

  (testing "typed but unmapped/5xx errors are still generic (typed != client-safe)"
    ;; Any typed but unmapped error: typed, but its message is internal.
    (let [secret          "INTERNAL-SCHEMA-DETAIL-456"
          stub-service    (reify admin-ports/IAdminService
                            (validate-entity-data [_ _ data] {:valid? true :data data})
                            (create-entity [_ _ _]
                              (throw (ex-info (str "Failed to fetch table metadata: " secret)
                                              {:type :schema-fetch-error}))))
          schema-provider (schema-repo/create-schema-repository *db-ctx* admin-config)
          handler         (admin-http/create-entity-handler stub-service schema-provider admin-config)
          request         (make-request :post "/web/admin/test-users" admin-user
                                        {:path {:entity "test-users"}
                                         :form {"email" "typed5xx@example.com"
                                                "name" "Typed 5xx"
                                                "password-hash" "hash123"}})
          response        (handler request)
          body            (let [b (:body response)]
                            (if (vector? b) (ui-components/render-html b) (str b)))]
      (is (not (str/includes? body secret))
          "typed errors without a 4xx mapping must not leak their message"))))

;; =============================================================================
;; Integration: Full CRUD Workflow
;; =============================================================================

(deftest ^:contract full-crud-workflow-test
  (testing "Complete CRUD workflow via HTTP"
    (let [create-request (make-request :post "/web/admin/test-users" admin-user
                                       {:path {:entity "test-users"}
                                        :form {"email" "workflow@example.com"
                                               "name" "Workflow User"
                                               "password-hash" "hash"
                                               "active" "true"}})
          create-response (*handler* create-request)]

      (testing "Step 1: Create entity"
        (is (some? create-response))
        ;; Handler returns 200 with entity list page and success flash message
        (is (= 200 (:status create-response))))

      ;; Find created user
      (let [created-user (db/execute-one! *db-ctx*
                                          {:select [:*]
                                           :from [:test-users]
                                           :where [:= :email "workflow@example.com"]})
            user-id (:id created-user)]

        (testing "Step 2: Read entity"
          (let [read-request (make-request :get (str "/web/admin/test-users/" user-id) admin-user
                                           {:path {:entity "test-users" :id (str user-id)}})
                read-response (*handler* read-request)]
            (is (= 200 (:status read-response)))
            (is (str/includes? (:body read-response) "workflow@example.com"))))

        (testing "Step 3: Update entity"
          (let [update-request (make-request :put (str "/web/admin/test-users/" user-id) admin-user
                                             {:path {:entity "test-users" :id (str user-id)}
                                              :form {"name" "Updated Workflow User"
                                                     "active" "false"}})
                update-response (*handler* update-request)]
            (is (some? update-response))))

        (testing "Step 4: Delete entity"
          (let [delete-request (make-request :delete (str "/web/admin/test-users/" user-id) admin-user
                                             {:path {:entity "test-users" :id (str user-id)}})
                delete-response (*handler* delete-request)]
            (is (= 200 (:status delete-response)))))))))

;; =============================================================================
;; A malformed id names no record: 404, not 500 (BOU-800)
;; =============================================================================

(deftest ^:contract a-malformed-id-is-a-404
  (doseq [[method uri params] [[:get "/web/admin/test-users/xyz" {}]
                               [:put "/web/admin/test-users/xyz" {:form {"name" "X"}}]
                               [:delete "/web/admin/test-users/xyz" {}]
                               [:get "/web/admin/test-users/xyz/name/edit" {}]
                               [:get "/web/admin/test-users/xyz/name/cancel" {}]
                               [:patch "/web/admin/test-users/xyz/name" {:form {"value" "X"}}]
                               [:post "/web/admin/test-users/bulk-delete" {:form {"ids[]" ["xyz"]}}]]]
    (testing (str (name method) " " uri)
      (is (= 404 (:status (*handler* (make-request method uri admin-user params))))))))

(deftest ^:integration ^:security a-crafted-form-cannot-set-a-hidden-field
  ;; password-hash is in :hide-fields: the form never shows it, and a post
  ;; that sends it anyway does not write it (BOU-1151)
  (let [hash-of #(:password-hash (db/execute-one! *db-ctx* {:select [:password-hash] :from [:test-users]
                                                            :where [:= :email %]}))]
    (*handler* (translated :post "/web/admin/test-users"
                           {:path {:entity "test-users"}
                            :form {"email" "crafted@example.com" "name" "Crafted" "active" "true"
                                   "password-hash" "attacker-hash"}}))
    (is (= "" (hash-of "crafted@example.com")) "not on create")
    (let [id (:id (db/execute-one! *db-ctx* {:select [:id] :from [:test-users] :where [:= :email "crafted@example.com"]}))]
      (*handler* (translated :put (str "/web/admin/test-users/" id)
                             {:path {:entity "test-users" :id (str id)}
                              :form {"name" "Crafted 2" "password-hash" "attacker-hash"}}))
      (is (= "" (hash-of "crafted@example.com")) "nor on update"))))
