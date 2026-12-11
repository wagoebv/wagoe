(ns wagoe.admin.shell.create-with-children-test
  "BOU-570: a parent whose editable has-many has a :min is created with its
   first children, in one form and one transaction; fewer than :min is
   refused. A parent without one keeps the create-then-add flow."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [wagoe.admin.core.forms :as forms]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http.handlers.crud :as crud]
            [wagoe.admin.shell.http.handlers.detail :as detail]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.scoped-service :as scoped]
            [wagoe.admin.shell.service :as service]
            [wagoe.events.ports :as events]
            [wagoe.events.shell.module-wiring]
            [wagoe.i18n.shell.catalogue :as catalogue]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]
            [wagoe.test.logging :refer [logged-errors with-silent-logging]]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private lines-rel
  {:entity :nc-lines :table :nc_lines :foreign-key :nc-invoice-id
   :label "Lines" :fields [:description] :editable true :on-delete :cascade :min 1})

(def ^:private config
  {:entity-discovery {:mode :allowlist :allowlist #{:nc-invoices :nc-lines :nc-drafts :tc-orders :tc-items :tc-customers}}
   :entities         {:nc-invoices {:label "Invoices" :has-many [lines-rel]}
                      :nc-lines    {:label "Line"}
                      ;; The same table, without a :min: today's flow.
                      :nc-drafts   {:label "Drafts" :table-name :nc-invoices
                                    :has-many [(dissoc lines-rel :min)]}
                      :tc-orders   {:label "Orders" :scope {:tenant-id :tenant-id}
                                    :has-many [{:entity :tc-items :table :tc_items :foreign-key :tc-order-id
                                                :label "Items" :fields [:description :tenant-id :tc-customer-id] :editable true :min 1}]}
                      :tc-items    {:label "Item" :scope {:tenant-id :tenant-id}}
                      :tc-customers {:label "Customers" :scope {:tenant-id :tenant-id}}}
   :pagination       {:default-page-size 20 :max-page-size 200}})

(def ^:private ^:dynamic *db* nil)

(use-fixtures :once
  (fn [f]
    (let [ctx (db-factory/db-context {:adapter       :h2
                                      :database-path "mem:admin_nested_create;DB_CLOSE_DELAY=-1"
                                      :pool          {:minimum-idle 1 :maximum-pool-size 3}})]
      (db/execute-update! ctx {:raw "CREATE TABLE nc_invoices (id UUID PRIMARY KEY, number VARCHAR(20) NOT NULL)"})
      (db/execute-update! ctx {:raw "CREATE TABLE nc_lines (id UUID PRIMARY KEY,
                                                           nc_invoice_id UUID NOT NULL REFERENCES nc_invoices(id),
                                                           description VARCHAR(50) NOT NULL,
                                                           qty INT DEFAULT 1 NOT NULL,
                                                           CONSTRAINT uq_nc_lines UNIQUE (nc_invoice_id, description))"})
      (db/execute-update! ctx {:raw "CREATE TABLE tc_customers (id UUID PRIMARY KEY, name VARCHAR(20) NOT NULL, tenant_id VARCHAR(36))"})
      (db/execute-update! ctx {:raw "CREATE TABLE tc_orders (id UUID PRIMARY KEY, number VARCHAR(20) NOT NULL, tenant_id VARCHAR(36),
                                                            tc_customer_id UUID REFERENCES tc_customers(id))"})
      (db/execute-update! ctx {:raw "CREATE TABLE tc_items (id UUID PRIMARY KEY, tc_order_id UUID NOT NULL REFERENCES tc_orders(id),
                                                           description VARCHAR(50) NOT NULL, tenant_id VARCHAR(36),
                                                           tc_customer_id UUID REFERENCES tc_customers(id))"})
      (try (binding [*db* ctx] (f))
           (finally
             (db/execute-update! ctx {:raw "DROP TABLE tc_items"})
             (db/execute-update! ctx {:raw "DROP TABLE tc_orders"})
             (db/execute-update! ctx {:raw "DROP TABLE tc_customers"})
             (db/execute-update! ctx {:raw "DROP TABLE nc_lines"})
             (db/execute-update! ctx {:raw "DROP TABLE nc_invoices"})
             (db-factory/close-db-context! ctx))))))

(use-fixtures :each
  (fn [f]
    (db/execute-update! *db* {:raw "DELETE FROM tc_items"})
    (db/execute-update! *db* {:raw "DELETE FROM tc_orders"})
    (db/execute-update! *db* {:raw "DELETE FROM tc_customers"})
    (db/execute-update! *db* {:raw "DELETE FROM nc_lines"})
    (db/execute-update! *db* {:raw "DELETE FROM nc_invoices"})
    (f)))

(defn- system [& [bus]]
  (let [sp (schema-repo/create-schema-repository *db* config)]
    {:sp sp :svc (service/create-admin-service *db* sp nil nil config bus)}))

(defn- count-rows [table]
  (:total (db/execute-one! *db* {:select [[:%count.* :total]] :from [table]})))

(def ^:private i18n-catalogue
  (catalogue/create-map-catalogue (catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id (random-uuid) :role :admin :active true})

(defn- request [method entity & [form path]]
  {:request-method      method
   :uri                 (str "/web/admin/" (name entity))
   :user                admin
   :headers             {}
   :path-params         (merge {:entity (name entity)} path)
   :form-params         form
   :i18n/catalogue      i18n-catalogue
   :i18n/default-locale :en})

(defn- line [index field]
  (forms/child-param :nc-lines index field))

(deftest ^:integration the-service-creates-parent-and-children-together
  (let [{:keys [svc]} (system)
        {:keys [record children]} (ports/create-entity-with-children
                                   svc :nc-invoices {:number "INV-1"}
                                   {:nc-lines [{:description "Hours"} {:description "Travel" :qty 2}]})]
    (is (= "INV-1" (:number record)))
    (is (= 2 (count children)))
    (is (every? #(= (:id record) (get-in % [:record :nc-invoice-id])) children))
    (is (= 1 (:qty (:record (first children)))) "a child's column default applies")))

(deftest ^:integration ^:security a-hidden-child-field-is-not-written-but-its-key-is
  ;; A child that hides its foreign key still gets it: the service sets it,
  ;; after the hidden fields a request sent are left out (BOU-1151).
  (let [cfg (assoc-in config [:entities :nc-lines :hide-fields] #{:nc-invoice-id :qty})
        sp  (schema-repo/create-schema-repository *db* cfg)
        svc (service/create-admin-service *db* sp nil nil cfg nil)
        {:keys [record children]} (ports/create-entity-with-children
                                   svc :nc-invoices {:number "INV-H"}
                                   {:nc-lines [{:description "Hours" :qty 9}]})
        stored (db/execute-one! *db* {:select [:nc-invoice-id :qty] :from [:nc-lines]
                                      :where [:= :id (str (get-in (first children) [:record :id]))]})]
    (is (= (str (:id record)) (str (:nc-invoice-id stored))) "the key the service sets is written")
    (is (= 1 (:qty stored)) "the hidden qty sent is not: the column default applies")))

(deftest ^:integration the-service-refuses-fewer-than-min
  (let [{:keys [svc]} (system)
        e (try (ports/create-entity-with-children svc :nc-invoices {:number "INV-2"} {:nc-lines []})
               nil
               (catch clojure.lang.ExceptionInfo e e))]
    (is (= :validation-error (:type (ex-data e))))
    (is (= {:nc-lines {:min 1 :count 0 :label "Lines"}} (:too-few (ex-data e))))
    (is (zero? (count-rows :nc_invoices)))))

(deftest ^:integration a-failing-child-rolls-the-parent-back
  (let [{:keys [svc]} (system)
        e (with-silent-logging
            (try (ports/create-entity-with-children svc :nc-invoices {:number "INV-3"}
                                                    {:nc-lines [{:description "ok"} {:qty 3}]})
                 nil
                 (catch clojure.lang.ExceptionInfo e e)))]
    (is (= :validation-error (:type (ex-data e))))
    (is (= {:entity :nc-lines :index 1} (:child (ex-data e))) "names the row")
    (is (zero? (count-rows :nc_invoices)))
    (is (zero? (count-rows :nc_lines)))))

(deftest ^:integration each-child-publishes-its-created-event
  (let [bus  (ig/init-key :wagoe/events {:provider :memory})
        seen (atom [])]
    (try
      (events/subscribe! bus :admin #(swap! seen conj %))
      (let [{:keys [svc]} (system bus)]
        (ports/create-entity-with-children svc :nc-invoices {:number "INV-4"}
                                           {:nc-lines [{:description "a"} {:description "b"}]})
        (loop [n 0]
          (when (and (< n 100) (< (count @seen) 3)) (Thread/sleep 20) (recur (inc n))))
        (is (= {:nc-invoices 1 :nc-lines 2}
               (frequencies (map #(get-in % [:payload :entity])
                                 (filter #(= :admin/entity-created (:type %)) @seen))))))
      (finally (ig/halt-key! :wagoe/events bus)))))

(deftest ^:integration the-create-form-has-min-child-rows
  (let [{:keys [sp svc]} (system)
        body (str (:body ((detail/new-entity-handler svc sp config) (request :get :nc-invoices))))]
    (is (str/includes? body (str "name=\"" (line 0 :description) "\"")))
    (is (not (str/includes? body (line 1 :description))) "as many as :min")
    (is (not (str/includes? body (str "name=\"" (line 0 :nc-invoice-id) "\""))) "the parent sets the foreign key")
    (is (str/includes? body "hx-get=\"/web/admin/nc-invoices/new/rows/nc-lines\"") "more are added through HTMX")
    (testing "a parent without :min keeps today's form"
      (let [body (str (:body ((detail/new-entity-handler svc sp config) (request :get :nc-drafts))))]
        (is (not (str/includes? body "__child.")))))))

(deftest ^:integration the-row-endpoint-answers-a-new-row
  (let [{:keys [sp svc]} (system)
        handler (detail/new-child-row-handler svc sp config)
        row     #(str (:body (handler (request :get :nc-invoices nil {:child "nc-lines"}))))
        index   #(second (re-find #"__child\.nc-lines\.(\d+)\.description" %))
        [a b]   [(row) (row)]]
    (is (some? (index a)))
    (is (not= (index a) (index b)) "each row its own index")
    (is (str/includes? a "child-row"))))

(deftest ^:integration the-form-creates-parent-and-children
  (let [{:keys [sp svc]} (system)
        response ((crud/create-entity-handler svc sp config)
                  (request :post :nc-invoices {"number" "INV-5"
                                               (line 0 :description) "Hours"
                                               (line 0 :qty) "4"
                                               (line 7 :description) "Travel"
                                               (line 7 :qty) ""}))]
    (is (< (:status response 200) 400) (str "status was " (:status response)))
    (is (= 1 (count-rows :nc_invoices)))
    (is (= #{["Hours" 4] ["Travel" 1]}
           (set (map (juxt :description :qty)
                     (db/execute-query! *db* {:select [:*] :from [:nc_lines]})))))))

(deftest ^:integration the-form-refuses-fewer-than-min
  (let [{:keys [sp svc]} (system)
        response ((crud/create-entity-handler svc sp config)
                  (request :post :nc-invoices {"number" "INV-6" (line 0 :description) "  "}))
        body     (str (:body response))]
    (is (= 422 (:status response)))
    (is (str/includes? body "Lines: at least 1 required, 0 given"))
    (is (str/includes? body (str "name=\"" (line 0 :description) "\"")) "the row is still there to fill in")
    (is (zero? (count-rows :nc_invoices)))))

(deftest ^:integration a-bad-child-row-is-marked-and-nothing-is-written
  (let [{:keys [sp svc]} (system)
        response ((crud/create-entity-handler svc sp config)
                  (request :post :nc-invoices {"number" "INV-7"
                                               (line 0 :description) "Hours"
                                               (line 3 :description) ""
                                               (line 3 :qty) "forty"}))
        body     (str (:body response))]
    (is (= 422 (:status response)))
    (is (re-find (re-pattern (str "has-errors\"><label for=\"" (java.util.regex.Pattern/quote (line 3 :qty)) "\"")) body)
        "the field in its row carries the error")
    (is (str/includes? body "value=\"forty\"") "as typed")
    (is (zero? (count-rows :nc_invoices)))
    (is (zero? (count-rows :nc_lines)))))

(defn- post! [form]
  (let [{:keys [sp svc]} (system)]
    ((crud/create-entity-handler svc sp config) (request :post :nc-invoices form))))

(deftest ^:integration a-row-index-too-large-to-read-is-not-a-500
  (let [response (post! {"number" "INV-8"
                         (line 0 :description) "Hours"
                         "__child.nc-lines.99999999999999999999.description" "x"})]
    (is (< (:status response 200) 400) (str "status was " (:status response)))
    (is (= 1 (count-rows :nc_lines)) "the unreadable row is dropped")))

(deftest ^:integration added-rows-get-random-indexes
  ;; A per-process counter gives two replicas the same indexes, and two rows
  ;; with one index merge into one.
  (let [{:keys [sp svc]} (system)
        handler (detail/new-child-row-handler svc sp config)
        index   #(parse-long (second (re-find #"__child\.nc-lines\.(\d+)\.description"
                                              (str (:body (handler (request :get :nc-invoices nil {:child "nc-lines"})))))))
        indexes (repeatedly 20 index)]
    (is (every? #(< 0 % 1000000000) indexes) "a positive index the parser reads")
    (is (< 1 (count (set indexes))))))

(deftest ^:integration two-rows-under-one-index-are-refused
  (let [response (post! {"number" "INV-9"
                         (line 5 :description) ["Hours" "Travel"]})
        body     (str (:body response))]
    (is (= 422 (:status response)))
    (is (str/includes? body "Two rows were sent under one index"))
    (is (zero? (count-rows :nc_invoices)))))

(deftest ^:integration more-rows-than-the-cap-are-refused
  (let [n        (inc forms/max-child-rows)
        response (post! (into {"number" "INV-10"}
                              (for [i (range n)] [(line i :description) (str "line " i)])))
        body     (str (:body response))]
    (is (= 422 (:status response)))
    (is (str/includes? body (str "at most " forms/max-child-rows " allowed, " n " given")))
    (is (zero? (count-rows :nc_invoices))))
  (testing "the service refuses them too"
    (let [{:keys [svc]} (system)
          e (try (ports/create-entity-with-children
                  svc :nc-invoices {:number "INV-11"}
                  {:nc-lines (vec (repeat (inc forms/max-child-rows) {:description "x"}))})
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (= :validation-error (:type (ex-data e))))
      (is (contains? (:too-many (ex-data e)) :nc-lines))
      (is (zero? (count-rows :nc_invoices))))))

(deftest ^:integration crafted-row-fields-are-ignored
  (let [{:keys [sp svc]} (system)
        other   (:record (ports/create-entity-with-children svc :nc-invoices {:number "OTHER"}
                                                            {:nc-lines [{:description "theirs"}]}))
        crafted (random-uuid)
        response ((crud/create-entity-handler svc sp config)
                  (request :post :nc-invoices {"number" "INV-12"
                                               (line 0 :description) "Hours"
                                               (line 0 :nc-invoice-id) (str (:id other))
                                               (line 0 :id) (str crafted)
                                               "__child.nc-drafts.0.number" "SMUGGLED"}))
        mine    (db/execute-one! *db* {:select [:*] :from [:nc_invoices] :where [:= :number "INV-12"]})
        lines   (db/execute-query! *db* {:select [:*] :from [:nc_lines] :where [:= :description "Hours"]})]
    (is (< (:status response 200) 400) (str "status was " (:status response)))
    (testing "the foreign key is the new parent's, not the one sent"
      (is (= [(:id mine)] (map :nc-invoice-id lines))))
    (testing "a read-only field is not written"
      (is (not= crafted (:id (first lines)))))
    (testing "rows for an entity the parent is not created with are not written"
      (is (= 2 (count-rows :nc_invoices)))
      (is (nil? (db/execute-one! *db* {:select [:*] :from [:nc_invoices] :where [:= :number "SMUGGLED"]}))))))

(defn- marked? [body field]
  (boolean (re-find (re-pattern (str "has-errors\"><label for=\"" (java.util.regex.Pattern/quote field) "\"")) body)))

(deftest ^:integration a-child-row-on-a-taken-key-is-a-409-on-its-row
  ;; A key over two columns, one of them the parent's id (BOU-721).
  (let [[response errors] (logged-errors #(post! {"number"              "INV-13"
                                                  (line 0 :description) "Hours"
                                                  (line 4 :description) "Hours"}))
        body              (str (:body response))]
    (is (= 409 (:status response)))
    (is (= [] errors))
    (is (str/includes? body "Taken in this combination"))
    (is (= [(line 4 :description)] (filter #(marked? body %) [(line 0 :description) (line 4 :description)]))
        "the row the database refused, and only it")
    (is (zero? (count-rows :nc_invoices)))))

(defn- thrown-data
  "The ex-data `(f)` throws, or nil."
  [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))

(deftest ^:integration ^:security a-tenants-admin-creates-children-only-in-their-tenant
  ;; Only the parent's scope was checked: a child row named any tenant, or none (BOU-992)
  (let [{:keys [svc sp]} (system)
        [a b]    [(str (random-uuid)) (str (random-uuid))]
        as-a     (scoped/for-request svc sp {:user {:id (random-uuid) :role :admin :tenant-id a}})
        create!  #(ports/create-entity-with-children as-a :tc-orders {:number "O-1" :tenant-id a} {:tc-items %&})
        refused? #(= :validation-error (:type (thrown-data (fn [] (apply create! %&)))))]
    (is (refused? {:description "x" :tenant-id b}) "another tenant's")
    (is (refused? {:description "x" :tenant-id nil}) "no tenant's")
    (is (refused? {:description "x"}) "a row that names no tenant at all")
    (is (zero? (count-rows :tc_orders)))
    (is (= {:entity :tc-items :index 1}
           (:child (thrown-data #(create! {:description "ok" :tenant-id a} {:description "bad" :tenant-id b}))))
        "the refusal names the row, so the form marks it")
    (create! {:description "x" :tenant-id a})
    (is (= 1 (count-rows :tc_items)))))

(deftest ^:integration ^:security a-tenants-admin-points-a-foreign-key-only-at-their-tenants-records
  ;; A belongs-to value was not checked: an item of A's hung under B's order (BOU-997)
  (let [{:keys [svc sp]} (system)
        [a b]         [(str (random-uuid)) (str (random-uuid))]
        order         #(:id (:record (ports/create-entity-with-children svc :tc-orders {:number "O" :tenant-id %}
                                                                        {:tc-items [{:description "first" :tenant-id %}]})))
        customer      #(:id (ports/create-entity svc :tc-customers {:name "C" :tenant-id %}))
        [mine theirs] [(order a) (order b)]
        [ours others] [(customer a) (customer b)]
        as-a          (scoped/for-request svc sp {:user {:id (random-uuid) :role :admin :tenant-id a}})
        item          (:id (ports/create-entity as-a :tc-items {:description "ok" :tenant-id a :tc-order-id mine}))]
    (is (some? item) "their own tenant's order")
    (testing "create, update and one field"
      (is (= ["No such record"]
             (get-in (thrown-data #(ports/create-entity as-a :tc-items {:description "x" :tenant-id a :tc-order-id theirs}))
                     [:errors :tc-order-id])))
      (is (contains? (:errors (thrown-data #(ports/update-entity as-a :tc-items item {:tc-order-id theirs}))) :tc-order-id))
      (is (contains? (:errors (thrown-data #(ports/update-entity-field as-a :tc-items item :tc-order-id theirs)))
                     :tc-order-id)))
    (is (= #{mine} (set (map :tc-order-id (db/execute-query! *db* {:select [:tc_order_id] :from [:tc_items]
                                                                   :where [:= :tenant_id a]})))))
    (testing "a nested create, on the parent and on a child row"
      (let [nested! #(ports/create-entity-with-children as-a :tc-orders (merge {:number "O-2" :tenant-id a} %1)
                                                        {:tc-items %2})
            row     {:description "x" :tenant-id a}]
        (is (contains? (:errors (thrown-data #(nested! {:tc-customer-id others} [row]))) :tc-customer-id))
        (is (= {:entity :tc-items :index 1}
               (:child (thrown-data #(nested! {:tc-customer-id ours} [row (assoc row :tc_customer_id others)])))))
        (is (some? (nested! {:tc-customer-id ours} [(assoc row :tc-customer-id ours)])) "their own customer")))))

(deftest ^:integration a-save-keeps-a-foreign-key-it-does-not-change
  ;; A pointer set by a platform admin does not block a tenant's admin's other edits (BOU-997)
  (let [{:keys [svc sp]} (system)
        [a b]  [(str (random-uuid)) (str (random-uuid))]
        theirs (:id (:record (ports/create-entity-with-children svc :tc-orders {:number "O" :tenant-id b}
                                                                {:tc-items [{:description "first" :tenant-id b}]})))
        stale  (:id (ports/create-entity svc :tc-items {:description "stale" :tenant-id a :tc-order-id theirs}))
        as-a   (scoped/for-request svc sp {:user {:id (random-uuid) :role :admin :tenant-id a}})]
    (is (some? (ports/update-entity as-a :tc-items stale {:description "edited" :tc-order-id theirs})))))

(deftest ^:integration a-platform-admin-points-a-foreign-key-anywhere
  (let [{:keys [svc sp]} (system)
        order    #(:id (:record (ports/create-entity-with-children svc :tc-orders {:number "O" :tenant-id %}
                                                                   {:tc-items [{:description "first" :tenant-id %}]})))
        [a b]    [(str (random-uuid)) (str (random-uuid))]
        [mine theirs] [(order a) (order b)]
        item     (:id (ports/create-entity svc :tc-items {:description "x" :tenant-id a :tc-order-id mine}))
        platform (scoped/for-request svc sp {:user {:id (random-uuid) :role :admin}})]
    (is (some? (ports/update-entity platform :tc-items item {:tc-order-id theirs})))))

(deftest ^:integration ^:security a-tenants-admin-cannot-move-a-record-by-the-columns-name
  ;; `tenant_id` reached the column past the scope check, which read `:tenant-id` (BOU-997)
  (let [{:keys [svc sp]} (system)
        [a b] [(str (random-uuid)) (str (random-uuid))]
        mine  (:id (ports/create-entity svc :tc-customers {:name "C" :tenant-id a}))
        as-a  (scoped/for-request svc sp {:user {:id (random-uuid) :role :admin :tenant-id a}})]
    (is (= :validation-error (:type (thrown-data #(ports/update-entity as-a :tc-customers mine {:tenant_id b})))))
    (is (= #{a} (set (map :tenant-id (db/execute-query! *db* {:select [:tenant_id] :from [:tc_customers]})))))))

(deftest ^:integration ^:security a-key-that-is-not-a-field-is-refused-not-written
  ;; Every key became a column: `:tenant_id` wrote `tenant_id` past a check on `:tenant-id` (BOU-998)
  (let [{:keys [svc]} (system)
        [a b]   [(str (random-uuid)) (str (random-uuid))]
        order   (:id (:record (ports/create-entity-with-children svc :tc-orders {:number "O" :tenant-id a}
                                                                 {:tc-items [{:description "first" :tenant-id a}]})))
        errors  #(:errors (thrown-data %))]
    (is (= {:tenant_id ["Unknown field"]} (errors #(ports/update-entity svc :tc-orders order {:tenant_id b}))) "update")
    (is (= {:tenant_id ["Unknown field"]} (errors #(ports/create-entity svc :tc-customers {:name "C" :tenant_id b}))) "create")
    (is (contains? (errors #(ports/create-entity svc :tc-customers {:name "C" :x/tenant-id b})) :x/tenant-id)
        "a namespaced key, whose name the write would use")
    (is (= {:entity :tc-items :index 1}
           (:child (thrown-data #(ports/create-entity-with-children svc :tc-orders {:number "O-2" :tenant-id a}
                                                                    {:tc-items [{:description "ok" :tenant-id a}
                                                                                {:description "x" :tenant_id b}]}))))
        "a child row, named")
    (is (= #{a} (set (map :tenant-id (db/execute-query! *db* {:select [:tenant_id] :from [:tc_orders]})))))
    (is (= 1 (count-rows :tc_orders)) "the refused nested create wrote no parent")
    (is (zero? (count-rows :tc_customers)))))

(deftest ^:integration one-field-is-saved-on-a-table-without-updated-at
  ;; The single-field update always set updated_at, so it failed on a table without one
  (let [{:keys [svc]} (system)
        id (:id (ports/create-entity svc :tc-customers {:name "C" :tenant-id "t"}))]
    (ports/update-entity-field svc :tc-customers id :name "D")
    (is (= "D" (:name (ports/get-entity svc :tc-customers id))))))

(defn- invoice-writer
  "Creates an invoice itself, marking its number, as a module's service would."
  []
  (reify
    ports/IEntityWriter
    (update-record! [_ _ _] nil)
    (delete-records! [_ ids _] (mapv str ids))
    ports/IEntityCreator
    (create-record! [_ data]
      (let [id (random-uuid)]
        (db/execute-update! *db* {:insert-into :nc-invoices :values [{:id id :number (str "W-" (:number data))}]})
        id))))

(deftest ^:integration a-writer-creates-the-parent-and-its-children-join-it
  ;; BOU-1170: create with children did a raw INSERT, past the writer
  (let [cfg (assoc-in config [:entities :nc-invoices :writer] :invoices)
        sp  (schema-repo/create-schema-repository *db* cfg)
        svc (service/create-admin-service *db* sp nil nil cfg nil nil {:invoices (invoice-writer)})]
    (testing "the parent through the writer, its children under the writer's id"
      (let [{:keys [record children]} (ports/create-entity-with-children
                                       svc :nc-invoices {:number "1"} {:nc-lines [{:description "Hours"}]})]
        (is (= "W-1" (:number record)))
        (is (= [(str (:id record))] (map #(str (get-in % [:record :nc-invoice-id])) children)))))
    (testing "a refused child rolls the writer's parent back"
      (let [before (count-rows :nc-invoices)]
        (is (thrown? Exception (ports/create-entity-with-children
                                svc :nc-invoices {:number "2"}
                                {:nc-lines [{:description "Same"} {:description "Same"}]})))
        (is (= before (count-rows :nc-invoices)))))))

(deftest ^:integration a-configured-default-starts-the-create-form
  ;; BOU-1171: :default-value only left a nil out of the INSERT
  (let [cfg  (assoc-in config [:entities :nc-invoices :fields :number :default-value] "INV-0")
        sp   (schema-repo/create-schema-repository *db* cfg)
        svc  (service/create-admin-service *db* sp nil nil cfg nil)
        body (str (:body ((detail/new-entity-handler svc sp cfg) (request :get :nc-invoices))))]
    (is (str/includes? body "value=\"INV-0\""))))
