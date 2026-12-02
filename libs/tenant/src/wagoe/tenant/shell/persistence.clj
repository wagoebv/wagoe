(ns wagoe.tenant.shell.persistence
  (:require [wagoe.core.utils.type-conversion :as type-conversion]
            [wagoe.platform.database :as db]
            [wagoe.platform.ports.database :as db-ports]
            [wagoe.platform.shell.persistence-interceptors :as persistence-interceptors]
            [wagoe.tenant.ports :as ports]
            [wagoe.tenant.shell.audit-persistence :as audit-persistence]
            [wagoe.tenant.shell.provisioning :as provisioning]
            [wagoe.tenant.shell.tenant-tables :as tenant-tables]
            [cheshire.core]
            [clojure.set]
            [clojure.tools.logging :as log]))

;; =============================================================================
;; Schema Initialization
;; =============================================================================

(defn initialize-tenant-schema!
  "Create the tenant tables at boot; see wagoe.tenant.shell.tenant-tables."
  [ctx]
  (log/info "Initializing tenant schema")
  (tenant-tables/ensure-tables! ctx))

;; =============================================================================
;; Entity Transformations
;; =============================================================================

(defn- tenant-entity->db
  [ctx tenant-entity]
  (let [_adapter (:adapter ctx)]
    (-> tenant-entity
        (update :id type-conversion/uuid->string)
        (update :status type-conversion/keyword->string)
        (update :settings #(when % (cheshire.core/generate-string %)))
        (clojure.set/rename-keys {:schema-name :schema_name
                                  :created-at :created_at
                                  :updated-at :updated_at
                                  :deleted-at :deleted_at}))))

(defn- parse-json-value [value]
  (cond
    (nil? value) nil
    (map? value) value
    (string? value) (cheshire.core/parse-string value true)
    (= "org.postgresql.util.PGobject" (.getName (class value))) (some-> (.getValue value) (cheshire.core/parse-string true))
    :else value))

(defn- db->tenant-entity
  [ctx db-record]
  (when db-record
    (let [_adapter (:adapter ctx)]
      (-> db-record
          (clojure.set/rename-keys {:schema_name :schema-name
                                    :created_at :created-at
                                    :updated_at :updated_at
                                    :deleted_at :deleted-at})
          (update :id type-conversion/string->uuid)
          (update :status type-conversion/string->keyword)
          (update :created-at type-conversion/string->instant)
          (update :updated-at type-conversion/string->instant)
          (update :deleted-at type-conversion/string->instant)
          (update :settings parse-json-value)))))

(defrecord TenantRepository [ctx logger error-reporter]
  ports/ITenantRepository

  (find-tenant-by-id [_this tenant-id]
    (persistence-interceptors/execute-persistence-operation
     :find-tenant-by-id
     {:tenant-id tenant-id}
     (fn [{:keys [params]}]
       (let [tenant-id (:tenant-id params)
             query {:select [:*]
                    :from [:tenants]
                    :where [:and
                            [:= :id (type-conversion/uuid->string tenant-id)]
                            [:is :deleted_at nil]]}
             result (db/execute-one! ctx query)]
         (db->tenant-entity ctx result)))
     ctx))

  (find-tenant-by-slug [_this slug]
    (persistence-interceptors/execute-persistence-operation
     :find-tenant-by-slug
     {:slug slug}
     (fn [{:keys [params]}]
       (let [slug (:slug params)
             query {:select [:*]
                    :from [:tenants]
                    :where [:and
                            [:= :slug slug]
                            [:is :deleted_at nil]]}
             result (db/execute-one! ctx query)]
         (db->tenant-entity ctx result)))
     ctx))

  (find-all-tenants [_this {:keys [limit offset include-deleted? status search]}]
    (persistence-interceptors/execute-persistence-operation
     :find-all-tenants
     {:limit (or limit 50) :offset (or offset 0) :include-deleted? include-deleted?
      :status status :search search}
     (fn [{:keys [params]}]
       (let [{:keys [limit offset include-deleted? status search]} params
             adapter (:adapter ctx)
             where   (cond-> [:and]
                       (not include-deleted?) (conj [:is :deleted_at nil])
                       status  (conj [:= :status (name status)])
                       search  (conj [:or (db-ports/like adapter :name :contains search)
                                      (db-ports/like adapter :slug :contains search)]))
             query (cond-> {:select [:*]
                            :from [:tenants]
                            :order-by [[:created_at :desc] [:id :asc]]
                            :limit limit
                            :offset offset}
                     (next where) (assoc :where where))
             records (db/execute-query! ctx query)]
         (mapv #(db->tenant-entity ctx %) records)))
     ctx))

  (create-tenant [_this tenant-entity]
    (persistence-interceptors/execute-persistence-operation
     :create-tenant
     {:tenant-id (:id tenant-entity) :slug (:slug tenant-entity)}
     (fn [_]
       (let [db-record (tenant-entity->db ctx tenant-entity)
             query {:insert-into :tenants
                    :values [db-record]}
             _ (db/execute-update! ctx query)]
         tenant-entity))
     ctx))

  (update-tenant [_this tenant-entity]
    ;; A deleted tenant takes its memberships with it (BOU-611; see
    ;; shell.user-foreign-keys). Keyed on deleted_at, which only delete sets.
    (persistence-interceptors/execute-persistence-operation
     :update-tenant
     {:tenant-id (:id tenant-entity)}
     (fn [_]
       (let [db-record (tenant-entity->db ctx tenant-entity)]
         (db/with-transaction [tx ctx]
           (db/execute-update! tx {:update :tenants
                                   :set    (select-keys db-record [:name :status :settings :updated_at :deleted_at])
                                   :where  [:= :id (:id db-record)]})
           (when (:deleted-at tenant-entity)
             (db/execute-update! tx {:delete-from :public.tenant_memberships
                                     :where       [:= :tenant_id (:id db-record)]})))
         tenant-entity))
     ctx))

  (delete-tenant [_this tenant-id]
    (persistence-interceptors/execute-persistence-operation
     :delete-tenant
     {:tenant-id tenant-id}
     (fn [{:keys [params]}]
       (let [tenant-id (:tenant-id params)
             query {:delete-from :tenants
                    :where [:= :id (type-conversion/uuid->string tenant-id)]}
             _ (db/execute-update! ctx query)]
         nil))
     ctx))

  (tenant-slug-exists? [_this slug]
    (persistence-interceptors/execute-persistence-operation
     :tenant-slug-exists?
     {:slug slug}
     (fn [{:keys [params]}]
       (let [slug (:slug params)
             query {:select [1]
                    :from [:tenants]
                    :where [:= :slug slug]}
             result (db/execute-one! ctx query)]
         (boolean result)))
     ctx))

  (create-tenant-schema [_this schema-name]
    (persistence-interceptors/execute-persistence-operation
     :create-tenant-schema
     {:schema-name schema-name}
     (fn [{:keys [params]}]
       (let [schema-name (:schema-name params)]
         (provisioning/provision-tenant! ctx {:schema-name schema-name})
         nil))
     ctx))

  (drop-tenant-schema [_this schema-name]
    (persistence-interceptors/execute-persistence-operation
     :drop-tenant-schema
     {:schema-name schema-name}
     (fn [{:keys [params]}]
       ;; Through provisioning: it refuses an unsafe name and forgets the schema,
       ;; whose stale entry let a cached tenant's request run on public (BOU-1135)
       (provisioning/deprovision-tenant! ctx {:schema-name (:schema-name params)})
       nil)
     ctx))

  ports/ITenantPurge
  (find-tenant-for-purge [_this tenant-id]
    (persistence-interceptors/execute-persistence-operation
     :find-tenant-for-purge
     {:tenant-id tenant-id}
     (fn [_]
       (db->tenant-entity ctx (db/execute-one! ctx {:select [:*] :from [:tenants]
                                                    :where  [:= :id (type-conversion/uuid->string tenant-id)]})))
     ctx))

  (purge-tenant! [_this tenant-id audit-entry]
    (persistence-interceptors/execute-persistence-operation
     :purge-tenant
     {:tenant-id tenant-id}
     (fn [_]
       (let [id (type-conversion/uuid->string tenant-id)]
         (db/with-transaction [tx ctx]
           (db/execute-update! tx {:delete-from :public.tenant_member_invites :where [:= :tenant_id id]})
           (db/execute-update! tx {:delete-from :public.tenant_memberships :where [:= :tenant_id id]})
           (db/execute-update! tx {:delete-from :tenants :where [:= :id id]})
           (db/execute-update! tx {:insert-into :public.tenant_audit_log
                                   :values      [(audit-persistence/entry->db audit-entry)]}))
         nil))
     ctx)))

(defn create-tenant-repository
  [ctx logger error-reporter]
  (->TenantRepository ctx logger error-reporter))
