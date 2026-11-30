(ns wagoe.tenant.shell.tenant-middleware-test
  "Tests for multi-tenant HTTP middleware."
  (:require [wagoe.platform.shell.adapters.database.postgresql.core :as postgresql]
            [cheshire.core :as json]
            [clojure.test :refer [deftest testing is]]
            [wagoe.platform.database :as db]
            [wagoe.tenant.shell.membership-middleware :as membership-mw]
            [wagoe.tenant.shell.provisioning]
            [wagoe.tenant.shell.tenant-middleware :as tenant-mw]
            [wagoe.platform.ports.database]
            [wagoe.tenant.ports :as tenant-ports]
            [next.jdbc])
  (:import (java.util UUID)))

(defn- error-of
  "The :error of a refusal, whose body goes out encoded."
  [response]
  (:error (json/parse-string (:body response) true)))

;; =============================================================================
;; Test Data
;; =============================================================================

(def test-tenant-1
  {:id (UUID/fromString "11111111-1111-1111-1111-111111111111")
   :slug "acme-corp"
   :name "Acme Corporation"
   :schema-name "tenant_acme_corp"
   :status :active
   :settings {}
   :created-at (java.time.Instant/parse "2024-01-01T00:00:00Z")})

(def test-tenant-2
  {:id (UUID/fromString "22222222-2222-2222-2222-222222222222")
   :slug "widgets-inc"
   :name "Widgets Inc"
   :schema-name "tenant_widgets_inc"
   :status :active
   :settings {}
   :created-at (java.time.Instant/parse "2024-01-02T00:00:00Z")})

;; =============================================================================
;; Mock Tenant Service
;; =============================================================================

(defrecord MockTenantService [tenants-atom]
  tenant-ports/ITenantService

  (get-tenant [_ tenant-id]
    (first (filter #(= (:id %) tenant-id) @tenants-atom)))

  (get-tenant-by-slug [_ slug]
    (first (filter #(= (:slug %) slug) @tenants-atom)))

  (list-tenants [_ _options]
    @tenants-atom)

  (create-new-tenant [_ tenant-input]
    (let [new-tenant (assoc tenant-input :id (UUID/randomUUID))]
      (swap! tenants-atom conj new-tenant)
      new-tenant))

  (update-existing-tenant [_ _tenant-id _update-data]
    (throw (UnsupportedOperationException. "Not implemented in mock")))

  (delete-existing-tenant [_ _tenant-id]
    (throw (UnsupportedOperationException. "Not implemented in mock")))

  (suspend-tenant [_ _tenant-id]
    (throw (UnsupportedOperationException. "Not implemented in mock")))

  (activate-tenant [_ _tenant-id]
    (throw (UnsupportedOperationException. "Not implemented in mock"))))

(defn create-mock-tenant-service
  ([]
   (create-mock-tenant-service [test-tenant-1 test-tenant-2]))
  ([tenants]
   (->MockTenantService (atom tenants))))

;; =============================================================================
;; Mock Database Context
;; =============================================================================

(defn create-mock-db-context
  "Create mock database context that tracks schema switches."
  []
  (let [schema-calls (atom [])
        mock-datasource (proxy [Object clojure.lang.ILookup] []
                          (valAt
                            ([_k] nil)
                            ([_k _default] nil)))
        mock-adapter (postgresql/new-adapter)]
    {:datasource mock-datasource
     :adapter mock-adapter
     :schema-calls-atom schema-calls  ; Store atom in context for test access
     :get-schema-calls (fn [] @schema-calls)}))

;; =============================================================================
;; Helper Functions
;; =============================================================================

(defn simple-handler
  "Simple handler that returns tenant info."
  [request]
  {:status 200
   :body {:tenant (:tenant request)
          :uri (:uri request)}})

(defn schema-tracking-handler
  "Handler that returns current schema (for testing schema switching)."
  [request]
  {:status 200
   :body {:tenant (:tenant request)
          :uri (:uri request)}})

;; =============================================================================
;; Tenant Resolution Tests
;; =============================================================================

(deftest ^:unit subdomain-resolution-turned-off
  ;; An app on acc.example.com that finds the tenant another way (BOU-1132).
  (let [asked   (atom [])
        service (let [m (create-mock-tenant-service)]
                  (reify tenant-ports/ITenantService
                    (get-tenant [_ id] (swap! asked conj [:id id]) (tenant-ports/get-tenant m id))
                    (get-tenant-by-slug [_ slug] (swap! asked conj [:slug slug]) (tenant-ports/get-tenant-by-slug m slug))
                    (list-tenants [_ o] (tenant-ports/list-tenants m o))
                    (create-new-tenant [_ t] (tenant-ports/create-new-tenant m t))
                    (update-existing-tenant [_ id d] (tenant-ports/update-existing-tenant m id d))
                    (delete-existing-tenant [_ id] (tenant-ports/delete-existing-tenant m id))
                    (suspend-tenant [_ id] (tenant-ports/suspend-tenant m id))
                    (activate-tenant [_ id] (tenant-ports/activate-tenant m id))))
        handler (tenant-mw/wrap-tenant-resolution simple-handler service {:subdomains? false})]
    (testing "the host is not read as a slug"
      (is (nil? (get-in (handler {:server-name "acme-corp.myapp.com" :uri "/hooks/x" :request-method :post})
                        [:body :tenant])))
      (is (empty? @asked) "nothing looked up, so nothing warned"))
    (testing "the signed-in user's tenant still resolves"
      (is (= "widgets-inc" (get-in (handler {:server-name "acme-corp.myapp.com" :uri "/web/x" :request-method :get
                                             :user {:tenant-id (:id test-tenant-2)}})
                                   [:body :tenant :slug])))
      (is (not-any? #(= :slug (first %)) @asked)))))

(deftest ^:unit wrap-tenant-resolution-subdomain-test
  (testing "resolves tenant from subdomain"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "acme-corp.myapp.com"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "acme-corp" (get-in response [:body :tenant :slug])))
      (is (= "tenant_acme_corp" (get-in response [:body :tenant :schema-name])))))

  (testing "handles subdomain with multiple dots"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "widgets-inc.myapp.example.com"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "widgets-inc" (get-in response [:body :tenant :slug])))))

  (testing "ignores localhost"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "localhost:3000"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (nil? (get-in response [:body :tenant]))))) ; No tenant = continues without tenant

  (testing "ignores single-domain names"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (nil? (get-in response [:body :tenant]))))))

(deftest ^:unit wrap-tenant-resolution-jwt-test
  (testing "resolves tenant from JWT slug claim"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :identity {:user-id (UUID/randomUUID)
                              :tenant-slug "acme-corp"}
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "acme-corp" (get-in response [:body :tenant :slug])))))

  (testing "resolves tenant from JWT ID claim"
    (let [tenant-service (create-mock-tenant-service)
          tenant-id (:id test-tenant-1)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :identity {:user-id (UUID/randomUUID)
                              :tenant-id tenant-id}
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= tenant-id (get-in response [:body :tenant :id]))))))

(deftest ^:unit wrap-tenant-resolution-header-test
  (testing "resolves tenant from X-Tenant-Slug header"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :headers {"x-tenant-slug" "widgets-inc"}
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "widgets-inc" (get-in response [:body :tenant :slug])))))

  (testing "resolves tenant from X-Tenant-Id header"
    (let [tenant-service (create-mock-tenant-service)
          tenant-id (:id test-tenant-2)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :headers {"x-tenant-id" (str tenant-id)}
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= tenant-id (get-in response [:body :tenant :id]))))))

(deftest ^:unit wrap-tenant-resolution-priority-test
  (testing "subdomain takes priority over JWT"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "acme-corp.myapp.com"
                   :identity {:tenant-slug "widgets-inc"} ; Different tenant in JWT
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "acme-corp" (get-in response [:body :tenant :slug])))))

  (testing "JWT takes priority over header"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          request {:server-name "myapp.com"
                   :identity {:tenant-slug "acme-corp"}
                   :headers {"x-tenant-slug" "widgets-inc"} ; Different tenant in header
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (= "acme-corp" (get-in response [:body :tenant :slug]))))))

(deftest ^:unit wrap-tenant-resolution-not-found-test
  (testing "returns 404 when tenant not found and required"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution
                   simple-handler
                   tenant-service
                   {:require-tenant? true})
          request {:server-name "nonexistent.myapp.com"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 404 (:status response)))
      (is (= "not-found" (:type (error-of response))))
      (is (re-find #"does not exist" (:message (error-of response))))))

  (testing "continues without tenant when not required"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution
                   simple-handler
                   tenant-service
                   {:require-tenant? false})
          request {:server-name "nonexistent.myapp.com"
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 200 (:status response)))
      (is (nil? (get-in response [:body :tenant])))))

  (testing "returns 404 when no tenant identifier and required"
    (let [tenant-service (create-mock-tenant-service)
          handler (tenant-mw/wrap-tenant-resolution
                   simple-handler
                   tenant-service
                   {:require-tenant? true})
          request {:server-name "myapp.com" ; No subdomain
                   :uri "/api/users"
                   :request-method :get}
          response (handler request)]

      (is (= 404 (:status response)))
      (is (= "No tenant identifier in request" (:message (error-of response)))))))

(deftest ^:unit wrap-tenant-resolution-caching-test
  (testing "caches tenant lookup"
    (let [lookup-count (atom 0)
          tenants-atom (atom [test-tenant-1])
          tenant-service (reify tenant-ports/ITenantService
                           (get-tenant [_ _] nil)
                           (get-tenant-by-slug [_ slug]
                             (swap! lookup-count inc)
                             (first (filter #(= (:slug %) slug) @tenants-atom)))
                           (list-tenants [_ _] @tenants-atom)
                           (create-new-tenant [_ _] nil)
                           (update-existing-tenant [_ _ _] nil)
                           (delete-existing-tenant [_ _] nil)
                           (suspend-tenant [_ _] nil)
                           (activate-tenant [_ _] nil))
          cache (tenant-mw/wrap-tenant-resolution simple-handler tenant-service)
          handler cache
          request {:server-name "acme-corp.myapp.com"
                   :uri "/api/users"
                   :request-method :get}]

      ;; First request - should hit database
      (handler request)
      (is (= 1 @lookup-count))

      ;; Second request - should use cache
      (handler request)
      (is (= 1 @lookup-count)) ; Still 1 - cached!

      ;; Third request - should still use cache
      (handler request)
      (is (= 1 @lookup-count))))) ; Still 1 - cached!

(deftest ^:unit ^:security a-suspended-tenant-does-not-serve
  ;; The lookup filtered deleted_at only, and trusted a cached tenant for an hour (BOU-992)
  (let [tenants (atom [(assoc test-tenant-1 :status :suspended)])
        request {:server-name "acme-corp.myapp.com" :uri "/api/users" :request-method :get}]
    (doseq [required? [true false]]
      (testing (str "require-tenant? " required?)
        (is (= 403 (:status ((tenant-mw/wrap-tenant-resolution simple-handler (->MockTenantService tenants)
                                                                {:require-tenant? required?})
                             request))))))
    (testing "any status but active, as a keyword or a string, for anyone"
      (doseq [status [:deleted "suspended"]]
        (is (= 403 (:status ((tenant-mw/wrap-tenant-resolution simple-handler
                                                               (->MockTenantService (atom [(assoc test-tenant-1 :status status)])))
                             (assoc request :user {:id (UUID/randomUUID) :role :admin}))))
            (pr-str status))))
    (testing "a tenant suspended after it was cached, once the cache lapses"
      (reset! tenants [test-tenant-1])
      (let [handler (tenant-mw/wrap-tenant-resolution simple-handler (->MockTenantService tenants) {:cache-ttl-ms 0})]
        (is (= 200 (:status (handler request))))
        (swap! tenants (fn [ts] (mapv #(assoc % :status :suspended) ts)))
        (is (= 403 (:status (handler request))))))))

;; =============================================================================
;; Schema Switching Tests
;; =============================================================================

(deftest ^:unit wrap-tenant-schema-test
  (testing "switches schema when tenant present"
    (let [db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-tenant-schema schema-tracking-handler db-ctx)]
      (with-redefs [db/with-transaction* (fn [ctx f] (f ctx))
                    wagoe.tenant.shell.provisioning/known-schema? (constantly true)
                    next.jdbc/execute! (fn [_ds [sql]]
                                         (swap! (:schema-calls-atom db-ctx) conj sql)
                                         nil)]
        (let [request {:tenant test-tenant-1
                       :uri "/api/users"
                       :request-method :get}
              response (handler request)]

          (is (= 200 (:status response)))
          (is (= ["SET LOCAL search_path TO tenant_acme_corp, public"]
                 ((:get-schema-calls db-ctx))))))))

  (testing "does not switch schema when no tenant"
    (let [db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-tenant-schema schema-tracking-handler db-ctx)]
      (with-redefs [next.jdbc/execute! (fn [_ds [sql]]
                                         (swap! (:schema-calls-atom db-ctx) conj sql)
                                         nil)]
        (let [request {:uri "/api/users"
                       :request-method :get}
              response (handler request)]

          (is (= 200 (:status response)))
          (is (empty? ((:get-schema-calls db-ctx))))))))  ; No schema switch

  (testing "handles schema switch failure gracefully"
    (let [db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-tenant-schema schema-tracking-handler db-ctx)]
      (with-redefs [db/with-transaction* (fn [ctx f] (f ctx))
                    wagoe.tenant.shell.provisioning/known-schema? (constantly true)
                    next.jdbc/execute! (fn [_ _] (throw (Exception. "Schema not found")))]
        (let [request {:tenant test-tenant-1
                       :uri "/api/users"
                       :request-method :get}
              response (handler request)]

          (is (= 500 (:status response)))  ; Should return 500 on error
          (is (= "internal-error" (:type (error-of response)))))))))

;; =============================================================================
;; Combined Middleware Tests
;; =============================================================================

(deftest ^:unit wrap-multi-tenant-test
  (testing "combined middleware resolves tenant and switches schema"
    (let [tenant-service (create-mock-tenant-service)
          db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-multi-tenant
                   schema-tracking-handler
                   tenant-service
                   db-ctx)]
      (with-redefs [db/with-transaction* (fn [ctx f] (f ctx))
                    wagoe.tenant.shell.provisioning/known-schema? (constantly true)
                    next.jdbc/execute! (fn [_ds [sql]]
                                         (swap! (:schema-calls-atom db-ctx) conj sql)
                                         nil)]
        (let [request {:server-name "acme-corp.myapp.com"
                       :uri "/api/users"
                       :request-method :get}
              response (handler request)]

          (is (= 200 (:status response)))
          (is (= "acme-corp" (get-in response [:body :tenant :slug])))
          (is (= ["SET LOCAL search_path TO tenant_acme_corp, public"]
                 ((:get-schema-calls db-ctx))))))))

  (testing "combined middleware with require-tenant option"
    (let [tenant-service (create-mock-tenant-service)
          db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-multi-tenant
                   schema-tracking-handler
                   tenant-service
                   db-ctx
                   {:require-tenant? true})]
      (with-redefs [db/with-transaction* (fn [ctx f] (f ctx))
                    wagoe.tenant.shell.provisioning/known-schema? (constantly true)
                    next.jdbc/execute! (fn [_ds [sql]]
                                         (swap! (:schema-calls-atom db-ctx) conj sql)
                                         nil)]
        (let [request {:server-name "nonexistent.myapp.com"
                       :uri "/api/users"
                       :request-method :get}
              response (handler request)]

          (is (= 404 (:status response)))
          (is (= "not-found" (:type (error-of response))))))))

  (testing "combined middleware without tenant (optional)"
    (let [tenant-service (create-mock-tenant-service)
          db-ctx (create-mock-db-context)
          handler (tenant-mw/wrap-multi-tenant
                   schema-tracking-handler
                   tenant-service
                   db-ctx
                   {:require-tenant? false})]
      (with-redefs [db/with-transaction* (fn [ctx f] (f ctx))
                    wagoe.tenant.shell.provisioning/known-schema? (constantly true)
                    next.jdbc/execute! (fn [_ds [sql]]
                                         (swap! (:schema-calls-atom db-ctx) conj sql)
                                         nil)]
        (let [request {:server-name "localhost"
                       :uri "/health"
                       :request-method :get}
              response (handler request)]

          (is (= 200 (:status response)))
          (is (nil? (get-in response [:body :tenant])))
          (is (empty? ((:get-schema-calls db-ctx)))))))))  ; No schema switch for localhost) ; No schema switch

(deftest ^:unit wrap-tenant-resolution-falls-back-to-the-users-tenant
  ;; Nothing sets :identity; a user of a tenant runs in it (BOU-982)
  (let [handler (tenant-mw/wrap-tenant-resolution simple-handler (create-mock-tenant-service))
        user    {:id (UUID/randomUUID) :tenant-id (:id test-tenant-1)}]
    (is (= (:id test-tenant-1)
           (get-in (handler {:server-name "myapp.com" :user user :uri "/x" :request-method :get})
                   [:body :tenant :id])))
    (testing "a tenant named by header wins, so the scope gate sees it"
      (is (= (:id test-tenant-2)
             (get-in (handler {:server-name "myapp.com" :user user :uri "/x" :request-method :get
                               :headers {"x-tenant-id" (str (:id test-tenant-2))}})
                     [:body :tenant :id]))))
    (testing "a host that names no tenant, app.myapp.com, leaves the user in their own"
      (is (= (:id test-tenant-1)
             (get-in (handler {:server-name "app.myapp.com" :user user :uri "/x" :request-method :get})
                     [:body :tenant :id]))))))

(deftest ^:unit ^:security resolution-and-the-scope-gate-refuse-another-tenant
  (let [handler (tenant-mw/wrap-tenant-resolution
                 (membership-mw/wrap-tenant-scope simple-handler) (create-mock-tenant-service))
        user    {:id (UUID/randomUUID) :role :user :tenant-id (:id test-tenant-1)}
        req     {:server-name "myapp.com" :user user :uri "/x" :request-method :get}]
    (is (= 200 (:status (handler req))))
    (is (= 403 (:status (handler (assoc req :headers {"x-tenant-slug" (:slug test-tenant-2)})))))
    (is (= 403 (:status (handler (assoc req :server-name (str (:slug test-tenant-2) ".myapp.com"))))))))

(deftest ^:unit ^:security without-the-host-a-header-still-meets-the-scope-gate
  ;; With :subdomains? false a header may name the tenant first (BOU-1132).
  (let [handler (tenant-mw/wrap-tenant-resolution
                 (membership-mw/wrap-tenant-scope simple-handler) (create-mock-tenant-service) {:subdomains? false})
        user    {:id (UUID/randomUUID) :role :user :tenant-id (:id test-tenant-1)}
        req     {:server-name "acc.myapp.com" :user user :uri "/x" :request-method :get}]
    (is (= "acme-corp" (get-in (handler req) [:body :tenant :slug])) "the user's own")
    (is (= 403 (:status (handler (assoc req :headers {"x-tenant-slug" (:slug test-tenant-2)})))))))
