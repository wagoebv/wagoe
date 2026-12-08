(ns wagoe.admin.shell.http.api-test
  "The admin's JSON API (BOU-885): each UI action on the same ports, scoping
   and permissions, answered as JSON."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [muuntaja.core :as m]
            [reitit.ring :as ring]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.core.http.problem-details :as problem-details]
            [wagoe.platform.database :as db]
            [support.test-db :as test-db]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private tenant-a #uuid "a0000000-0000-0000-0000-00000000000a")
(def ^:private tenant-b #uuid "b0000000-0000-0000-0000-00000000000b")

(def ^:private settings
  {:enabled?           true
   :base-path          "/web/admin"
   :authorization-mode :off
   :entity-discovery   {:mode :allowlist :allowlist #{:api-customers :api-orders :api-lines}}
   :entities           {:api-customers {:label       "Customers"
                                        :title-field :name
                                        :hide-fields #{:secret-token}
                                        :scope       {:tenant-id :tenant-id}
                                        :has-many    [{:entity :api-orders :table :api_orders
                                                       :foreign-key :api-customer-id :label "Orders"
                                                       :fields [:number] :on-delete :restrict}]}
                        :api-orders    {:label    "Orders"
                                        :has-many [{:entity :api-lines :table :api_lines
                                                    :foreign-key :api-order-id :label "Lines"
                                                    :fields [:description :qty] :editable true
                                                    :on-delete :cascade :min 1}]}
                        :api-lines     {:label "Lines"}}
   :pagination         {:default-page-size 50 :max-page-size 200}})

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(deftype ^:private ActionService [inner]
  ports/IAdminService
  (list-entities [_ e o] (ports/list-entities inner e o))
  (get-entity [_ e id] (ports/get-entity inner e id))
  (create-entity [_ e d] (ports/create-entity inner e d))
  (create-entity-with-children [_ e d c] (ports/create-entity-with-children inner e d c))
  (update-entity [_ e id d] (ports/update-entity inner e id d))
  (update-entity-field [_ e id f v] (ports/update-entity-field inner e id f v))
  (delete-entity [_ e id] (ports/delete-entity inner e id))
  (count-entities [_ e f] (ports/count-entities inner e f))
  (validate-entity-data [_ e d] (ports/validate-entity-data inner e d))
  (bulk-delete-entities [_ e ids] (ports/bulk-delete-entities inner e ids))
  (list-related-entities [_ e id rel] (ports/list-related-entities inner e id rel))
  ports/IActionExecutor
  (execute-action [_ action _ ids data]
    (if (= :touch action)
      {:success? true :affected-count (count ids) :echo data}
      (throw (ex-info "No such action" {:type :action-not-found :action action}))))
  (list-available-actions [_ _]
    [{:name :touch :label "Touch" :bulk? true :requires-confirmation? false}])
  (register-action [_ _ _] false)
  (unregister-action [_ _ _] false))

(def ^:dynamic ^:private *db* nil)
(def ^:dynamic ^:private *svc* nil)
(def ^:dynamic ^:private *provider* nil)

(use-fixtures :each
  (fn [f]
    (test-db/with-db "admin_api"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw (str "CREATE TABLE api_customers (id UUID PRIMARY KEY, name VARCHAR(50) NOT NULL,"
                                              " email VARCHAR(100) NOT NULL UNIQUE, nickname VARCHAR(50),"
                                              " active BOOLEAN DEFAULT TRUE NOT NULL, secret_token VARCHAR(50),"
                                              " tenant_id VARCHAR(36), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)")})
        (db/execute-update! db-ctx {:raw (str "CREATE TABLE api_orders (id UUID PRIMARY KEY, number VARCHAR(20) NOT NULL,"
                                              " api_customer_id UUID REFERENCES api_customers(id))")})
        (db/execute-update! db-ctx {:raw (str "CREATE TABLE api_lines (id UUID PRIMARY KEY,"
                                              " api_order_id UUID NOT NULL REFERENCES api_orders(id),"
                                              " description VARCHAR(50) NOT NULL, qty INT DEFAULT 1 NOT NULL)")})
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})
              svc      (service/create-admin-service db-ctx provider
                                                     (logging-no-op/create-logging-component {})
                                                     (error-reporting-no-op/create-error-reporting-component {})
                                                     settings)]
          (binding [*db* db-ctx *svc* svc *provider* provider]
            (f)))))))

(defn- app
  "The API routes behind the platform's error mapping, with bodies through
   JSON and back as a client reads them."
  ([] (app settings *svc*))
  ([cfg svc]
   (let [handler (ring/ring-handler (ring/router (admin-http/api-routes svc *provider* cfg nil) {:conflicts nil}))]
     (fn [request]
       (let [response (try (handler request)
                           (catch clojure.lang.ExceptionInfo e
                             (problem-details/exception->problem-response e "cid" (:uri request))))
             body     (:body response)]
         (cond-> response
           (map? body)    (assoc :body (m/decode "application/json" (m/encode "application/json" body)))
           (string? body) (assoc :body (m/decode "application/json" body))))))))

(defn- call [user method uri & {:keys [body query tenant via]}]
  ((or via (app)) (cond-> {:request-method method :uri uri :headers {} :query-params (or query {})
                           :i18n/catalogue catalogue :i18n/default-locale :en}
                    user   (assoc :user user)
                    body   (assoc :body-params body)
                    tenant (assoc :tenant {:id tenant}))))

(def ^:private admin {:id (random-uuid) :role :admin})
(def ^:private regular {:id (random-uuid) :role :user})
(def ^:private admin-of-a {:id (random-uuid) :role :admin :tenant-id tenant-a})

(defn- customer! [& {:as attrs}]
  (let [row (merge {:id (random-uuid) :name "Alice" :email (str (random-uuid) "@example.com")} attrs)]
    (db/execute-update! *db* {:insert-into :api_customers :values [row]})
    (str (:id row))))

(defn- order! [customer-id]
  (let [id (random-uuid)]
    (db/execute-update! *db* {:insert-into :api_orders :values [{:id id :number "O-1" :api_customer_id (parse-uuid customer-id)}]})
    (db/execute-update! *db* {:insert-into :api_lines :values [{:id (random-uuid) :api_order_id id :description "Hours"}]})
    (str id)))

(defn- customer [id]
  (db/execute-one! *db* {:select [:name :email :nickname] :from [:api_customers] :where [:= :id (parse-uuid id)]}))

(deftest ^:integration entities-and-config
  (testing "the entities the user may view, labelled"
    (let [r (call admin :get "/admin/entities")]
      (is (= 200 (:status r)))
      (is (= #{"api-customers" "api-orders" "api-lines"} (set (map :name (get-in r [:body :entities])))))
      (is (= "Customers" (:label (first (filter #(= "api-customers" (:name %)) (get-in r [:body :entities]))))))))
  (testing "what a frontend renders, keys camelCase"
    (let [{:keys [status body]} (call admin :get "/admin/api-customers/config")
          by-name (into {} (map (juxt :name identity)) (:fields body))]
      (is (= 200 status))
      (is (= "id" (:primaryKey body)))
      (is (true? (get-in by-name ["name" :required])))
      (is (true? (get-in by-name ["secretToken" :hidden])))
      (is (= "boolean" (get-in by-name ["active" :type])))
      (is (some #{"name"} (:editableFields body)))
      (is (= [{:entity "api-orders" :label "Orders" :editable false :min nil}] (:hasMany body)))
      (is (true? (get-in body [:permissions :canDelete]))))))

(deftest ^:integration list-and-get
  (let [id (customer! :name "Alice" :nickname "Al" :secret-token "s3cret" :tenant-id (str tenant-a))]
    (customer! :name "Bob")
    (testing "a page, searched and sorted as the UI does"
      (let [{:keys [status body]} (call admin :get "/admin/api-customers"
                                        :query {"search" "ali" "sort" "name" "sortDir" "desc" "pageSize" "10"})]
        (is (= 200 status))
        (is (= 1 (:totalCount body)))
        (is (= 10 (:pageSize body)))
        (is (= ["Alice"] (map :name (:records body))))
        (is (not (contains? (first (:records body)) :secretToken)) "a hidden field stays out")))
    (testing "a filter by a camelCase field"
      (is (= ["Bob"] (map :name (get-in (call admin :get "/admin/api-customers"
                                              :query {"filters[tenantId][op]" "is-null"}) [:body :records]))))
      (is (= ["Alice"] (map :name (get-in (call admin :get "/admin/api-customers" :query {"nickname" "Al"})
                                          [:body :records])))))
    (testing "one record"
      (let [{:keys [status body]} (call admin :get (str "/admin/api-customers/" id))]
        (is (= 200 status))
        (is (= "Al" (:nickname body)))
        (is (string? (:createdAt body)))
        (is (not (contains? body :secretToken)))))
    (testing "404 for an unknown id or entity"
      (is (= 404 (:status (call admin :get (str "/admin/api-customers/" (random-uuid))))))
      (is (= 404 (:status (call admin :get "/admin/api-customers/not-a-uuid"))))
      (is (= 404 (:status (call admin :get "/admin/nothing"))))
      (is (= "not-found" (get-in (call admin :get "/admin/nothing") [:body :error :type]))))))

(deftest ^:integration create
  (testing "201 with the record, values read as the form reads them"
    (let [{:keys [status body]} (call admin :post "/admin/api-customers"
                                      :body {:name "Carol" :email "carol@example.com" :active false})]
      (is (= 201 status))
      (is (= "Carol" (:name body)))
      (is (false? (:active body)))
      (is (= "carol@example.com" (:email (customer (:id body)))))))
  (testing "422 with the field errors"
    (let [{:keys [status body]} (call admin :post "/admin/api-customers" :body {:email "x@example.com"})]
      (is (= 422 status))
      (is (= "validation-error" (get-in body [:error :type])))
      (is (seq (get-in body [:error :details :errors :name])))))
  (testing "a taken value on its field"
    (let [{:keys [status body]} (call admin :post "/admin/api-customers"
                                      :body {:name "Again" :email "carol@example.com"})]
      (is (= 422 status))
      (is (seq (get-in body [:error :details :errors :email])))))
  (testing "a field that is not one"
    (is (= 422 (:status (call admin :post "/admin/api-customers"
                              :body {:name "D" :email "d@example.com" :shoeSize 44})))))
  (testing "a body that is not an object"
    (is (= 400 (:status (call admin :post "/admin/api-customers" :body ["name"]))))))

(deftest ^:integration create-with-children
  (let [cid (customer!)]
    (testing "a has-many with a :min is created with its rows"
      (let [{:keys [status body]} (call admin :post "/admin/api-orders"
                                        :body {:number "O-9" :apiCustomerId cid
                                               :children {:api-lines [{:description "Hours" :qty 2}]}})]
        (is (= 201 status))
        (is (= "O-9" (:number body)))
        (is (= [{:description "Hours" :qty 2}]
               (map #(select-keys % [:description :qty])
                    (get-in (call admin :get (str "/admin/api-orders/" (:id body) "/related/api-lines")) [:body :records]))))))
    (testing "without them, 422 saying how many it needs"
      (let [{:keys [status body]} (call admin :post "/admin/api-orders" :body {:number "O-10"})]
        (is (= 422 status))
        (is (= 1 (get-in body [:error :details :tooFew :api-lines :min])))))
    (testing "a bad row, on its index"
      (let [{:keys [status body]} (call admin :post "/admin/api-orders"
                                        :body {:number "O-11" :children {:api-lines [{:description "ok"} {:qty "many"}]}})]
        (is (= 422 status))
        (is (seq (get-in body [:error :details :children :api-lines :1 :qty])))))
    (testing "children that are not an object"
      (is (= 422 (:status (call admin :post "/admin/api-orders" :body {:number "O-12" :children [1]})))))))

(deftest ^:integration patch-leaves-absent-fields
  (let [id (customer! :name "Alice" :email "alice@example.com" :nickname "Al")]
    (let [{:keys [status body]} (call admin :patch (str "/admin/api-customers/" id) :body {:name "Alicia"})]
      (is (= 200 status))
      (is (= "Alicia" (:name body))))
    (is (= {:name "Alicia" :email "alice@example.com" :nickname "Al"} (customer id)))
    (testing "null clears a field"
      (is (= 200 (:status (call admin :put (str "/admin/api-customers/" id) :body {:nickname nil}))))
      (is (nil? (:nickname (customer id)))))
    (testing "422 for a value the record cannot hold"
      (is (= 422 (:status (call admin :patch (str "/admin/api-customers/" id) :body {:name nil})))))
    (testing "404 for an unknown id"
      (is (= 404 (:status (call admin :patch (str "/admin/api-customers/" (random-uuid)) :body {:name "X"})))))))

(deftest ^:integration delete-and-bulk-delete
  (let [lone (customer!)
        with-order (customer!)]
    (order! with-order)
    (testing "204"
      (is (= 204 (:status (call admin :delete (str "/admin/api-customers/" lone)))))
      (is (nil? (customer lone))))
    (testing "409 when a rule keeps it, saying why"
      (let [{:keys [status body]} (call admin :delete (str "/admin/api-customers/" with-order))]
        (is (= 409 status))
        (is (= "conflict" (get-in body [:error :type])))
        (is (string? (get-in body [:error :message])))
        (is (some? (customer with-order)))))
    (testing "404 for an unknown id"
      (is (= 404 (:status (call admin :delete (str "/admin/api-customers/" (random-uuid))))))))
  (testing "bulk"
    (let [ids [(customer!) (customer!)]
          {:keys [status body]} (call admin :post "/admin/api-customers/bulk-delete" :body {:ids ids})]
      (is (= 200 status))
      (is (= 2 (:successCount body)))
      (is (every? nil? (map customer ids)))
      (is (= 400 (:status (call admin :post "/admin/api-customers/bulk-delete" :body {:ids "x"})))))))

(deftest ^:integration related-and-options
  (let [cid (customer! :name "Alice")]
    (order! cid)
    (testing "a has-many's records"
      (is (= ["O-1"] (map :number (get-in (call admin :get (str "/admin/api-customers/" cid "/related/api-orders"))
                                          [:body :records])))))
    (testing "404 for a relationship the entity does not have"
      (is (= 404 (:status (call admin :get (str "/admin/api-customers/" cid "/related/api-lines"))))))
    (testing "a foreign key's options, by its camelCase name"
      (let [{:keys [status body]} (call admin :get "/admin/api-orders/options/apiCustomerId" :query {"q" "Ali"})]
        (is (= 200 status))
        (is (= [{:id cid :label "Alice"}] (:options body)))))))

(deftest ^:integration actions
  (testing "none when the service runs none"
    (is (= [] (get-in (call admin :get "/admin/api-customers/actions") [:body :actions])))
    (is (= 404 (:status (call admin :post "/admin/api-customers/actions/touch" :body {:ids []})))))
  (testing "a service's actions, listed and run"
    (let [with-actions (app settings (->ActionService *svc*))
          id (customer!)]
      (is (= [{:name "touch" :label "Touch" :bulk true :requiresConfirmation false}]
             (get-in (call admin :get "/admin/api-customers/actions" :via with-actions) [:body :actions])))
      (is (= {:success true :affectedCount 1 :echo {:to "x"}}
             (:body (call admin :post "/admin/api-customers/actions/touch" :via with-actions
                          :body {:ids [id] :data {:to "x"}}))))
      (is (= 404 (:status (call admin :post "/admin/api-customers/actions/nope" :via with-actions :body {:ids [id]})))))))

(deftest ^:integration ^:security who-may
  (let [id (customer!)]
    (testing "401 without a user"
      (is (= 401 (:status (call nil :get "/admin/api-customers")))))
    (testing "403 for a user the UI refuses, on every endpoint"
      (doseq [[method uri body] [[:get "/admin/entities"]
                                 [:get "/admin/api-customers/config"]
                                 [:get "/admin/api-customers"]
                                 [:get (str "/admin/api-customers/" id)]
                                 [:post "/admin/api-customers" {:name "X" :email "x@example.com"}]
                                 [:patch (str "/admin/api-customers/" id) {:name "X"}]
                                 [:delete (str "/admin/api-customers/" id)]
                                 [:post "/admin/api-customers/bulk-delete" {:ids [id]}]
                                 [:get "/admin/api-customers/actions"]]]
        (is (= 403 (:status (call regular method uri :body body))) (str (name method) " " uri)))
      (is (some? (customer id))))
    (testing "under :enforce, by the user's rights as in the UI"
      (let [cfg    (assoc settings :authorization-mode :enforce
                          :access (fn [user] {:mode :enforce :platform-admin? false
                                              :rights (when (= (:id user) (:id regular))
                                                        [{:permission :admin.api-customers/read :scope {}}])}))
            viewer (app cfg *svc*)]
        (is (= 200 (:status (call regular :get "/admin/api-customers" :via viewer))))
        (is (= ["api-customers"] (map :name (get-in (call regular :get "/admin/entities" :via viewer) [:body :entities]))))
        (is (false? (get-in (call regular :get "/admin/api-customers/config" :via viewer) [:body :permissions :canEdit])))
        (is (= 403 (:status (call regular :patch (str "/admin/api-customers/" id) :via viewer :body {:name "X"}))))
        (is (= 403 (:status (call regular :delete (str "/admin/api-customers/" id) :via viewer))))))))

(deftest ^:integration ^:security a-tenants-admin-reaches-only-their-tenants-records
  (let [a (customer! :name "A" :tenant-id (str tenant-a))
        b (customer! :name "B" :tenant-id (str tenant-b))]
    (is (= ["A"] (map :name (get-in (call admin-of-a :get "/admin/api-customers") [:body :records]))))
    (is (= 200 (:status (call admin-of-a :get (str "/admin/api-customers/" a)))))
    (is (= 404 (:status (call admin-of-a :get (str "/admin/api-customers/" b)))))
    (is (= 404 (:status (call admin-of-a :patch (str "/admin/api-customers/" b) :body {:name "Taken"}))))
    (is (= 404 (:status (call admin-of-a :delete (str "/admin/api-customers/" b)))))
    (is (= "B" (:name (customer b))))
    (testing "on another tenant's host, nothing"
      (is (= 403 (:status (call admin-of-a :get "/admin/api-customers" :tenant tenant-b)))))))
