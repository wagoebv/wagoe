(ns wagoe.tenant-row-wall-test
  "`:row-security? true`: PostgreSQL refuses a tenant's work every other
   tenant's rows, on every shared table the libraries ship."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [integrant.core :as ig]
            [next.jdbc :as jdbc]
            [support.embedded-pg :as epg]
            [wagoe.audience.shell.persistence :as audience]
            [wagoe.events.ports :as events]
            [wagoe.events.shell.adapters.in-memory :as in-memory]
            [wagoe.events.shell.outbox :as outbox]
            [wagoe.events.shell.publisher :as publisher]
            [wagoe.jobs.shell.adapters.db :as jobs-db]
            [wagoe.jobs.shell.tenant-context :as tenant-jobs]
            [wagoe.platform.database :as db]
            [wagoe.platform.ports.privacy :as ports-privacy]
            [wagoe.platform.shell.adapters.database.factory :as factory]
            [wagoe.platform.shell.database.migrations :as migrations]
            [wagoe.platform.shell.privacy :as privacy]
            [wagoe.push.ports :as push]
            [wagoe.push.shell.persistence :as push-persistence]
            [wagoe.search.ports :as search]
            [wagoe.search.shell.persistence :as search-persistence]
            [wagoe.tenant.ports :as tenant-ports]
            [wagoe.tenant.shell.http :as tenant-http]
            [wagoe.tenant.shell.membership-http :as membership-http]
            [wagoe.tenant.shell.membership-persistence :as memberships]
            [wagoe.tenant.shell.membership-service :as membership-service]
            [wagoe.tenant.shell.module-wiring]
            [wagoe.tenant.shell.persistence :as tenant-persistence]
            [wagoe.tenant.shell.provisioning :as provisioning]
            [wagoe.tenant.shell.row-wall :as sut]
            [wagoe.tenant.shell.service :as tenant-service]
            [wagoe.user.ports :as user]
            [wagoe.user.shell.persistence :as user-persistence])
  (:import (java.time Instant)))

(def ^:private tenant-a #uuid "a0000000-0000-0000-0000-00000000000a")
(def ^:private tenant-b #uuid "b0000000-0000-0000-0000-00000000000b")
(def ^:private admin #uuid "c0000000-0000-0000-0000-00000000000c")

(def ^:private open-tables
  "Shared tables a tenant's work may read and write whole, and why. A table
   with a tenant_id is never one; a new one without is walled in
   `row-wall/rules` or named here."
  {"schema_migrations"    "the migration ledger"
   "geo_cache"            "public addresses, by hash"
   "audience_segments"    "span tenants; platform admins only"
   "audience_memberships" "as the segments"
   "event_outbox"         "written in a tenant, relayed outside one; the tenant is in the envelope"
   "event_outbox_relay"   "a lease"
   "job_queue"            "enqueued in a tenant, claimed outside one; the tenant is in the payload"
   "job_store"            "as the queue"
   "job_outcomes"         "one row per job type"
   "job_idempotency_keys" "keys, no data"
   "job_recurring"        "schedules"
   "job_ticker_lease"     "a lease"})

(def ^:private written-for-anyone
  "Tables a tenant's work may insert another's row into: a new tenant, and an
   audit entry."
  #{"tenants" "user_audit_log"})

(def ^:dynamic *ctx* nil)
(def ^:dynamic *superuser* nil)
(def ^:dynamic *pg* nil)

(defn- sql! [ctx & sql] (db/execute-query! ctx [(apply str sql)]))

(defn- in-tenant [schema f]
  (provisioning/with-tenant-schema *ctx* schema (fn [_] (f))))

;; -- one row per table and tenant, from the catalogue ------------------------

(defn- values-of
  "Values a table needs beyond a filler of each column's type."
  [table tenant user]
  (let [id (str tenant)]
    (merge {"tenant_id" id "user_id" (str user) "group_id" id "owner_id" (str user)}
           (case table
             "tenants"               {"id" id "slug" (str "t-" (subs id 0 8)) "schema_name" (str "tenant_" (subs id 0 1)) "status" "active"}
             "auth_users"            {"id" (str user) "deleted_at" nil}
             "users"                 {"id" (str user) "role" "user"}
             "user_groups"           {"id" id}
             "user_group_roles"      {"scope" "{}"}
             "user_audit_log"        {"action" "login" "result" "success" "target_user_id" (str user)}
             "tenant_audit_log"      {"action" "tenant-purged"}
             "tenant_memberships"    {"role" "member" "status" "active"}
             "tenant_member_invites" {"role" "member" "status" "pending"}
             "search_documents"      {"language" "english" "filters" (str "{\"tenant_id\":\"" id "\"}")}
             "storage_export_jobs"   {"subject_type" "tenant" "subject_id" id}
             {}))))

(defn- columns [table]
  (sql! *ctx* "SELECT attname AS name, format_type(atttypid, atttypmod) AS type,
                      attnotnull AND NOT atthasdef AS required, left(md5(random()::text), 8) AS filler
               FROM pg_attribute WHERE attrelid = 'public." table "'::regclass AND attnum > 0
                 AND NOT attisdropped AND attgenerated = ''"))

(defn- filler [type text]
  (cond (= "uuid" type)                 (str (random-uuid))
        (str/starts-with? type "time")  "2026-01-01T00:00:00Z"
        (str/starts-with? type "json")  "{}"
        (= "boolean" type)              "true"
        (re-find #"^(int|bigint|num)" type) "1"
        :else                           text))

(defn- seed! [table tenant user]
  (let [given (values-of table tenant user)
        cols  (keep (fn [{:keys [name type required] :as c}]
                      (cond (contains? given name) (assoc c :value (given name))
                            required               (assoc c :value (filler type (:filler c)))))
                    (columns table))]
    (db/execute-query! *ctx* (into [(str "INSERT INTO public." table " (" (str/join ", " (map :name cols)) ") VALUES ("
                                         (str/join ", " (map #(str "?::" (:type %)) cols)) ") RETURNING 1 AS done")]
                                   (map :value) cols))))

(defn- rows
  "ctid → the row, as JSON text."
  [table]
  (into {} (map (juxt :id :body)) (sql! *ctx* "SELECT ctid::text AS id, to_jsonb(t)::text AS body FROM public." table " t")))

(defn- walled [] (:walled (sut/coverage *ctx*)))

(defn- parents-first [tables]
  (let [first-ones ["tenants" "auth_users" "users" "user_groups"]]
    (concat first-ones (remove (set first-ones) tables))))

(defn- with-wall [f]
  (let [pg (epg/start!)]
    (try
      ;; Embedded PostgreSQL logs in as a superuser; an app logs in as this
      (doseq [s ["CREATE ROLE app LOGIN CREATEROLE PASSWORD 'app'" "CREATE DATABASE app OWNER app"]]
        (jdbc/execute! (epg/datasource pg) [s]))
      (let [ctx   (epg/db-context pg {:name "app" :username "app" :password "app" :pool {:minimum-idle 1 :maximum-pool-size 2}})
            super (epg/db-context pg {:name "app"})]
        (try
          (migrations/migrate-datasource! (:datasource ctx))
          (user-persistence/initialize-user-schema! ctx)
          (tenant-persistence/initialize-tenant-schema! ctx)
          (jobs-db/create-jobs-table! (:datasource ctx))
          (jobs-db/create-recurring-tables! (:datasource ctx))
          (outbox/create-outbox-table! (:datasource ctx))
          (audience/initialize-audience-schema! (:datasource ctx))
          (doseq [schema ["tenant_a" "tenant_b"]]
            (db/execute-ddl! ctx (str "CREATE SCHEMA " schema))
            (db/execute-ddl! ctx (str "CREATE TABLE " schema ".notes (body TEXT)")))
          (sut/raise! ctx)
          (binding [*ctx* ctx *superuser* super *pg* pg] (f))
          (finally (sut/forget! ctx) (run! factory/close-db-context! [ctx super]))))
      (finally (epg/stop! pg)))))

(defn- seeded
  "Each walled table holding a row of tenant A and one of B:
   {table {:a rows :b rows}}. The user of each tenant has the tenant's id."
  []
  (let [tables (parents-first (walled))]
    (doseq [t tables] (seed! t tenant-a tenant-a))
    (let [a (into {} (map (juxt identity rows)) tables)]
      (doseq [t tables] (seed! t tenant-b tenant-b))
      (into {} (map (fn [t] [t {:a (a t) :b (apply dissoc (rows t) (keys (a t)))}])) tables))))

(use-fixtures :each with-wall)

(defn- sql-state [f]
  (try (f) nil
       (catch Exception e
         (some #(when (instance? java.sql.SQLException %) (.getSQLState ^java.sql.SQLException %))
               (take-while some? (iterate ex-cause e))))))

;; -- tests --------------------------------------------------------------------

(deftest ^:integration ^:security every-shared-table-is-walled-or-says-why-not
  (is (= (set (keys open-tables)) (set (:open (sut/coverage *ctx*))))
      "a table in public without a tenant_id takes a rule in row-wall/rules or a reason here"))

(deftest ^:integration ^:security sql-without-a-filter-reaches-no-other-tenant
  (doseq [[table {:keys [a b]}] (seeded)
          :let [row-b  (val (first b))
                here   #(in-tenant "tenant_a" %)
                target (str " WHERE ctid = '" (key (first b)) "'")
                col    (:name (first (columns table)))
                names  (str/join ", " (map :name (columns table)))]]
    (testing table
      (is (= [1 1] [(count a) (count b)]) "one row of each tenant")
      (is (= (if (= "tenants" table) (merge a b) a) (here #(rows table))) "read")
      (is (empty? (here #(sql! *ctx* "UPDATE public." table " SET " col " = " col target " RETURNING 1 AS done"))) "update")
      (is (empty? (here #(sql! *ctx* "DELETE FROM public." table target " RETURNING 1 AS done"))) "delete")
      (is (= (if (written-for-anyone table) "23505" "42501")
             (sql-state (fn [] (here #(db/execute-query! *ctx* [(str "INSERT INTO public." table " (" names ") SELECT " names
                                                                     " FROM jsonb_populate_record(NULL::public." table ", ?::jsonb)") row-b])))))
          "insert")
      (is (= (merge a b) (rows table)) "bound to no tenant, both are there"))))

(deftest ^:integration ^:security the-tenant-ends-with-its-transaction
  (seeded)
  (jdbc/with-transaction [held (:datasource *ctx*)] ; leaves the pool one connection
    (let [state #(sql! *ctx* "SELECT pg_backend_pid() AS pid, current_user::text AS role, coalesce(current_setting('wagoe.tenant_id', true), '') AS tenant")
          pid   (:pid (first (state)))]
      (is (some? held))
      (is (= {:pid pid :role "wagoe_tenant_app" :tenant (str tenant-a)} (first (in-tenant "tenant_a" state))))
      (is (= {:pid pid :role "app" :tenant ""} (first (state))) "after a commit")
      (is (thrown? Exception (in-tenant "tenant_a" #(sql! *ctx* "SELECT 1/0"))))
      (is (= {:pid pid :role "app" :tenant ""} (first (state))) "after a rollback"))))

(deftest ^:integration ^:security jobs-and-events-run-behind-the-wall
  (seeded)
  (let [service #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify tenant-ports/ITenantService
          (get-tenant [_ id] {:id id :schema-name (if (= (str tenant-a) (str id)) "tenant_a" "tenant_b")}))
        ctx     *ctx* ; the bus handles events on a thread of its own
        tenants #(mapv :tenant-id (sql! ctx "SELECT tenant_id FROM push_device_tokens"))
        seen    (atom {})
        bus     (in-memory/create-in-memory-bus {:tenant-runner (ig/init-key :wagoe/in-tenant {:tenant-service service :db-context *ctx*})})]
    (try
      (tenant-jobs/process-tenant-job! {:id (random-uuid) :job-type :t :args {} :metadata {:tenant-id tenant-a}}
                                       (fn [_ _] (swap! seen assoc :job (tenants)))
                                       *ctx* service (provisioning/create-tenant-schema-provider))
      (events/subscribe! bus :t (fn [_] (swap! seen assoc :event (tenants))))
      (publisher/emit! bus :t :t/happened :test {} {:tenant-id (str tenant-b)})
      (in-memory/drain! bus :t)
      (is (= {:job [tenant-a] :event [tenant-b]} @seen))
      (finally (in-memory/stop! bus)))))

(deftest ^:integration ^:security a-table-that-came-later-is-refused-until-walled
  (seeded)
  (db/execute-ddl! *ctx* "CREATE TABLE invoices (tenant_id TEXT, total INT)")
  (doseq [t [tenant-a tenant-b]] (db/execute-update! *ctx* {:insert-into :invoices :values [{:tenant_id (str t) :total 1}]}))
  (let [invoices #(mapv :tenant-id (sql! *ctx* "SELECT tenant_id FROM invoices"))]
    (is (= "42501" (sql-state #(in-tenant "tenant_a" invoices))))
    (sut/raise! *ctx*)
    (is (= [(str tenant-a)] (in-tenant "tenant_a" invoices)))
    (testing "a view reads as its owner, so a tenant gets one only with security_invoker"
      (db/execute-ddl! *ctx* "CREATE VIEW all_invoices AS SELECT * FROM invoices")
      (db/execute-ddl! *ctx* "CREATE VIEW my_invoices WITH (security_invoker = true) AS SELECT * FROM invoices")
      (sut/raise! *ctx*)
      (is (= "42501" (sql-state #(in-tenant "tenant_a" (fn [] (sql! *ctx* "SELECT * FROM all_invoices"))))))
      (is (= 1 (count (in-tenant "tenant_a" #(sql! *ctx* "SELECT * FROM my_invoices"))))))))

(deftest ^:integration ^:security a-wall-the-role-passes-is-refused-at-boot
  (seeded)
  (testing "a superuser login is behind it like any other"
    (sut/raise! *superuser*)
    (is (= 1 (count (binding [*ctx* *superuser*] (in-tenant "tenant_a" #(rows "users"))))))
    (sut/forget! *superuser*))
  (doseq [[change undo] [["BYPASSRLS" "NOBYPASSRLS"] ["SUPERUSER" "NOSUPERUSER"]]]
    (db/execute-ddl! *superuser* (str "ALTER ROLE wagoe_tenant_app " change))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"WGE-110.*users" (sut/raise! *ctx*)) change)
    (db/execute-ddl! *superuser* (str "ALTER ROLE wagoe_tenant_app " undo)))
  (doseq [s ["CREATE ROLE clerk LOGIN PASSWORD 'clerk'" "GRANT SELECT ON ALL TABLES IN SCHEMA public TO clerk"
             "GRANT USAGE ON SCHEMA tenant_a TO clerk"
             "GRANT wagoe_tenant_app TO clerk WITH INHERIT FALSE, SET TRUE"]]
    (db/execute-ddl! *superuser* s))
  (let [clerk (epg/db-context *pg* {:name "app" :username "clerk" :password "clerk"})]
    (try
      (testing "a login that does not own the tables is behind it in a tenant, and sees all outside one"
        (sut/raise! clerk)
        (binding [*ctx* clerk]
          (is (= [1 2] [(count (in-tenant "tenant_a" #(rows "users"))) (count (rows "users"))]))))
      (testing "unless it inherits the role, and with it the policies"
        (db/execute-ddl! *superuser* "GRANT wagoe_tenant_app TO clerk WITH INHERIT TRUE")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"WGE-110" (sut/raise! clerk))))
      (finally
        (sut/forget! clerk)
        (factory/close-db-context! clerk)))))

(deftest ^:integration ^:security what-spans-tenants-still-works
  (seeded)
  (let [sessions (user-persistence/create-session-repository *ctx*)
        users    (user-persistence/create-user-repository *ctx*)
        members  (memberships/create-membership-repository *ctx* nil nil)]
    (db/execute-update! *ctx* {:insert-into :auth_users :values [{:id admin :email "root@example.com" :password_hash "x" :active true :created_at (Instant/now)}]})
    (db/execute-update! *ctx* {:insert-into :users :values [{:id admin :name "Root" :role "admin" :created_at (Instant/now)}]})
    (testing "a platform admin working in a tenant finds, changes and signs out their own account"
      (user/create-session sessions {:user-id admin :session-token "admins" :expires-at (.plusSeconds (Instant/now) 600)})
      (in-tenant "tenant_a" (fn []
                              (is (= "Root" (:name (user/find-user-by-id users admin))))
                              (user/update-user users {:id admin :name "Rooted"})
                              (is (true? (user/invalidate-session sessions "admins")))))
      (is (nil? (user/find-session-by-token sessions "admins")))
      (is (= "Rooted" (:name (user/find-user-by-id users admin)))))
    (testing "a member's account is found where they are a member, and only there"
      (is (nil? (in-tenant "tenant_a" #(user/find-user-by-id users tenant-b))))
      (tenant-ports/create-membership members {:id (random-uuid) :user-id tenant-b :tenant-id tenant-a :role :member :status :active
                                               :invited-at (Instant/now) :created-at (Instant/now)})
      (is (some? (in-tenant "tenant_a" #(user/find-user-by-id users tenant-b)))))
    (testing "a check across tenants sees over it"
      (is (= #{tenant-a tenant-b}
             (into #{} (map :tenant-id)
                   (in-tenant "tenant_a" #(tenant-ports/memberships-of-user
                                           (membership-service/create-membership-service members nil nil nil) tenant-b)))))
      (let [devices (push-persistence/->DeviceTokenStore *ctx*)
            device  {:token "shared" :platform :ios :app-id "one"}]
        (in-tenant "tenant_b" #(push/register-device! devices tenant-b (assoc device :tenant-id tenant-b)))
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"another tenant"
                              (in-tenant "tenant_a" #(push/register-device! devices tenant-a (assoc device :app-id "two" :tenant-id tenant-a))))))
      (let [everything (reify ports-privacy/IDataExporter
                         (export-data [_ _] {:devices (count (rows "push_device_tokens"))}))]
        (is (= 3 (get-in (in-tenant "tenant_a" #(ports-privacy/export-subject
                                                 (privacy/create-data-export {:push everything}) {:type :user :id tenant-a}))
                         [:sections :push :devices]))
            "a person's data export is whole"))
      (is (= 1 (in-tenant "tenant_a" (fn []
                                       (try (db/across-tenants #(throw (ex-info "x" {}))) (catch Exception _ nil))
                                       (count (rows "push_device_tokens")))))
          "and back behind it when the check throws"))))

(deftest ^:integration ^:security a-platform-admin-manages-any-tenant-from-within-one
  (seeded)
  (let [service (tenant-service/create-tenant-service (tenant-persistence/create-tenant-repository *ctx* nil nil) {} nil nil nil)
        members (membership-service/create-membership-service (memberships/create-membership-repository *ctx* nil nil) nil nil nil)
        route   (fn [routes path method]
                  (let [data (some (fn [[p d]] (when (= path p) d)) (:api routes))
                        spec (get data method)]
                    (reduce #(%2 %1) (:handler spec) (reverse (concat (:middleware data) (:middleware spec))))))
        ask     (fn [handler request]
                  (:status (in-tenant "tenant_a" #(handler (merge {:user {:id admin :role :admin} :tenant {:id tenant-a}} request)))))
        name-of #(:name (first (sql! *ctx* "SELECT name FROM tenants WHERE id = '" % "'")))]
    (is (= 200 (ask (route (tenant-http/tenant-routes service *ctx* {}) "/tenants/:id" :put)
                    {:path-params {:id (str tenant-b)} :body-params {:name "Renamed"}})))
    (is (= "Renamed" (name-of tenant-b)))
    (let [invite (route (membership-http/membership-routes members) "/tenants/:tenant-id/memberships" :post)
          by     (fn [user] (ask invite {:user user :path-params {:tenant-id (str tenant-b)}
                                         :body-params {:userId (str tenant-a) :role "member"}}))]
      (is (= 403 (by {:id tenant-a :role :admin :tenant-id tenant-a})) "another tenant's admin does not")
      (is (= 201 (by {:id admin :role :admin}))))))

(deftest ^:integration ^:security a-tenants-search-runs-in-its-transaction
  (seeded)
  (let [store  (search-persistence/create-search-store (:datasource *ctx*) (:adapter *ctx*))
        entity (random-uuid)
        doc    (fn [tenant] {:id (str (random-uuid)) :index-id :items :entity-type :item :entity-id entity :content-all "widget" :weight-a "widget"
                             :filters {:tenant-id tenant} :updated-at (Instant/now)})
        found  #(count (search/search-documents store :items :item "widget" {}))]
    (in-tenant "tenant_b" #(search/upsert-document! store (doc tenant-b)))
    (is (= [0 1] [(in-tenant "tenant_a" found) (in-tenant "tenant_b" found)]) "with no tenant filter at all")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"another tenant"
                          (in-tenant "tenant_a" #(search/upsert-document! store (doc tenant-a)))))
    (is (= [0 1] [(in-tenant "tenant_a" found) (in-tenant "tenant_b" found)]) "and the refusal ends no transaction")))
