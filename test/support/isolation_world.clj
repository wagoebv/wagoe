(ns support.isolation-world
  "What `wagoe.test.isolation/prove` needs to know about the framework itself:
   one tenant's data in every module, the requests nobody can guess, the work
   that has no route, and who listens."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [support.route-table :as rt]
            [wagoe.cache.ports :as cache]
            [wagoe.events.ports :as events]
            [wagoe.events.shell.publisher :as publisher]
            [wagoe.jobs.ports :as jobs]
            [wagoe.platform.database :as db]
            [wagoe.push.ports :as push]
            [wagoe.push.shell.adapters.mock :as mock]
            [wagoe.push.shell.registry :as push-registry]
            [wagoe.realtime.ports :as realtime]
            [wagoe.realtime.shell.handlers.sse :as sse]
            [wagoe.reports.ports :as reports]
            [wagoe.search.ports :as search]
            [wagoe.storage.ports :as storage]
            [wagoe.system-config :as system-config]
            [wagoe.tenant.ports :as tenant]
            [wagoe.test :as wt]
            [wagoe.test.isolation :as isolation]
            [wagoe.user.ports :as user]
            [wagoe.user.shell.group-service :as group-service]
            [wagoe.webhooks.ports :as webhooks]
            [wagoe.workflow.ports :as workflow]
            [ring.core.protocols :as ring])
  (:import [com.sun.net.httpserver HttpHandler HttpServer]
           [java.io ByteArrayOutputStream]
           [java.net InetSocketAddress]))

;; =============================================================================
;; An app with tenant data of its own: projects with tasks
;; =============================================================================

(def ^:private scoped {:scope {:tenant-id :tenant-id}})

(def ^:private entities
  {:prove-projects (merge scoped {:label "Projects" :title-field :name
                                  :list-fields [:name :code] :search-fields [:name :code]
                                  :has-many [{:entity :prove-tasks :table :prove_tasks :foreign-key :prove-project-id
                                              :label "Tasks" :fields [:title :tenant-id] :editable true}]})
   :prove-tasks    (merge scoped {:label "Tasks" :title-field :title :list-fields [:title :prove-project-id]})})

(def ^:private index
  {:id :prove-notes :entity-type :note :api? true :filters [:tenant-id]
   :fields [{:name :title :weight :a}] :options {:highlight? true :trigrams? true}})

(def ^:private approval
  {:id :prove-approval :initial-state :open :states #{:open :approved :closed}
   :transitions [{:from :open :to :approved :required-permissions [:admin]} {:from :open :to :closed}]})

(defn- prepare! [datasource]
  (doseq [sql ["CREATE TABLE prove_projects (id UUID PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id UUID NOT NULL,
                                             name VARCHAR(80) NOT NULL, code VARCHAR(40), deleted_at TIMESTAMPTZ)"
               "CREATE TABLE prove_tasks (id UUID PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id UUID NOT NULL,
                                          prove_project_id UUID REFERENCES prove_projects(id), title VARCHAR(80) NOT NULL)"
               "CREATE TABLE prove_work (id UUID PRIMARY KEY DEFAULT gen_random_uuid(), tenant_id UUID, note VARCHAR(200))"]]
    (jdbc/execute! datasource [sql])))

(defn- config [_]
  (-> (#'rt/every-module-config "unused")
      (update-in [:active :wagoe/admin :entity-discovery :allowlist] into (keys entities))
      (update-in [:active :wagoe/admin :entities] merge entities)
      (update-in [:active :wagoe/webhooks] merge {:allowed-hosts #{"127.0.0.1"} :require-https? false})))

(def ^:private hooks
  "Where the tenants' webhooks go: a server that says 200 to all."
  (delay (doto (HttpServer/create (InetSocketAddress. "127.0.0.1" 0) 0)
           (.createContext "/" (reify HttpHandler
                                 (handle [_ exchange]
                                   (.sendResponseHeaders exchange 200 -1)
                                   (.close exchange))))
           (.start))))

(defn- hook-url [word] (str "http://127.0.0.1:" (.getPort (.getAddress ^HttpServer @hooks)) "/" word "-hook"))

(defn- done!
  "Nil; throws when a service answered with an error, or a step that failed looks like one that shows nothing."
  [{:keys [error]}]
  (when error (throw (ex-info (pr-str error) error))))

(defn- noted!
  "What a job or a handler saw as its tenant: the bound id, and the schema its SQL lands in."
  [system note]
  (let [ctx (:wagoe/db-context system)
        at  (:s (db/execute-one! ctx ["SELECT current_schema() AS s"]))]
    (db/execute-one! ctx ["INSERT INTO prove_work (tenant_id, note) VALUES (?, ?)" db/*tenant-id* (str note " in " at)])))

(def ^:private topic :prove/orders)

(defn- handlers! [system]
  (push-registry/register-push! {:id :prove-ping :title "Hello" :body "There" :channels #{:fcm}})
  (workflow/register-workflow! (:registry (:wagoe/workflow system)) approval)
  (jobs/register-handler! (:wagoe/job-registry system) :prove/note
                          (fn [args] (noted! system (str "job " (:n args))) {:success? true :result {}}))
  (events/subscribe! (:wagoe/events system) topic
                     (fn [event] (noted! system (str "event " (get-in event [:payload :n] (:n event)))))))

;; =============================================================================
;; One tenant's data
;; =============================================================================

(defn- seed [system {:keys [word tenant admin member]}]
  (let [ctx (:wagoe/db-context system)
        tid (:id tenant)
        in  (partial isolation/in-tenant system tenant)
        one #(db/execute-one! ctx (into [(str %1 " RETURNING *")] %&))
        project (one "INSERT INTO prove_projects (tenant_id, name, code) VALUES (?, ?, ?)" tid (str word " bridge") (str word "-0001"))
        _       (one "INSERT INTO prove_projects (tenant_id, name, code) VALUES (?, ?, ?)" tid (str word " tunnel") (str word "-0002"))
        task    (one "INSERT INTO prove_tasks (tenant_id, prove_project_id, title) VALUES (?, ?, ?)" tid (:id project) (str word " survey"))
        loose   (one "INSERT INTO prove_tasks (tenant_id, title) VALUES (?, ?)" tid (str word " loose end"))
        gone    (one "INSERT INTO prove_projects (tenant_id, name, code, deleted_at) VALUES (?, ?, ?, now())" tid (str word " ruin") (str word "-0003"))
        groups  (:wagoe/user-group-service system)]
    (group-service/with-tenant tid #(user/create-role groups {:name (keyword (str word "-clerk")) :description (str word " clerks")
                                                              :permissions #{:admin.users/read}}))
    (group-service/with-tenant tid #(user/import-groups! groups [{:name (str word " readers") :members [(:id member)]
                                       :roles [{:role :user/viewer}]}] {}))
    (doseq [[who token] [[admin "device-one"] [member "device-two"]]]
      (in #(push/register-device! (:wagoe.push/device-store system) (:id who)
                                  {:token (str word "-" token) :platform :fcm :app-id "com.prove" :tenant-id tid})))
    ;; A phone both tenants know, from before a token was one tenant's (BOU-990)
    (one "INSERT INTO push_device_tokens (id, user_id, tenant_id, token, platform, app_id) VALUES (gen_random_uuid(), ?, ?, 'gone-phone', 'fcm', ?)"
         (:id member) tid (str "com." word))
    (search/index-document! (:engine (:wagoe/search system)) :prove-notes (random-uuid)
                            {:title (str "minutes of " word " meeting")} {:filter-values {:tenant-id tid}})
    (let [file (storage/upload-file (:service (:wagoe/storage system) (:wagoe/storage system))
                                    {:bytes (.getBytes (str word " contract")) :content-type "text/plain"}
                                    {:filename (str word ".txt") :owner {:user-id (:id member) :tenant-id tid}} {})
          hook (in #(webhooks/create-subscription! (:wagoe/webhooks system)
                                                   {:url (hook-url word) :event-pattern "prove/*" :tenant-id (str tid)}))
          flow (in #(workflow/start-workflow! (:engine (:wagoe/workflow system))
                                              {:workflow-id :prove-approval :entity-type :project :entity-id (:id project)}))
          mail (tenant/invite-external-member (:wagoe/invite-service system) tid (str word "-guest@" word ".example.com") :member {})
          spare (user/register-user (:wagoe/user-service system)
                                    {:email (str word "-spare@" word ".example.com") :name (str word " spare")
                                     :role :user :password "Prove-Isolation-1!" :tenant-id tid})
          open (user/register-user (:wagoe/user-service system)
                                   {:email (str word "-invited@" word ".example.com") :name (str word " invited")
                                    :role :user :password "Prove-Isolation-1!" :tenant-id tid})]
      (tenant/invite-user (:wagoe/membership-service system) tid (:id open) :member)
      (user/share-preference (:wagoe/user-service system) tid "admin.filters.prove-projects" (:id admin)
                             {:name (str word " open") :query (str "q=" word)})
      (storage/create-export-job! (:store (:wagoe.storage/export-jobs system))
                                  {:id (random-uuid) :subject {:type :user :id (:id member)} :requested-by (:id member)
                                   :status :done :file-key (:key (:data file)) :created-at (java.time.Instant/now)
                                   :finished-at (java.time.Instant/now) :expires-at (.plusSeconds (java.time.Instant/now) 86400)})
      {:project project :task task :loose loose :gone gone :spare spare :file file :hook hook :flow flow :mail mail :invited open})))

(defn- hints [_system {:keys [member spare project task loose gone flow]}]
  (let [path  "prove-projects"
        id    (str (:id project))
        form  {"name" "alpha renamed" "code" "alpha-0009"}]
    {[:post "/api/v1/push/devices"]       [{:body {:token "alpha-device-three" :platform "fcm" :app-id "com.prove"} :as :json}
                                           {:body {:token "alpha-device-one" :platform "fcm" :app-id "com.other"} :as :json}]
     [:delete "/api/v1/push/devices"]     [{:query {"token" "alpha-device-one" "app-id" "com.prove"}}]
     [:post "/api/v1/tenants/:tenant-id/memberships"]
     [{:params {"tenant-id" (str (:tenant-id project))} :body {:userId (str (:id spare)) :role "member"} :as :json}]
     [:post "/api/v1/tenants"]            [{:body {:slug "charlie-works" :name "Charlie Works"} :as :json}]
     [:post "/api/v1/users"]              [{:body {:email "alpha-new@alpha.example.com" :name "alpha new" :password "Prove-Isolation-1!" :role "user"} :as :json}
                                           {:body {:email "alpha-member@alpha.example.com" :name "alpha new" :password "Prove-Isolation-1!" :role "user"} :as :json}]
     [:post "/web/users"]                 [{:body {"email" "alpha-new@alpha.example.com" "name" "alpha new" "password" "Prove-Isolation-1!" "role" "user"} :as :form}]
     [:post "/web/users/bulk"]            [{:body {"ids[]" (str (:id member)) "action" "deactivate"} :as :form}]
     [:post "/api/v1/workflow/instances"] [{:body {:workflow-id "prove-approval" :entity-type "project" :entity-id id} :as :json}]
     [:get "/api/v1/workflow/instances"]  [{:query {"entity-type" "project" "entity-id" id}}]
     [:post "/api/v1/workflow/instances/:id/transition"] [{:params {"id" (str (:id flow))} :body {:transition "closed"} :as :json}
                                                                 {:params {"id" (str (:id flow))} :body {:transition "approved"} :as :json}]
     [:post "/api/v1/search/:index-id"]          [{:params {"index-id" "prove-notes"} :body {:query "alpha"} :as :json}
                                                  {:params {"index-id" "prove-notes"} :body {:query "minutes"} :as :json}]
     [:post "/api/v1/search/:index-id/suggest"]  [{:params {"index-id" "prove-notes"} :body {:query "minu"} :as :json}]
     [:post "/web/admin/search/:index-id/search"] [{:params {"index-id" "prove-notes"} :body {"q" "minutes" "query" "minutes"} :as :form}]
     [:get "/web/admin/search/:index-id"]        [{:params {"index-id" "prove-notes"}}]
     [:post "/api/v1/search/documents"]          [{:body {:indexId "prove-notes" :entityId (str (:id task)) :fields {:title "alpha again"}
                                                          :filterValues {:tenant-id (str (:tenant-id project))}} :as :json}]
     [:post "/api/v1/storage/upload"]     [{:as :raw :body {:type "multipart/form-data; boundary=prove"
                                                            :text (str "--prove\r\nContent-Disposition: form-data; name=\"file\"; filename=\"n.txt\"\r\nContent-Type: text/plain\r\n\r\nhi\r\n"
                                                                       "--prove\r\nContent-Disposition: form-data; name=\"path\"\r\n\r\nshared/alpha.txt\r\n--prove--\r\n")}}]
     [:post "/api/v1/audiences"]          [{:body {:id "alpha-people" :label "Alpha" :filters [{:type "demographic" :field "role" :op "=" :value "user"}]} :as :json}]
     [:post "/api/v1/admin/:entity"]      [{:params {"entity" path} :body (assoc form "tenant-id" (str (:tenant-id project))) :as :json}
                                           {:params {"entity" "prove-tasks"} :as :json
                                            :body {"title" "alpha task" "tenant-id" (str (:tenant-id project)) "prove-project-id" id}}]
     [:put "/api/v1/admin/:entity/:id"]   [{:params {"entity" path "id" id} :body form :as :json}
                                           {:params {"entity" "prove-tasks" "id" (str (:id task))} :as :json
                                            :body {"title" "alpha task" "prove-project-id" id}}
                                           {:params {"entity" path "id" id} :as :json
                                            :body (assoc form "tenant-id" (str (:tenant-id project)))}]
     [:patch "/api/v1/admin/:entity/:id"] [{:params {"entity" path "id" id} :body {"name" "alpha renamed"} :as :json}
                                           {:params {"entity" "users" "id" (str (:id member))} :body {"email" "alpha-moved@alpha.example.com"} :as :json}]
     [:post "/api/v1/admin/:entity/bulk-delete"] [{:params {"entity" "prove-tasks"} :body {"ids" [(str (:id task))]} :as :json}]
     [:post "/web/admin/:entity/bulk-delete"]    [{:params {"entity" "prove-tasks"} :body {"ids[]" (str (:id task))} :as :form}
                                                  {:params {"entity" "prove-tasks"} :body {"ids" (str (:id task))} :as :form}]
     [:put "/api/v1/users/:id"]           [{:params {"id" (str (:id member))} :body {:name "alpha changed"} :as :json}
                                           {:params {"id" (str (:id member))} :body {:email "alpha-moved@alpha.example.com"} :as :json}]
     [:post "/web/admin/groups"]          [{:body {"name" "alpha writers" "description" "x"} :as :form}]
     [:post "/api/v1/admin/:entity/:id/restore"] [{:params {"entity" path "id" (str (:id gone))} :as :json}]
     [:post "/web/admin/:entity/:id/restore"]    [{:params {"entity" path "id" (str (:id gone))} :body {} :as :form}]
     [:post "/api/v1/admin/:entity/:id/related/:relationship/link"]
     [{:params {"entity" path "id" id "relationship" "prove-tasks"} :body {:id (str (:id loose))} :as :json}]
     [:post "/api/v1/admin/:entity/:id/related/:relationship/unlink"]
     [{:params {"entity" path "id" id "relationship" "prove-tasks"} :body {:id (str (:id task))} :as :json}]
     [:post "/web/admin/:entity/:id/children/:child/link"]
     [{:params {"entity" path "id" id "child" "prove-tasks"} :body {"child-id" (str (:id loose))} :as :form}]
     [:post "/web/admin/:entity/:id/children/:child/:child-id/unlink"]
     [{:params {"entity" path "id" id "child" "prove-tasks" "child-id" (str (:id task))} :body {} :as :form}]
     [:post "/web/admin/:entity/validate-field"]
     [{:params {"entity" path} :body (assoc form "__field" "name" "__id" id) :as :form}
      {:params {"entity" "prove-tasks"} :body {"__field" "prove-project-id" "prove-project-id" id "title" "x"} :as :form}]
     [:put "/web/admin/:entity/view"]     [{:params {"entity" path} :body {"view" "{\"density\":\"compact\"}"} :as :form}]
     [:post "/web/admin/roles/save"]      [{:body {"name" "alpha-clerk" "description" "x" "permissions" "admin.users/read"} :as :form}]
     [:post "/web/admin/roles/duplicate"] [{:body {"name" "alpha-clerk" "new-name" "alpha-typist"} :as :form}]
     [:post "/web/admin/roles/delete"]    [{:body {"name" "alpha-clerk"} :as :form}]
     [:post "/web/admin/roles"]           [{:body {"name" "alpha-typist" "description" "x" "permissions" "admin.users/read"} :as :form}]
     [:post "/web/users/:id/grant/role"]  [{:params {"id" (str (:id member))} :body {"name" "alpha-typist" "permission" "admin.users/read"} :as :form}]
     [:get "/web/users/:id/grant"]        [{:params {"id" (str (:id member))} :query {"permission" "admin.users/read"}}]
     [:post "/web/profile/password"]      [{:body {"current-password" "Prove-Isolation-1!" "new-password" "Prove-Isolation-2!" "confirm-password" "Prove-Isolation-2!"} :as :form}]
     [:post "/api/v1/audiences/preview"]  [{:body {:audienceId "alpha-people"} :as :json}]
     [:post "/api/v1/admin/:entity/actions/:action"]
     [{:params {"entity" "users" "action" "deactivate"} :body {:ids [(str (:id member))]} :as :json}]}))

(defn- params [_system {:keys [project]}]
  {"entity"       ["prove-projects" "users" "prove-tasks" "tenants"]
   "child"        ["prove-tasks"]
   "relationship" ["prove-tasks"]
   "field"        ["name" "title" "prove-project-id"]
   "index-id"     ["prove-notes"]
   "tenant-id"    [(str (:tenant-id project))]})

;; =============================================================================
;; Work without a request
;; =============================================================================

(defn- actions [_system {:keys [tenant admin member project task]}]
  (let [realtime #(:service (:wagoe/realtime %) (:wagoe/realtime %))]
    [{:name "publish an event" :gave ["5"]
      :run  (fn [{:keys [system]}] (publisher/emit! (:wagoe/events system) topic :prove/ordered :prove {:n 5}) nil)}
     {:name "enqueue a job"
      :run  (fn [{:keys [system]}]
              (jobs/enqueue-job! (:wagoe/job-queue system) :default
                                 {:id (random-uuid) :job-type :prove/note :args {:n 7} :status :pending :queue :default
                                  :priority :normal :retry-count 0 :max-retries 0 :created-at (java.time.Instant/now) :updated-at (java.time.Instant/now)})
              nil)}
     {:name "broadcast a push" :run (fn [{:keys [system]}] (push/broadcast! (:wagoe.push/service system) :prove-ping {} {:platform :fcm}) nil)}
     {:name "push to a user"   :run (fn [{:keys [system]}] (push/send-push! (:wagoe.push/service system) :prove-ping {} {:user-id (:id member)}) nil)}
     {:name "message a role"   :run (fn [{:keys [system]}] (realtime/send-to-role (realtime system) :admin {:type :note :text "alpha role"}) nil)}
     {:name "broadcast a message" :run (fn [{:keys [system]}] (realtime/broadcast (realtime system) {:type :note :text "alpha all"}) nil)}
     {:name "publish to a topic"  :run (fn [{:keys [system]}] (realtime/publish-to-topic (realtime system) "orders" {:type :note :text "alpha topic"}) nil)}
     {:name "start a workflow"
      :run  (fn [{:keys [system]}]
              (workflow/start-workflow! (:engine (:wagoe/workflow system))
                                        {:workflow-id :prove-approval :entity-type :task :entity-id (:id task)}) nil)}
     {:name "list webhook subscriptions" :run (fn [{:keys [system]}] (webhooks/subscriptions (:wagoe/webhooks system) {}))}
     {:name "subscribe a webhook"
      :run  (fn [{:keys [system]}]
              (done! (webhooks/create-subscription! (:wagoe/webhooks system) {:url (hook-url "alpha-new") :event-pattern "prove/*"})))}
     {:name "dispatch a webhook"
      :run  (fn [{:keys [system]}] (when (zero? (webhooks/dispatch! (:wagoe/webhooks system) topic (publisher/build :prove/ordered :prove {:n 5})))
                                      (throw (ex-info "No webhook was due" {}))))}
     {:name "search"          :run (fn [{:keys [system]}]
                                     (try (map :entity-id (:results (search/search (:engine (:wagoe/search system)) :prove-notes "minutes" {})))
                                          (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))}
     {:name "list workflows"  :run (fn [{:keys [system]}] (map :id (workflow/list-instances (:store (:wagoe/workflow system)) {})))}
     {:name "find a workflow" :run (fn [{:keys [system]}] (:id (workflow/find-instance-by-entity (:store (:wagoe/workflow system)) :project (:id project))))}
     {:name "list groups"     :run (fn [{:keys [system]}] (group-service/with-tenant (:id tenant)
                                                               #(map :name (user/list-groups (:wagoe/user-group-service system)))))}
     {:name "rights of a user" :run (fn [{:keys [system]}] (user/user-grants (:wagoe/user-group-service system) admin))}
     {:name "cache a value"
      :run  (fn [{:keys [system]}] (when-let [c (:wagoe/cache system)] (cache/get-value c (str "tenant:" (:id tenant) ":x"))))}
     {:name "list reports"    :run (fn [{:keys [system]}] (reports/list-reports (:wagoe/reports system)))}]))

(defn- stream
  "An SSE stream of `user` in `tenant`, read as it is written."
  [system {:keys [user tenant role]}]
  (fn [tell]
    (let [handler (sse/sse-handler (:service (:wagoe/realtime system) (:wagoe/realtime system))
                                   :authorize-topic (constantly true) :heartbeat-ms 600000)
          answer  (handler {:user user :tenant tenant :query-params {"topic" "orders"}
                            :tenant-membership {:tenant-id (:id tenant) :user-id (:id user) :role role :status :active}})
          ;; A line that opens with a colon is only a heartbeat
          tell    #(when-not (or (= "" %) (= \: (first %))) (tell %))
          out     (proxy [ByteArrayOutputStream] []
                    (write
                      ([b] (tell (String. ^bytes b "UTF-8")))
                      ([b off len] (tell (String. ^bytes b (int off) (int len) "UTF-8")))))]
      (doto (Thread. #(try (ring/write-body-to-stream (:body answer) answer out) (catch Throwable _ nil)))
        (.setDaemon true) (.start))
      ;; Its connection is made on that thread
      (Thread/sleep 50))))

(defn- subscription [system {:keys [tenant]} topic]
  (fn [tell]
    (binding [db/*tenant-id* (:id tenant)]
      (events/subscribe! (:wagoe/events system) topic #(tell (pr-str (dissoc % :id :published-at)))))))

(defn- observe [system who]
  [(stream system who) (subscription system who :admin) (subscription system who topic)])

(defn- settle [system]
  (doseq [t [:admin topic]] (wt/drain-events! system t)))

(defn- fcm-that-knows
  "A provider that says a token beginning with `gone` is no longer registered."
  []
  (let [mock (mock/->MockFCMProvider)
        said (fn [token r] (cond-> r (str/starts-with? (str token) "gone")
                                   (assoc :success? false :token-invalid? true :error {:type :provider-error :message "UNREGISTERED"})))]
    (reify
      push/IFCMProvider
      (fcm-send! [_ payload] (let [r (push/fcm-send! mock payload)] (said (:device-token r) r)))
      (fcm-send-multicast! [_ payload tokens] (mapv #(said (:device-token %) %) (push/fcm-send-multicast! mock payload tokens)))
      (fcm-validate-token [_ token] (push/fcm-validate-token mock token)))))

(defn options
  "For `prove`, on the PostgreSQL at `database`. `authorization` is the mode of
   that name: :off, as an app from before it has, or :enforce, as a new one."
  [database & [authorization]]
  {:ig-config #(-> (system-config/ig-config %)
                   (assoc-in [:wagoe/search :indexes] {(:id index) index})
                   (assoc-in [:wagoe.push/service :fcm-provider] (fcm-that-knows)))
   :config #(assoc-in (config %) [:active :wagoe/authorization] {:mode (or authorization :off)}) :database database :prepare prepare! :ready handlers!
   :seed seed :hints hints :params params :actions actions :observe observe :settle settle})
