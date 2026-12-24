(ns wagoe.tenant-isolation-registry-test
  "A library that carries a tenant id says how it keeps tenants apart and names
   its :security tests or the ticket for the gap (BOU-900)."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def registry
  "lib -> {:scoped-by how, :tests {file [deftest]}, :gaps [ticket]} or {:carries why}.
   :carries is for code that passes a tenant id along but stores no tenant data."
  {"tenant"        {:scoped-by "explicit tenant_id; tenant-admin guards on membership routes; a request runs only in a tenant its caller is in, and only an active one"
                    :tests     {"libs/tenant/test/wagoe/tenant/shell/membership_http_test.clj"
                                ["a-tenant-admin-cannot-reach-another-tenants-memberships" "changing-memberships-takes-a-tenant-admin"]
                                "libs/tenant/test/wagoe/tenant/shell/tenant_scope_test.clj"
                                ["a-caller-outside-the-chosen-tenant-is-refused" "a-user-of-a-tenant-gets-no-public-schema"]
                                "libs/tenant/test/wagoe/tenant/shell/tenant_middleware_test.clj"
                                ["a-suspended-tenant-does-not-serve"]
                                "libs/tenant/test/wagoe/tenant/shell/invite_service_test.clj"
                                ["an-invite-binds-to-its-email-when-the-caller-names-one"]
                                "libs/tenant/test/wagoe/tenant/shell/membership_middleware_test.clj"
                                ["a-view-keeps-to-what-the-administrator-may-see"]}}
   "workflow"      {:scoped-by "tables in each tenant schema; tenant work refuses the shared tables"
                    :tests     {"libs/workflow/test/wagoe/workflow/shell/tenant_isolation_test.clj"
                                ["a-tenant-sees-only-its-own-instances" "tenant-work-never-falls-back-to-public"]
                                "libs/workflow/test/wagoe/workflow/shell/http_test.clj"
                                ["every-api-route-refuses-a-caller-outside-the-tenant"
                                 "an-admin-elsewhere-transitions-here-only-as-what-they-are-here"]}}
   "jobs"          {:scoped-by "a job enqueued in a tenant carries it and runs in its schema (:wagoe/in-tenant)"
                    :tests     {"test/wagoe/tenant_jobs_test.clj"
                                ["a-tenant-job-reads-its-tenants-schema"]
                                "libs/jobs/test/wagoe/jobs/shell/bound_tenant_test.clj"
                                ["a-job-enqueued-in-a-tenant-carries-it"]}}
   "reports"       {:scoped-by "an async report runs as a job in the tenant that asked for it"
                    :tests     {"libs/reports/test/wagoe/reports/shell/service_test.clj"
                                ["a-report-requested-in-a-tenant-runs-in-it"]}}
   "webhooks"      {:scoped-by "explicit tenant_id on subscriptions and deliveries; the API keeps a request to its tenant's"
                    :tests     {"libs/webhooks/test/wagoe/webhooks/core/delivery_test.clj"
                                ["per-tenant-filtering"]
                                "libs/webhooks/test/wagoe/webhooks/shell/service_test.clj"
                                ["only-the-events-tenant-is-delivered"
                                 "a-request-in-a-tenant-reaches-only-its-subscriptions"]}}
   "cache"         {:scoped-by "tenant:<id>: key prefix, when the app uses create-tenant-cache"
                    :tests     {"libs/cache/test/wagoe/cache/shell/tenant_cache_test.clj"
                                ["tenant-cache-key-test"
                                 "extract-tenant-cache-test"]}}
   "search"        {:scoped-by "tenant_id filter from the request; an index without it is refused to a tenant's caller unless :global?"
                    :tests     {"libs/search/test/wagoe/search/shell/tenant_scope_test.clj"
                                ["a-member-reads-only-their-own-tenant"
                                 "an-index-without-a-tenant-filter-is-refused-to-a-caller-in-a-tenant"
                                 "only-a-platform-admin-writes-documents"]
                                "libs/search/test/wagoe/search/shell/http_test.clj"
                                ["a-tenants-admin-sees-no-count-across-tenants"
                                 "an-admin-elsewhere-gets-no-admin-pages-here"]}}
   "user"          {:scoped-by "users.tenant_id, one account per tenant with its email unique there; listings and routes by user id forced to the caller's tenant; roles, groups and Everyone per tenant, managed by that tenant's admins"
                    :tests     {"libs/user/test/wagoe/user/shell/authz_negative_security_test.clj"
                                ["require-tenant-member-denies-non-member"
                                 "an-admin-elsewhere-is-no-admin-here"]
                                "libs/user/test/wagoe/user/shell/tenant_scope_test.clj"
                                ["a-listing-holds-only-the-callers-tenant"
                                 "a-route-naming-another-tenants-user-answers-404"
                                 "a-bulk-action-skips-another-tenants-users"
                                 "a-tenants-admin-creates-users-in-their-tenant"
                                 "another-tenants-users-rights-are-not-found"
                                 "a-tenants-admin-manages-their-tenants-roles-and-groups"]
                                "libs/user/test/wagoe/user/shell/user_list_access_test.clj"
                                ["a-tenants-admin-filters-only-their-tenants-users-and-groups"
                                 "an-admin-with-no-reach-here-gets-no-filters"]
                                "libs/user/test/wagoe/user/shell/group_tenancy_test.clj"
                                ["a-tenants-admin-sees-and-changes-only-their-tenants-groups"
                                 "a-group-takes-only-its-tenants-users"
                                 "a-users-rights-come-from-their-own-tenant"
                                 "everyone-is-per-tenant"
                                 "the-groups-of-before-move-into-their-members-tenants"
                                 "a-member-of-another-tenant-has-that-tenants-rights-there"
                                 "removing-a-member-of-another-tenants-group-changes-nothing"
                                 "a-tenants-everyone-changes-stay-off-other-tenants-timelines"
                                 "an-import-adds-only-its-tenants-users"]
                                "libs/user/test/wagoe/user/shell/tenant_accounts_test.clj"
                                ["creating-a-user-answers-the-same-whether-the-email-exists-in-another-tenant"
                                 "an-email-is-unique-per-tenant"
                                 "sign-in-finds-the-account-of-the-tenant-or-of-the-password"
                                 "a-wrong-password-gives-no-choice-and-tells-nothing"
                                 "a-lookup-by-email-names-the-callers-tenants-account"
                                 "a-right-password-does-not-count-against-the-other-accounts"
                                 "a-failed-sign-in-on-an-email-of-several-accounts-is-audited"
                                 "an-email-change-is-checked-in-its-tenant-only"
                                 "a-lookup-by-email-of-several-accounts-is-none"]
                                "libs/user/test/wagoe/user/shell/oidc_flow_test.clj"
                                ["a-provider-sign-in-makes-no-account-in-a-tenant"
                                 "a-provider-sign-in-takes-no-account-when-the-email-has-several"
                                 "a-linked-identity-opens-no-account-of-another-tenant"]}}
   "audience"      {:scoped-by "segments span every tenant, so only a platform admin reaches them"
                    :tests     {"libs/audience/test/wagoe/audience/shell/http_test.clj"
                                ["a-tenants-admin-gets-no-audience"]}}
   "admin"         {:scoped-by "an entity mapping :tenant-id under :scope shows a tenant's caller only their tenant's records; its events carry the tenant; shared saved filters by the request's tenant"
                    :tests     {"libs/admin/test/wagoe/admin/shell/tenant_scope_test.clj"
                                ["a-tenants-admin-reaches-only-their-tenants-records"
                                 "a-platform-admin-reaches-every-tenant-or-the-resolved-one"
                                 "an-admin-elsewhere-is-only-what-they-are-here"]
                                "libs/admin/test/wagoe/admin/shell/create_with_children_test.clj"
                                ["a-tenants-admin-creates-children-only-in-their-tenant"
                                 "a-tenants-admin-points-a-foreign-key-only-at-their-tenants-records"
                                 "a-tenants-admin-cannot-move-a-record-by-the-columns-name"
                                 "a-key-that-is-not-a-field-is-refused-not-written"]
                                "libs/admin/test/wagoe/admin/shell/lifecycle_events_test.clj"
                                ["a-tenants-write-publishes-in-that-tenant"
                                 "a-platform-admins-write-publishes-in-the-rows-tenant"]
                                "libs/admin/test/wagoe/admin/shell/http/list_handler_test.clj"
                                ["a-filter-shared-by-a-writer-shows-for-everyone-of-the-tenant"
                                 "only-its-owner-or-an-admin-changes-a-shared-filter"]
                                "libs/user/test/wagoe/user/shell/preferences_test.clj"
                                ["a-shared-preference-is-kept-per-tenant-and-key"]}}
   "storage"       {:scoped-by "download, delete and URL check the uploader or tenant in the upload index; a tenant's named path sits under its id; a signed URL dies with its file"
                    :tests     {"libs/storage/test/wagoe/storage/shell/http_handlers_test.clj"
                                ["a-file-is-reached-only-by-its-owner-its-tenant-or-an-admin"
                                 "an-upload-cannot-replace-another-users-file"
                                 "a-signed-url-dies-with-the-file-it-was-signed-for"
                                 "tenants-name-the-same-path-without-colliding"]}}
   "push"          {:scoped-by "a device records the request's tenant and stays in it; a send or broadcast reaches the sender's tenant's devices"
                    :tests     {"libs/push/test/wagoe/push/shell/tenant_scope_test.clj"
                                ["a-tenants-send-reaches-only-its-devices"
                                 "a-send-of-no-tenant-reaches-no-tenants-devices"
                                 "all-tenants-is-honoured-only-outside-a-tenant"
                                 "a-job-of-no-tenant-reaches-only-no-tenants-devices"
                                 "another-tenants-device-is-not-taken-over"
                                 "delete-removes-only-the-requests-tenants-device"
                                 "a-store-without-removal-deletes-only-what-stays-in-reach"
                                 "a-callback-counts-in-the-tenant-of-its-send"]}}
   "events"        {:scoped-by "an event takes the bound tenant; a subscriber in a tenant gets only its tenant's and system events"
                    :tests     {"libs/events/test/wagoe/events/shell/tenant_scope_test.clj"
                                ["a-subscriber-in-a-tenant-sees-only-that-tenants-events"
                                 "an-event-built-in-a-tenant-carries-it"
                                 "a-handler-runs-in-its-events-tenant"
                                 "history-in-a-tenant-shows-its-own-and-system-events"]
                                "libs/events/test/wagoe/events/adapter_surface_test.clj"
                                ["a-tenants-events-stay-in-that-tenant-on-every-adapter"
                                 "a-tenants-subscriber-enters-no-other-tenant-on-every-adapter"]
                                "test/wagoe/events_tenant_schema_test.clj"
                                ["a-boot-handler-writes-into-its-events-tenant-schema"]}}
   "realtime"      {:scoped-by "role, broadcast and topic messages reach only the sender's tenant, and a stream holds only the roles held there; subscribing needs the app's :authorize-topic"
                    :tests     {"libs/realtime/test/wagoe/realtime/shell/tenant_scope_test.clj"
                                ["role-and-broadcast-stay-in-the-senders-tenant"
                                 "a-topic-stays-in-the-senders-tenant"]
                                "libs/realtime/test/wagoe/realtime/shell/handlers/sse_test.clj"
                                ["an-admin-elsewhere-gets-only-the-roles-held-here"]
                                "libs/realtime/test/wagoe/realtime/core/sse_test.clj"
                                ["roles-are-those-held-in-the-connections-tenant"]}}
   "config"        {:carries "reads a default tenant id from config"}
   "core"          {:scoped-by "in-tenant-scope? and tenant-admin?, the predicates route guards call"
                    :tests     {"libs/core/test/wagoe/core/http/access_test.clj"
                                ["in-tenant-scope" "tenant-admin"]}}
   "observability" {:carries "puts the tenant id on logs, metrics and error context"}
   "platform"      {:carries "binds the request's tenant for the layers below"}
   "platform-sql"  {:carries "holds the bound tenant id and schema for a transaction"}
   "test"          {:carries "`wagoe prove` makes two tenants in databases of its own and tells their rows apart"}})

(defn- files-under [dir pred]
  (filter #(and (.isFile ^java.io.File %) (pred (.getName ^java.io.File %)))
          (file-seq (io/file dir))))

(defn- libs-with-tenant-data
  "Libraries whose source names a tenant id, or whose SQL migrations add a tenant_id column."
  []
  (set (for [lib   (map #(.getName ^java.io.File %) (.listFiles (io/file "libs")))
             :when (some #(re-find #"tenant[_-]id" (slurp %))
                         (concat (files-under (str "libs/" lib "/src") #(re-find #"\.clj[cs]?$" %))
                                 (files-under (str "libs/" lib "/resources") #(str/ends-with? % ".sql"))))]
         lib)))

(defn- security-deftest? [source test-name]
  (boolean (re-find (re-pattern (str "\\(deftest\\s+[^(\\n]*\\^:security[^(\\n]*\\s"
                                     (java.util.regex.Pattern/quote test-name) "\\s"))
                    source)))

(deftest ^:unit ^:security every-library-with-tenant-data-is-registered
  (let [found (libs-with-tenant-data)]
    (is (contains? found "tenant") "the scan reads libs/ from the repo root")
    (doseq [lib (sort found)]
      (is (contains? registry lib)
          (str "libs/" lib " carries a tenant id but is not in " `registry
               ": say how it keeps tenants apart and which :security test holds it")))))

(deftest ^:unit ^:security every-entry-names-a-test-or-a-ticket
  (doseq [[lib {:keys [carries tests gaps]}] registry]
    (testing lib
      (is (or carries (seq tests) (seq gaps)) "no test, no ticket, no reason")
      (doseq [[file names] tests
              :let [source (let [f (io/file file)] (when (.exists f) (slurp f)))]
              test-name names]
        (is (and source (security-deftest? source test-name))
            (str file " has no deftest " test-name " tagged :security"))))))
