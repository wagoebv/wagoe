(ns wagoe.admin.shell.write-only-test
  "A write-only field (BOU-1195): a secret the form sets that no list, record
   page or API shows, and that a blank field on edit keeps."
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

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:hooks}}
   :entities         {:hooks {:label "Hooks" :title-field :name
                              :write-only-fields #{:signing-secret}}}
   :pagination       {:default-page-size 50 :max-page-size 200}})

(def ^:private secret "s3cr3t-signing-key")
(def ^:private hook-id "00000000-0000-0000-0000-0000000000a1")

(defonce ^:private state (atom nil))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_write_only"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw (str "CREATE TABLE hooks (id VARCHAR(36) PRIMARY KEY, name VARCHAR(50) NOT NULL,"
                                              " signing_secret VARCHAR(100) NOT NULL)")})
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})]
          (reset! state {:db-ctx   db-ctx
                         :provider provider
                         :service  (service/create-admin-service db-ctx provider
                                                                 (logging-no-op/create-logging-component {})
                                                                 (error-reporting-no-op/create-error-reporting-component {})
                                                                 settings)})
          (try (f) (finally (reset! state nil))))))))

(use-fixtures :each
  (fn [f]
    (let [db-ctx (:db-ctx @state)]
      (db/execute-update! db-ctx {:raw "DELETE FROM hooks"})
      (db/execute-update! db-ctx {:insert-into :hooks :values [{:id hook-id :name "Deploys" :signing_secret secret}]}))
    (f)))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin})

(defn- app [routes]
  (let [{:keys [service provider]} @state
        h (ring/ring-handler (ring/router (routes service provider settings nil) {:conflicts nil}))]
    (fn [method uri & [form query]]
      (h (cond-> {:request-method method :uri uri :headers {} :query-params (or query {}) :user admin
                  :i18n/catalogue catalogue :i18n/default-locale :en}
           form (assoc :form-params form :body-params form))))))

(defn- stored []
  (:v (db/execute-one! (:db-ctx @state) {:select [[:signing_secret :v]] :from [:hooks]
                                         :where [:= :id hook-id]})))

(defn- body [response]
  (let [b (:body response)] (if (string? b) b (pr-str b))))

(deftest ^:integration ^:security nothing-shows-a-write-only-field
  (let [web (app admin-http/web-routes)
        api (app admin-http/api-routes)]
    (testing "the list, its search and sort, the record page and the drawer"
      (doseq [[uri query] [["/hooks"] ["/hooks" {"search" "s3cr3t"}] ["/hooks" {"sort" "signing-secret"}]
                           [(str "/hooks/" hook-id)]]]
        (let [response (web :get uri nil query)]
          (is (= 200 (:status response)) (str uri query))
          (when-not (get query "search") (is (str/includes? (body response) "Deploys") (str uri query)))
          (is (not (str/includes? (body response) secret)) (str uri query)))))
    (testing "a search on it finds nothing"
      (is (= [] (:records (ports/list-entities (:service @state) :hooks {:search "s3cr3t"})))))
    (testing "the API"
      (let [one  (api :get (str "/admin/hooks/" hook-id))
            many (api :get "/admin/hooks")]
        (is (= 200 (:status one)))
        (is (not (str/includes? (body one) secret)))
        (is (not (str/includes? (body many) secret)))))
    (testing "the service, which every reader goes through"
      (is (not (contains? (ports/get-entity (:service @state) :hooks hook-id) :signing-secret))))))

(deftest ^:integration the-form-sets-it-and-a-blank-keeps-it
  (let [web  (app admin-http/web-routes)
        page (body (web :get (str "/hooks/" hook-id)))]
    (testing "the form has a blank password input for it"
      (is (re-find #"<input[^>]*type=\"password\"[^>]*name=\"signing-secret\"|<input[^>]*name=\"signing-secret\"[^>]*type=\"password\"" page))
      (is (not (str/includes? page secret))))
    (testing "saved blank, the stored value stays"
      (is (#{200 302 303} (:status (web :put (str "/hooks/" hook-id) {"name" "Builds" "signing-secret" ""}))))
      (is (= secret (stored))))
    (testing "saved with a value, it is replaced"
      (web :put (str "/hooks/" hook-id) {"name" "Builds" "signing-secret" "rotated"})
      (is (= "rotated" (stored))))
    (testing "the API sets it too, and a PATCH without it keeps it"
      (let [api (app admin-http/api-routes)]
        (is (= 200 (:status (api :patch (str "/admin/hooks/" hook-id) {:name "Pushes"}))))
        (is (= "rotated" (stored)))
        (is (= 200 (:status (api :patch (str "/admin/hooks/" hook-id) {:signingSecret "again"}))))
        (is (= "again" (stored)))))
    (testing "a create still needs it, as its column does"
      (is (= 422 (:status ((app admin-http/api-routes) :post "/admin/hooks" {:name "New"})))))))
