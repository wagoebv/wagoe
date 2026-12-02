(ns wagoe.tenant.ports)

(defprotocol ITenantRepository
  (find-tenant-by-id [this tenant-id])

  (find-tenant-by-slug [this slug])

  (find-all-tenants [this options])

  (create-tenant [this tenant-entity])

  (update-tenant [this tenant-entity])

  (delete-tenant [this tenant-id])

  (tenant-slug-exists? [this slug])

  (create-tenant-schema [this schema-name])

  (drop-tenant-schema [this schema-name]))

(defprotocol ITenantService
  (get-tenant [this tenant-id])

  (get-tenant-by-slug [this slug])

  (list-tenants [this options])

  (create-new-tenant [this tenant-input])

  (update-existing-tenant [this tenant-id update-data])

  (delete-existing-tenant [this tenant-id])

  (suspend-tenant [this tenant-id])

  (activate-tenant [this tenant-id]))

(defprotocol ITenantMembershipRepository
  (find-membership-by-id              [this membership-id])
  (find-membership-by-user-and-tenant [this user-id tenant-id])
  (find-memberships-by-tenant         [this tenant-id options])
  (find-memberships-by-user           [this user-id])
  (create-membership                  [this membership-entity])
  (update-membership                  [this membership-entity])
  (membership-exists?                 [this user-id tenant-id]))

(defprotocol ITenantMembershipDeletion
  "Its own protocol, as ITenantMembershipRepository is stable."
  (delete-membership [this membership-id]))

(defprotocol ITenantMembershipsByKeyset
  "Its own protocol, as ITenantMembershipRepository is stable."
  (find-memberships-after [this tenant-id options]
    "A tenant's memberships ordered by id, after `:after-id` when given, at most
     `:limit` when given, only `:status` when given. Joins and leaves do not
     shift a page (BOU-1090)."))

(defprotocol ITenantMembershipService
  (invite-user           [this tenant-id user-id role])
  (bootstrap-open?       [this tenant-id])
  (bootstrap-first-member [this tenant-id user-id role])
  (accept-invitation     [this membership-id])
  (update-member-role    [this membership-id role])
  (suspend-member        [this membership-id])
  (revoke-member         [this membership-id])
  (get-membership        [this membership-id])
  (get-active-membership [this user-id tenant-id])
  (list-tenant-members   [this tenant-id options]))

(defprotocol ITenantMembershipsOfUser
  "Its own protocol, as ITenantMembershipService is stable."
  (memberships-of-user [this user-id]
    "The user's memberships in every tenant but those revoked: an invited one
     is theirs once they accept it (BOU-1008)."))

(defprotocol ITenantMembers
  "Its own protocol, as ITenantMembershipService is stable."
  (tenant-members [this tenant-id options]
    "Every member of the tenant, ordered by id; `{:after-id :limit :status}`
     pages by keyset, so a page is stable while members join and leave (BOU-1090)."))

(defprotocol ITenantInviteRepository
  (find-invite-by-id [this invite-id])
  (find-pending-invite-by-token-hash [this token-hash])
  (find-pending-invite-by-email-and-tenant [this tenant-id email])
  (find-invites-by-tenant [this tenant-id options])
  (create-invite [this invite-entity])
  (update-invite [this invite-entity]
    "Writes the invite's status and timestamps, only while it is pending; throws
     :validation-error otherwise, so a revoke cannot undo an accept (BOU-1093)."))

(defprotocol ITenantInviteService
  (invite-external-member [this tenant-id email role options])
  (get-external-invite [this invite-id]
    "The invite by id, in any tenant: a caller in one checks its :tenant-id (BOU-992).")
  (get-external-invite-by-token [this token])
  (accept-external-invite [this token accepted-by-user-id]
    "Accept as `accept-external-invite!` without :accepted-by-email: the token is a bearer token.")
  (revoke-external-invite [this invite-id]
    "Revoke by id, in any tenant: a caller in one checks the invite's :tenant-id first (BOU-992).")
  (list-tenant-invites [this tenant-id options]))

(defprotocol ITenantInviteAcceptanceService
  (load-external-invite-for-acceptance [this request]
    "Resolve a pending invite for an acceptance flow.

     Request shape:
       {:token raw-token
        :tx-context optional-db-tx}

     Returns:
       Pending invite entity

     Throws:
       - :not-found when no pending invite exists for the token
       - :validation-error when the invite has expired")
  (accept-external-invite! [this request]
    "Atomically accept a pending external invite.

     Request shape:
       {:token raw-token
        :accepted-by-user-id uuid
        :accepted-by-email optional-email
        :tx-context optional-db-tx
        :hooks {:after-accept-tx (fn [{:keys [invite membership tx-context]}] ...)}}

     Without :accepted-by-email the token is a bearer token: whoever holds it
     joins. Pass the accepting user's email to bind it to the invited one; a
     different email throws :forbidden (BOU-992).

     Returns:
       {:invite updated-invite
        :membership created-membership
        :effects {:after-accept-tx hook-result}}"))

(defprotocol ITenantSchemaProvider
  "Protocol for executing code within a tenant's database schema context.
   
   This protocol abstracts tenant schema switching operations, allowing
   different implementations for different database types (PostgreSQL vs others)."

  (with-tenant-schema [this db-ctx schema-name f]
    "Execute function f within the specified tenant schema context.

     Sets search_path to the tenant schema for the duration of f. Tenancy is
     PostgreSQL-only; other databases are refused at boot (BOU-449).

     Args:
       db-ctx: Database context map with :datasource
       schema-name: Tenant schema name (e.g., 'tenant_acme_corp')
       f: Function to execute, receives transaction context as argument

     Returns:
       Result of executing f

     Throws:
       ex-info with :type :unsupported-database if database doesn't support schemas
       ex-info with :type :schema-not-found if schema doesn't exist")

  (tenant-provisioned? [this db-ctx tenant-entity]
    "Check if a tenant's database schema has been provisioned.
     Returns true if the schema exists in PostgreSQL, false otherwise.
     Returns false for non-PostgreSQL databases.")

  (list-tenant-schemas [this db-ctx]
    "List all tenant_* schemas in the database.
     Returns a vector of schema name strings.
     Returns empty vector for non-PostgreSQL databases."))

(defprotocol ITenantPurge
  "Optional beside ITenantRepository: a tenant deleted for good, where
   `delete-tenant` removes only its row and the soft delete keeps it (BOU-1135)."
  (find-tenant-for-purge [this tenant-id]
    "The tenant, soft-deleted or not; nil when there is none.")
  (purge-tenant! [this tenant-id audit-entry]
    "In one transaction: delete the tenant's invites, memberships and row, and
     record `audit-entry` (a TenantAuditEntry) in the tenant audit log, which
     keeps it. Its schema is not dropped here: DDL takes no part in it."))

(defprotocol ITenantAuditRepository
  (record-tenant-audit! [this entry]
    "Store `entry`, a TenantAuditEntry. Returns it.")
  (find-tenant-audit [this tenant-id options]
    "A tenant's audit entries, newest first. `options`: :limit, :offset."))
