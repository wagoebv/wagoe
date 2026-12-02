(ns wagoe.tenant.shell.purge
  "A tenant deleted for good (BOU-1135). The soft delete keeps the tenant's row,
   invites and schema; this removes them, for a tenant soft-deleted first. It
   does not remove what lies outside the tenant library: see `purge-tenant!`."
  (:require [clojure.tools.logging :as log]
            [wagoe.tenant.core.audit :as audit]
            [wagoe.tenant.core.tenant :as tenant-core]
            [wagoe.tenant.ports :as ports])
  (:import [java.time Instant]))

(defn purge-tenant!
  "Delete soft-deleted `tenant-id` for good: drop its schema, then delete its
   invites, memberships and row in one transaction with an audit entry saying
   who did it. `context` is the actor, as for the data export: {:actor-id
   :actor-email :ip-address :user-agent}.

   The schema goes first: a row deleted beside a schema left behind frees the
   slug, and a new tenant of that slug would be provisioned onto the old data.
   A failed drop leaves everything; a retry finishes it.

   Throws `:not-found` for an unknown tenant, `:conflict` for one not
   soft-deleted, and a configuration error when `tenant-repository` cannot
   purge. Rows outside the tenant library keep the tenant's id: user accounts
   registered in it, and the user (groups, roles), push, storage, webhooks,
   search and jobs tables, besides the app's own tables and files."
  [{:keys [tenant-repository]} tenant-id context]
  (when-not (satisfies? ports/ITenantPurge tenant-repository)
    (throw (ex-info "The tenant repository cannot delete a tenant for good: it does not implement ITenantPurge"
                    {:type :configuration-error})))
  (let [tenant (or (ports/find-tenant-for-purge tenant-repository tenant-id)
                   (throw (ex-info "Tenant not found" {:type :not-found :tenant-id tenant-id})))]
    (when-not (tenant-core/can-purge-tenant? tenant)
      (throw (ex-info "Delete the tenant before deleting it for good"
                      {:type :conflict :tenant-id tenant-id})))
    (log/info "Deleting tenant for good" {:tenant-id tenant-id :actor-id (:actor-id context)})
    (when-let [schema (:schema-name tenant)]
      (ports/drop-tenant-schema tenant-repository schema))
    (ports/purge-tenant! tenant-repository tenant-id
                         (audit/tenant-purged-entry (random-uuid) tenant-id context (Instant/now)))
    nil))
