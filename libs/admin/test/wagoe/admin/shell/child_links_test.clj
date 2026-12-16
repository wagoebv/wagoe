(ns wagoe.admin.shell.child-links-test
  "Linking an existing child to a parent and unlinking it (BOU-1189): only
   where the child's foreign key may be empty, keeping the has-many's :min."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [wagoe.admin.core.permissions :as permissions]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http.handlers.children :as children]
            [wagoe.admin.shell.http.handlers.detail :as detail]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.scoped-service :as scoped-service]
            [wagoe.admin.shell.service :as service]
            [wagoe.events.ports :as events]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]))

^{:kaocha.testable/meta {:integration true :admin true}}

(def ^:private tasks-rel
  {:entity :cl-tasks :table :cl_tasks :foreign-key :cl-project-id
   :label "Tasks" :fields [:title] :editable true :min 1})

(def ^:private config
  {:enabled?         true
   :base-path        "/web/admin"
   :require-role     :admin
   :entity-discovery {:mode :allowlist :allowlist #{:cl-projects :cl-tasks :cl-steps}}
   :entities         {:cl-projects {:label    "Projects" :scope {:area :area}
                                    :has-many [tasks-rel
                                               {:entity :cl-steps :table :cl_steps :foreign-key :cl-project-id
                                                :label "Steps" :fields [:title] :editable true}]}
                      :cl-tasks    {:label "Tasks" :scope {:area :area}}
                      :cl-steps    {:label "Steps"}}
   :pagination       {:default-page-size 20 :max-page-size 200}})

(def ^:private ^:dynamic *db* nil)

(defn- ddl! [ctx sql] (db/execute-update! ctx {:raw sql}))

(use-fixtures :once
  (fn [f]
    (let [ctx (db-factory/db-context {:adapter       :h2
                                      :database-path "mem:admin_child_links;DB_CLOSE_DELAY=-1"
                                      :pool          {:minimum-idle 1 :maximum-pool-size 3}})]
      (ddl! ctx "CREATE TABLE cl_projects (id UUID PRIMARY KEY, name VARCHAR(20) NOT NULL, area INT DEFAULT 1)")
      ;; A task may be without a project; a step may not
      (ddl! ctx "CREATE TABLE cl_tasks (id UUID PRIMARY KEY, cl_project_id UUID REFERENCES cl_projects(id),
                                        title VARCHAR(50) NOT NULL, updated_at TIMESTAMP,
                                        area INT DEFAULT 1)")
      (ddl! ctx "CREATE TABLE cl_steps (id UUID PRIMARY KEY, cl_project_id UUID NOT NULL REFERENCES cl_projects(id),
                                        title VARCHAR(50) NOT NULL)")
      (try (binding [*db* ctx] (f))
           (finally
             (doseq [t ["cl_steps" "cl_tasks" "cl_projects"]]
               (ddl! ctx (str "DROP TABLE " t)))
             (db-factory/close-db-context! ctx))))))

(use-fixtures :each
  (fn [f]
    (doseq [t ["cl_steps" "cl_tasks" "cl_projects"]]
      (ddl! *db* (str "DELETE FROM " t)))
    (f)))

(defn- sp [] (schema-repo/create-schema-repository *db* config))

(defn- svc []
  (service/create-admin-service *db* (sp) nil nil config))

(defn- project! [& [area]]
  (let [id (random-uuid)]
    (ddl! *db* (str "INSERT INTO cl_projects (id, name, area) VALUES ('" id "', 'P', " (or area 1) ")"))
    id))

(defn- task! [project-id title & [area]]
  (let [id (random-uuid)]
    (ddl! *db* (str "INSERT INTO cl_tasks (id, cl_project_id, title, area) VALUES ('" id "', "
                    (if project-id (str "'" project-id "'") "NULL") ", '" title "', " (or area 1) ")"))
    id))

(defn- parent-of [task-id]
  (some-> (db/execute-one! *db* {:select [:cl_project_id] :from [:cl_tasks] :where [:= :id (str task-id)]})
          :cl-project-id str))

(defn- refusal [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest ^:integration a-child-with-no-parent-is-linked-and-unlinked
  (let [s       (svc)
        p       (project!)
        other   (project!)
        free    (task! nil "free")
        kept    (task! p "kept")
        foreign (task! other "foreign")]
    (testing "an unattached child is linked, its foreign key set"
      (is (= (str free) (str (:id (ports/link-child s :cl-projects p :cl-tasks free)))))
      (is (= (str p) (parent-of free))))
    (testing "one of another parent is not taken: not found"
      (is (= :not-found (refusal #(ports/link-child s :cl-projects p :cl-tasks foreign))))
      (is (= (str other) (parent-of foreign))))
    (testing "linking to a missing parent is not found"
      (is (= :not-found (refusal #(ports/link-child s :cl-projects (random-uuid) :cl-tasks (task! nil "x"))))))
    (testing "unlinked, its foreign key is empty"
      (ports/unlink-child s :cl-projects p :cl-tasks free)
      (is (nil? (parent-of free))))
    (testing "the last child stays, by :min"
      (is (= :conflict (refusal #(ports/unlink-child s :cl-projects p :cl-tasks kept))))
      (is (= (str p) (parent-of kept))))
    (testing "a child of another parent is not unlinked here"
      (is (= :not-found (refusal #(ports/unlink-child s :cl-projects p :cl-tasks foreign)))))))

(deftest ^:integration ^:security a-scoped-user-links-only-inside-their-scopes
  (let [user   (permissions/with-access {:id (random-uuid)}
                 {:mode :enforce :platform-admin? false
                  :rights [{:permission :admin.cl-projects/read :scope {:area #{1}}}
                           {:permission :admin.cl-tasks/read :scope {:area #{1}}}
                           {:permission :admin.cl-tasks/write :scope {:area #{1}}}]})
        s      (scoped-service/for-user (svc) (sp) user)
        p      (project!)
        far    (project! 2)
        free   (task! nil "free")
        out    (task! nil "out" 2)
        theirs (task! p "theirs" 2)]
    (testing "a parent outside the read scopes: not found, nothing linked"
      (is (= :not-found (refusal #(ports/link-child s :cl-projects far :cl-tasks free))))
      (is (nil? (parent-of free))))
    (testing "a child outside the write scopes: not found, nothing linked"
      (is (= :not-found (refusal #(ports/link-child s :cl-projects p :cl-tasks out))))
      (is (nil? (parent-of out))))
    (testing "nor unlinked"
      (is (= :not-found (refusal #(ports/unlink-child s :cl-projects p :cl-tasks theirs))))
      (is (= (str p) (parent-of theirs))))
    (testing "inside them, linked"
      (ports/link-child s :cl-projects p :cl-tasks free)
      (is (= (str p) (parent-of free))))))

(deftest ^:integration ^:security a-foreign-key-no-update-writes-is-not-linked
  ;; Read-only, as a hidden one: an update leaves it out, so a link may not set it
  (let [cfg (assoc-in config [:entities :cl-tasks :readonly-fields] [:cl-project-id])
        s   (service/create-admin-service *db* (schema-repo/create-schema-repository *db* cfg) nil nil cfg)
        p   (project!)
        t   (task! nil "free")
        k   (task! p "kept")]
    (task! p "other")
    (is (= :validation-error (refusal #(ports/link-child s :cl-projects p :cl-tasks t))))
    (is (nil? (parent-of t)))
    (is (= :validation-error (refusal #(ports/unlink-child s :cl-projects p :cl-tasks k))))
    (is (= (str p) (parent-of k)))))

(deftest ^:integration ^:security an-unlink-does-not-take-a-child-out-of-the-write-scopes
  ;; Scoped by its project: unlinked, a task would leave the scope it was written in
  (let [p    (project!)
        cfg  (assoc-in config [:entities :cl-tasks :scope] {:project :cl-project-id})
        sp   (schema-repo/create-schema-repository *db* cfg)
        user (permissions/with-access {:id (random-uuid)}
               {:mode :enforce :platform-admin? false
                :rights [{:permission :admin.cl-projects/read}
                         {:permission :admin.cl-tasks/read :scope {:project #{(str p)}}}
                         {:permission :admin.cl-tasks/write :scope {:project #{(str p)}}}]})
        s    (scoped-service/for-user (service/create-admin-service *db* sp nil nil cfg) sp user)
        t    (task! p "one")]
    (task! p "two")
    (is (= :validation-error (refusal #(ports/unlink-child s :cl-projects p :cl-tasks t))))
    (is (= (str p) (parent-of t)))))

(deftest ^:integration ^:security a-platform-foreign-key-is-linked-by-a-platform-admin-only
  (let [cfg  (assoc-in config [:entities :cl-tasks :platform-fields] #{:cl-project-id})
        sp   (schema-repo/create-schema-repository *db* cfg)
        user (permissions/with-access {:id (random-uuid)}
               {:mode :enforce :platform-admin? false
                :rights [{:permission :admin.cl-projects/read} {:permission :admin.cl-tasks/read}
                         {:permission :admin.cl-tasks/write}]})
        s    (scoped-service/for-user (service/create-admin-service *db* sp nil nil cfg) sp user)
        p    (project!)
        free (task! nil "free")]
    (is (= :forbidden (refusal #(ports/link-child s :cl-projects p :cl-tasks free))))
    (is (nil? (parent-of free)))))

(deftest ^:integration a-link-publishes-the-child-s-update
  (let [seen  (atom [])
        bus   (reify events/IEventPublisher
                (publish! [_ _ e] (swap! seen conj e) {:ok true}))
        s     (service/create-admin-service *db* (sp) nil nil config bus)
        p     (project!)
        free  (task! nil "free")]
    (task! p "kept")
    (ports/link-child s :cl-projects p :cl-tasks free)
    (let [[{:keys [type payload]} & more] @seen]
      (is (empty? more))
      (is (= :admin/entity-updated type))
      (is (= [:cl-tasks (str free)] [(:entity payload) (str (:id payload))]))
      (is (nil? (get-in payload [:prior :cl-project-id])))
      (is (= (str p) (str (get-in payload [:attrs :cl-project-id])))))
    (testing "unlinked, the prior holds the parent"
      (reset! seen [])
      (ports/unlink-child s :cl-projects p :cl-tasks free)
      (is (= (str p) (str (get-in (first @seen) [:payload :prior :cl-project-id])))))
    (testing "a refused link publishes nothing"
      (reset! seen [])
      (refusal #(ports/link-child s :cl-projects p :cl-tasks (task! (project!) "elsewhere")))
      (is (empty? @seen)))))

(deftest ^:integration a-required-foreign-key-is-neither-linked-nor-unlinked
  (let [s (svc)
        p (project!)]
    (is (= :validation-error (refusal #(ports/link-child s :cl-projects p :cl-steps (random-uuid)))))
    (is (= :validation-error (refusal #(ports/unlink-child s :cl-projects p :cl-steps (random-uuid)))))
    (is (= :validation-error (refusal #(ports/link-child s :cl-projects p :cl-nothing (random-uuid)))))))

;; =============================================================================
;; On the parent's page
;; =============================================================================

(def ^:private admin {:id #uuid "00000000-0000-0000-0000-000000000001" :role :admin :active true})

(defn- call
  "`make`'s handler on a request for project `p`'s `child` (`id` its row)."
  [make method p child & {:keys [id form query user] :or {user admin}}]
  (let [s (svc)]
    ((make s (sp) config)
     {:request-method method :uri "/web/admin/cl-projects" :headers {"hx-request" "true"}
      :user user :session {:user user}
      :path-params (cond-> {:entity "cl-projects" :id (str p) :child (name child)}
                     id (assoc :child-id (str id)))
      :query-params (or query {}) :form-params (or form {})})))

(defn- titles [p]
  (sort (map :title (db/execute-query! *db* {:select [:title] :from [:cl_tasks]
                                             :where [:= :cl_project_id (str p)]}))))

(defn- row [title] {"__child.cl-tasks.0.title" title})

(deftest ^:integration a-parent-page-changes-its-children-in-place
  (let [p     (project!)
        first (task! p "first")
        page  (:body (call (fn [s sp c] (detail/entity-detail-handler s sp c)) :get p :cl-tasks))]
    (testing "the page has each child as a row saved by itself, a blank row, and the link box"
      (is (str/includes? page (str "/web/admin/cl-projects/" p "/children/cl-tasks/" first)))
      (is (str/includes? page (str "/web/admin/cl-projects/" p "/children/cl-tasks/link")))
      (is (str/includes? page (str "/web/admin/cl-projects/" p "/children/cl-steps\""))
          "steps are added and saved here too")
      (is (not (str/includes? page (str "/web/admin/cl-projects/" p "/children/cl-steps/link")))
          "but their foreign key may not be empty: no linking"))
    (testing "a row added from the blank one"
      (let [resp (call children/add-child-handler :post p :cl-tasks :form (row "second"))]
        (is (= 200 (:status resp)))
        (is (str/includes? (:body resp) "second") "the panel again, with it")
        (is (= ["first" "second"] (titles p)))))
    (testing "a refused row comes back with its error and its value; nothing saved"
      (let [resp (call children/add-child-handler :post p :cl-tasks :form (row ""))]
        (is (= 422 (:status resp)))
        (is (str/includes? (:body resp) "has-errors"))
        (is (= ["first" "second"] (titles p)))))
    (testing "a row saved in place"
      (is (= 200 (:status (call children/save-child-handler :post p :cl-tasks :id first :form (row "renamed")))))
      (is (= ["renamed" "second"] (titles p))))
    (testing "a child of another parent is not saved through this one"
      (let [other (task! (project!) "other")]
        (is (= 409 (:status (call children/save-child-handler :post p :cl-tasks :id other :form (row "taken")))))
        (is (= ["other"] (map :title (db/execute-query! *db* {:select [:title] :from [:cl_tasks]
                                                              :where [:= :id (str other)]}))))
        (testing "nor removed"
          (let [resp (call children/delete-child-handler :post p :cl-tasks :id other)]
            (is (= 409 (:status resp)))
            (is (= "none" (get-in resp [:headers "HX-Reswap"])) "the panel stays as it is")
            (is (some? (parent-of other)))))))
    (testing "nor one without a parent: it is not this one's"
      (let [free (task! nil "free")]
        (is (= 409 (:status (call children/save-child-handler :post p :cl-tasks :id free :form (row "taken")))))
        (is (= 409 (:status (call children/delete-child-handler :post p :cl-tasks :id free))))
        (is (nil? (parent-of free)))
        (is (= ["free"] (map :title (db/execute-query! *db* {:select [:title] :from [:cl_tasks]
                                                             :where [:= :id (str free)]}))))))
    (testing "a row removed; the last one stays, by :min"
      (is (= 200 (:status (call children/delete-child-handler :post p :cl-tasks :id first))))
      (is (= ["second"] (titles p)))
      (let [last-id (:id (db/execute-one! *db* {:select [:id] :from [:cl_tasks] :where [:= :cl_project_id (str p)]}))
            resp    (call children/delete-child-handler :post p :cl-tasks :id last-id)]
        (is (= 409 (:status resp)))
        (is (= "none" (get-in resp [:headers "HX-Reswap"])))
        (is (str/includes? (pr-str (:headers resp)) "delete-below-min") "the toast says why")
        (is (= ["second"] (titles p)))))))

(deftest ^:integration a-parent-page-links-and-unlinks-children
  (let [p    (project!)
        kept (task! p "kept")
        free (task! nil "free one")
        _    (task! (project!) "elsewhere")]
    (testing "the link box offers only children without a parent"
      (let [body (:body (call children/link-options-handler :get p :cl-tasks))]
        (is (str/includes? body "free one"))
        (is (not (str/includes? body "elsewhere")))
        (is (not (str/includes? body "kept")))))
    (testing "one linked"
      (is (= 200 (:status (call children/link-child-handler :post p :cl-tasks :form {"child-id" (str free)}))))
      (is (= ["free one" "kept"] (titles p))))
    (testing "one unlinked, kept without a parent"
      (is (= 200 (:status (call children/unlink-child-handler :post p :cl-tasks :id free))))
      (is (= ["kept"] (titles p)))
      (is (nil? (parent-of free))))
    (testing "the last one is not unlinked, by :min"
      (is (= 409 (:status (call children/unlink-child-handler :post p :cl-tasks :id kept))))
      (is (= ["kept"] (titles p))))
    (testing "one of another parent is not linked, nor unlinked"
      (let [theirs (task! (project!) "theirs")]
        (is (= 409 (:status (call children/link-child-handler :post p :cl-tasks :form {"child-id" (str theirs)}))))
        (is (= 409 (:status (call children/unlink-child-handler :post p :cl-tasks :id theirs))))
        (is (not= (str p) (parent-of theirs)))
        (is (some? (parent-of theirs)))))
    (testing "none chosen: nothing linked"
      (is (= 409 (:status (call children/link-child-handler :post p :cl-tasks :form {"child-id" ""}))))
      (is (= ["kept"] (titles p))))
    (testing "a has-many whose foreign key may not be empty links nothing"
      (let [step (random-uuid)]
        (ddl! *db* (str "INSERT INTO cl_steps (id, cl_project_id, title) VALUES ('" step "', '" p "', 's')"))
        (is (= 409 (:status (call children/link-child-handler :post p :cl-steps :form {"child-id" (str step)}))))
        (is (= 409 (:status (call children/unlink-child-handler :post p :cl-steps :id step))))))))

(deftest ^:integration a-snake-case-foreign-key-adds-a-child-too
  (let [cfg  (assoc-in config [:entities :cl-projects :has-many 0 :foreign-key] :cl_project_id)
        sp   (schema-repo/create-schema-repository *db* cfg)
        p    (project!)
        resp ((children/add-child-handler (service/create-admin-service *db* sp nil nil cfg) sp cfg)
              {:request-method :post :uri "/web/admin/cl-projects" :headers {"hx-request" "true"}
               :user admin :session {:user admin}
               :path-params {:entity "cl-projects" :id (str p) :child "cl-tasks"}
               :query-params {} :form-params (row "snake")})]
    (is (= 200 (:status resp)))
    (is (= ["snake"] (titles p)))))

(def ^:private viewer
  (permissions/with-access {:id (random-uuid) :role :admin}
    {:mode :enforce :platform-admin? false
     :rights [{:permission :admin.cl-projects/read} {:permission :admin.cl-tasks/read}]}))

(deftest ^:integration ^:security one-who-may-only-view-changes-no-child
  (let [p    (project!)
        kept (task! p "kept")
        free (task! nil "free")
        page (:body (call (fn [s sp c] (detail/entity-detail-handler s sp c)) :get p :cl-tasks :user viewer))
        no   (fn [f] (try (:status (f)) (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))]
    (testing "the page keeps the read-only table"
      (is (str/includes? page "kept"))
      (is (not (str/includes? page "/children/cl-tasks"))))
    (testing "and every change is refused"
      (doseq [[what f] {"add"    #(call children/add-child-handler :post p :cl-tasks :form (row "new") :user viewer)
                        "save"   #(call children/save-child-handler :post p :cl-tasks :id kept :form (row "x") :user viewer)
                        "remove" #(call children/delete-child-handler :post p :cl-tasks :id kept :user viewer)
                        "link"   #(call children/link-child-handler :post p :cl-tasks :form {"child-id" (str free)} :user viewer)
                        "unlink" #(call children/unlink-child-handler :post p :cl-tasks :id kept :user viewer)}]
        (is (contains? #{403 404 :forbidden :not-found} (no f)) what))
      (is (= ["kept"] (titles p)))
      (is (nil? (parent-of free))))))

(deftest ^:integration ^:security a-read-only-child-is-not-written-from-its-parent
  ;; BOU-1194: the child's own :permissions hold on its parent's page
  (let [ro      (assoc-in config [:entities :cl-tasks :permissions] {:create false :edit false :delete false})
        ro-sp   (schema-repo/create-schema-repository *db* ro)
        ro-svc  (service/create-admin-service *db* ro-sp nil nil ro)
        p       (project!)
        kept    (task! p "kept")
        free    (task! nil "free")
        req     (fn [make method & {:keys [id form]}]
                  ((make ro-svc ro-sp ro)
                   {:request-method method :uri "/web/admin/cl-projects" :headers {"hx-request" "true"}
                    :user admin :session {:user admin}
                    :path-params (cond-> {:entity "cl-projects" :id (str p) :child "cl-tasks"}
                                   id (assoc :child-id (str id)))
                    :query-params {} :form-params (or form {})}))
        page    (:body (req (fn [s sp c] (detail/entity-detail-handler s sp c)) :get))]
    (testing "the parent's page offers no add, save, link or remove of one"
      (is (str/includes? page "kept"))
      (is (not (str/includes? page (str "/children/cl-tasks/" kept))))
      (is (not (str/includes? page "/children/cl-tasks/link")))
      (is (not (str/includes? page "/children/cl-tasks\""))))
    (testing "and refuses each: not a child the page manages"
      (doseq [[label make opts] [["add" children/add-child-handler {:form (row "new")}]
                                 ["save" children/save-child-handler {:id kept :form (row "renamed")}]
                                 ["delete" children/delete-child-handler {:id kept}]
                                 ["link" children/link-child-handler {:form {"child-id" (str free)}}]
                                 ["unlink" children/unlink-child-handler {:id kept}]]]
        (is (= :not-found (refusal #(apply req make :post (mapcat identity opts)))) label)))
    (is (= ["kept"] (titles p)) "nothing changed")
    (is (nil? (parent-of free)))))

(deftest ^:integration ^:security a-managed-child-keeps-its-own-turned-off-writes
  ;; BOU-1194: with edit on it is managed here, so its own check refuses
  (let [p    (project!)
        kept (task! p "kept")
        _    (task! p "second")
        req  (fn [perms make & {:keys [id form]}]
               (let [cfg (assoc-in config [:entities :cl-tasks :permissions] perms)
                     sp  (schema-repo/create-schema-repository *db* cfg)]
                 ((make (service/create-admin-service *db* sp nil nil cfg) sp cfg)
                  {:request-method :post :uri "/web/admin/cl-projects" :headers {"hx-request" "true"}
                   :user admin :session {:user admin}
                   :path-params (cond-> {:entity "cl-projects" :id (str p) :child "cl-tasks"}
                                  id (assoc :child-id (str id)))
                   :query-params {} :form-params (or form {})})))]
    (is (= :forbidden (refusal #(req {:delete false} children/delete-child-handler :id kept))) "delete off")
    (is (= :forbidden (refusal #(req {:create false} children/add-child-handler :form (row "new")))) "create off")
    (is (= ["kept" "second"] (titles p)))))
