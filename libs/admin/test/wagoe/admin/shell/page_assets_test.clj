(ns wagoe.admin.shell.page-assets-test
  "An app's own stylesheets and scripts on the admin's pages, and an entity's
   nav item with a count of its rows (BOU-1198)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [malli.core :as m]
            [reitit.ring :as ring]
            [wagoe.admin.schema :as schema]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.core.http.nav :as nav]
            [wagoe.platform.database :as db]
            [support.test-db :as test-db]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:alerts :notes}}
   :entities         {:alerts {:label     "Alerts"
                               :nav-badge {:where {:status :open} :id "alerts-count" :label "open"}}
                      :notes  {:label "Notes"}}
   :css              ["/css/monitoring.css"]
   :js               ["/js/monitoring.js"]
   :pagination       {:default-page-size 50 :max-page-size 200}})

(defonce ^:private state (atom nil))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_page_assets"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw "CREATE TABLE alerts (id INT PRIMARY KEY, status VARCHAR(20) NOT NULL)"})
        (db/execute-update! db-ctx {:raw "CREATE TABLE notes (id INT PRIMARY KEY, body VARCHAR(50))"})
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})]
          (reset! state {:db-ctx   db-ctx
                         :provider provider
                         :service  (service/create-admin-service db-ctx provider
                                                                 (logging-no-op/create-logging-component {})
                                                                 (error-reporting-no-op/create-error-reporting-component {})
                                                                 settings)})
          (try (f) (finally (reset! state nil))))))))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin})

(defn- page
  "The body of GET `uri` on the admin's web routes, its sidebar from the
   admin's nav, as the platform binds it per request."
  [uri]
  (let [{:keys [service provider db-ctx]} @state
        config (assoc settings :db-ctx db-ctx)
        routes (admin-http/admin-routes service provider config nil)
        h      (ring/ring-handler (ring/router (admin-http/web-routes service provider config nil) {:conflicts nil}))]
    (binding [nav/*nav* {:groups (delay [(:admin ((:nav routes)))]) :uri uri}]
      (:body (h {:request-method :get :uri uri :headers {} :query-params {} :user admin
                 :i18n/catalogue catalogue :i18n/default-locale :en})))))

(defn- badge [body]
  (re-find #"<span class=\"nav-badge\"[^>]*>.*?</span></span>|<span class=\"nav-badge\"[^>]*>.*?</span>" body))

(deftest ^:integration the-admin-loads-the-apps-css-and-js
  (doseq [uri ["/" "/alerts" "/alerts/new"]]
    (let [body (page uri)]
      (testing uri
        (is (str/includes? body "href=\"/css/monitoring.css\""))
        (is (str/includes? body "src=\"/js/monitoring.js\""))
        (is (< (str/index-of body "wagoe-admin.css") (str/index-of body "/css/monitoring.css"))
            "after the shell's own")))))

(deftest ^:integration an-entitys-nav-item-counts-its-open-rows
  (let [db-ctx (:db-ctx @state)]
    (db/execute-update! db-ctx {:raw "DELETE FROM alerts"})
    (testing "none open: the badge stays, hidden, for a script to update"
      (db/execute-update! db-ctx {:insert-into :alerts :values [{:id 1 :status "closed"}]})
      (let [b (badge (page "/notes"))]
        (is (str/includes? b "id=\"alerts-count\""))
        (is (str/includes? b "hidden"))
        (is (str/includes? b ">0<"))))
    (testing "two open of three: 2, on any admin page"
      (db/execute-update! db-ctx {:insert-into :alerts :values [{:id 2 :status "open"} {:id 3 :status "open"}]})
      (doseq [uri ["/" "/notes" "/alerts"]]
        (let [b (badge (page uri))]
          (is (str/includes? b ">2<") uri)
          (is (not (str/includes? b "hidden")) uri)
          (is (str/includes? b "open") uri))))
    (testing "only the entity that asks for one has a badge"
      (is (= 1 (count (re-seq #"class=\"nav-badge\"" (page "/notes"))))))))

(deftest ^:unit nav-badge-is-checked-at-startup
  (is (m/validate schema/EntityOverrides {:nav-badge {:where {:status :open} :id "a" :label "open"}}))
  (is (not (m/validate schema/EntityOverrides {:nav-badge {:count 3}})))
  (is (not (m/validate schema/EntityOverrides {:nav-badge {:id :alerts}}))))
