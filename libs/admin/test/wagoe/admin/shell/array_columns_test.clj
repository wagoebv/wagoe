(ns wagoe.admin.shell.array-columns-test
  "An array column, native (PostgreSQL's text[], H2's ARRAY) or a JSON array,
   shows as its items in the list and on the record page (BOU-1196)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [jsonista.core :as j]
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
(def ^:private empty-id "00000000-0000-0000-0000-0000000000a2")
(def ^:private null-id "00000000-0000-0000-0000-0000000000a3")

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
                                                (str ", events " (if (= :pg test-db/engine) "TEXT[]" "VARCHAR(50) ARRAY")
                                                     ", counts " (if (= :pg test-db/engine) "INTEGER[]" "INTEGER ARRAY")))
                                              ")")})
        (db/execute-update! db-ctx {:raw (str "INSERT INTO hooks (id, name, topics" (when native? ", events") ") VALUES ('"
                                              hook-id "', 'Deploys', " (json-literal "[\"ops\",\"release\"]")
                                              (when native? ", ARRAY['deploy.created','deploy.failed']") ")")})
        (db/execute-update! db-ctx {:raw (str "INSERT INTO hooks (id, name, topics" (when native? ", events") ") VALUES ('"
                                              empty-id "', 'Quiet', " (json-literal "[]")
                                              (when native? (if (= :pg test-db/engine) ", '{}'" ", ARRAY[]")) ")")})
        (db/execute-update! db-ctx {:raw (str "INSERT INTO hooks (id, name) VALUES ('" null-id "', 'Unset')")})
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

(defn- page [uri & [routes]]
  (let [{:keys [service provider]} @state
        h (ring/ring-handler (ring/router ((or routes admin-http/web-routes) service provider settings nil) {:conflicts nil}))
        response (h {:request-method :get :uri uri :headers {} :query-params {} :user admin
                     :i18n/catalogue catalogue :i18n/default-locale :en})]
    (is (= 200 (:status response)) uri)
    (:body response)))

(deftest ^:integration an-array-column-shows-its-items
  (testing "read as its items"
    (let [record (ports/get-entity (:service @state) :hooks hook-id)]
      (is (= ["ops" "release"] (:topics record)))
      (when native?
        (is (= ["deploy.created" "deploy.failed"] (:events record))))
      (is (= [] (:topics (ports/get-entity (:service @state) :hooks empty-id))))
      (is (nil? (:topics (ports/get-entity (:service @state) :hooks null-id))))
      (is (every? #(or (nil? %) (sequential? %)) (mapcat (juxt :topics :events) (:records (ports/list-entities (:service @state) :hooks {})))))))
  (testing "an empty or unset one shows as nothing"
    (doseq [id [empty-id null-id]]
      (let [body (page (str "/hooks/" id))]
        (is (not (re-find #"LazySeq|JdbcArray|PgArray|\[Ljava|>null<" body)) id))))
  (testing "the API answers its items"
    (let [body (page (str "/admin/hooks/" hook-id) admin-http/api-routes)
          data (if (string? body) (j/read-value body) body)]
      (is (= ["ops" "release"] (vec (get data :topics (get data "topics")))))
      (when native?
        (is (= ["deploy.created" "deploy.failed"] (vec (get data :events (get data "events"))))))))
  (testing "the list shows a JSON array as its items"
    (let [body (page "/hooks")]
      (is (str/includes? body "ops, release"))
      (is (not (re-find #"\[&quot;ops&quot;|LazySeq" body)))))
  (testing "the record page edits either as JSON"
    (is (re-find #"<textarea[^>]*name=\"topics\"[^>]*>\[ &quot;ops&quot;, &quot;release&quot; \]" (page (str "/hooks/" hook-id)))))
  (when native?
    (testing "a native array: the list shows its items, the record page edits it as a JSON list"
      (let [body (page "/hooks")]
        (is (str/includes? body "deploy.created, deploy.failed"))
        (is (not (re-find #"\{deploy|JdbcArray|PgArray|\[Ljava" body)) "not as a raw array"))
      (is (re-find #"<textarea[^>]*name=\"events\"[^>]*>\[ &quot;deploy.created&quot;, &quot;deploy.failed&quot; \]"
                   (page (str "/hooks/" hook-id)))))))

(deftest ^:integration a-native-array-is-written-from-its-json-list
  (if-not native?
    (let [{:keys [service provider]} @state
          h (ring/ring-handler (ring/router (admin-http/web-routes service provider settings nil) {:conflicts nil}))
          r (h {:request-method :put :uri (str "/hooks/" empty-id) :headers {} :query-params {} :user admin
                :i18n/catalogue catalogue :i18n/default-locale :en
                :form-params {"name" "Quiet" "topics" "[\"a\", \"b\"]"}})]
      (try
        (testing "MySQL has no array column: the JSON one standing in is written from its list"
          (is (= 200 (:status r)))
          (is (= ["a" "b"] (:topics (ports/get-entity service :hooks empty-id)))))
        ;; Other tests read this row as empty, in any order
        (finally (ports/update-entity service :hooks empty-id {:topics []}))))
    (let [{:keys [service provider]} @state
          h (ring/ring-handler (ring/router (admin-http/web-routes service provider settings nil) {:conflicts nil}))]
      (h {:request-method :put :uri (str "/hooks/" empty-id) :headers {} :query-params {} :user admin
          :i18n/catalogue catalogue :i18n/default-locale :en
          :form-params {"name" "Quiet" "events" "[\"deploy.created\", \"ping\"]" "topics" "[]"}})
      (is (= ["deploy.created" "ping"] (:events (ports/get-entity service :hooks empty-id))))
      (doseq [[input expected] [["[]" []] ["" nil]]]
        (let [r (h {:request-method :put :uri (str "/hooks/" empty-id) :headers {} :query-params {} :user admin
                    :i18n/catalogue catalogue :i18n/default-locale :en
                    :form-params {"name" "Quiet" "events" input "topics" "[]"}})]
          (is (= 200 (:status r)) (pr-str input))
          (is (= expected (:events (ports/get-entity service :hooks empty-id))) (pr-str input))))
      (testing "anything but a JSON list of plain values is refused, not a 500"
        (doseq [input ["a, b" "{\"a\":1}" "[[1]]" "[null]"]]
          (let [r (h {:request-method :put :uri (str "/hooks/" empty-id) :headers {} :query-params {} :user admin
                      :i18n/catalogue catalogue :i18n/default-locale :en
                      :form-params {"name" "Quiet" "events" input "topics" "[]"}})]
            (is (= 422 (:status r)) input))))
      (testing "an item with a quote, comma or backslash, and an integer array"
        (ports/update-entity service :hooks empty-id {:events ["a,\"b\"" "c\\d"] :counts [1 2]})
        (let [record (ports/get-entity service :hooks empty-id)]
          (is (= ["a,\"b\"" "c\\d"] (:events record)))
          (is (= [1 2] (:counts record)))))
      (testing "and through the service"
        (ports/update-entity service :hooks empty-id {:events ["one"]})
        (is (= ["one"] (:events (ports/get-entity service :hooks empty-id))))))))
