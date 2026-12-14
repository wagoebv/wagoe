(ns wagoe.admin.shell.http.list-handler-test
  "The table fragment handler's response against the page it is swapped into."
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.ui :as ui]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http.handlers.list :as list]
            [support.htmx-swap :as htmx-swap]
            [clojure.string]
            [wagoe.admin.core.permissions]
            [wagoe.user.ports]))

(def ^:private entity-config
  {:label       "Users"
   :primary-key :id
   :list-fields [:email :name]
   :search-fields [:email]
   :fields      {:id    {:type :uuid}
                 :email {:type :string :label "Email"}
                 :name  {:type :string :label "Name"}}})

(def ^:private record {:id #uuid "00000000-0000-0000-0000-000000000002"
                       :email "user@example.com" :name "User"})

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin :active true})

(def ^:private filters {:email {:op :eq :value "user@example.com"}})

(def ^:private tq {:sort :email :dir :asc :page 2 :page-size 20})

(def ^:private permissions
  {:can-view true :can-create true :can-edit true :can-delete true :can-bulk-delete true})

(def ^:private schema
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify ports/ISchemaProvider
    (validate-entity-exists [_ _] true)
    (get-entity-config [_ _] entity-config)
    (list-available-entities [_] [:users])))

(def ^:private service
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify ports/IAdminService
    (list-entities [_ _ _]
      {:records [record] :total-count 100 :page-size 20 :page-number 2})))

(defn- request [uri headers]
  {:request-method :get
   :uri            uri
   :headers        headers
   :user           admin
   :path-params    {:entity "users"}
   :query-params   {"sort" "email" "page" "2"
                    "filters[email][op]" "eq"
                    "filters[email][value]" "user@example.com"}})

(defn- fragment
  "The body `entity-table-fragment-handler` answers a request aimed at `target`."
  [target]
  (:body ((list/entity-table-fragment-handler service schema {})
          (request "/web/admin/users/table" {"hx-request" "true" "hx-target" target}))))

(deftest ^:unit table-refresh-keeps-one-container-test
  ;; Search, refresh, sort, paging and filter controls fetched a fragment
  ;; rooted at their target's own id and swapped it innerHTML, nesting a copy
  ;; on every request (BOU-386).
  ;; The filter form and clear-all live in the filter drawer, so the page is
  ;; rendered with it open
  (let [page [:div
              (ui/entity-search-form :users entity-config "" filters)
              (ui/entity-list-page :users [record] entity-config tq 100 permissions {:filters filters})
              (ui/filter-drawer :users entity-config filters)]]
    (testing "#entity-table-container"
      (let [results (htmx-swap/ids-after-swaps page "entity-table-container"
                                               (fragment "entity-table-container"))]
        (is (<= 8 (count results)) "container, search, refresh, sort headers and pager counted")
        (is (every? #(= 1 (:ids %)) results) (pr-str (remove #(= 1 (:ids %)) results)))))

    (testing "#filter-table-container"
      (let [results (htmx-swap/ids-after-swaps page "filter-table-container"
                                               (fragment "filter-table-container"))]
        (is (<= 4 (count results)) "filter form, rows and clear-all counted")
        (is (every? #(= 1 (:ids %)) results) (pr-str (remove #(= 1 (:ids %)) results)))))))

(deftest ^:unit filter-fragment-matches-the-page-test
  ;; The fragment dropped the page's spacing class, so the layout shifted on
  ;; the first filter change.
  (is (re-find #"^\s*<div [^>]*class=\"space-y-3\"[^>]*id=\"filter-table-container\"|^\s*<div [^>]*id=\"filter-table-container\"[^>]*class=\"space-y-3\""
               (fragment "filter-table-container"))))

(deftest ^:unit the-list-url-answers-its-own-controls-test
  ;; The controls request the page URL and push it, so the address bar holds
  ;; sort, filters and page without rewriting a fragment URL in JS.
  (let [handler (list/entity-list-handler service schema {})
        answer  #(handler (request "/web/admin/users" %))]
    (testing "a request aimed at the table gets the table and the count out of band"
      (let [{:keys [body headers]} (answer {"hx-request" "true" "hx-target" "entity-table-container"})]
        (is (re-find #"^\s*<div[^>]*id=\"entity-table-container\"" body))
        (is (not (re-find #"<html" body)))
        (is (re-find #"<span[^>]*hx-swap-oob=\"true\"[^>]*id=\"record-count-badge\"" body))
        (is (= "HX-Request, HX-Target" (get headers "Vary")))))
    (testing "the filter container gets the filter summary too"
      (is (re-find #"^\s*<div[^>]*id=\"filter-table-container\""
                   (:body (answer {"hx-request" "true" "hx-target" "filter-table-container"})))))
    (testing "a browser, another htmx target or a history restore gets the page"
      (doseq [headers [{}
                       {"hx-request" "true" "hx-target" "record-drawer"}
                       {"hx-request" "true" "hx-target" "entity-table-container"
                        "hx-history-restore-request" "true"}]]
        (let [response (answer headers)]
          (is (re-find #"class=\"[^\"]*entity-list-page" (:body response)) (pr-str headers))
          (is (= "HX-Request, HX-Target" (get-in response [:headers "Vary"]))))))))

(deftest ^:unit controls-outside-the-swap-keep-the-sort-test
  ;; The toolbar search and the filter drawer sit outside the table swap, so
  ;; they read the sort from the table rather than from their own URL.
  (let [table  (ui/entity-table :users [record] entity-config tq 100 permissions filters)
        inputs (fn [cls] (->> (tree-seq coll? seq table)
                              (filter #(and (vector? %) (= cls (get-in % [1 :class]))))
                              first
                              (tree-seq coll? seq)
                              (filter #(and (vector? %) (= :input (first %))))
                              (map #(get-in % [1 :name]))
                              set))
        drawer (str (ui/filter-drawer :users entity-config filters))]
    (is (= #{"sort" "dir" "page-size"} (inputs "table-sort")) "no page: a new search starts at one")
    (is (contains? (inputs "table-state") "filters[email][value]"))
    (is (re-find #"table-sort input" drawer) "the drawer sends the sort, not the old filters")))

(defn- prefs-service
  "A user service holding preferences in `store`, {[user-id k] v}."
  [store]
  (reify wagoe.user.ports/IUserPreferences
    (user-preference [_ user-id k] (get @store [user-id k]))
    (save-user-preference [_ user-id k v] (swap! store assoc [user-id k] v) nil)))

(deftest ^:unit the-list-carries-the-users-saved-view
  ;; BOU-1177: the column choice lived in one browser's localStorage
  (let [store (atom {[(:id admin) "admin.view.users"] {"hidden" ["name"]}})
        page  #(:body ((list/entity-list-handler service schema {} %) (request "/web/admin/users" {})))]
    (is (re-find #"data-view-saved=\"\{&quot;hidden&quot;:\[&quot;name&quot;\]\}\"" (page (prefs-service store))))
    (is (re-find #"data-view-url=\"/web/admin/users/view\"" (page (prefs-service store))))
    (testing "another list's view is not this one's"
      (is (not (re-find #"data-view-saved"
                        (page (prefs-service (atom {[(:id admin) "admin.view.groups"] {"hidden" ["x"]}})))))))
    (testing "the v and i keys are on the hints"
      (is (re-find #"<kbd>v</kbd>" (page nil)))
      (is (re-find #"<kbd>i</kbd>" (page nil))))
    (testing "none saved, or no store: the browser's choice applies"
      (is (not (re-find #"data-view-saved" (page (prefs-service (atom {}))))))
      (is (not (re-find #"data-view-saved" (page nil)))))))

(deftest ^:unit a-view-is-saved-for-the-user-only-when-well-formed
  (let [store (atom {})
        save  (fn [view-json]
                (:status ((list/save-view-handler service schema {} (prefs-service store))
                          (assoc (request "/web/admin/users/view" {})
                                 :request-method :put
                                 :form-params {"view" view-json}))))]
    (is (= 204 (save "{\"density\":\"comfortable\",\"hidden\":[\"email\"]}")))
    (is (= {:density "comfortable" :hidden ["email"]} (get @store [(:id admin) "admin.view.users"])))
    (testing "refused, and nothing kept"
      (reset! store {})
      (doseq [bad ["not json" "[]" "{\"density\":\"huge\"}" "{\"hidden\":\"email\"}"
                   "{\"other\":1}" (str "{\"hidden\":[\"" (apply str (repeat 101 "x")) "\"]}")
                   (str "{\"hidden\":[" (clojure.string/join "," (repeat 201 "\"a\"")) "]}")
                   nil]]
        (is (= 400 (save bad)) (str bad)))
      (is (= {} @store)))
    (testing "an entity the admin lacks: 404, nothing kept"
      (let [none #_{:clj-kondo/ignore [:missing-protocol-method]}
            (reify ports/ISchemaProvider
              (validate-entity-exists [_ _] false)
              (get-entity-config [_ _] nil)
              (list-available-entities [_] []))]
        (is (= 404 (:status ((list/save-view-handler service none {} (prefs-service store))
                             (assoc (request "/web/admin/nope/view" {})
                                    :request-method :put
                                    :path-params {:entity "nope"}
                                    :form-params {"view" "{}"})))))
        (is (= {} @store))))
    (testing "no store: accepted and dropped, so the page keeps working"
      (is (= 204 (:status ((list/save-view-handler service schema {} nil)
                           (assoc (request "/web/admin/users/view" {})
                                  :request-method :put
                                  :form-params {"view" "{}"}))))))))

(deftest ^:unit ^:security a-view-is-saved-only-for-a-list-the-user-may-read
  ;; One who may read groups but not users learns nothing by saving a users
  ;; view, and keeps no key for it
  (let [store   (atom {})
        two     #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify ports/ISchemaProvider
          (validate-entity-exists [_ _] true)
          (get-entity-config [_ _] entity-config)
          (list-available-entities [_] [:users :groups]))
        reader  (wagoe.admin.core.permissions/with-access
                  {:id (random-uuid) :active true}
                  {:mode :enforce :platform-admin? false :rights [{:permission :admin.groups/read}]})
        save    (fn [entity]
                  (try ((list/save-view-handler service two {} (prefs-service store))
                        (assoc (request (str "/web/admin/" entity "/view") {})
                               :user reader :request-method :put
                               :path-params {:entity entity}
                               :form-params {"view" "{\"hidden\":[\"email\"]}"}))
                       (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
    (is (= :forbidden (save "users")))
    (is (= {} @store))
    (is (= 204 (:status (save "groups"))) "a list they may read")
    (is (= [[(:id reader) "admin.view.groups"]] (keys @store)) "kept under their own id")))

(deftest ^:unit a-saved-view-of-the-wrong-shape-is-not-rendered
  ;; users.preferences is a column an app's admin could edit by hand
  (let [store (atom {[(:id admin) "admin.view.users"] {"hidden" "email"}})]
    (is (not (re-find #"data-view-saved"
                      (:body ((list/entity-list-handler service schema {} (prefs-service store))
                              (request "/web/admin/users" {}))))))))

(defn- post-filter
  "Posts `params` to `handler`, a save or delete of a saved filter."
  [handler store params]
  ((handler service schema {} (prefs-service store))
   (assoc (request "/web/admin/users/saved-filters" {}) :request-method :post :form-params params)))

(deftest ^:unit a-saved-filter-is-kept-for-the-user-and-opens-the-list-at-its-query
  ;; BOU-1178
  (let [store (atom {})
        save  #(post-filter list/save-filter-handler store %)
        kept  #(get @store [(:id admin) "admin.filters.users"])]
    (let [resp (save {"name" " Active " "query" "filters%5Bactive%5D%5Bvalue%5D=true&page=3&sort=email"})]
      (is (= 303 (:status resp)))
      (is (= "/web/admin/users?filters%5Bactive%5D%5Bvalue%5D=true&sort=email"
             (get-in resp [:headers "Location"])) "back on page one"))
    (is (= [{:name "Active" :query "filters%5Bactive%5D%5Bvalue%5D=true&sort=email"}] (kept)))
    (testing "the same name replaces it, and goes last"
      (save {"name" "Other" "query" "sort=name"})
      (save {"name" "Active" "query" "search=x"})
      (is (= ["Other" "Active"] (map :name (kept))))
      (is (= "search=x" (:query (last (kept))))))
    (testing "past twenty the oldest goes"
      (doseq [i (range 25)] (save {"name" (str "f" i) "query" ""}))
      (is (= 20 (count (kept))))
      (is (= "f24" (:name (last (kept))))))
    (testing "refused, and nothing changed"
      (let [before (kept)]
        (doseq [bad [{"name" "" "query" "a=1"} {"name" "  " "query" "a=1"}
                     {"name" (apply str (repeat 61 "x")) "query" "a=1"}
                     {"name" "x" "query" "a=1\r\nSet-Cookie: s=1"} {"name" "x" "query" "a=1#frag"}
                     {"name" "x" "query" (apply str (repeat 2001 "a"))}]]
          (is (= 400 (:status (save bad))) (pr-str bad)))
        (is (= before (kept)))))
    (testing "delete drops that one, the last leaves no key value"
      (reset! store {[(:id admin) "admin.filters.users"] [{"name" "A" "query" "a=1"} {"name" "B" "query" "b=1"}]})
      (let [resp (post-filter list/delete-filter-handler store {"name" "A" "query" "b=1"})]
        (is (= 303 (:status resp)))
        (is (= "/web/admin/users?b=1" (get-in resp [:headers "Location"])) "back where the user was"))
      (is (= [{:name "B" :query "b=1"}] (kept)))
      (post-filter list/delete-filter-handler store {"name" "B"})
      (is (nil? (kept))))))

(deftest ^:unit the-list-shows-the-saved-filters-as-tabs
  (let [store (atom {[(:id admin) "admin.filters.users"] [{"name" "Active" "query" "sort=email"}
                                                          {"name" "bad"} "junk"]})
        page  #(:body ((list/entity-list-handler service schema {} (prefs-service store))
                       (assoc (request "/web/admin/users" {}) :query-string %)))]
    (is (re-find #"<a aria-current=\"true\" class=\"saved-filter\" data-query=\"sort=email\" data-saved-filter=\"1\" href=\"/web/admin/users\?sort=email\">Active</a>"
                 (page "sort=email"))
        "the tab of the current query is marked; 1 opens it")
    (is (re-find #"<a aria-current=\"true\" class=\"saved-filter\" data-query=\"sort=email\""
                 (page "sort=email&page=2"))
        "on another page of it too")
    (is (not (re-find #">bad<" (page nil))) "a malformed entry is skipped")
    (testing "only the matching tab is current: All for no query, none for another"
      (is (re-find #"<a aria-current=\"true\" class=\"saved-filter\" data-query=\"\" href=\"/web/admin/users\">" (page nil)))
      (is (= 1 (count (re-seq #"aria-current=\"true\" class=\"saved-filter\"" (page nil)))))
      (is (not (re-find #"aria-current=\"true\" class=\"saved-filter\"" (page "x=1")))))
    (testing "keys 1-9 reach the first nine tabs, none past them"
      (reset! store {[(:id admin) "admin.filters.users"] (vec (for [i (range 10)] {"name" (str "f" i) "query" (str "q=" i)}))})
      (let [body (page nil)]
        (is (= (map str (range 1 10)) (map second (re-seq #"data-saved-filter=\"(\d+)\"" body))))
        (is (re-find #">f9<" body) "the tenth still shows")))
    (is (re-find #"action=\"/web/admin/users/saved-filters\"" (page nil)))
    (is (re-find #"<kbd>1–9</kbd>" (page nil)))
    (testing "a tab's search is in the search box"
      (is (re-find #"name=\"search\"[^>]*value=\"admin\"|value=\"admin\"[^>]*name=\"search\""
                   (:body ((list/entity-list-handler service schema {} nil)
                           (assoc-in (request "/web/admin/users" {}) [:query-params "search"] "admin"))))))
    (testing "no store: only All, and the save form"
      (let [body (:body ((list/entity-list-handler service schema {} nil) (request "/web/admin/users" {})))]
        (is (= 1 (count (re-seq #"class=\"saved-filter\"" body))))))))

(deftest ^:unit ^:security a-filter-is-saved-only-for-a-list-the-user-may-read
  (let [store  (atom {})
        reader (wagoe.admin.core.permissions/with-access
                 {:id (random-uuid) :active true}
                 {:mode :enforce :platform-admin? false :rights [{:permission :admin.groups/read}]})]
    (doseq [handler [list/save-filter-handler list/delete-filter-handler]]
      (is (= :forbidden
             (try ((handler service schema {} (prefs-service store))
                   (assoc (request "/web/admin/users/saved-filters" {}) :user reader :request-method :post
                          :form-params {"name" "x" "query" ""}))
                  (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
    (is (= {} @store))))

(deftest ^:unit a-saved-filter-post-for-no-entity-or-no-store
  (let [store (atom {})
        none  #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify ports/ISchemaProvider
          (validate-entity-exists [_ _] false)
          (get-entity-config [_ _] nil)
          (list-available-entities [_] []))
        post  (fn [schema user-service]
                ((list/save-filter-handler service schema {} user-service)
                 (assoc (request "/web/admin/nope/saved-filters" {}) :request-method :post
                        :path-params {:entity "nope"} :form-params {"name" "x" "query" "a=1"})))]
    (is (= 404 (:status (post none (prefs-service store)))))
    (is (= {} @store))
    (testing "no store: back to the list, nothing kept"
      (is (= "/web/admin/nope?a=1" (get-in (post schema nil) [:headers "Location"]))))))

(deftest ^:unit ^:security a-saved-filter-and-the-query-are-escaped
  ;; The name is free text, and users.preferences can be edited by hand
  (let [store (atom {[(:id admin) "admin.filters.users"] [{"name" "\"><x>" "query" "a=%22"}]})
        body  (:body ((list/entity-list-handler service schema {} (prefs-service store))
                      (assoc (request "/web/admin/users" {}) :query-string "b=\"><y>")))]
    (is (not (re-find #"<x>|<y>" body)))
    (is (re-find #"&quot;&gt;&lt;x&gt;" body))
    (is (re-find #"b=&quot;&gt;&lt;y&gt;" body))))
