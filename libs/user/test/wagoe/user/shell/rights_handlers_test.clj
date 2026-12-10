(ns wagoe.user.shell.rights-handlers-test
  "The admin's role, permission and rights pages, through their routes, on H2."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [reitit.ring :as ring]
            [support.test-db :as test-db]
            [wagoe.platform.shell.authorization :as authz]
            [wagoe.user.core.group :as group-core]
            [wagoe.user.core.rights-ui :as rights-ui]
            [wagoe.user.ports :as ports]
            [wagoe.user.shell.group-persistence :as group-persistence]
            [wagoe.user.shell.group-service :as group-service]
            [wagoe.user.shell.http :as http]
            [wagoe.user.shell.persistence :as persistence]
            [wagoe.user.shell.rights-handlers :as rights-handlers]
            [wagoe.user.shell.service :as user-service]))

(def ^:private registry
  (authz/create-registry
   {:wagoe/invoice {:permissions {:invoice/approve {:label "Approve invoices"}}}
    :wagoe/app     {:scopes        {:department-id {:label "Department" :sources #{:user/department}
                                                    ;; A department and the one beneath it
                                                    :expand (fn [ids] (into ids (map #(* 10 %)) ids))}
                                    :domain-id     {:label "Domain" :schema :int}}
                    :scope-sources {:user/department {:label "department" :resolve (constantly #{7})}}}}))

(defn- with-app [f]
  (test-db/with-db "user_rights_pages"
    (fn [ctx]
      (persistence/initialize-user-schema! ctx)
      (let [users  (persistence/create-user-repository ctx)
            audit  (persistence/create-audit-repository ctx {:default-limit 50 :max-limit 100})
            usvc   (user-service/->UserService users nil audit {} nil)
            gsvc   (group-service/create-group-service (group-persistence/create-group-repository ctx)
                                                       users audit
                                                       (group-service/with-registry-scopes
                                                         (group-service/prepare-settings nil) registry)
                                                       {:registry registry
                                                        :explain  (partial authz/explain registry)
                                                        :resolve  (partial authz/resolve-rights registry)})
            routes (http/group-routes usvc gsvc nil)
            app    (ring/ring-handler (ring/router ["/web" (:web routes)]))
            admin  (ports/create-user users {:email "admin@example.com" :name "Admin" :role :admin
                                             :active true :password-hash "x"})]
        (f {:app app :users users :usvc usvc :gsvc gsvc :admin admin :audit audit})))))

(defn- req
  ([user method uri] (req user method uri {}))
  ([user method uri form]
   {:request-method method :uri uri :user user :form-params form :headers {}
    :query-params (some-> (second (str/split uri #"\?")) (str/split #"=") ((fn [[k v]] {k (java.net.URLDecoder/decode v "UTF-8")})))}))

(defn- path-of [uri] (first (str/split uri #"\?")))

(defn- get-page [app user uri]
  (app (update (req user :get uri) :uri path-of)))

(deftest ^:integration an-admin-composes-duplicates-and-deletes-roles
  (with-app
    (fn [{:keys [app gsvc admin]}]
      (testing "code roles are listed locked"
        (let [page (:body (get-page app admin "/web/admin/roles"))]
          (is (str/includes? page "invoice/editor"))
          (is (str/includes? page "role-locked"))
          (is (str/includes? page "value=\"invoice/approve\"") "the registry's permissions are offered")))

      (testing "a managed role from ticked permissions"
        (let [r (app (req admin :post "/web/admin/roles" {"name" "invoice/clerk" "description" "Enters"
                                                          "permissions" ["invoice/read" "invoice/write"]}))]
          (is (= 303 (:status r)))
          (is (= "/web/admin/roles/view?name=invoice%2Fclerk" (get-in r [:headers "Location"]))))
        (is (= #{:invoice/read :invoice/write}
               (:permissions (some #(when (= :invoice/clerk (:name %)) %) (ports/list-roles gsvc))))))

      (testing "refused on the page: a code role's name, a taken one, no permission, one nobody declares"
        (doseq [[form text] [[{"name" "invoice/editor" "permissions" "invoice/read"} "error-name-code"]
                             [{"name" "invoice/clerk" "permissions" "invoice/read"} "error-name-taken"]
                             [{"name" "invoice/empty"} "error-invalid"]
                             [{"name" "invoice/odd" "permissions" "invoice/fly"} "error-permissions"]]]
          (let [r (app (req admin :post "/web/admin/roles" form))]
            (is (= 422 (:status r)) (pr-str form))
            (is (str/includes? (:body r) text) (pr-str form)))))

      (testing "a code role is duplicated into a managed one, then changed"
        (let [r (app (req admin :post "/web/admin/roles/duplicate" {"name" "invoice/viewer" "new-name" "invoice/reader"}))]
          (is (= "/web/admin/roles/view?name=invoice%2Freader" (get-in r [:headers "Location"]))))
        (is (= 303 (:status (app (req admin :post "/web/admin/roles/save"
                                      {"name" "invoice/reader" "permissions" ["invoice/read" "invoice/approve"] "confirm" "true"})))))
        (is (= #{:invoice/read :invoice/approve}
               (:permissions (some #(when (= :invoice/reader (:name %)) %) (ports/list-roles gsvc))))))

      (testing "a code role is not saved or deleted"
        (is (= 422 (:status (app (req admin :post "/web/admin/roles/save"
                                      {"name" "invoice/viewer" "permissions" "invoice/read"})))))
        (is (= 404 (:status (app (req admin :post "/web/admin/roles/delete" {"name" "invoice/viewer" "confirm" "true"}))))))

      (testing "a managed role is deleted"
        (is (= 303 (:status (app (req admin :post "/web/admin/roles/delete" {"name" "invoice/reader" "confirm" "true"})))))
        (is (= 404 (:status (get-page app admin "/web/admin/roles/view?name=invoice/reader"))))))))

(deftest ^:integration a-role-and-a-permission-show-who-holds-them
  (with-app
    (fn [{:keys [app users gsvc admin]}]
      (let [ada (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                          :active true :password-hash "x"})
            g   (ports/create-group gsvc {:name "Finance"})]
        (ports/add-group-member gsvc (:id g) (:id ada))
        (ports/add-group-role gsvc (:id g) {:role :invoice/editor :scope {:domain-id 4}})
        (doseq [uri ["/web/admin/roles/view?name=invoice/editor" "/web/admin/permissions/view?name=invoice/write"]]
          (let [page (:body (get-page app admin uri))]
            (is (str/includes? page "Finance") uri)
            (is (str/includes? page "ada@example.com") uri)
            (is (str/includes? page "Domain: <strong class=\"scope-value\">4</strong>") uri)))
        (is (str/includes? (:body (get-page app admin "/web/admin/permissions")) "invoice/approve"))
        (is (= 404 (:status (get-page app admin "/web/admin/permissions/view?name=invoice/fly"))))))))

(deftest ^:integration the-rights-tab-shows-where-each-right-comes-from
  (with-app
    (fn [{:keys [app users gsvc admin]}]
      (let [ada (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                          :active true :password-hash "x"})
            g   (ports/create-group gsvc {:name "Finance"})]
        (ports/add-group-member gsvc (:id g) (:id ada))
        (ports/add-group-role gsvc (:id g) {:role :invoice/viewer :scope {:department-id :user/department}})
        (let [page (:body (get-page app admin (str "/web/users/" (:id ada) "/rights")))]
          (is (str/includes? page "Finance"))
          (is (str/includes? page "invoice/read"))
          (is (str/includes? page "may-viewer") "a code role's level, in a sentence")
          (testing "a scope from the user shows its source and resolved value, expanded as enforcement does"
            (is (str/includes? page "within-source"))
            (is (str/includes? page "<strong class=\"scope-value\">7, 70</strong>")))
          (is (not (str/includes? page "platform-admin-note"))))
        (is (str/includes? (:body (get-page app admin (str "/web/users/" (:id admin) "/rights")))
                           "platform-admin-note"))
        (is (= 404 (:status (get-page app admin (str "/web/users/" (random-uuid) "/rights")))))))))

(defn- holds
  "Whether the rights page `page` shows `permission` as held: :held,
   :not-held, or nil when it is not listed (BOU-1000)."
  [page permission]
  (some->> (re-find (re-pattern (str "<tr class=\"rights-(held|not-held)\">((?!</tr>).)*?<code>"
                                     (java.util.regex.Pattern/quote permission) "</code>"))
                    page)
           second keyword))

(deftest ^:integration the-rights-tab-shows-what-a-user-can-and-cannot-do
  (with-app
    (fn [{:keys [app users gsvc admin]}]
      (let [ada  (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                           :active true :password-hash "x"})
            g    (ports/create-group gsvc {:name "Finance"})
            page #(:body (get-page app admin (str "/web/users/" (:id ada) "/rights")))]
        (ports/add-group-role gsvc (:id g) {:role :invoice/viewer :scope {}})
        (testing "in no group, nothing is held, and each permission links to granting it"
          (is (= :not-held (holds (page) "invoice/read")))
          (is (str/includes? (page) (str "/web/users/" (:id ada) "/grant?permission=invoice%2Fread")))
          (is (re-find #"class=\"rights-admin\">[^<]*admin-no" (page))))
        (testing "a membership that has ended gives nothing"
          (ports/insert-member-until (:group-repository gsvc) (:id g) (:id ada)
                                     (.minusSeconds (java.time.Instant/now) 3600))
          (is (= :not-held (holds (page) "invoice/read"))))
        (testing "a current membership gives the role's permissions, and the role is listed"
          (ports/add-group-member gsvc (:id g) (:id ada))
          (is (= :held (holds (page) "invoice/read")))
          (is (= :not-held (holds (page) "invoice/approve")))
          (is (re-find #"class=\"rights-role\"" (page))))
        (testing "a platform admin holds every permission"
          (is (= :held (holds (:body (get-page app admin (str "/web/users/" (:id admin) "/rights"))) "invoice/approve"))))))))

(deftest ^:integration the-lists-signal-hygiene-and-the-rights-tab-shows-changes
  (with-app
    (fn [{:keys [app users gsvc admin]}]
      (let [ada   (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                            :active true :password-hash "x"})
            solo  (ports/create-group gsvc {:name "Solo"})
            _     (ports/create-group gsvc {:name "Hollow"})
            get!  #(:body (get-page app admin %))]
        (ports/create-role gsvc {:name :invoice/reader :permissions #{:invoice/read}})
        (ports/add-group-role gsvc (:id solo) {:role :invoice/editor :scope {}})
        (ports/add-group-member gsvc (:id solo) (:id ada))
        (testing "groups: empty and single-member, and a filter keeping one"
          (let [page (get! "/web/admin/groups")]
            (is (str/includes? page "signal-empty"))
            (is (str/includes? page "signal-single-member")))
          (let [page (get! "/web/admin/groups?filters[signal][value]=empty")]
            (is (str/includes? page "Hollow"))
            (is (not (str/includes? page ">Solo<")))))
        (testing "roles: the unused managed role, near a code role"
          (let [page (get! "/web/admin/roles")]
            (is (str/includes? page "signal-unused"))
            (is (str/includes? page "signal-near-duplicate"))))
        (testing "permissions: one no assigned role gives, as a filter tab, not a badge on each row"
          (let [page (get! "/web/admin/permissions")]
            (is (str/includes? page "signal-filter-unheld"))
            (is (not (str/includes? page "signal-unheld")))))
        (testing "the rights tab: who changed what, newest first"
          (let [page (get! (str "/web/users/" (:id ada) "/rights"))]
            (is (str/includes? page "timeline-entry"))
            (is (str/includes? page "audit-group-join"))
            (is (str/includes? page "tone-success\">gains"))))))))

(deftest ^:integration a-change-to-everyone-shows-on-each-users-timeline
  ;; BOU-862
  (with-app
    (fn [{:keys [app users gsvc admin]}]
      (let [user! #(ports/create-user users {:email % :name "U" :role :user :active true :password-hash "x"})
            ada   (user! "ada@example.com")
            page  #(:body (get-page app admin (str "/web/users/" (:id %) "/rights")))]
        (ports/ensure-everyone (:group-repository gsvc))
        (ports/add-group-role gsvc group-core/everyone-id {:role :invoice/editor :scope {}})
        (is (str/includes? (page ada) "timeline-counts"))
        (is (not (str/includes? (page (user! "bob@example.com")) "timeline-counts"))
            "not on a user created after it")))))

(deftest ^:integration the-rights-page-asks-the-membership-hook-once
  (with-app
    (fn [{:keys [users usvc gsvc admin]}]
      (let [ada     (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                              :active true :password-hash "x"})
            _       (ports/create-group gsvc {:name "Finance"})
            calls   (atom 0)
            handler (rights-handlers/user-rights usvc (assoc gsvc :membership (fn [_] (swap! calls inc) #{"Finance"})) :off)
            page    (handler (assoc (req admin :get "/") :path-params {:id (str (:id ada))}))]
        (is (= 200 (:status page)))
        (is (str/includes? (:body page) "Finance") "the hook's group")
        (is (= 1 @calls))))))

(defn- explain [handler admin user params]
  (handler {:request-method :get :uri "/" :user admin :headers {}
            :path-params {:id (str (:id user))} :query-params params}))

(deftest ^:integration explain-says-why-a-user-may-or-may-not
  (with-app
    (fn [{:keys [users usvc gsvc admin]}]
      (let [ada     (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user
                                              :active true :password-hash "x"})
            finance (ports/create-group gsvc {:name "Finance"})
            ops     (ports/create-group gsvc {:name "Ops"})
            ;; Ops comes from the identity provider
            gsvc    (assoc gsvc :membership (fn [_] #{"Ops"}))
            handler (rights-handlers/explain-access usvc gsvc)
            page    #(:body (explain handler admin ada %))]
        (ports/add-group-member gsvc (:id finance) (:id ada))
        (ports/add-group-role gsvc (:id finance) {:role :invoice/editor :scope {:domain-id 4}})
        (ports/add-group-role gsvc (:id ops) {:role :invoice/viewer :scope {:department-id :user/department}})
        (testing "the port answers with the path, as enforcement decides"
          (let [r (ports/explain-access gsvc ada :invoice/write {:domain-id "4"})]
            (is (:allowed? r))
            (is (= [["Finance" :member :invoice/editor]] (map (juxt :group-name :membership :role) (:paths r))))))
        (testing "yes on a record: the group, how the user is in it, the role"
          (let [body (page {"permission" "invoice/write" "scope.domain-id" "4"})]
            (is (str/includes? body "yes-record"))
            (is (str/includes? body "Finance"))
            (is (str/includes? body "via-member"))))
        (testing "no on another record: the scope that misses, and what would give it"
          (let [body (page {"permission" "invoice/write" "scope.domain-id" "5"})]
            (is (str/includes? body "no-record"))
            (is (str/includes? body "key-outside"))
            (is (str/includes? body "explain-alternative"))))
        (testing "everywhere, as a route without a scope asks: a scoped right does not do"
          (let [body (page {"permission" "invoice/write" "everywhere" "true"})]
            (is (str/includes? body "no-everywhere"))
            (is (str/includes? body "not-everywhere"))))
        (testing "an identity provider group, with where to change it, and the resolved source"
          (let [body (page {"permission" "invoice/read"})]
            (is (str/includes? body "yes-anywhere"))
            (is (str/includes? body "via-provider"))
            (is (str/includes? body "<strong class=\"scope-value\">7, 70</strong>"))))
        (testing "nothing gives it"
          (let [body (page {"permission" "invoice/approve"})]
            (is (str/includes? body ">no</div>"))
            (is (str/includes? body "no-alternatives"))))
        (testing "a platform admin is named"
          (is (str/includes? (:body (explain handler admin admin {"permission" "invoice/approve"}))
                             "yes-platform-admin")))
        (testing "without a permission, the form"
          (let [body (page {})]
            (is (str/includes? body "explain-form"))
            (is (not (str/includes? body "explain-verdict")))))))))

(deftest ^:integration access-given-until-a-date-says-so
  ;; BOU-856
  (with-app
    (fn [{:keys [app users usvc gsvc admin]}]
      (let [user!  #(ports/create-user users {:email % :name % :role :user :active true :password-hash "x"})
            ada    (user! "ada@example.com")
            bob    (user! "bob@example.com")
            g      (ports/create-group gsvc {:name "Stand-ins"})
            later  (.truncatedTo (.plusSeconds (java.time.Instant/now) 3600) java.time.temporal.ChronoUnit/MILLIS)
            ends   #(count (re-seq #"class=\"expires-on" %))]
        (ports/add-group-member-until gsvc (:id g) (:id ada) later)
        (ports/add-group-role gsvc (:id g) {:role :invoice/editor :scope {} :expires-at later})
        (testing "explain names when the membership and the assignment end"
          (is (= [[later later]] (map (juxt :membership-expires-at :expires-at)
                                      (:paths (ports/explain-access gsvc ada :invoice/write nil)))))
          (is (= 2 (ends (:body (explain (rights-handlers/explain-access usvc gsvc) admin ada {"permission" "invoice/write"}))))))
        (testing "the wizard offers an end date, and its new group's membership keeps it"
          (is (str/includes? (:body (explain (rights-handlers/grant-wizard usvc gsvc) admin bob {"permission" "invoice/write"}))
                             "name=\"expires-at\" type=\"date\""))
          (is (= 303 (:status (app (req admin :post (str "/web/users/" (:id bob) "/grant/group")
                                        {"permission" "invoice/write" "role" "invoice/editor" "name" "Bob stands in"
                                         "description" "Holiday cover" "expires-at" "2099-01-31" "confirm" "true"})))))
          (is (= [(java.time.Instant/parse "2099-01-31T00:00:00Z")]
                 (map :expires-at (ports/user-groups gsvc bob)))))))))

(deftest ^:integration the-access-overview-shows-groups-by-module
  (with-app
    (fn [{:keys [app gsvc admin]}]
      (let [sales (ports/create-group gsvc {:name "Sales NL"})
            desk  (ports/create-group gsvc {:name "Desk"})
            get!  (fn [query headers]
                    (app {:request-method :get :uri "/web/admin/access" :user admin :headers headers
                          :query-params query}))]
        (ports/add-group-role gsvc (:id sales) {:role :invoice/editor :scope {:domain-id 4}})
        (ports/add-group-role gsvc (:id desk) {:role :invoice/viewer :scope {}})
        (testing "the page: the superusers first, then the matrix"
          (let [body (:body (get! {} {}))]
            (is (str/includes? body "access-widest"))
            (is (str/includes? body "admin@example.com"))
            (is (str/includes? body "passes-every-check"))
            (is (str/includes? body "level-editor"))
            (is (str/includes? body "scoped"))
            (is (str/includes? body "Desk"))
            (is (str/includes? body "hx-push-url=\"true\""))))
        (testing "a filter's request gets the matrix alone, narrowed"
          (let [r    (get! {"group" (str (:id sales))} {"hx-request" "true" "hx-target" "access-matrix"})
                body (:body r)]
            (is (= 200 (:status r)))
            (is (not (str/includes? body "access-widest")))
            (is (str/includes? body "Sales NL"))
            (is (not (str/includes? body ">Desk<")))
            (is (= "HX-Request, HX-Target" (get-in r [:headers "Vary"])))))))))

(deftest ^:integration ^:security only-admins-reach-the-rights-pages
  (with-app
    (fn [{:keys [app users]}]
      (let [user (ports/create-user users {:email "u@example.com" :name "U" :role :user
                                           :active true :password-hash "x"})]
        (doseq [[method uri] [[:get "/web/admin/roles"] [:post "/web/admin/roles"]
                              [:post "/web/admin/roles/duplicate"] [:get "/web/admin/permissions"]
                              [:get (str "/web/users/" (:id user) "/rights")]
                              [:get (str "/web/users/" (:id user) "/explain")]
                              [:get (str "/web/users/" (:id user) "/grant")]
                              [:post (str "/web/users/" (:id user) "/grant/role")]
                              [:post (str "/web/users/" (:id user) "/grant/group")]
                              [:get (str "/web/users/" (:id user) "/revoke")]
                              [:post (str "/web/users/" (:id user) "/revoke/expire")]
                              [:get "/web/admin/permissions/grant"]
                              [:get "/web/admin/access"]]]
          (let [r (app (req user method uri {"name" "x/y"}))]
            (is (= 403 (:status r)) (str method " " uri))
            (is (nil? (get-in r [:headers "Location"])) (str method " " uri))))))))

(deftest ^:integration an-assignment-takes-a-scope-value-from-the-member
  (with-app
    (fn [{:keys [app gsvc admin]}]
      (let [path (get-in (app (req admin :post "/web/admin/groups" {"name" "Desks"})) [:headers "Location"])
            gid  (parse-uuid (last (str/split path #"/")))
            page (:body (get-page app admin path))]
        (testing "each declared key is a field; a key taking a source offers it"
          (is (str/includes? page "name=\"scope-domain-id\""))
          (is (str/includes? page "name=\"scope-source-department-id\""))
          (is (str/includes? page "value=\"user/department\""))
          (is (not (str/includes? page "name=\"scope-source-domain-id\""))))
        (is (= 303 (:status (app (req admin :post (str path "/roles")
                                      {"role" "invoice/viewer" "scope-domain-id" "4"
                                       "scope-source-department-id" "user/department" "confirm" "true"})))))
        (is (= [{:domain-id 4 :department-id :user/department}] (map :scope (:roles (ports/get-group gsvc gid)))))
        (testing "a source the key does not take is refused"
          (is (= 422 (:status (app (req admin :post (str path "/roles")
                                        {"role" "invoice/viewer" "scope-source-department-id" "user/boss"}))))))))))

(deftest ^:integration a-change-shows-its-effect-on-rights-before-it-is-made
  (with-app
    (fn [{:keys [app users gsvc admin audit]}]
      (let [user! #(ports/create-user users {:email % :name "U" :role :user :active true :password-hash "x"})
            ada   (user! "ada@example.com")
            bob   (user! "bob@example.com")
            path  (get-in (app (req admin :post "/web/admin/groups" {"name" "Desks"})) [:headers "Location"])
            gid   (parse-uuid (last (str/split path #"/")))
            a     (ports/add-group-role gsvc gid {:role :invoice/viewer :scope {:department-id :user/department}})]
        (ports/add-group-member gsvc gid (:id bob))
        (testing "adding a member shows their gain, resolved as enforcement resolves it, and changes nothing"
          (let [r (app (req admin :post (str path "/members") {"user-id" (str (:id ada))}))]
            (is (= 200 (:status r)))
            (is (str/includes? (:body r) "preview-added"))
            (is (str/includes? (:body r) "<strong class=\"scope-value\">7, 70</strong>"))
            (is (str/includes? (:body r) (str "name=\"user-id\" type=\"hidden\" value=\"" (:id ada) "\"")))
            (is (str/includes? (:body r) "name=\"confirm\" type=\"hidden\" value=\"true\""))
            (is (empty? (ports/user-grants gsvc ada)))))
        (testing "confirmed, it is made, and its audit entry keeps the diff"
          (is (= 303 (:status (app (req admin :post (str path "/members") {"user-id" (str (:id ada)) "confirm" "true"})))))
          (is (= [{:permission "invoice/read" :scope "{:department-id #{7 70}}"}]
                 (->> (ports/find-audit-logs-by-user audit (:id ada) {:limit 10})
                      (some #(when (= "group-join" (name (:action %))) %))
                      :changes :effective :added
                      (map #(update-keys % keyword))))))
        (testing "removing the role names every member it reaches"
          (let [body (:body (app (req admin :post (str path "/roles/" (:id a) "/remove"))))]
            (is (str/includes? body "preview-affected-count"))
            (is (str/includes? body "ada@example.com"))
            (is (str/includes? body "bob@example.com"))
            (is (= 1 (count (:roles (ports/get-group gsvc gid)))))))
        (testing "a role's permissions changed are previewed on its page"
          (ports/create-role gsvc {:name :invoice/clerk :permissions #{:invoice/read}})
          (ports/add-group-role gsvc gid {:role :invoice/clerk :scope {}})
          (let [body (:body (app (req admin :post "/web/admin/roles/save"
                                      {"name" "invoice/clerk" "permissions" ["invoice/read" "invoice/approve"]})))]
            (is (str/includes? body "preview-permission"))
            (is (str/includes? body "invoice/approve"))
            (is (str/includes? body "name=\"permissions\" type=\"hidden\" value=\"invoice/approve\""))
            (is (= #{:invoice/read} (:permissions (some #(when (= :invoice/clerk (:name %)) %) (ports/list-roles gsvc)))))))))))

(defn- index-of [s x] (or (str/index-of s x) -1))

(deftest ^:integration the-grant-wizard-gives-a-permission-through-a-group
  (with-app
    (fn [{:keys [app users usvc gsvc admin]}]
      (let [user!   #(ports/create-user users {:email % :name % :role :user :active true :password-hash "x"})
            ada     (user! "ada@example.com")
            bob     (user! "bob@example.com")
            cy      (user! "cy@example.com")
            finance (ports/create-group gsvc {:name "Finance"})
            desk    (ports/create-group gsvc {:name "Desk"})
            wizard  (rights-handlers/grant-wizard usvc gsvc)
            page    #(:body (explain wizard admin %1 %2))]
        (ports/add-group-role gsvc (:id finance) {:role :invoice/editor :scope {}})
        (ports/add-group-member gsvc (:id finance) (:id bob))
        (doseq [u [ada cy]] (ports/add-group-member gsvc (:id desk) (:id u)))
        (testing "options ranked by what else they give, each with its preview; a new group last"
          (let [body (page ada {"permission" "invoice/read"})]
            (is (< -1 (index-of body "grant-join") (index-of body "grant-narrow") (index-of body "grant-new-group")))
            (is (not (str/includes? body "grant-new-role")) "invoice/viewer holds only invoice/read")
            (is (str/includes? body "grant-extra"))
            (is (str/includes? body "preview-added"))
            (is (str/includes? body "preview-affected-count") "the narrower assignment reaches Cy too")
            (is (str/includes? body (str "action=\"/web/admin/groups/" (:id desk) "/roles\"")))))
        (testing "an option applies through the group's own page, confirmed"
          (is (= 303 (:status (app (req admin :post (str "/web/admin/groups/" (:id desk) "/roles")
                                        {"role" "invoice/viewer" "confirm" "true"})))))
          (is (str/includes? (page ada {"permission" "invoice/read"}) "grant-allowed")))
        (testing "no role holds only the permission: a managed role is proposed, then offered"
          (let [body (page ada {"permission" "invoice/approve"})]
            (is (str/includes? body "grant-new-role"))
            (is (not (str/includes? body "grant-new-group")) "no role to give it with"))
          (let [r (app (req admin :post (str "/web/users/" (:id ada) "/grant/role")
                            {"permission" "invoice/approve" "name" "invoice/approver"}))]
            (is (= 303 (:status r)))
            (is (= (str "/web/users/" (:id ada) "/grant?permission=invoice%2Fapprove") (get-in r [:headers "Location"]))))
          (let [body (page ada {"permission" "invoice/approve"})]
            (is (str/includes? body "grant-narrow"))
            (is (not (str/includes? body "grant-new-role")))))
        (testing "a new group of one needs a name and a purpose"
          (let [form {"permission" "invoice/write" "role" "invoice/editor" "name" "Cy writes" "confirm" "true"}
                uri  (str "/web/users/" (:id cy) "/grant/group")
                r    (app (req admin :post uri form))]
            (is (= 422 (:status r)))
            (is (str/includes? (:body r) "error-purpose"))
            (is (not-any? #(= "Cy writes" (:name %)) (ports/list-groups gsvc)))
            (let [r (app (req admin :post uri (assoc form "description" "Signs off the audit")))
                  g (some #(when (= "Cy writes" (:name %)) %) (ports/list-groups gsvc))]
              (is (= 303 (:status r)))
              (is (= ["cy@example.com"] (map :email (:members (ports/get-group gsvc (:id g))))))
              (is (= [[:invoice/editor {}]] (map (juxt :role :scope) (:roles (ports/get-group gsvc (:id g))))))
              (is (:allowed? (ports/explain-access gsvc cy :invoice/write :everywhere))))))
        (testing "a refusal on the explain page leads to the wizard"
          (is (str/includes? (:body (explain (rights-handlers/explain-access usvc gsvc) admin bob {"permission" "invoice/approve"}))
                             (str "/web/users/" (:id bob) "/grant?permission=invoice%2Fapprove"))))
        (testing "several users at once: who is refused, and the smallest fix for each"
          (let [body (:body ((rights-handlers/grant-bulk usvc gsvc)
                             {:request-method :get :uri "/" :user admin :headers {}
                              :query-params {"permission" "invoice/write"
                                             "users"      (str "ada@example.com\n" (:id bob) "\nnobody@example.com")}}))]
            (is (str/includes? body "grant-bulk-row"))
            (is (str/includes? body "ada@example.com"))
            (is (not (str/includes? body ">bob@example.com<")) "Bob may already")
            (is (str/includes? body "nobody@example.com"))))))))

(deftest ^:integration a-refused-option-does-not-break-the-wizard
  ;; BOU-863: a domain the scope schema refuses refuses the new group, not the join
  (with-app
    (fn [{:keys [users usvc gsvc admin]}]
      (let [ada     (ports/create-user users {:email "ada@example.com" :name "Ada" :role :user :active true
                                              :password-hash "x"})
            finance (ports/create-group gsvc {:name "Finance"})
            page    #(explain (rights-handlers/grant-wizard usvc gsvc) admin ada
                              {"permission" "invoice/write" "scope.domain-id" "x"})]
        (is (= 200 (:status (page))) "no option but the refused one")
        (ports/add-group-role gsvc (:id finance) {:role :invoice/editor :scope {}})
        (let [r (page)]
          (is (= 200 (:status r)))
          (is (str/includes? (:body r) "grant-join"))
          (is (str/includes? (:body r) "grant-refused"))
          (is (str/includes? (:body r) "error-scope")))))))

(deftest ^:integration the-remove-wizard-takes-a-permission-away
  (with-app
    (fn [{:keys [app users usvc gsvc admin]}]
      (let [user!   #(ports/create-user users {:email % :name % :role :user :active true :password-hash "x"})
            ada     (user! "ada@example.com")
            bob     (user! "bob@example.com")
            finance (ports/create-group gsvc {:name "Finance"})
            desk    (ports/create-group gsvc {:name "Desk"})
            page    (fn [svc u p] (:body (explain (rights-handlers/revoke-wizard usvc svc) admin u {"permission" p})))
            member  #(str "/web/admin/groups/" (:id %1) "/members/" (:id %2))
            holds?  #(:allowed? (ports/explain-access gsvc %1 %2 nil))
            a       (ports/add-group-role gsvc (:id finance) {:role :invoice/editor :scope {}})]
        (ports/add-group-role gsvc (:id desk) {:role :invoice/viewer :scope {}})
        (doseq [u [ada bob]] (ports/add-group-member gsvc (:id finance) (:id u)))
        (ports/add-group-member gsvc (:id desk) (:id ada))
        (testing "a held permission links to the wizard from the rights page"
          (is (str/includes? (:body (explain (rights-handlers/user-rights usvc gsvc :off) admin ada {}))
                             (str "/web/users/" (:id ada) "/revoke?permission=invoice%2Fwrite"))))
        (testing "leaving the group before ending its assignment, which reaches Bob too; each previewed"
          (let [body (page gsvc ada "invoice/write")]
            (is (< -1 (index-of body "revoke-leave") (index-of body "revoke-end-assignment")))
            (is (str/includes? body "revoke-nothing-else") "Desk still gives invoice/read")
            (is (str/includes? body "preview-removed"))
            (is (str/includes? body "bob@example.com"))
            (is (str/includes? body (str "action=\"" (member finance ada) "/remove\"")))
            (is (str/includes? body (str "action=\"/web/admin/groups/" (:id finance) "/roles/" (:id a) "/remove\"")))
            (is (str/includes? body (str "action=\"/web/users/" (:id ada) "/revoke/expire\"")))
            (is (not (str/includes? body "revoke-still-held")))))
        (testing "held through two groups: no option alone takes it away, and each says so"
          (is (str/includes? (page gsvc ada "invoice/read") "revoke-still-held")))
        (testing "not held, the wizard says so"
          (is (str/includes? (page gsvc ada "invoice/approve") "revoke-not-held")))
        (testing "a group service that cannot end a membership on a day offers no day"
          (is (not (str/includes? (page (assoc gsvc :expiry? false) ada "invoice/write") "/revoke/expire"))))
        (let [day     #(str (.plusDays (java.time.LocalDate/now java.time.ZoneOffset/UTC) %))
              ends-on #(some-> (some (fn [g] (when (= (:id desk) (:id g)) g)) (ports/user-groups gsvc ada))
                               :expires-at rights-ui/expiry-date)
              expire  #(app (req admin :post (str "/web/users/" (:id ada) "/revoke/expire")
                                 (merge {"group-id" (str (:id desk)) "permission" "invoice/read"} %)))]
          (testing "a membership ended on a day changes nothing now, and the timeline says when"
            (let [r (expire {"expires-at" (day 30)})]
              (is (= 303 (:status r)))
              (is (= (str "/web/users/" (:id ada) "/rights") (get-in r [:headers "Location"]))))
            (is (= (day 30) (ends-on)))
            (is (holds? ada :invoice/read))
            (is (str/includes? (:body (explain (rights-handlers/user-rights usvc gsvc :off) admin ada {}))
                               "timeline-ends-on")))
          (testing "refused on the wizard, the membership as it was: a later day, a past one, none"
            (doseq [[form why] [[{"expires-at" (day 40)} "error-ends-sooner"]
                                [{"expires-at" "2000-01-01"} "error-expires-at"]
                                [{} "error-expires-at"]]]
              (let [r (expire form)]
                (is (= 422 (:status r)) why)
                (is (str/includes? (:body r) why))
                (is (str/includes? (:body r) "revoke-option") "back on the wizard")))
            (is (= (day 30) (ends-on))))
          (testing "no membership, or one that has expired but not been swept: refused, nothing given"
            (let [cy (user! "cy@example.com")
                  r  (app (req admin :post (str "/web/users/" (:id cy) "/revoke/expire")
                               {"group-id" (str (:id desk)) "expires-at" (day 30)}))]
              (is (= 422 (:status r)))
              (is (str/includes? (:body r) "error-not-member"))
              (ports/insert-member-until (:group-repository gsvc) (:id desk) (:id cy) (.minusSeconds (java.time.Instant/now) 60))
              (is (= 422 (:status (app (req admin :post (str "/web/users/" (:id cy) "/revoke/expire")
                                            {"group-id" (str (:id desk)) "expires-at" (day 30)})))))
              (is (not (holds? cy :invoice/read))))))
        (testing "an option applies through the group's own page"
          (is (= 303 (:status (app (req admin :post (str (member finance ada) "/remove") {"confirm" "true"})))))
          (is (not (holds? ada :invoice/write)))
          (is (holds? bob :invoice/write))
          (is (= 303 (:status (app (req admin :post (str "/web/admin/groups/" (:id finance) "/roles/" (:id a) "/remove")
                                        {"confirm" "true"})))))
          (is (not (holds? bob :invoice/write)) "ending the assignment takes it from every member"))
        (testing "the same permission in two scopes, through two groups: neither alone takes it away"
          (let [eve (user! "eve@example.com")
                g1  (ports/create-group gsvc {:name "North"})
                g2  (ports/create-group gsvc {:name "South"})]
            (ports/add-group-role gsvc (:id g1) {:role :invoice/editor :scope {:domain-id 1}})
            (ports/add-group-role gsvc (:id g2) {:role :invoice/editor :scope {:domain-id 2}})
            (doseq [g [g1 g2]] (ports/add-group-member gsvc (:id g) (:id eve)))
            (is (str/includes? (page gsvc eve "invoice/write") "revoke-still-held"))))
        (testing "what cannot be taken away here says where it can, and offers nothing for it"
          (let [body (page gsvc admin "invoice/read")]
            (is (str/includes? body "revoke-platform-admin"))
            (is (str/includes? body (str "href=\"/web/admin/users/" (:id admin) "\"")))
            (is (not (str/includes? body "revoke-option"))))
          (let [cy   (user! "cy2@example.com")
                ops  (ports/create-group gsvc {:name "Ops"})
                svc  (assoc gsvc :membership (fn [_] #{"Ops"}))
                body (fn [p] (page svc cy p))]
            (ports/add-group-role gsvc (:id ops) {:role :invoice/viewer :scope {}})
            (is (str/includes? (body "invoice/read") "revoke-via-provider"))
            (is (str/includes? (body "invoice/read") (str "href=\"/web/admin/groups/" (:id ops) "\"")))
            (is (not (str/includes? (body "invoice/read") "revoke-leave")))
            (testing "added by hand too, the provider still keeps them in"
              (ports/add-group-member gsvc (:id ops) (:id cy))
              (let [b (body "invoice/read")]
                (is (str/includes? b "revoke-via-provider"))
                (is (not (str/includes? b "revoke-leave")))
                (is (str/includes? b "revoke-end-assignment") "the assignment still ends for everyone")))
            (testing "Everyone gives it: said, with its page, and a member group's option says it is not enough"
              (ports/ensure-everyone (:group-repository gsvc))
              (ports/add-group-role gsvc group-core/everyone-id {:role :invoice/viewer :scope {}})
              (let [b (page gsvc ada "invoice/read")]
                (is (str/includes? b "revoke-via-everyone"))
                (is (str/includes? b (str "href=\"/web/admin/groups/" group-core/everyone-id "\"")))
                (is (str/includes? b "revoke-leave"))
                (is (str/includes? b "revoke-still-held"))))))))))

(deftest ^:unit the-permissions-list-searches-what-it-shows
  (let [items [{:label "Read orders" :shown-label [:t :platform.authz/read {:noun "orders"}]}
               {:label "Refund" :shown-label "Refund"}]
        t     (fn [k params] (str (:noun params) " lezen " k))]
    (is (= ["orders lezen :platform.authz/read" "Refund"]
           (map :label (#'rights-handlers/in-language items {:i18n/t t}))))
    (is (= items (#'rights-handlers/in-language items {})) "no translator, nothing to change")
    (testing "translated as the page renders, from the catalogue and locale chain"
      (is (= "orders lezen"
             (:label (first (#'rights-handlers/in-language
                             items {:i18n/catalogue      {:nl {:platform.authz/read "{noun} lezen"}}
                                    :i18n/default-locale :nl
                                    :i18n/t              t}))))))))
