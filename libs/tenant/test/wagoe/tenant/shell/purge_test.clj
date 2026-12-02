(ns wagoe.tenant.shell.purge-test
  "A tenant deleted for good, on H2 and PostgreSQL (BOU-1135)."
  (:require [clojure.test :refer [deftest is testing]]
            [support.embedded-pg :as epg]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as factory]
            [wagoe.tenant.ports :as ports]
            [wagoe.tenant.shell.audit-persistence :as audit-persistence]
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

(deftest ^:integration ^:security a-tenant-is-deleted-for-good-and-its-neighbour-is-not
  (each-backend
   (fn [label ctx {:keys [tenants memberships invites audit] :as repos}]
     (let [acme   (seed! repos "acme")
           other  (seed! repos "other")
           actor  {:actor-id (random-uuid) :actor-email "admin@example.com"}]
       (when (= "postgresql" label)
         (ports/create-tenant-schema tenants "tenant_acme")
         (is (schema? ctx "tenant_acme") "there to be dropped"))
       (sut/purge-tenant! {:tenant-repository tenants} (:id acme) actor)
       (is (nil? (ports/find-tenant-by-id tenants (:id acme))))
       (is (empty? (ports/find-memberships-by-tenant memberships (:id acme) {})))
       (is (empty? (ports/find-invites-by-tenant invites (:id acme) {})) "the invitees' emails go too")
       (is (= [[:tenant-deleted (:actor-id actor) "admin@example.com"]]
              (map (juxt :action :actor-id :actor-email) (ports/find-tenant-audit audit (:id acme) {})))
           "the audit log keeps who deleted it")
       (when (= "postgresql" label)
         (is (not (schema? ctx "tenant_acme")) "its schema is dropped"))
       (testing "another tenant keeps everything"
         (is (some? (ports/find-tenant-by-id tenants (:id other))))
         (is (= 1 (count (ports/find-memberships-by-tenant memberships (:id other) {}))))
         (is (= 1 (count (ports/find-invites-by-tenant invites (:id other) {})))))))))

(deftest ^:integration an-unknown-tenant-is-not-found
  (each-backend
   (fn [_ _ {:keys [tenants]}]
     (is (= :not-found (try (sut/purge-tenant! {:tenant-repository tenants} (random-uuid) {}) nil
                            (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))))

(deftest ^:unit a-repository-that-cannot-purge-is-a-configuration-error
  (is (= :configuration-error
         (try (sut/purge-tenant! {:tenant-repository (reify ports/ITenantRepository)} (random-uuid) {}) nil
              (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))))
