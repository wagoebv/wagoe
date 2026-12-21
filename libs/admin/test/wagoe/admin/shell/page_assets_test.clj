(ns wagoe.admin.shell.page-assets-test
  "An app's own stylesheets and scripts on the admin's pages, and an entity's
   nav item with a count of its rows (BOU-1198), on any page in the shell
   (BOU-1200)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [malli.core :as m]
            [malli.util :as mu]
            [reitit.ring :as ring]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.core.ui.layout :as layout]
            [wagoe.admin.schema :as schema]
            [wagoe.admin.shell.http :as admin-http]
            [wagoe.admin.shell.http.support :as support]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
            [wagoe.i18n.shell.catalogue :as i18n-catalogue]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.http.interceptors :as interceptors]
            [wagoe.shared.ui.core.shell :as shell]
            [support.test-db :as test-db]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private settings
  {:enabled?         true
   :base-path        "/web/admin"
   :entity-discovery {:mode :allowlist :allowlist #{:alerts :notes :gone}}
   :entities         {:alerts {:label     "Alerts"
                               :scope     {:tenant-id :tenant-id}
                               :nav-badge {:where {:status :open} :id "alerts-count" :label "open"}}
                      :notes  {:label "Notes" :nav-badge {:where {}}}
                      ;; No table: its count fails
                      :gone   {:label "Gone" :nav-badge {:where {}}}}
   :css              ["/css/monitoring.css"]
   :js               ["/js/monitoring.js"]
   :pagination       {:default-page-size 50 :max-page-size 200}})

(defonce ^:private state (atom nil))

(use-fixtures :once
  (fn [f]
    (test-db/with-db "admin_page_assets"
      (fn [db-ctx]
        (db/execute-update! db-ctx {:raw "CREATE TABLE alerts (id VARCHAR(36) PRIMARY KEY, status VARCHAR(20) NOT NULL, tenant_id VARCHAR(36))"})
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

(def ^:private record-id "00000000-0000-0000-0000-0000000000a9")

(def ^:private tenant-a #uuid "a0000000-0000-0000-0000-00000000000a")
(def ^:private tenant-b #uuid "b0000000-0000-0000-0000-00000000000b")

(defn- other-module-page
  "Another module's page in the shell, as the workflow's or the roles' are."
  [request]
  (support/html-response request (shell/shell-page "Workflows" [:p "flows"] {:user (:user request)})))

(defn- page
  "The body of GET `uri` on the admin's web routes, or with `other?` on another
   module's page, wrapped as the platform wraps every request: the admin's nav
   and its :shell-assets outside, the request after its middleware inside.
   `extra` goes on the request, as tenant resolution puts :tenant there; its
   ::settings over the admin's."
  [uri & [user other? extra]]
  (let [{:keys [service provider db-ctx]} @state
        config (merge (assoc settings :db-ctx db-ctx) (::settings extra))
        routes (admin-http/admin-routes service provider config nil)
        h      (if other?
                 other-module-page
                 (ring/ring-handler (ring/router (admin-http/web-routes service provider config nil) {:conflicts nil})))
        h      (interceptors/wrap-nav (cond-> h (not (::raw extra)) interceptors/wrap-nav-request)
                                      #(vector (:admin ((:nav routes)))) (:shell-assets routes) (:shell-brand routes))]
    (:body (h (merge {:request-method :get :uri uri :headers {} :query-params {} :user (or user admin)
                      :i18n/catalogue catalogue :i18n/default-locale :en}
                     (dissoc extra ::settings ::raw))))))

(defn- badge
  "The alerts item's badge in `body`."
  [body]
  (re-find #"<span[^>]*id=\"alerts-count\"[^>]*>.*?</span></span>" body))

(defn- badges [body]
  (count (re-seq #"class=\"nav-badge\"" body)))

(deftest ^:integration the-admin-loads-the-apps-css-and-js
  (db/execute-update! (:db-ctx @state) {:raw "DELETE FROM alerts"})
  (db/execute-update! (:db-ctx @state) {:insert-into :alerts :values [{:id record-id :status "open"}]})
  (doseq [uri ["/" "/alerts" "/alerts/new" (str "/alerts/" record-id)]]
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
      (db/execute-update! db-ctx {:insert-into :alerts :values [{:id "1" :status "closed"}]})
      (let [b (badge (page "/notes"))]
        (is (str/includes? b "id=\"alerts-count\""))
        (is (str/includes? b "hidden"))
        (is (str/includes? b ">0<"))))
    (testing "two open of three: 2, on any admin page"
      (db/execute-update! db-ctx {:insert-into :alerts :values [{:id "2" :status "open"} {:id "3" :status "open"}]})
      (doseq [uri ["/" "/notes" "/alerts"]]
        (let [b (badge (page uri))]
          (is (str/includes? b ">2<") uri)
          (is (not (str/includes? b "hidden")) uri)
          (is (str/includes? b "open") uri))))
    (testing "no :id: none at zero; a count that fails: none, and the page still shows"
      (db/execute-update! db-ctx {:raw "DELETE FROM notes"})
      (is (= 1 (badges (page "/notes"))))
      (db/execute-update! db-ctx {:insert-into :notes :values [{:id 1 :body "x"}]})
      (let [body (page "/notes")]
        (is (= 2 (badges body)))
        (is (re-find #"<span class=\"nav-badge\"><span class=\"nav-badge-count\">1</span>" body))
        (is (str/includes? (badge body) ">2<") "the alerts badge beside it")
        (is (str/includes? body "href=\"/web/admin/gone\"") "the item whose count failed, without a badge")))))

(deftest ^:integration ^:security a-tenants-admin-counts-only-their-tenants-rows
  (let [db-ctx (:db-ctx @state)]
    (db/execute-update! db-ctx {:raw "DELETE FROM alerts"})
    (db/execute-update! db-ctx {:insert-into :alerts
                                :values [{:id "1" :status "open" :tenant_id (str tenant-a)}
                                         {:id "2" :status "open" :tenant_id (str tenant-b)}
                                         {:id "3" :status "open" :tenant_id (str tenant-b)}]})
    (is (str/includes? (badge (page "/notes" {:id (random-uuid) :role :admin :tenant-id tenant-a})) ">1<"))
    (is (str/includes? (badge (page "/notes" {:id (random-uuid) :role :admin :tenant-id tenant-b})) ">2<"))
    (is (str/includes? (badge (page "/notes")) ">3<") "a platform admin: every tenant's")))

(deftest ^:integration another-modules-page-in-the-shell-has-them-too
  (let [db-ctx (:db-ctx @state)]
    (db/execute-update! db-ctx {:raw "DELETE FROM alerts"})
    (db/execute-update! db-ctx {:insert-into :alerts
                                :values [{:id "1" :status "open" :tenant_id (str tenant-a)}
                                         {:id "2" :status "open" :tenant_id (str tenant-b)}]})
    (let [body (page "/web/admin/workflows" admin true)]
      (is (str/includes? body "href=\"/css/monitoring.css\""))
      (is (str/includes? body "src=\"/js/monitoring.js\""))
      (is (< (str/index-of body "wagoe-admin.css") (str/index-of body "/css/monitoring.css")))
      (is (str/includes? (badge body) ">2<")))
    (testing "counted as the admin scopes it"
      (is (str/includes? (badge (page "/web/admin/workflows" {:id (random-uuid) :role :admin :tenant-id tenant-a} true)) ">1<")))
    (testing "a platform admin in tenant B counts B's, as B's admin pages do"
      (is (str/includes? (badge (page "/web/admin/workflows" admin true {:tenant {:id tenant-b}})) ">1<")))
    (testing "without the request the router's middleware hands on: no count"
      (is (nil? (badge (page "/web/admin/workflows" admin true {::raw true})))))
    (testing "loaded once on the admin's own pages"
      (is (= 1 (count (re-seq #"/css/monitoring\.css" (page "/notes"))))))))

(deftest ^:integration ^:security a-badge-counts-only-where-the-caller-is-an-admin
  ;; BOU-1200: counted from the request after tenant resolution, as the
  ;; admin's own handlers see it, not the request as it came in
  (let [db-ctx    (:db-ctx @state)
        home-a    {:id (random-uuid) :role :admin :tenant-id tenant-a}
        member-b  {:tenant {:id tenant-b} :tenant-membership {:role :member}}]
    (db/execute-update! db-ctx {:raw "DELETE FROM alerts"})
    (db/execute-update! db-ctx {:insert-into :alerts
                                :values [{:id "1" :status "open" :tenant_id (str tenant-a)}
                                         {:id "2" :status "open" :tenant_id (str tenant-b)}
                                         {:id "3" :status "open" :tenant_id (str tenant-b)}]})
    ;; B's admin pages refuse them; another module's page in B shows the item
    ;; by their home role, and must count nothing
    (is (nil? (badge (page "/web/admin/workflows" home-a true member-b)))
        "an admin of A who is a member of B counts nothing of B's")
    (doseq [[uri other?] [["/web/admin/workflows" true] ["/notes" false]]]
      (is (str/includes? (badge (page uri home-a other?)) ">1<") (str uri ": in their own tenant, theirs")))
    (is (str/includes? (badge (page "/web/admin/workflows" admin true {:tenant {:id tenant-b}})) ">2<")
        "a platform admin in B: B's, not every tenant's")
    (is (nil? (badge (:body ((interceptors/wrap-nav
                              (interceptors/wrap-nav-request
                               (fn [request] (support/html-response request (shell/shell-page "Public" [:p "x"] {:user admin}))))
                              #(vector (:admin ((:nav (admin-http/admin-routes (:service @state) (:provider @state)
                                                                               (assoc settings :db-ctx db-ctx) nil))))))
                             {:request-method :get :uri "/web/public" :headers {} :i18n/catalogue catalogue}))))
        "a page that renders the shell for an admin the request does not carry counts nothing")))

(deftest ^:integration ^:security under-enforce-a-badge-counts-with-the-readers-rights
  ;; BOU-1200: on another module's page no admin middleware gave the user
  ;; their rights; the badge reads them itself
  (let [db-ctx  (:db-ctx @state)
        reader  {:id (random-uuid) :role :user :tenant-id tenant-a}
        narrow  {:id (random-uuid) :role :user :tenant-id tenant-a}
        nobody  {:id (random-uuid) :role :user :tenant-id tenant-a}
        enforce {::settings {:authorization-mode :enforce
                             :access (fn [u] {:mode :enforce :platform-admin? false
                                              :rights (condp = (:id u)
                                                        (:id reader) [{:permission :admin.alerts/read :scope {}}]
                                                        ;; read only in a tenant with no rows
                                                        (:id narrow) [{:permission :admin.alerts/read
                                                                       :scope {:tenant-id #{"none"}}}]
                                                        nil)})}}]
    (db/execute-update! db-ctx {:raw "DELETE FROM alerts"})
    (db/execute-update! db-ctx {:insert-into :alerts
                                :values [{:id "1" :status "open" :tenant_id (str tenant-a)}
                                         {:id "2" :status "open" :tenant_id (str tenant-b)}]})
    (is (str/includes? (badge (page "/web/admin/workflows" reader true enforce)) ">1<")
        "who may read alerts: their tenant's")
    (is (str/includes? (badge (page "/web/admin/workflows" narrow true enforce)) ">0<")
        "rights narrower than the tenant: what they allow")
    (is (nil? (badge (page "/web/admin/workflows" nobody true enforce))) "who may not: no item, no count")))

(deftest ^:unit nav-badge-is-checked-at-startup
  (is (m/validate schema/EntityOverrides {:nav-badge {:where {:status :open} :id "a" :label "open"}}))
  (is (not (m/validate schema/EntityOverrides {:nav-badge {:count 3}})))
  (is (not (m/validate schema/EntityOverrides {:nav-badge {:id :alerts}})))
  (is (not (m/validate schema/EntityOverrides {:nav-badge {:where {:status [:open :new]}}}))
      "one value per field: an operator map or a list is not converted")
  (is (m/validate (mu/get schema/AdminConfig :css) ["/a.css"]))
  (is (not (m/validate (mu/get schema/AdminConfig :js) "/a.js"))))

(defn- badge-of
  "The alerts item's :badge, its config `fields` and `where`."
  [fields where]
  (let [provider (reify ports/ISchemaProvider
                   (fetch-table-metadata [_ _] nil)
                   (get-entity-config [_ _] {:label "Alerts" :fields fields :nav-badge {:where where}})
                   (list-available-entities [_] [:alerts])
                   (get-entity-label [_ _] nil)
                   (validate-entity-exists [_ _] true))]
    (-> ((:nav (admin-http/admin-routes nil provider {} nil))) :admin :items first :badge)))

(deftest ^:unit a-where-on-a-field-the-list-does-not-filter-on-shows-no-badge
  (let [status {:status {:name :status :type :string}}]
    (is (fn? (badge-of status {:status "open"})) "a field it filters on: a badge")
    (is (nil? (badge-of status {:stauts "open"})) "a typo, which the count would drop and count every row")
    (is (nil? (badge-of {:status {:name :status :type :string :filterable false}} {:status "open"})))))

(deftest ^:integration the-apps-theme-reaches-every-page-in-the-shell
  ;; BOU-886: the admin wears the app's brand, not Wagoe's
  (let [theme {::settings {:theme {:name "Acme" :primary-color "#7A3E9D"}}}]
    (doseq [[what body] [["an admin page" (page "/notes" admin false theme)]
                         ["another module's page" (page "/web/admin/workflows" admin true theme)]]]
      (testing what
        (is (str/includes? body "sidebar-brand-monogram"))
        (is (str/includes? body ">Acme</span>"))
        (is (not (str/includes? body ">wagoe</span>")))
        (is (re-find #"href=\"/web/admin/theme\.css\?v=[0-9a-f]+\"" body))
        (is (< (str/index-of body "/web/admin/theme.css") (str/index-of body "/css/monitoring.css"))
            "before the app's own stylesheets, which may override it")))
    (testing "the stylesheet sets the primary token"
      (is (= ":root { --color-primary: #7A3E9D; }\n" (page "/theme.css" admin false theme))))
    (testing "without a theme: Wagoe's mark, and no stylesheet"
      (let [body (page "/notes")]
        (is (str/includes? body ">wagoe</span>"))
        (is (not (str/includes? body "theme.css")))))))

(deftest ^:unit ^:security a-theme-colour-is-only-a-colour
  ;; It is written into a stylesheet
  (let [color? #(m/validate (mu/get schema/AdminConfig :theme) {:primary-color %})]
    (is (color? "#7A3E9D"))
    (is (color? "light-dark(#7A3E9D, #C9A2E0)"))
    (is (color? "oklch(55% 0.15 300)"))
    (is (not (color? "red; } body { display: none")))
    (is (not (color? "url(https://example.com/x)")) "no url()")
    (is (not (color? "url(evil.png)")) "not even with a relative path")
    (is (not (color? "image-set(x)")))
    (is (nil? (layout/theme-css {:primary-color "url(evil.png)"})) "nor written, whatever the config check")))

(deftest ^:unit a-blank-theme-name-is-none
  (is (nil? (:shell-brand (admin-http/admin-routes nil nil {:theme {:name " "}} nil)))))
