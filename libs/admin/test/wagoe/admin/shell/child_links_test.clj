(ns wagoe.admin.shell.child-links-test
  "Linking an existing child to a parent and unlinking it (BOU-1189): only
   where the child's foreign key may be empty, keeping the has-many's :min."
  (:require [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.string :as str]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.http.handlers.children :as children]
            [wagoe.admin.shell.http.handlers.detail :as detail]
            [wagoe.admin.shell.schema-repository :as schema-repo]
            [wagoe.admin.shell.service :as service]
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
   :entities         {:cl-projects {:label    "Projects"
                                    :has-many [tasks-rel
                                               {:entity :cl-steps :table :cl_steps :foreign-key :cl-project-id
                                                :label "Steps" :fields [:title] :editable true}]}
                      :cl-tasks    {:label "Tasks"}
                      :cl-steps    {:label "Steps"}}
   :pagination       {:default-page-size 20 :max-page-size 200}})

(def ^:private ^:dynamic *db* nil)

(defn- ddl! [ctx sql] (db/execute-update! ctx {:raw sql}))

(use-fixtures :once
  (fn [f]
    (let [ctx (db-factory/db-context {:adapter       :h2
                                      :database-path "mem:admin_child_links;DB_CLOSE_DELAY=-1"
                                      :pool          {:minimum-idle 1 :maximum-pool-size 3}})]
      (ddl! ctx "CREATE TABLE cl_projects (id UUID PRIMARY KEY, name VARCHAR(20) NOT NULL)")
      ;; A task may be without a project; a step may not
      (ddl! ctx "CREATE TABLE cl_tasks (id UUID PRIMARY KEY, cl_project_id UUID REFERENCES cl_projects(id),
                                        title VARCHAR(50) NOT NULL, updated_at TIMESTAMP)")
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

(defn- project! []
  (let [id (random-uuid)]
    (ddl! *db* (str "INSERT INTO cl_projects (id, name) VALUES ('" id "', 'P')"))
    id))

(defn- task! [project-id title]
  (let [id (random-uuid)]
    (ddl! *db* (str "INSERT INTO cl_tasks (id, cl_project_id, title) VALUES ('" id "', "
                    (if project-id (str "'" project-id "'") "NULL") ", '" title "')"))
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
  [make method p child & {:keys [id form query]}]
  (let [s (svc)]
    ((make s (sp) config)
     {:request-method method :uri "/web/admin/cl-projects" :headers {"hx-request" "true"}
      :user admin :session {:user admin}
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
                                                              :where [:= :id (str other)]}))))))
    (testing "a row removed; the last one stays, by :min"
      (is (= 200 (:status (call children/delete-child-handler :post p :cl-tasks :id first))))
      (is (= ["second"] (titles p)))
      (let [last-id (:id (db/execute-one! *db* {:select [:id] :from [:cl_tasks] :where [:= :cl_project_id (str p)]}))
            resp    (call children/delete-child-handler :post p :cl-tasks :id last-id)]
        (is (= 409 (:status resp)))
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
    (testing "a has-many whose foreign key may not be empty links nothing"
      (is (= 409 (:status (call children/link-child-handler :post p :cl-steps :form {"child-id" (str (random-uuid))})))))))
