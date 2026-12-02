(ns wagoe.tenant.shell.purge-test
  "A tenant deleted for good, on H2 and PostgreSQL (BOU-1135)."
  (:require [clojure.test :refer [deftest is testing]]
            [support.embedded-pg :as epg]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as factory]
            [wagoe.tenant.core.tenant :as tenant-core]
            [wagoe.tenant.ports :as ports]
            [wagoe.tenant.shell.audit-persistence :as audit-persistence]
            [wagoe.tenant.shell.provisioning :as provisioning]
            [wagoe.tenant.shell.invite-persistence :as invite-persistence]
            [wagoe.tenant.shell.membership-persistence :as membership-persistence]
            [wagoe.tenant.shell.persistence :as tenant-persistence]
            [wagoe.tenant.shell.purge :as sut])
  (:import [java.time Instant]
           [java.time.temporal ChronoUnit]))

(defn- backends []
  [["h2" (fn []
           (let [ctx (factory/db-context
                      (factory/h2-config (str "mem:tenant_purge_" (System/nanoTime) ";DB_CLOSE_DELAY=-1")))]
             [ctx #(factory/close-db-context! ctx)]))]
   ["postgresql" (fn []
                   (let [pg  (epg/start!)
                         ctx (epg/db-context pg)]
                     [ctx (fn []
                            (factory/close-db-context! ctx)
                            (epg/stop! pg))]))]])

(defn- each-backend [f]
  (doseq [[label open] (backends)]
    (testing label
      (let [[ctx close!] (open)]
        (try
          (tenant-persistence/initialize-tenant-schema! ctx)
          (f label ctx {:audit       (audit-persistence/create-tenant-audit-repository ctx)
                        :tenants     (tenant-persistence/create-tenant-repository ctx nil nil)
                        :memberships (membership-persistence/create-membership-repository ctx nil nil)
                        :invites     (invite-persistence/create-invite-repository ctx nil nil)})
          (finally (close!)))))))

(defn- seed! [{:keys [tenants memberships invites]} slug]
  (let [now    (.truncatedTo (Instant/now) ChronoUnit/MILLIS)
        tenant (ports/create-tenant tenants {:id (random-uuid) :slug slug :name slug
                                             :schema-name (str "tenant_" slug) :status :active :created-at now})]
    (ports/create-membership memberships {:id (random-uuid) :tenant-id (:id tenant) :user-id (random-uuid)
                                          :role :member :status :active :invited-at now :created-at now})
    (ports/create-invite invites {:id (random-uuid) :tenant-id (:id tenant) :email (str "new@" slug ".example")
                                  :role :member :status :pending :token-hash (apply str (repeat 64 (first slug)))
                                  :expires-at (.plus now 7 ChronoUnit/DAYS) :created-at now})
    tenant))

(defn- schema? [ctx schema]
  (some? (db/execute-one! ctx {:select [:schema_name] :from [:information_schema.schemata]
                               :where  [:= [:lower :schema_name] schema]})))

(defn- soft-delete! [tenants tenant]
  (ports/update-tenant tenants (tenant-core/prepare-tenant-deletion tenant (Instant/now))))

(defn- error-type [f]
  (try (f) nil (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))

(deftest ^:integration ^:security a-tenant-is-deleted-for-good-and-its-neighbour-is-not
  (each-backend
   (fn [label ctx {:keys [tenants memberships invites audit] :as repos}]
     (let [acme   (seed! repos "acme")
           other  (seed! repos "other")
           actor  {:actor-id (random-uuid) :actor-email "admin@example.com"
                   :ip-address "10.0.0.1" :user-agent "test"}]
       (when (= "postgresql" label)
         (ports/create-tenant-schema tenants "tenant_acme")
         (is (provisioning/known-schema? ctx ctx "tenant_acme") "there to be dropped, and cached as known"))
       (soft-delete! tenants acme)
       (sut/purge-tenant! {:tenant-repository tenants} (:id acme) actor)
       (is (nil? (ports/find-tenant-for-purge tenants (:id acme))) "the row is gone, not only soft-deleted")
       (is (empty? (ports/find-memberships-by-tenant memberships (:id acme) {})))
       (is (empty? (ports/find-invites-by-tenant invites (:id acme) {})) "the invitees' emails go too")
       (is (= [[:tenant-purged (:id acme) (:actor-id actor) "admin@example.com" "10.0.0.1" "test"]]
              (map (juxt :action :tenant-id :actor-id :actor-email :ip-address :user-agent)
                   (ports/find-tenant-audit audit (:id acme) {})))
           "the audit log keeps who deleted it")
       (when (= "postgresql" label)
         (is (not (schema? ctx "tenant_acme")) "its schema is dropped")
         (is (= :schema-not-found (error-type #(provisioning/call-in-schema ctx "tenant_acme" (fn [_] :ran))))
             "a request for the cached tenant does not run on public (BOU-988)"))
       (testing "another tenant keeps everything"
         (is (some? (ports/find-tenant-by-id tenants (:id other))))
         (is (= 1 (count (ports/find-memberships-by-tenant memberships (:id other) {}))))
         (is (= 1 (count (ports/find-invites-by-tenant invites (:id other) {})))))))))

(deftest ^:integration ^:security a-live-tenant-is-not-purged
  (each-backend
   (fn [_ _ {:keys [tenants memberships] :as repos}]
     (let [acme (seed! repos "acme")]
       (is (= :conflict (error-type #(sut/purge-tenant! {:tenant-repository tenants} (:id acme) {}))))
       (is (some? (ports/find-tenant-by-id tenants (:id acme))))
       (is (= 1 (count (ports/find-memberships-by-tenant memberships (:id acme) {}))))))))

(deftest ^:integration a-failed-purge-deletes-nothing
  ;; The audit row cannot be written without an id: the deletes before it roll back.
  (each-backend
   (fn [_ _ {:keys [tenants memberships invites] :as repos}]
     (let [acme (seed! repos "acme")]
       (is (thrown? Exception (ports/purge-tenant! tenants (:id acme) {:id nil :tenant-id (:id acme)
                                                                       :action :tenant-purged
                                                                       :created-at (Instant/now)})))
       (is (some? (ports/find-tenant-by-id tenants (:id acme))))
       (is (= 1 (count (ports/find-memberships-by-tenant memberships (:id acme) {}))))
       (is (= 1 (count (ports/find-invites-by-tenant invites (:id acme) {}))))))))

(defn- recording-repo
  "A repository of one soft-deleted tenant with `schema`, recording its calls;
   its drop runs `drop!`."
  [calls schema drop!]
  (reify
    ports/ITenantRepository
    (find-tenant-by-id [_ _])
    (find-tenant-by-slug [_ _])
    (find-all-tenants [_ _])
    (create-tenant [_ _])
    (update-tenant [_ _])
    (delete-tenant [_ _])
    (tenant-slug-exists? [_ _])
    (create-tenant-schema [_ _])
    (drop-tenant-schema [_ s] (swap! calls conj [:drop s]) (drop!))
    ports/ITenantPurge
    (find-tenant-for-purge [_ id] {:id id :schema-name schema :status :deleted :deleted-at (Instant/now)})
    (purge-tenant! [_ _ _] (swap! calls conj [:rows]))))

(deftest ^:unit ^:security the-schema-goes-before-the-rows
  ;; Rows deleted beside a schema left behind free the slug onto the old data.
  (let [calls (atom [])]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"lock timeout"
                          (sut/purge-tenant! {:tenant-repository (recording-repo calls "tenant_acme"
                                                                                 #(throw (ex-info "lock timeout" {})))}
                                             (random-uuid) {})))
    (is (= [[:drop "tenant_acme"]] @calls) "a failed drop leaves the rows"))
  (let [calls (atom [])]
    (sut/purge-tenant! {:tenant-repository (recording-repo calls "tenant_acme" (constantly nil))} (random-uuid) {})
    (is (= [[:drop "tenant_acme"] [:rows]] @calls)))
  (let [calls (atom [])]
    (sut/purge-tenant! {:tenant-repository (recording-repo calls nil (constantly nil))} (random-uuid) {})
    (is (= [[:rows]] @calls) "a tenant without a schema has none to drop")))

(deftest ^:integration ^:security a-dropped-schema-is-forgotten-even-if-already-gone
  ;; A stale known-schemas entry let a request run on public (BOU-988, BOU-1135).
  (let [pg  (epg/start!)
        ctx (epg/db-context pg)]
    (try
      (tenant-persistence/initialize-tenant-schema! ctx)
      (let [tenants (tenant-persistence/create-tenant-repository ctx nil nil)]
        (ports/create-tenant-schema tenants "tenant_gone")
        (is (provisioning/known-schema? ctx ctx "tenant_gone"))
        ;; Gone behind the cache's back, as on another node
        (db/execute-ddl! ctx "DROP SCHEMA tenant_gone CASCADE")
        (ports/drop-tenant-schema tenants "tenant_gone")
        (is (= :schema-not-found (error-type #(provisioning/call-in-schema ctx "tenant_gone" (fn [_] :ran))))))
      (finally
        (factory/close-db-context! ctx)
        (epg/stop! pg)))))

(deftest ^:integration an-unknown-tenant-is-not-found
  (each-backend
   (fn [_ _ {:keys [tenants]}]
     (is (= :not-found (error-type #(sut/purge-tenant! {:tenant-repository tenants} (random-uuid) {})))))))

(deftest ^:unit a-repository-that-cannot-purge-is-a-configuration-error
  (is (= :configuration-error
         (error-type #(sut/purge-tenant! {:tenant-repository (reify ports/ITenantRepository)} (random-uuid) {})))))
