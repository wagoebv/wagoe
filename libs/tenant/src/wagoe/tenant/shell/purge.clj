(ns wagoe.tenant.shell.purge
  "A tenant deleted for good (BOU-1135). The soft delete keeps the tenant's row,
   invites and schema; this removes them. It does not remove what lives outside
   the tenant library: user accounts registered in the tenant, an application's
   own tables outside the tenant's schema, stored files."
  (:require [clojure.tools.logging :as log]
            [wagoe.tenant.core.audit :as audit]
            [wagoe.tenant.ports :as ports])
  (:import [java.time Instant]))

(defn purge-tenant!
  "Delete `tenant-id` for good: its invites, memberships and row in one
   transaction with an audit entry saying who did it, then drop its schema.
   `context` is the actor, as for the data export: {:actor-id :actor-email
   :ip-address :user-agent}. Throws `:not-found` for an unknown tenant, and a
   configuration error when `tenant-repository` cannot purge."
  [{:keys [tenant-repository]} tenant-id context]
  (when-not (satisfies? ports/ITenantPurge tenant-repository)
    (throw (ex-info "The tenant repository cannot delete a tenant for good: it does not implement ITenantPurge"
                    {:type :configuration-error})))
  (let [tenant (or (ports/find-tenant-by-id tenant-repository tenant-id)
                   (throw (ex-info "Tenant not found" {:type :not-found :tenant-id tenant-id})))]
    (log/info "Deleting tenant for good" {:tenant-id tenant-id :actor-id (:actor-id context)})
    (ports/purge-tenant! tenant-repository tenant-id
                         (audit/tenant-deleted-entry (random-uuid) tenant-id context (Instant/now)))
    ;; After the commit: the rows are gone either way, and a schema left behind
    ;; is one `drop-tenant-schema` away
    (when-let [schema (:schema-name tenant)]
      (ports/drop-tenant-schema tenant-repository schema))
    nil))
