(ns wagoe.admin.shell.json-fields-test
  "A JSON column is written as JSON and read back as data, an object and a
   list of records too (BOU-1169). On the engine WAGOE_TEST_DB names."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [hiccup2.core :as h]
            [support.test-db :as test-db]
            [wagoe.admin.core.permissions :as core-permissions]
            [wagoe.admin.core.ui :as admin-ui]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http.handlers.api :as api]
            [wagoe.admin.shell.http.handlers.crud :as crud]
            [wagoe.admin.shell.http.handlers.detail :as detail]
            [wagoe.admin.shell.http.support :as support]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as catalogue]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.database :as db]))

(def ^:private accounts-ddl
  {:h2    "CREATE TABLE accounts (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50), billing_address JSON, legal_ids JSON, settings JSON, contact VARCHAR(500), notes CLOB)"
   :pg    "CREATE TABLE accounts (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50), billing_address JSONB, legal_ids JSONB, settings JSON, contact VARCHAR(500), notes TEXT)"
   :mysql "CREATE TABLE accounts (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50), billing_address JSON, legal_ids JSON, settings JSON, contact VARCHAR(500), notes LONGTEXT)"})

(def ^:private config
  {:entity-discovery {:mode :allowlist :allowlist #{:accounts}}
   :entities         {:accounts {:fields {:billing-address {:object [{:name :street} {:name :number :type :int}]}
                                          :legal-ids       {:records [{:name :type} {:name :value}]}
                                          ;; JSON in text columns
                                          :contact         {:object [{:name :phone}]}
                                          :notes           {:type :json}}}}
   :pagination       {:default-page-size 20 :max-page-size 200}})

(def ^:dynamic ^:private *ctx* nil)

(use-fixtures :each
  (fn [f]
    (test-db/with-db "admin_json"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw (accounts-ddl test-db/engine)})
        (binding [*ctx* db-ctx] (f))))))

(defn- system []
  (let [schema (schema-repo/create-schema-repository *ctx* config)]
    {:schema schema
     :svc    (service/create-admin-service *ctx* schema
                                           (logging-no-op/create-logging-component {})
                                           (error-reporting-no-op/create-error-reporting-component {})
                                           config)}))

(deftest ^:integration json-round-trips-as-data
  (let [{:keys [schema svc]} (system)
        cfg  (ports/get-entity-config schema :accounts)
        [data errors] (support/parse-form-params-checked
                       {"name"                   "Acme"
                        "billing-address.street" "Main"
                        "billing-address.number" "12"
                        "legal-ids"              ""
                        "legal-ids.0.type"       "kvk"
                        "legal-ids.0.value"      "123"
                        "legal-ids.1.type"       "vat"
                        "legal-ids.1.value"      "NL1"
                        "settings"               "{\"theme\": \"dark\"}"}
                       cfg)]
    (is (= {} errors))
    (let [created (ports/create-entity svc :accounts data)
          read    (ports/get-entity svc :accounts (:id created))]
      (testing "the form's object and records are written as JSON and read back as data"
        (is (= {"street" "Main" "number" 12} (:billing-address read)))
        (is (= [{"type" "kvk" "value" "123"} {"type" "vat" "value" "NL1"}] (:legal-ids read)))
        (is (= {"theme" "dark"} (:settings read))))

      (testing "removing every row empties the list"
        (let [[data _] (support/parse-form-params-checked {"legal-ids" ""} cfg)
              updated  (ports/update-entity svc :accounts (:id created) data)]
          (is (= [] (:legal-ids updated)))))

      (testing "an object in a text column, and JSON in a CLOB"
        (let [[data errors] (support/parse-form-params-checked {"contact.phone" "555" "notes" "[1, 2]"} cfg)
              updated       (ports/update-entity svc :accounts (:id created) data)]
          (is (= {} errors))
          (is (= {"phone" "555"} (:contact updated)))
          (is (= [1 2] (:notes updated)))))

      (testing "one field edited alone is written as JSON too"
        (let [updated (ports/update-entity-field svc :accounts (:id created) :settings {"theme" "light"})]
          (is (= {"theme" "light"} (:settings updated))))))))

(def ^:private i18n-catalogue
  (catalogue/create-map-catalogue (catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id (random-uuid) :role :admin :active true})

(defn- request [method & [form path user]]
  {:request-method      method
   :uri                 "/web/admin/accounts"
   :user                (or user admin)
   :headers             {}
   :path-params         (merge {:entity "accounts"} path)
   :form-params         form
   :i18n/catalogue      i18n-catalogue
   :i18n/default-locale :en})

(deftest ^:integration the-form-edits-an-object-and-records
  (let [{:keys [schema svc]} (system)
        created (ports/create-entity svc :accounts {:name "Acme"
                                                    :billing-address {"street" "Main" "number" 12}
                                                    :legal-ids [{"type" "kvk" "value" "123"}]})
        page    (str (:body ((detail/entity-detail-handler svc schema config)
                             (request :get nil {:id (str (:id created))}))))]
    (testing "one input per key, holding the stored value"
      (is (re-find #"name=\"billing-address\.street\"[^>]*value=\"Main\"|value=\"Main\"[^>]*name=\"billing-address\.street\"" page))
      (is (str/includes? page "name=\"billing-address.number\""))
      (is (str/includes? page "type=\"number\"")))
    (testing "a row per record, with remove, and add through HTMX"
      (is (str/includes? page "name=\"legal-ids.0.value\""))
      (is (str/includes? page "data-remove-closest=\".json-record\""))
      (is (str/includes? page "hx-get=\"/web/admin/accounts/record-row/legal-ids\"")))
    (testing "the row endpoint answers a blank row with its own index"
      (let [row (str (:body ((detail/record-row-handler svc schema config)
                             (request :get nil {:field "legal-ids"}))))]
        (is (re-find #"name=\"legal-ids\.\d+\.type\"" row))))
    (testing "a value that is not a number is refused on its field, and nothing is written"
      (let [body (str (:body ((crud/update-entity-handler svc schema config)
                              (request :put {"name" "Acme" "billing-address.street" "Main"
                                             "billing-address.number" "twelve" "legal-ids" ""}
                                       {:id (str (:id created))}))))]
        (is (str/includes? body "number: not a whole number"))
        (is (= 12 (get-in (ports/get-entity svc :accounts (:id created)) [:billing-address "number"])))))))

(deftest ^:integration a-plain-json-field-edits-as-json-text
  (let [{:keys [schema svc]} (system)
        created (ports/create-entity svc :accounts {:name "Acme" :settings {"theme" "dark"}})
        page    (str (:body ((detail/entity-detail-handler svc schema config)
                             (request :get nil {:id (str (:id created))}))))]
    (is (str/includes? page "&quot;theme&quot; : &quot;dark&quot;") "the textarea holds JSON, not EDN")
    (testing "and saving that text unchanged succeeds"
      ((crud/update-entity-handler svc schema config)
       (request :put {"name" "Acme 2" "settings" "{\n  \"theme\" : \"dark\"\n}" "legal-ids" ""}
                {:id (str (:id created))}))
      (let [stored (ports/get-entity svc :accounts (:id created))]
        (is (= "Acme 2" (:name stored)) "the save went through")
        (is (= {"theme" "dark"} (:settings stored)))))))

(deftest ^:integration the-api-writes-and-reads-json-fields
  (let [{:keys [schema svc]} (system)
        created ((api/create-handler svc schema config)
                 (assoc (request :post) :body-params {:name           "Acme"
                                                      :billingAddress {:street "Main" :number 12}
                                                      :legalIds       [{:type "kvk" :value "123"}]
                                                      :settings       {:theme "dark" :n [1 2]}}))
        id      (get-in created [:body "id"] (get-in created [:body :id]))
        body    (:body ((api/get-handler svc schema config) (request :get nil {:id (str id)})))]
    (is (= 201 (:status created)))
    (is (= {"street" "Main" "number" 12} (get body "billingAddress")))
    (is (= [{"type" "kvk" "value" "123"}] (get body "legalIds")))
    (is (= {"theme" "dark" "n" [1 2]} (get body "settings")))))

(deftest ^:integration ^:security the-record-row-route-checks-the-field-and-the-user
  (let [{:keys [schema svc]} (system)
        handler (detail/record-row-handler svc schema config)
        refusal #(try (handler %) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e))))]
    (is (= :not-found (refusal (request :get nil {:field "settings"}))) "a JSON field without :records")
    (is (= :not-found (refusal (request :get nil {:field "name"}))))
    (testing "an admin user who may not read the entity"
      (with-redefs [core-permissions/can-view-entity? (constantly false)]
        (is (= :forbidden (refusal (request :get nil {:field "legal-ids"}))))))))

(deftest ^:integration ^:security json-data-is-escaped-in-every-widget
  (let [html (str (h/html (admin-ui/render-field-widget :settings ["script" "x"] {:type :json :widget :markdown} nil)))]
    (is (not (str/includes? html "<script>")))
    (is (str/includes? html "&quot;script&quot;"))))
