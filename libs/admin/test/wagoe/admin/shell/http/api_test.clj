(ns wagoe.admin.shell.http.api-test
  "The admin's JSON API (BOU-885): each UI action on the same ports, scoping
   and permissions, answered as JSON."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [muuntaja.core :as m]
            [reitit.ring :as ring]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.scoped-service :as scoped]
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
   :entity-discovery   {:mode :allowlist :allowlist #{:api-customers :api-orders :api-lines :api-tags :api-customer-tags}}
   :entities           {:api-customers {:label           "Customers"
                                        :title-field     :name
                                        :hide-fields     #{:secret-token}
                                        :platform-fields #{:plan}
                                        :scope           {:tenant-id :tenant-id}
                                        :fields          {:tier {:type :enum :options [[:gold "Gold"] [:silver "Silver"]]}}
                                        :has-many        [{:entity :api-orders :table :api_orders
                                                           :foreign-key :api-customer-id :label "Orders"
                                                           ;; Editable: an order may be without a customer, so linked (BOU-1189)
                                                           :fields [:number] :on-delete :restrict :editable true}
                                                          ;; A table the admin does not expose, with a secret
                                                          {:entity :api-tokens :table :api_tokens
                                                           :foreign-key :api-customer-id :label "Tokens"
                                                           :fields [:label] :on-delete :cascade}]}
                        :api-orders    {:label    "Orders"
                                        :has-many [{:entity :api-lines :table :api_lines
                                                    :foreign-key :api-order-id :label "Lines"
                                                    :fields [:description :qty] :editable true
                                                    :on-delete :cascade :min 1}]}
                        :api-lines     {:label "Lines" :platform-fields #{:qty}}
                        :api-tags      {:label "Tags" :title-field :name :soft-delete true}}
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
    (case action
      :touch   {:success? true :affected-count (count ids) :echo data}
      :guarded (throw (ex-info "Not for you" {:type :action-not-allowed :action action}))
      (throw (ex-info "No such action" {:type :action-not-found :action action}))))
  (list-available-actions [_ _]
    [{:name :touch :label "Touch" :bulk? true :requires-confirmation? false}])
  (register-action [_ _ _] false)
  (unregister-action [_ _ _] false))

(def ^:dynamic ^:private *db* nil)
(def ^:dynamic ^:private *svc* nil)
(def ^:dynamic ^:private *provider* nil)

(def ^:private uuid-col
  "MySQL has no UUID type; CHAR(36) reads as one."
  (if (= :mysql test-db/engine) "CHAR(36)" "UUID"))

(def ^:private zoned-col
  (if (= :mysql test-db/engine) "TIMESTAMP NULL" "TIMESTAMP WITH TIME ZONE"))

(defn- ddl
  "`s` with UUID and TIMESTAMPTZ spelled for the test's database."
  [s]
  (-> s (str/replace "UUID" uuid-col) (str/replace "TIMESTAMPTZ" zoned-col)))

(use-fixtures :each
  (fn [f]
    (test-db/with-db "admin_api"
      (fn [db-ctx]
        (doseq [stmt [(str "CREATE TABLE api_customers (id UUID PRIMARY KEY, name VARCHAR(50) NOT NULL,"
                           " email VARCHAR(100) NOT NULL UNIQUE, nickname VARCHAR(50),"
                           " active BOOLEAN DEFAULT TRUE NOT NULL, secret_token VARCHAR(50),"
                           " balance DECIMAL(10,2), birthday DATE, appointment_at TIMESTAMPTZ,"
                           " tier VARCHAR(10), plan VARCHAR(20),"
                           " tenant_id VARCHAR(36), created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)")
                      (str "CREATE TABLE api_orders (id UUID PRIMARY KEY, number VARCHAR(20) NOT NULL,"
                           " api_customer_id UUID REFERENCES api_customers(id))")
                      (str "CREATE TABLE api_lines (id UUID PRIMARY KEY,"
                           " api_order_id UUID NOT NULL REFERENCES api_orders(id),"
                           " description VARCHAR(50) NOT NULL, qty INT DEFAULT 1 NOT NULL)")
                      (str "CREATE TABLE api_tokens (id UUID PRIMARY KEY,"
                           " api_customer_id UUID NOT NULL REFERENCES api_customers(id),"
                           " label VARCHAR(50), token_hash VARCHAR(100))")
                      "CREATE TABLE api_tags (id UUID PRIMARY KEY, name VARCHAR(50) NOT NULL, deleted_at TIMESTAMP)"
                      (str "CREATE TABLE api_customer_tags (api_customer_id UUID NOT NULL REFERENCES api_customers(id),"
                           " api_tag_id UUID NOT NULL REFERENCES api_tags(id), PRIMARY KEY (api_customer_id, api_tag_id))")]]
          (db/execute-update! db-ctx {:raw (ddl stmt)}))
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

(defn- call [user method uri & {:keys [body query tenant via locale]}]
  ((or via (app)) (cond-> {:request-method method :uri uri :headers {} :query-params (or query {})
                           :i18n/catalogue catalogue :i18n/default-locale (or locale :en)}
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

(defn- column [table id col]
  (get (db/execute-one! *db* {:select [[col :v]] :from [table] :where [:= :id (parse-uuid (str id))]}) :v))

(defn- tag! [tag-name]
  (let [id (random-uuid)]
    (db/execute-update! *db* {:insert-into :api_tags :values [{:id id :name tag-name}]})
    (str id)))

(defn- enforce-app
  "The API under :enforce, `user` holding `permissions` everywhere."
  [user & permissions]
  (app (assoc settings :authorization-mode :enforce
              :access (fn [u] {:mode :enforce :platform-admin? false
                               :rights (when (= (:id u) (:id user))
                                         (mapv (fn [p] {:permission p :scope {}}) permissions))}))
       *svc*))

(deftest ^:integration entities-and-config
  (testing "the entities the user may view, labelled"
    (let [r (call admin :get "/admin/entities")]
      (is (= 200 (:status r)))
      (is (every? (set (map :name (get-in r [:body :entities]))) ["api-customers" "api-orders" "api-lines"]))
      (is (= "Customers" (:label (first (filter #(= "api-customers" (:name %)) (get-in r [:body :entities]))))))
      (is (every? #(and (string? (:label %)) (string? (:singularLabel %))) (get-in r [:body :entities]))
          "labels are text, never markers")))
  (testing "what a frontend renders, keys camelCase"
    (let [{:keys [status body]} (call admin :get "/admin/api-customers/config")
          by-name (into {} (map (juxt :name identity)) (:fields body))]
      (is (= 200 status))
      (is (= "id" (:primaryKey body)))
      (is (true? (get-in by-name ["name" :required])))
      (is (not (contains? by-name "secretToken")) "a hidden field is not in the config")
      (is (not-any? #{"secretToken"} (concat (:editableFields body) (:detailFields body))))
      (is (= "boolean" (get-in by-name ["active" :type])))
      (is (= [{:value "gold" :label "Gold"} {:value "silver" :label "Silver"}] (get-in by-name ["tier" :options])))
      (is (some #{"name"} (:editableFields body)))
      (is (= {:entity "api-orders" :label "Orders" :editable true :min nil} (first (:hasMany body))))
      (is (= "apiTags" (:key (first (:manyToMany body)))))
      (is (true? (get-in body [:permissions :canDelete])))))
  (testing "a foreign key names the entity its options come from"
    (let [fields (get-in (call admin :get "/admin/api-orders/config") [:body :fields])]
      (is (= "api-customers" (:references (first (filter #(= "apiCustomerId" (:name %)) fields))))))))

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
        (is (= 1 (get-in body [:error :details :children :api-lines :tooFew :min])))))
    (testing "a bad row, on its index"
      (let [{:keys [status body]} (call admin :post "/admin/api-orders"
                                        :body {:number "O-11" :children {:api-lines [{:description "ok"} {:qty "many"}]}})]
        (is (= 422 status))
        (is (seq (get-in body [:error :details :children :api-lines :rows :1 :qty])))))
    (testing "a blank row is skipped, a duplicate refused, as in the form"
      (is (= 201 (:status (call admin :post "/admin/api-orders"
                                :body {:number "O-13" :children {:api-lines [{:description "One"} {}]}}))))
      (is (= 422 (:status (call admin :post "/admin/api-orders"
                                :body {:number "O-14" :children {:api-lines [{:description ["Same" "Other"]}]}})))))
    (testing "a row field the form does not show is not read"
      (let [{:keys [status body]} (call admin :post "/admin/api-orders"
                                        :body {:number "O-15" :children {:api-lines [{:description "x" :id (str (random-uuid))}]}})]
        (is (= 201 status))
        (is (= 1 (count (get-in (call admin :get (str "/admin/api-orders/" (:id body) "/related/api-lines"))
                                [:body :records]))))))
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

(deftest ^:integration ^:security a-soft-deleted-record-is-not-updated
  ;; BOU-1190
  (let [id (tag! "Gone")]
    (is (= 204 (:status (call admin :delete (str "/admin/api-tags/" id)))))
    (is (= 404 (:status (call admin :patch (str "/admin/api-tags/" id) :body {:name "Back"}))))
    (is (= "Gone" (column :api_tags id :name)))))

(deftest ^:integration ^:security a-soft-deleted-record-is-not-deleted-again
  ;; BOU-1192
  (let [id (tag! "Gone")]
    (is (= 204 (:status (call admin :delete (str "/admin/api-tags/" id)))))
    (let [first-delete (column :api_tags id :deleted_at)
          {:keys [status body]} (call admin :post "/admin/api-tags/bulk-delete" :body {:ids [id]})]
      (is (= 200 status))
      (is (= {:successCount 0 :failedCount 1} (select-keys body [:successCount :failedCount])))
      (is (= first-delete (column :api_tags id :deleted_at))))))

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

(deftest ^:integration ^:security a-read-only-entity-is-read-and-never-written
  ;; BOU-1194: records another module writes, such as job runs
  (let [ro  (assoc-in settings [:entities :api-tags :permissions] {:create false :edit false :delete false})
        id  (tag! "kept")]
    (binding [*provider* (schema-repo/create-schema-repository *db* ro {})]
      (let [via (app ro (service/create-admin-service *db* *provider* (logging-no-op/create-logging-component {})
                                                      (error-reporting-no-op/create-error-reporting-component {}) ro))
            url (str "/admin/api-tags/" id)]
        (testing "read"
          (is (= 200 (:status (call admin :get "/admin/api-tags" :via via))))
          (is (= "kept" (get-in (call admin :get url :via via) [:body :name]))))
        (testing "every write refused"
          (doseq [[method uri body] [[:post "/admin/api-tags" {:name "new"}]
                                     [:patch url {:name "changed"}]
                                     [:delete url nil]
                                     [:post "/admin/api-tags/bulk-delete" {:ids [id]}]
                                     [:post (str url "/restore") nil]
                                     [:post "/admin/api-tags/actions/touch" {:ids [id]}]]]
            (is (= 403 (:status (call admin method uri :body body :via via))) (str (name method) " " uri))))
        (is (= "kept" (column :api_tags id :name)))
        (is (nil? (column :api_tags id :deleted_at)) "not deleted"))))
  (testing "a restore needs edit too, as the record page's Restore"
    (let [no-edit (assoc-in settings [:entities :api-tags :permissions] {:edit false})
          id      (tag! "gone")]
      (db/execute-update! *db* {:update :api_tags :set {:deleted_at [:raw "CURRENT_TIMESTAMP"]}
                                :where [:= :id (parse-uuid id)]})
      (binding [*provider* (schema-repo/create-schema-repository *db* no-edit {})]
        (let [via (app no-edit (service/create-admin-service *db* *provider* (logging-no-op/create-logging-component {})
                                                             (error-reporting-no-op/create-error-reporting-component {}) no-edit))]
          (is (= 403 (:status (call admin :post (str "/admin/api-tags/" id "/restore") :via via))))
          (is (some? (column :api_tags id :deleted_at)) "still deleted"))))))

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
    (is (= 404 (:status (call admin :post "/admin/api-customers/actions/touch" :body {:ids [(str (random-uuid))]})))))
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
                                 [:put (str "/admin/api-customers/" id) {:name "X"}]
                                 [:get "/admin/api-orders/options/apiCustomerId"]
                                 [:get (str "/admin/api-customers/" id "/related/api-orders")]
                                 [:post "/admin/api-customers/actions/touch" {:ids [id]}]
                                 [:delete (str "/admin/api-customers/" id)]
                                 [:post "/admin/api-customers/bulk-delete" {:ids [id]}]
                                 [:get "/admin/api-customers/actions"]]]
        (is (= 403 (:status (call regular method uri :body body))) (str (name method) " " uri)))
      (is (some? (customer id))))
    (testing "under :enforce, by the user's rights as in the UI"
      (let [viewer (enforce-app regular :admin.api-customers/read)]
        (is (= 200 (:status (call regular :get "/admin/api-customers" :via viewer))))
        (is (= ["api-customers"] (map :name (get-in (call regular :get "/admin/entities" :via viewer) [:body :entities]))))
        (is (false? (get-in (call regular :get "/admin/api-customers/config" :via viewer) [:body :permissions :canEdit])))
        (is (= 403 (:status (call regular :patch (str "/admin/api-customers/" id) :via viewer :body {:name "X"}))))
        (is (= 403 (:status (call regular :delete (str "/admin/api-customers/" id) :via viewer))))
        (is (= 403 (:status (call regular :post "/admin/api-customers" :via viewer
                                  :body {:name "X" :email "x@example.com"}))))
        (is (= 403 (:status (call regular :post "/admin/api-customers/bulk-delete" :via viewer :body {:ids [id]}))))
        (is (= 403 (:status (call regular :post "/admin/api-customers/actions/touch" :via viewer :body {:ids [id]}))))
        (is (some? (customer id))))
      (testing "a foreign key's options need view on the entity they come from"
        (let [orders-only (enforce-app regular :admin.api-orders/read)]
          (is (= 200 (:status (call regular :get "/admin/api-orders" :via orders-only))))
          (is (= 403 (:status (call regular :get "/admin/api-orders/options/apiCustomerId" :via orders-only)))))))))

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

(deftest ^:integration ^:security a-tenants-admin-bulk-deletes-only-their-tenants-records
  (let [a (customer! :name "A" :tenant-id (str tenant-a))
        b (customer! :name "B" :tenant-id (str tenant-b))]
    (is (= 404 (:status (call admin-of-a :post "/admin/api-customers/bulk-delete" :body {:ids [a b]}))))
    (is (some? (customer a)) "nothing went")
    (is (some? (customer b)))))

(deftest ^:integration bulk-delete-with-a-refused-or-unknown-record
  (testing "a refused record refuses them all, as in the UI"
    (let [deletable  (customer!)
          restricted (customer!)
          _          (order! restricted)
          {:keys [status body]} (call admin :post "/admin/api-customers/bulk-delete"
                                      :body {:ids [deletable restricted]})]
      (is (= 409 status))
      (is (= "conflict" (get-in body [:error :type])))
      (is (some? (customer deletable)))
      (is (some? (customer restricted)))))
  (testing "an unknown id is counted as failed"
    (let [deletable (customer!)
          {:keys [status body]} (call admin :post "/admin/api-customers/bulk-delete"
                                      :body {:ids [deletable (str (random-uuid))]})]
      (is (= 200 status))
      (is (= {:successCount 1 :failedCount 1} (select-keys body [:successCount :failedCount])))
      (is (nil? (customer deletable)))))
  (testing "more ids than a page is a 400"
    (is (= 400 (:status (call admin :post "/admin/api-customers/bulk-delete"
                              :body {:ids (vec (repeatedly 201 #(str (random-uuid))))}))))))

(deftest ^:integration each-type-is-read-as-the-form-reads-it
  (doseq [[field good echoed bad] [[:balance "12.50" 12.5 "abc"]
                                   [:birthday "2024-02-29" "2024-02-29" "2024-02-31"]
                                   [:appointmentAt "2026-01-02T03:04:05Z" "2026-01-02T03:04:05Z" "nope"]
                                   [:tier "gold" "gold" "platinum"]]]
    (testing (name field)
      (let [{:keys [status body]} (call admin :post "/admin/api-customers"
                                        :body {:name "T" :email (str (random-uuid) "@example.com") field good})]
        (is (= 201 status))
        (is (= echoed (get body field)) "echoed")
        (is (= echoed (get-in (call admin :get (str "/admin/api-customers/" (:id body))) [:body field])) "stored"))
      (when bad
        (let [{:keys [status body]} (call admin :post "/admin/api-customers"
                                          :body {:name "T" :email (str (random-uuid) "@example.com") field bad})]
          (is (= 422 status))
          (is (seq (get-in body [:error :details :errors field])))))))
  (testing "a foreign key's UUID"
    (let [cid (customer!)
          {:keys [status body]} (call admin :post "/admin/api-orders"
                                      :body {:number "O-1" :apiCustomerId cid
                                             :children {:api-lines [{:description "x"}]}})]
      (is (= 201 status))
      (is (= cid (:apiCustomerId body))))
    (is (= 422 (:status (call admin :post "/admin/api-orders"
                              :body {:number "O-2" :apiCustomerId "x" :children {:api-lines [{:description "x"}]}}))))))

(deftest ^:integration ^:security hidden-and-readonly-fields
  (testing "a hidden field is never answered, and never written (BOU-1151)"
    (let [{:keys [status body]} (call admin :post "/admin/api-customers"
                                      :body {:name "H" :email "h@example.com" :secretToken "s"})]
      (is (= 201 status))
      (is (not (contains? body :secretToken)))
      (is (nil? (column :api_customers (:id body) :secret_token)))
      (doseq [method [:patch :put]]
        (is (not (contains? (:body (call admin method (str "/admin/api-customers/" (:id body))
                                         :body {:nickname "x" :secretToken "s"}))
                            :secretToken)))
        (is (nil? (column :api_customers (:id body) :secret_token))))))
  (testing "a read-only field is left out of a write"
    (let [{:keys [body]} (call admin :post "/admin/api-customers"
                               :body {:name "R" :email "r@example.com" :createdAt "2000-01-01T00:00:00Z"})
          created (:createdAt body)]
      (is (not (str/starts-with? (str created) "2000")))
      (is (= 200 (:status (call admin :patch (str "/admin/api-customers/" (:id body)) :body {:createdAt "2000-01-01T00:00:00Z"}))))
      (is (= created (get-in (call admin :get (str "/admin/api-customers/" (:id body))) [:body :createdAt]))))))

(deftest ^:integration patch-edge-cases
  (let [id (customer! :name "Alice" :email "alice@example.com" :nickname "Al")]
    (customer! :email "taken@example.com")
    (testing "a taken value"
      (let [{:keys [status body]} (call admin :patch (str "/admin/api-customers/" id) :body {:email "taken@example.com"})]
        (is (= 422 status))
        (is (seq (get-in body [:error :details :errors :email])))))
    (testing "nothing sent, nothing changed"
      (is (= 200 (:status (call admin :patch (str "/admin/api-customers/" id) :body {}))))
      (is (= {:name "Alice" :email "alice@example.com" :nickname "Al"} (customer id))))
    (testing "null clears"
      (is (= 200 (:status (call admin :patch (str "/admin/api-customers/" id) :body {:nickname nil}))))
      (is (nil? (:nickname (customer id)))))
    (testing "a field that is not one"
      (is (= 422 (:status (call admin :patch (str "/admin/api-customers/" id) :body {:shoeSize 44})))))
    (testing "an enum value outside its options"
      (let [{:keys [status body]} (call admin :patch (str "/admin/api-customers/" id) :body {:tier "platinum"})]
        (is (= 422 status))
        (is (= ["Not one of the choices"] (get-in body [:error :details :errors :tier])))
        (is (not= "platinum" (:tier (customer id))) "nothing saved")))))

(deftest ^:integration many-to-many-links-are-read-back
  (let [t1 (tag! "red")
        t2 (tag! "blue")
        {:keys [status body]} (call admin :post "/admin/api-customers"
                                    :body {:name "L" :email "l@example.com" :apiTags [t1 t2]})
        id (:id body)]
    (is (= 201 status))
    (is (= #{t1 t2} (set (:apiTags body))))
    (is (= #{t1 t2} (set (get-in (call admin :get (str "/admin/api-customers/" id)) [:body :apiTags]))))
    (is (= [t2] (get-in (call admin :patch (str "/admin/api-customers/" id) :body {:apiTags [t2]}) [:body :apiTags])))))

(deftest ^:integration ^:security related-answers-only-the-panels-columns
  (let [cid (customer!)]
    (db/execute-update! *db* {:insert-into :api_tokens
                              :values [{:id (random-uuid) :api_customer_id (parse-uuid cid)
                                        :label "CI" :token_hash "hash-of-secret"}]})
    (let [[row :as rows] (get-in (call admin :get (str "/admin/api-customers/" cid "/related/api-tokens")) [:body :records])]
      (is (= 1 (count rows)))
      (is (= #{:id :label} (set (keys row))))
      (is (not (str/includes? (pr-str rows) "hash-of-secret"))))))

(deftest ^:integration related-limits-and-misses
  (let [cid (customer!)
        empty-cid (customer!)
        related #(get-in (call admin :get (str "/admin/api-customers/" %1 "/related/api-orders") :query %2) [:body :records])]
    (order! cid)
    (order! cid)
    (is (= 1 (count (related cid {"limit" "1"}))))
    (is (= 1 (count (related cid {"limit" "0"}))) "at least one")
    (is (= 2 (count (related cid {"limit" "abc"}))))
    (is (= 2 (count (related cid {"limit" "100000"}))))
    (is (= [] (related empty-cid {})))
    (is (= 404 (:status (call admin :get (str "/admin/api-customers/" (random-uuid) "/related/api-orders")))))
    (testing "options of a field that is no foreign key"
      (is (= 404 (:status (call admin :get "/admin/api-orders/options/number")))))))

(deftest ^:integration messages-are-translated
  (testing "a required field"
    (is (= ["Field is required"]
           (get-in (call admin :post "/admin/api-customers" :body {:email "m@example.com"})
                   [:body :error :details :errors :name]))))
  (let [cid (customer!)]
    (order! cid)
    (testing "a refused delete, in English and in Dutch"
      (is (= "Cannot delete Customer: Orders (1) still refer to it"
             (get-in (call admin :delete (str "/admin/api-customers/" cid)) [:body :error :message])))
      (is (= "Kan Customer niet verwijderen: Orders (1) verwijzen er nog naar"
             (get-in (call admin :delete (str "/admin/api-customers/" cid) :locale :nl) [:body :error :message]))))
    (testing "each error carries a correlation id"
      (is (string? (get-in (call admin :delete (str "/admin/api-customers/" cid)) [:body :error :correlation-id]))))))

(deftest ^:integration action-errors
  (let [with-actions (app settings (->ActionService *svc*))
        id (customer!)]
    (is (every? (comp string? :label) (get-in (call admin :get "/admin/api-customers/actions" :via with-actions) [:body :actions])))
    (is (= 403 (:status (call admin :post "/admin/api-customers/actions/guarded" :via with-actions :body {:ids [id]}))))
    (is (= 400 (:status (call admin :post "/admin/api-customers/actions/touch" :via with-actions :body {:ids [id] :data [1]}))))
    (is (= 400 (:status (call admin :post "/admin/api-customers/actions/touch" :via with-actions :body {:ids id}))))
    (is (= 400 (:status (call admin :post "/admin/api-customers/actions/touch" :via with-actions :body {:ids []})))
        "an action names the records it acts on")))

(deftest ^:integration ^:security scoped-callers-run-actions-only-on-their-records
  (let [svc (->ActionService *svc*)
        a   (customer! :tenant-id (str tenant-a))
        b   (customer! :tenant-id (str tenant-b))
        via (app settings svc)]
    (is (= [{:name "touch" :label "Touch" :bulk true :requiresConfirmation false}]
           (get-in (call admin-of-a :get "/admin/api-customers/actions" :via via) [:body :actions])))
    (is (= 200 (:status (call admin-of-a :post "/admin/api-customers/actions/touch" :via via :body {:ids [a]}))))
    (is (= 404 (:status (call admin-of-a :post "/admin/api-customers/actions/touch" :via via :body {:ids [a b]}))))))

(deftest ^:integration ^:security platform-fields-stay-the-platforms
  (let [a (customer! :tenant-id (str tenant-a) :plan "basic")]
    (testing "on the record"
      (is (= 200 (:status (call admin-of-a :patch (str "/admin/api-customers/" a) :body {:plan "pro"}))))
      (is (= "basic" (column :api_customers a :plan))))
    (testing "on a child row created with its parent"
      (let [{:keys [status body]} (call admin-of-a :post "/admin/api-orders"
                                        :body {:number "O-P" :children {:api-lines [{:description "x" :qty 5}]}})]
        (is (= 201 status))
        (is (= [1] (map :qty (db/execute-query! *db* {:select [:qty] :from [:api_lines]
                                                      :where [:= :api_order_id (parse-uuid (:id body))]}))))))
    (testing "the scoped service drops them from child rows itself"
      (let [svc (scoped/->ScopedAdminService *svc* *provider* (assoc admin-of-a ::scoped/tenant-id tenant-a))
            {:keys [children]} (ports/create-entity-with-children svc :api-orders {:number "O-Q"}
                                                                  {:api-lines [{:description "y" :qty 5}]})]
        (is (= 1 (column :api_lines (get-in (first children) [:record :id]) :qty)))))
    (testing "a platform admin sets them"
      (call admin :patch (str "/admin/api-customers/" a) :body {:plan "pro"})
      (is (= "pro" (column :api_customers a :plan))))))

(deftest ^:integration ^:security every-api-route-checks-for-itself
  (let [routes (:api (admin-http/admin-routes *svc* *provider* settings nil))]
    (is (seq routes))
    (is (every? #(= :self (:authorization (second %))) routes))))

(deftest ^:integration a-child-is-linked-and-unlinked-through-the-api
  ;; BOU-1189: the parent's page links and unlinks, so the API does too
  (let [c     (customer!)
        o     (order! c)
        other (customer!)
        path  (fn [cust op] (str "/admin/api-customers/" cust "/related/api-orders/" op))
        owner (fn [id] (some-> (db/execute-one! *db* {:select [:api_customer_id] :from [:api_orders]
                                                      :where [:= :id (parse-uuid id)]})
                               :api-customer-id str))]
    (testing "unlinked, the order is kept without a customer"
      (let [{:keys [status body]} (call admin :post (path c "unlink") :body {:id o})]
        (is (= 200 status))
        (is (= "O-1" (:number body))))
      (is (nil? (owner o))))
    (testing "linked to another"
      (is (= 200 (:status (call admin :post (path other "link") :body {:id o}))))
      (is (= other (owner o))))
    (testing "one of another customer is neither linked nor unlinked here: 404"
      (is (= 404 (:status (call admin :post (path c "link") :body {:id o}))))
      (is (= 404 (:status (call admin :post (path c "unlink") :body {:id o})))))
    (testing "a has-many whose foreign key may not be empty: 422; no id: 400; no right: 403"
      (is (= 422 (:status (call admin :post (str "/admin/api-orders/" o "/related/api-lines/link") :body {:id (str (random-uuid))}))))
      (is (= 400 (:status (call admin :post (path other "unlink") :body {}))))
      (is (= 403 (:status (call regular :post (path other "unlink") :body {:id o})))))))

(deftest ^:integration a-soft-deleted-record-is-restored-through-the-api
  ;; BOU-1187: the screen restores, so the API does too
  (let [id (random-uuid)]
    (db/execute-update! *db* {:insert-into :api_tags :values [{:id id :name "Gone"}]})
    (is (= 204 (:status (call admin :delete (str "/admin/api-tags/" id)))))
    (is (= 404 (:status (call admin :get (str "/admin/api-tags/" id)))))
    (is (= 403 (:status (call regular :post (str "/admin/api-tags/" id "/restore")))))
    (let [{:keys [status body]} (call admin :post (str "/admin/api-tags/" id "/restore"))]
      (is (= 200 status))
      (is (= "Gone" (:name body))))
    (is (= 200 (:status (call admin :get (str "/admin/api-tags/" id)))))
    (testing "404 for a live record, and for an entity without soft delete"
      (is (= 404 (:status (call admin :post (str "/admin/api-tags/" id "/restore")))))
      (is (= 404 (:status (call admin :post (str "/admin/api-customers/" (customer!) "/restore"))))))))
