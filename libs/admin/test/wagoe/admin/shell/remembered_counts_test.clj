(ns wagoe.admin.shell.remembered-counts-test
  "A list's total and facet counts of a large table are remembered for a few
   seconds, never across a role, a right or a tenant (BOU-1257)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [reitit.ring :as ring]
            [support.test-db :as test-db]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.platform.database :as db]))

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:tickets}}
   :entities         {:tickets {:label "Tickets" :list-fields [:number :state] :facet :state
                                :scope {:domain-id :domain-id}}}
   :pagination       {:default-page-size 50 :max-page-size 200}})

(def ^:private ^:dynamic *db* nil)
(def ^:private ^:dynamic *provider* nil)
(def ^:private ^:dynamic *service* nil)

(defn- add! [number state domain]
  (db/execute-update! *db* {:insert-into :tickets
                            :values [{:id (str (random-uuid)) :number number :state state :domain_id domain}]}))

(use-fixtures :each
  (fn [f]
    (test-db/with-db "admin_remembered_counts"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw "CREATE TABLE tickets (id VARCHAR(36) PRIMARY KEY, number VARCHAR(50) NOT NULL, state VARCHAR(20), domain_id INT NOT NULL)"})
        (let [provider (schema-repo/create-schema-repository db-ctx settings {})]
          (binding [*db*       db-ctx
                    *provider* provider
                    *service*  (service/create-admin-service db-ctx provider nil nil settings)]
            (add! "T-1" "open" 42)
            (add! "T-2" "open" 42)
            (add! "T-3" "done" 42)
            (add! "T-4" "done" 7)
            (f)))))))

(defn- total
  ([] (total {}))
  ([options] (:total-count (ports/list-entities *service* :tickets options))))

(defn- states []
  (get-in (ports/list-overview *service* :tickets {} []) [:facets :state]))

(deftest ^:integration a-small-list-is-always-exact
  (is (= [4 {"open" 2 "done" 2}] [(total) (states)]))
  (add! "T-5" "open" 42)
  (is (= [5 {"open" 3 "done" 2}] [(total) (states)])))

(deftest ^:integration the-counts-of-a-large-list-may-lag
  (with-redefs [service/remember-from 4]
    (is (= [4 {"open" 2 "done" 2}] [(total) (states)]))
    (add! "T-5" "open" 42)
    (testing "the counts lag, the rows don't"
      (let [page (ports/list-entities *service* :tickets {})]
        (is (= 4 (:total-count page)))
        (is (= 5 (count (:records page)))))
      (is (= {"open" 2 "done" 2} (states))))
    (testing "another search or filter is another count"
      (is (= 1 (total {:search "T-5"})))
      (is (= 3 (total {:filters {:state "open"}}))))
    (testing "count-entities is exact"
      (is (= 5 (ports/count-entities *service* :tickets {}))))
    (testing "in a transaction of its own a count sees that transaction's rows"
      (db/with-transaction* *db* (fn [_] (is (= 5 (total))))))))

(deftest ^:integration a-remembered-count-passes
  (with-redefs [service/remember-from 4
                service/remember-ns   0]
    (is (= 4 (total)))
    (add! "T-5" "open" 42)
    (is (= 5 (total)))))

(deftest ^:integration ^:security a-remembered-count-stays-in-its-tenant
  (with-redefs [service/remember-from 4]
    (let [in-tenant (fn [schema id] (binding [db/*tenant-schema* schema db/*tenant-id* id] [(total) (states)]))
          [a b]     [(random-uuid) (random-uuid)]
          before    [4 {"open" 2 "done" 2}]
          after     [5 {"open" 3 "done" 2}]]
      (is (= before (in-tenant "tenant_a" a)))
      (add! "T-5" "open" 42)
      (is (= after (in-tenant "tenant_b" b)) "another tenant")
      (is (= after (in-tenant nil b)) "a tenant without a schema of its own")
      (is (= after [(total) (states)]) "no tenant")
      (is (= before (in-tenant "tenant_a" a)) "the same one"))))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(deftest ^:integration ^:security a-remembered-count-does-not-outlive-a-right
  (with-redefs [service/remember-from 1]
    (let [rights  (atom nil)
          cfg     (assoc settings :authorization-mode :enforce
                         :access (fn [_] {:mode :enforce :platform-admin? false :rights @rights}))
          app     (ring/ring-handler (ring/router (admin-http/web-routes *service* *provider* cfg nil) {:conflicts nil}))
          reader  (fn [scope] [{:permission :admin.tickets/read :scope scope}])
          ;; Status, and the total the page shows
          shown   (fn [user]
                    (try (let [{:keys [status body]} (app {:request-method :get :uri "/tickets" :headers {} :query-params {}
                                                           :user user :i18n/catalogue catalogue :i18n/default-locale :en})]
                           [status (some->> (str body) (re-find #"(\d+) records") second)])
                         (catch clojure.lang.ExceptionInfo e [(:type (ex-data e))])))
          user    {:id (random-uuid) :name "Reader"}]
      (reset! rights (reader nil))
      (is (= [200 "4"] (shown user)))
      (testing "another scope, another count"
        (reset! rights (reader {:domain-id #{42}}))
        (is (= [200 "3"] (shown user))))
      (testing "no right any more"
        (reset! rights [])
        (is (= [:forbidden] (shown user))))
      (testing "no user: the session was revoked"
        (reset! rights (reader nil))
        (is (= [401 nil] (shown nil)))))))
