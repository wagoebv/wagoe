(ns wagoe.admin.shell.array-columns-test
  "An array column, native (PostgreSQL's text[], H2's ARRAY) or a JSON array,
   shows as its items in the list and on the record page (BOU-1196)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [reitit.ring :as ring]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.database :as db]
            [support.test-db :as test-db]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private native?
  "MySQL has no array column; a JSON one stands in."
  (not= :mysql test-db/engine))

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:hooks}}
   :entities         {:hooks {:label "Hooks" :title-field :name
                              :list-fields (cond-> [:name :topics] native? (conj :events))}}
   :pagination       {:default-page-size 50 :max-page-size 200}})

(def ^:private hook-id "00000000-0000-0000-0000-0000000000a1")

(defn- json-literal [s]
  (case test-db/engine
    :h2 (str "'" s "' FORMAT JSON")
    (str "CAST('" s "' AS JSON)")))

(defonce ^:private state (atom nil))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_array_columns"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw (str "CREATE TABLE hooks (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50) NOT NULL,"
                                              " topics JSON"
                                              (when native?
                                                (str ", events " (if (= :pg test-db/engine) "TEXT[]" "VARCHAR(50) ARRAY")))
                                              ")")})
        (db/execute-update! db-ctx {:raw (str "INSERT INTO hooks (id, name, topics" (when native? ", events") ") VALUES ('"
                                              hook-id "', 'Deploys', " (json-literal "[\"ops\",\"release\"]")
                                              (when native? ", ARRAY['deploy.created','deploy.failed']") ")")})
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})]
          (reset! state {:provider provider
                         :service  (service/create-admin-service db-ctx provider
                                                                 (logging-no-op/create-logging-component {})
                                                                 (error-reporting-no-op/create-error-reporting-component {})
                                                                 settings)})
          (try (f) (finally (reset! state nil))))))))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin})

(defn- page [uri]
  (let [{:keys [service provider]} @state
        h (ring/ring-handler (ring/router (admin-http/web-routes service provider settings nil) {:conflicts nil}))
        response (h {:request-method :get :uri uri :headers {} :query-params {} :user admin
                     :i18n/catalogue catalogue :i18n/default-locale :en})]
    (is (= 200 (:status response)) uri)
    (:body response)))

(deftest ^:integration an-array-column-shows-its-items
  (testing "read as its items"
    (let [record (ports/get-entity (:service @state) :hooks hook-id)]
      (is (= ["ops" "release"] (:topics record)))
      (when native?
        (is (= ["deploy.created" "deploy.failed"] (:events record))))))
  (testing "the list shows a JSON array as its items"
    (let [body (page "/hooks")]
      (is (str/includes? body "ops, release"))
      (is (not (re-find #"\[&quot;ops&quot;|LazySeq" body)))))
  (testing "the record page edits it as JSON, as the column is"
    (is (re-find #"<textarea[^>]*name=\"topics\"[^>]*>\[ &quot;ops&quot;, &quot;release&quot; \]" (page (str "/hooks/" hook-id)))))
  (doseq [uri ["/hooks" (str "/hooks/" hook-id)]]
    (testing (str uri ": a native array, read only, as its items")
      (let [body (page uri)]
        (when native?
          (is (str/includes? body "deploy.created, deploy.failed"))
          (is (not (re-find #"\{deploy|JdbcArray|PgArray|\[Ljava" body)) "not as a raw array"))))))

(deftest ^:integration a-native-array-is-not-written-by-the-form
  (when native?
    (is (get-in (ports/get-entity-config (:provider @state) :hooks) [:fields :events :readonly]))))
