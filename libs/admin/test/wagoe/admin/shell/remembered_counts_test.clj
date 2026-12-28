(ns wagoe.admin.shell.remembered-counts-test
  "A list page may show a large table's counts of a few seconds ago, never across
   a role, a right or a tenant, and nothing else reads them (BOU-1257)."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [reitit.ring :as ring]
            [support.test-db :as test-db]
            [wagoe.admin.core.permissions :as permissions]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.scoped-service :as scoped-service]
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
  "The total a list page gets, or with `options` of its own."
  ([] (total {}))
  ([options] (:total-count (ports/list-entities *service* :tickets (merge {:recent-counts? true} options)))))

(defn- states []
  (get-in (ports/list-overview *service* :tickets {:recent-counts? true} []) [:facets :state]))

(deftest ^:integration a-small-list-is-always-exact
  (is (= [4 {"open" 2 "done" 2}] [(total) (states)]))
  (add! "T-5" "open" 42)
  (is (= [5 {"open" 3 "done" 2}] [(total) (states)])))

(deftest ^:integration the-counts-of-a-large-list-may-lag
  (with-redefs [service/remember-from 4]
    (is (= [4 {"open" 2 "done" 2}] [(total) (states)]))
    (add! "T-5" "open" 42)
    (testing "the counts lag, the rows don't"
      (let [page (ports/list-entities *service* :tickets {:recent-counts? true})]
        (is (= 4 (:total-count page)))
        (is (= 5 (count (:records page)))))
      (is (= {"open" 2 "done" 2} (states))))
    (testing "another search or filter is another count"
      (is (= 1 (total {:search "T-5"})))
      (is (= 3 (total {:filters {:state "open"}}))))
    (testing "in a transaction of its own a count sees that transaction's rows"
      (db/with-transaction* *db* (fn [_] (is (= 5 (total)))))
      (binding [db/*tenant-schema* "tenant_a"]
        (is (= 5 (total)))
        (add! "T-6" "open" 42)
        (db/with-transaction* *db* (fn [_] (is (= 6 (total)) "a tenant bound on another database")))))
    (testing "who does not ask for a recent count gets an exact one, and refreshes it"
      (is (= 4 (total)))
      (is (= 6 (total {:recent-counts? false})))
      (is (= 6 (total))))))

(deftest ^:integration a-remembered-count-passes
  (with-redefs [service/remember-from 4
                service/remember-ns   0]
    (is (= 4 (total)))
    (add! "T-5" "open" 42)
    (is (= 5 (total)))))

(deftest ^:unit an-older-count-does-not-replace-a-newer-one
  (let [with-count @#'service/with-count
        entry      (fn [size until] {:answer size :size size :until until})
        newer      (entry 20000 9)]
    (is (= {:k newer} (with-count {:k newer} :k (entry 10000 5))))
    (is (= {:k newer} (with-count {:k (entry 10000 5)} :k newer)))
    (is (= {} (with-count {:k newer} :k (entry 3 10))) "a list that got small")
    (is (= {:k newer} (with-count (zipmap (range 1000) (repeat newer)) :k newer)) "bounded")))

(deftest ^:integration ^:security a-remembered-count-stays-in-its-tenant
  (with-redefs [service/remember-from 4]
    (let [counts-of (fn [schema id] (binding [db/*tenant-schema* schema db/*tenant-id* id] [(total) (states)]))
          [a b]     [(random-uuid) (random-uuid)]
          four      [4 {"open" 2 "done" 2}]]
      (is (= four (counts-of "tenant_a" a)))
      (add! "T-5" "open" 42)
      (is (= [5 {"open" 3 "done" 2}] (counts-of "tenant_b" a)) "another schema")
      (add! "T-6" "open" 42)
      (is (= [6 {"open" 4 "done" 2}] (counts-of "tenant_a" b)) "another tenant")
      (add! "T-7" "open" 42)
      (is (= [7 {"open" 5 "done" 2}] [(total) (states)]) "no tenant")
      (is (= four (counts-of "tenant_a" a)) "the same one"))))

(def ^:private in-42
  "A user who may read and write domain 42."
  {:id (random-uuid)
   ::permissions/access {:mode :enforce :platform-admin? false
                         :rights [{:permission :admin.tickets/read :scope {:domain-id #{42}}}
                                  {:permission :admin.tickets/write :scope {:domain-id #{42}}}]}})

(deftest ^:integration ^:security a-scope-check-never-reads-a-remembered-count
  (with-redefs [service/remember-from 1]
    (let [svc (scoped-service/for-user *service* *provider* in-42)
          ids (mapv (comp str :id) (:records (ports/list-entities svc :tickets {})))]
      (is (= 3 (count ids) (ports/count-entities svc :tickets {})))
      (testing "a count for ids is not kept"
        (is (= 3 (:total-count (ports/list-entities svc :tickets {:ids ids :recent-counts? true})))))
      (db/execute-update! *db* {:update :tickets :set {:domain_id 7} :where [:= :id (first ids)]})
      (is (= 2 (:total-count (ports/list-entities svc :tickets {:ids ids :recent-counts? true}))))
      (is (= 2 (ports/count-entities svc :tickets {})))
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not found" (ports/bulk-delete-entities svc :tickets ids)))
      (is (= 4 (ports/count-entities *service* :tickets {})) "nothing was deleted"))))

(def ^:private catalogue
  (i18n-catalogue/create-map-catalogue (i18n-catalogue/load-catalogue "wagoe/i18n/translations")))

(defn- page
  "Status and the total the page shows, or the type of the refusal."
  [cfg request]
  (let [app (ring/ring-handler (ring/router (admin-http/web-routes *service* *provider* cfg nil) {:conflicts nil}))]
    (try (let [{:keys [status body]} (app (merge {:request-method :get :uri "/tickets" :headers {} :query-params {}
                                                  :i18n/catalogue catalogue :i18n/default-locale :en}
                                                 request))]
           [status (some->> (str body) (re-find #"(\d+) records?") second)])
         (catch clojure.lang.ExceptionInfo e [(:type (ex-data e))]))))

(deftest ^:integration a-list-page-after-a-delete-shows-the-new-total
  (with-redefs [service/remember-from 1]
    (let [admin {:id (random-uuid) :role :admin}
          cfg   (assoc settings :authorization-mode :off)
          id    (str (:id (first (:records (ports/list-entities *service* :tickets {})))))]
      (is (= [200 "4"] (page cfg {:user admin})))
      (add! "T-5" "open" 42)
      (is (= [200 "4"] (page cfg {:user admin})) "a list page may lag")
      (is (= [200 "5"] (page (assoc-in cfg [:pagination :recent-counts?] false) {:user admin})) "not when told so")
      (is (= [200 "4"] (page cfg {:user admin :request-method :post :uri "/tickets/bulk-delete"
                                  :form-params {"ids[]" [id]}})))
      (add! "T-6" "open" 42)
      (is (= [200 "4"] (page cfg {:user admin})) "and the next page has the delete's total, not the older one"))))

(deftest ^:integration ^:security a-remembered-count-does-not-outlive-a-right
  (with-redefs [service/remember-from 1]
    (let [rights (atom nil)
          cfg    (assoc settings :authorization-mode :enforce
                        :access (fn [_] {:mode :enforce :platform-admin? false :rights @rights}))
          reader (fn [scope] [{:permission :admin.tickets/read :scope scope}])
          user   {:id (random-uuid) :name "Reader"}]
      (reset! rights (reader nil))
      (is (= [200 "4"] (page cfg {:user user})))
      (testing "another scope, another count"
        (reset! rights (reader {:domain-id #{42}}))
        (is (= [200 "3"] (page cfg {:user user}))))
      (testing "no right any more"
        (reset! rights [])
        (is (= [:forbidden] (page cfg {:user user}))))
      (testing "no user: the session was revoked"
        (reset! rights (reader nil))
        (is (= [401 nil] (page cfg {:user nil})))))))
