(ns wagoe.admin.shell.scoped-soft-delete-test
  "A soft-deleted record is outside the list, so the scoped service checks
   its scope on the record itself (BOU-1187)."
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.permissions :as permissions]
            [wagoe.admin.ports :as ports]
            [wagoe.admin.shell.scoped-service :as scoped]))

(def ^:private records
  {"in"  {:id "in" :domain-id 42 :deleted-at "2026-12-01"}
   "out" {:id "out" :domain-id 7 :deleted-at "2026-12-01"}})

(defn- inner [restored]
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify
    ports/IAdminService
    ports/ISoftDeleted
    (get-deleted-entity [_ _ id] (get records id))
    (restore-entity [_ _ id] (swap! restored conj id) (dissoc (get records id) :deleted-at))))

(def ^:private provider
  #_{:clj-kondo/ignore [:missing-protocol-method]}
  (reify ports/ISchemaProvider
    (get-entity-config [_ _] {:primary-key :id :scope {:domain-id :domain-id}
                              :fields {:id {:type :string} :domain-id {:type :int}}})))

(defn- user [rights]
  (permissions/with-access {:id (random-uuid)} {:mode :enforce :platform-admin? false :rights rights}))

(deftest ^:unit ^:security a-deleted-record-is-read-and-restored-only-inside-the-scopes
  (let [restored (atom [])
        reader   (scoped/for-user (inner restored) provider
                                  (user [{:permission :admin.orders/read :scope {:domain-id #{42}}}]))
        editor   (scoped/for-user (inner restored) provider
                                  (user [{:permission :admin.orders/read :scope {:domain-id #{42}}}
                                         {:permission :admin.orders/write :scope {:domain-id #{42}}}]))]
    (testing "read: inside found, outside nil as if missing"
      (is (= "in" (:id (ports/get-deleted-entity reader :orders "in"))))
      (is (nil? (ports/get-deleted-entity reader :orders "out"))))
    (testing "restore needs write in the record's scope"
      (is (nil? (ports/restore-entity reader :orders "in")) "no write")
      (is (nil? (ports/restore-entity editor :orders "out")) "outside")
      (is (= [] @restored))
      (is (= "in" (:id (ports/restore-entity editor :orders "in"))))
      (is (= ["in"] @restored)))
    (testing "an inner service without the port has no deleted records"
      (let [plain (reify ports/IAdminService)
            svc   (scoped/for-user plain provider (user [{:permission :admin.orders/write :scope {:domain-id #{42}}}]))]
        (is (nil? (ports/get-deleted-entity svc :orders "in")))
        (is (nil? (ports/restore-entity svc :orders "in")))))))

(deftest ^:unit ^:security a-tenant-bound-admin-reaches-only-its-tenants-deleted-records
  (let [restored (atom [])
        rows     {"a" {:id "a" :tenant-id "A" :deleted-at "2026-12-01"}
                  "b" {:id "b" :tenant-id "B" :deleted-at "2026-12-01"}}
        inner    (reify
          ports/IAdminService
          ports/ISoftDeleted
          (get-deleted-entity [_ _ id] (get rows id))
          (restore-entity [_ _ id] (swap! restored conj id) (get rows id)))
        tenants  #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify ports/ISchemaProvider
          (get-entity-config [_ _] {:primary-key :id :scope {:tenant-id :tenant-id}
                                    :fields {:id {:type :string} :tenant-id {:type :string}}}))
        svc      (scoped/->ScopedAdminService inner tenants {:id (random-uuid) :role :admin
                                                             ::scoped/tenant-id "A"})]
    (is (= "a" (:id (ports/get-deleted-entity svc :members "a"))))
    (is (nil? (ports/get-deleted-entity svc :members "b")) "another tenant's is missing")
    (is (nil? (ports/restore-entity svc :members "b")))
    (is (= [] @restored))
    (is (= "a" (:id (ports/restore-entity svc :members "a"))))))
