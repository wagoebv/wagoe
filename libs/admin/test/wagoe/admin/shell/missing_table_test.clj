(ns wagoe.admin.shell.missing-table-test
  "An allowlisted entity whose table is missing made every admin page a 500,
   with nothing logged (BOU-927). It is left out and named in the log."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.tools.logging.test :as log-test]
            [wagoe.admin.ports :as admin-ports]
            [wagoe.admin.shell.http.handlers.detail :as detail]
            [wagoe.admin.shell.http.support :as support]
            [wagoe.admin.shell.http.handlers.list :as list]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]))

^{:kaocha.testable/meta {:contract true :admin true}}

(def ^:private config
  {:enabled?         true
   :base-path        "/web/admin"
   :require-role     :admin
   ;; As with tenancy off: :tenants allowlisted, its table never made
   :entity-discovery {:mode :allowlist :allowlist #{:mt-orders :tenants}}
   :entities         {:mt-orders {:label "Orders"}}})

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin :active true})

(def ^:private sys (atom nil))

(use-fixtures :once
  (fn [f]
    (let [db-ctx (db-factory/db-context {:adapter       :h2
                                         :database-path "mem:admin_missing_table;DB_CLOSE_DELAY=-1"
                                         :pool          {:minimum-idle 1 :maximum-pool-size 2}})]
      (db/execute-update! db-ctx {:raw "CREATE TABLE mt_orders (id UUID PRIMARY KEY, name VARCHAR(100) NOT NULL)"})
      (let [sp  (schema-repo/create-schema-repository db-ctx config)
            svc (service/create-admin-service db-ctx sp
                                              (logging-no-op/create-logging-component {})
                                              (error-reporting-no-op/create-error-reporting-component {})
                                              config)]
        (reset! sys {:db db-ctx :sp sp :svc svc})
        (try (f)
             (finally
               (db/execute-update! db-ctx {:raw "DROP TABLE mt_orders"})
               (db-factory/close-db-context! db-ctx)))))))

(defn- request [entity & {:keys [id]}]
  (cond-> {:request-method :get
           :uri            (str "/web/admin/" entity)
           :headers        {}
           :user           admin
           :session        {:user admin}
           :path-params    (cond-> {} entity (assoc :entity entity))
           :query-params   {}
           :form-params    {}}
    id (assoc-in [:path-params :id] (str id))))

(defn- handler [make]
  (make (:svc @sys) (:sp @sys) config))

(deftest ^:contract the-admin-keeps-working-without-the-missing-table
  (let [id (random-uuid)]
    (db/execute-update! (:db @sys) {:raw (str "INSERT INTO mt_orders (id, name) VALUES ('" id "', 'Order')")})
    (log-test/with-log
      (doseq [[page resp] {"dashboard"   ((handler list/admin-home-handler) (request nil))
                           "list"        ((handler list/entity-list-handler) (request "mt-orders"))
                           "new form"    ((handler detail/new-entity-handler) (request "mt-orders"))
                           "detail page" ((handler detail/entity-detail-handler) (request "mt-orders" :id id))}]
        (is (= 200 (:status resp)) page)
        (is (str/includes? (str (:body resp)) "Orders") page))
      (let [errors (filter #(= :error (:level %)) (log-test/the-log))]
        (is (some #(str/includes? (str (:message %)) ":tenants") errors) "the entity is named")
        (is (some #(str/includes? (str (:message %)) "Table not found: tenants") errors) "and the cause")
        (is (= 1 (count (filter #(str/includes? (str (:message %)) "left out") errors)))
            "once, not on every page"))))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Table not found: tenants"
                        ((handler list/entity-list-handler) (request "tenants")))
      "its own page still reports the error"))

(deftest ^:unit a-driver-failure-is-named-by-its-class-not-its-message
  ;; BOU-1168: the schema-fetch message is constant, so the cause's class names it
  (let [provider #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify admin-ports/ISchemaProvider
          (list-available-entities [_] [:mt-driver-failure])
          (get-entity-config [_ _]
            (throw (ex-info "Failed to fetch table metadata" {:type :schema-fetch-error}
                            (java.sql.SQLException. "value 'secret-123' is wrong")))))]
    (log-test/with-log
      (is (= [] (:entities (support/entity-configs provider))))
      (let [line (str (:message (first (filter #(= :error (:level %)) (log-test/the-log)))))]
        (is (str/includes? line "java.sql.SQLException") line)
        (is (not (str/includes? line "secret-123")) line)))))
