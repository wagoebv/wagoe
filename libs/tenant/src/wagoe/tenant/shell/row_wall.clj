(ns wagoe.tenant.shell.row-wall
  "A second lock on the tables tenants share, inside PostgreSQL
   (`:wagoe/tenant {:row-security? true}`). A tenant's transaction runs as a
   role whose row-security policies hide and refuse other tenants' rows,
   whatever the query forgot. Work of no tenant keeps the login role, which the
   policies leave alone: sign-in, sweeps, platform admins and migrations.

   A role rather than FORCE and \"no tenant set, or this one\": that OR keeps
   PostgreSQL from using an index on tenant_id, and a superuser would skip it."
  (:require [clojure.string :as str]
            [clojure.tools.logging :as log]
            [wagoe.core.utils.text :as text]
            [wagoe.platform.database :as db]
            [wagoe.platform.ports.database :as protocols]))

;; NULL when unset, so the role sees nothing without a tenant
(def ^:private current "current_setting('wagoe.tenant_id', true)")

(def ^:private no-tenant "tenant_id IS NULL")

(defn- parent
  "A row whose `column` names a row of `table` that `condition` holds for. The
   parent's own policy applies inside, so this is never wider than it."
  ([table column] (parent table column "true"))
  ([table column condition]
   (format "EXISTS (SELECT 1 FROM public.%s p WHERE p.id = %s AND %s)" table column condition)))

(defn- account
  "auth_users and users: a member's account may live in another tenant, and a
   platform admin's in none; both work here and change their own."
  [table]
  (let [here (str no-tenant " OR EXISTS (SELECT 1 FROM public.tenant_memberships m WHERE m.user_id = "
                  table ".id AND m.tenant_id = " current "::uuid)")]
    {:read here :update here}))

(defn- group-row [table]
  (let [column (str table ".group_id")]
    {:own  (parent "user_groups" column (str "p.tenant_id = " current "::uuid"))
     :read (parent "user_groups" column)}))

(def ^:private document-tenant "(filters::jsonb->>'tenant_id')")

(def ^:private rules
  "Tables that need more than \"tenant_id is this tenant\", the rule of every
   other table with that column. `:own` replaces it; `:read`, `:insert` and
   `:update` say what else a tenant may do. `:index`: an expression to index.
   `:refused`: no access at all."
  {"tenants"               {:own    (str "id = " current "::uuid")
                            ;; Its name and slug are looked up across tenants
                            :read   "true"
                            :insert "true"}
   "auth_users"            (account "auth_users")
   "users"                 (account "users")
   "user_sessions"         {:own (parent "auth_users" "user_sessions.user_id")}
   "user_identities"       {:own (parent "auth_users" "user_identities.user_id")}
   ;; Written about whomever, read only about the tenant's own accounts
   "user_audit_log"        {:own    (parent "auth_users" "user_audit_log.target_user_id"
                                            (str "p.tenant_id = " current "::uuid"))
                            :insert "true"}
   ;; A provider's group falls back to that of no tenant (BOU-996)
   "user_groups"           {:read no-tenant}
   "user_roles"            {:read no-tenant}
   "user_group_members"    (group-row "user_group_members")
   "user_group_grants"     (group-row "user_group_grants")
   "user_group_roles"      (group-row "user_group_roles")
   ;; A subscription of no tenant gets every tenant's events, and logs them
   "webhook_subscriptions" {:read no-tenant}
   "webhook_deliveries"    {:read no-tenant :insert no-tenant}
   ;; Its tenant is in the filters; without one the document is for all (:global?).
   ;; Behind a policy PostgreSQL leaves the full-text index alone (@@ is not
   ;; leakproof), so the tenant needs one, or a search reads every document
   "search_documents"      {:own   (str document-tenant " = " current " OR " document-tenant " IS NULL")
                            :index document-tenant}
   "storage_export_jobs"   {:own (str "CASE subject_type WHEN 'tenant' THEN subject_id = " current
                                      " WHEN 'user' THEN " (parent "auth_users" "subject_id::uuid") " END")}
   ;; Tenants have their own, in their schema
   "workflow_instances"    :refused
   "workflow_audit"        :refused})

(defn- policies
  "[command clauses] of each policy on a table, given its rule and the type of
   its tenant_id column, nil when it has none."
  [{:keys [own read insert update]} column-type]
  (let [own  (or own (str "tenant_id = " current "::" column-type))
        or'  #(if % (str "(" own ") OR " %) own)]
    [["SELECT" (format "USING (%s)" (or' read))]
     ["INSERT" (format "WITH CHECK (%s)" (or' insert))]
     ["UPDATE" (format "USING (%s) WITH CHECK (%<s)" (or' update))]
     ["DELETE" (format "USING (%s)" own)]]))

(defn- tables
  "The tables in public, from the catalogue: name, the type of a tenant_id column."
  [tx]
  (db/execute-query! tx ["SELECT c.relname AS name, format_type(a.atttypid, NULL) AS tenant_type, c.relrowsecurity AS secured
                          FROM pg_class c
                          LEFT JOIN pg_attribute a ON a.attrelid = c.oid AND a.attname = 'tenant_id' AND NOT a.attisdropped
                          WHERE c.relnamespace = 'public'::regnamespace AND c.relkind IN ('r', 'p') AND NOT c.relispartition
                          ORDER BY 1"]))

(defn coverage
  "Every table in public as {:walled [..] :refused [..] :open [..]}: under the
   policies, closed to tenants, or shared by them as it is. By the catalogue
   and the rules, whether or not the wall is on."
  [ctx]
  (merge {:walled [] :refused [] :open []}
         (update-vals (group-by (fn [{:keys [name tenant-type]}]
                                  (let [rule (rules name)]
                                    (cond (= :refused rule)     :refused
                                          (or rule tenant-type) :walled
                                          :else                 :open)))
                                (tables ctx))
                      #(mapv :name %))))

(defn- quoted [identifier] (db/quote-identifier :postgresql identifier))

(defn- run-ddl! [tx & parts] (db/execute-ddl! tx (apply str parts)))

(defn- ensure-role!
  "The tenants' role, one per database since roles are the whole cluster's."
  [tx role]
  (when-not (db/execute-one! tx ["SELECT 1 AS found FROM pg_roles WHERE rolname = ?" role])
    (run-ddl! tx "CREATE ROLE " (quoted role) " NOLOGIN")
    ;; Not inherited, or its policies would bind a login role that does not own the tables
    (run-ddl! tx "GRANT " (quoted role) " TO CURRENT_USER"
              (when (:v16 (db/execute-one! tx ["SELECT current_setting('server_version_num')::int >= 160000 AS v16"]))
                " WITH INHERIT FALSE, SET TRUE"))))

(defn- ensure-policies!
  "Row security and the policies of a table, unless they are there as written:
   each statement locks the table, and this runs at every boot."
  [tx role {:keys [name tenant-type secured]}]
  (let [table  (str "public." (quoted name))
        ;; The permissive one gives every role its rows; the restrictive ones take from the tenants' role
        wanted (into {"wagoe_all" " USING (true)"}
                     (for [[command clauses] (policies (rules name) tenant-type)]
                       [(str "wagoe_tenant_" (text/lower-case command))
                        (str " AS RESTRICTIVE FOR " command " TO " (quoted role) " " clauses)]))
        stored (into {} (map (juxt :policy :definition))
                     (db/execute-query! tx ["SELECT polname AS policy, obj_description(oid, 'pg_policy') AS definition
                                             FROM pg_policy WHERE polrelid = ?::regclass" table]))]
    (doseq [[policy definition] wanted
            :when (not= definition (stored policy))]
      (run-ddl! tx "DROP POLICY IF EXISTS " policy " ON " table)
      (run-ddl! tx "CREATE POLICY " policy " ON " table definition)
      (run-ddl! tx "COMMENT ON POLICY " policy " ON " table " IS '" (str/replace definition "'" "''") "'"))
    (when-let [expression (:index (rules name))]
      (let [index (str "idx_" name "_wall")]
        (when-not (:found (db/execute-one! tx ["SELECT to_regclass(?)::text AS found" (str "public." index)]))
          (run-ddl! tx "CREATE INDEX " index " ON " table " (" expression ")"))))
    (when-not secured
      (run-ddl! tx "ALTER TABLE " table " ENABLE ROW LEVEL SECURITY"))))

(defn- grant!
  "Open `schema`'s tables and sequences to the tenants' role, but the
   `refused`. Table by table, those not open yet: a view reads as its owner,
   past every policy, unless it says otherwise."
  [tx role schema refused]
  (let [to (str " TO " (quoted role))]
    (when-not (:open (db/execute-one! tx ["SELECT has_schema_privilege(?, ?, 'USAGE') AS open" role schema]))
      (run-ddl! tx "GRANT USAGE ON SCHEMA " (quoted schema) to))
    (doseq [{:keys [name kind]} (db/execute-query!
                                 tx ["SELECT relname AS name, relkind::text AS kind FROM pg_class
                                      WHERE relnamespace = ?::regnamespace
                                        AND (relkind IN ('r', 'p') AND NOT has_table_privilege(?, oid, 'DELETE')
                                             OR relkind = 'S' AND NOT has_sequence_privilege(?, oid, 'USAGE')
                                             OR relkind = 'v' AND 'security_invoker=true' = ANY(reloptions))"
                                     (quoted schema) role role])
            :when (not (and (= "public" schema) (contains? refused name)))]
      (run-ddl! tx "GRANT " (case kind "S" "USAGE, SELECT ON SEQUENCE " "v" "SELECT ON " "SELECT, INSERT, UPDATE, DELETE ON ")
                (quoted schema) "." (quoted name) to))))

(defn- unguarded
  "The `walled` tables whose policies do not hold as they should: ones the
   tenants' role passes (it owns them, or is a superuser or BYPASSRLS), and
   ones whose policies bind the login role too."
  [tx role walled]
  (let [active (fn [condition] (mapv :relname (db/execute-query! tx {:select [:relname] :from [:pg_class]
                                                                    :where  [:and [:= :relnamespace [:raw "'public'::regnamespace"]]
                                                                             [:in :relname walled] condition]})))]
    (into (active [:and [:row_security_active :oid] [:pg_has_role role "USAGE"]])
          (do (run-ddl! tx "SET LOCAL ROLE " (quoted role))
              (active [:not [:row_security_active :oid]])))))

;; The tenants' role by datasource, for those whose wall is up
(defonce ^:private roles (atom {}))

(defn role
  "The role a tenant's transaction on `ctx` runs as, or nil without a wall."
  [ctx]
  (get @roles (:datasource ctx)))

(defn- refuse! [message data cause]
  (throw (ex-info (str "WGE-110: row security between tenants is not on: " message)
                  (merge {:type :configuration-error :wagoe/error-code "WGE-110"} data) cause)))

(defn raise!
  "Put the wall up on `ctx`'s database, or throw: never on in the config and
   off in the database."
  [ctx]
  (when-not (= :postgresql (protocols/engine (:adapter ctx)))
    (refuse! "it needs PostgreSQL" {} nil))
  (let [role (:role (db/execute-one! ctx ["SELECT left('wagoe_tenant_' || current_database(), 63) AS role"]))
        {:keys [walled refused] :as found} (coverage ctx)]
    (try
      (db/with-transaction [tx ctx]
        ;; Two replicas boot at once
        (db/execute-query! tx ["SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtext('wagoe-row-wall'))"])
        (ensure-role! tx role)
        (run! #(ensure-policies! tx role %) (filter (comp (set walled) :name) (tables tx)))
        (doseq [{:keys [schema]} (db/execute-query! tx ["SELECT nspname AS schema FROM pg_namespace
                                                         WHERE nspname = 'public' OR nspname LIKE 'tenant\\_%'"])]
          (grant! tx role schema (set refused)))
        (when-let [open (seq (unguarded tx role walled))]
          (refuse! (str "its policies do not hold for " (str/join ", " open)) {:tables (vec open) :role role} nil)))
      (catch clojure.lang.ExceptionInfo e
        (if (= :configuration-error (:type (ex-data e)))
          (throw e)
          (refuse! (db/loggable-message e) {:role role} e))))
    (swap! roles assoc (:datasource ctx) role)
    (log/info "Row security between tenants is on" found)))

(defn forget!
  "Leave the wall in the database and stop running tenants behind it."
  [ctx]
  (swap! roles dissoc (:datasource ctx)))

(defn open-schema!
  "Give tenants the tables of `schema`, just provisioned. Nothing without a wall."
  [ctx schema]
  (when-let [role (role ctx)]
    (db/with-transaction [tx ctx]
      (grant! tx role schema #{}))))

(defn enter!
  "Bind the rest of transaction `tx` to the tenant that owns `schema`. By the
   schema and not `db/*tenant-id*`, which not every caller binds; LOCAL, so it
   ends with the transaction and never reaches the pool."
  [tx role schema]
  (when-not (db/execute-one! tx ["SELECT set_config('wagoe.tenant_id', id::text, true) AS tenant, set_config('role', ?, true) AS role
                                  FROM public.tenants WHERE schema_name = ?" role schema])
    (throw (ex-info (str "No tenant has schema " schema)
                    {:type :tenant-not-found :schema schema}))))
