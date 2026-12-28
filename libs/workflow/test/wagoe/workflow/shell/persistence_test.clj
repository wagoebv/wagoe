(ns wagoe.workflow.shell.persistence-test
  "Integration tests for WorkflowStore persistence layer.

   Runs on the engine WAGOE_TEST_DB names (H2 by default) to verify all
   IWorkflowStore operations against a real JDBC datasource:
   - save-instance! / find-instance / find-instance-by-entity
   - update-instance-state!
   - save-audit-entry! / find-audit-log"
  (:require [clojure.test :refer [deftest testing is use-fixtures]]
            [wagoe.workflow.ports :as ports]
            [wagoe.workflow.shell.persistence :as persistence]
            [wagoe.workflow.shell.admin-adapter :as admin-adapter]
            [wagoe.workflow.shell.registry :as registry]
            [wagoe.workflow.shell.service :as service]
            [wagoe.platform.ports.admin :as admin-ports]
            [wagoe.platform.shell.database.migrations :as mig]
            [clojure.string :as str]
            [migratus.core :as migratus]
            [next.jdbc :as jdbc]
            [support.test-db :as test-db])
  (:import [java.util UUID]
           [java.time Instant]))

;; =============================================================================
;; Test database setup
;; =============================================================================

(def ^:private test-store (atom nil))

(defn- db-fixture [test-fn]
  (test-db/with-db "workflow"
    (fn [{:keys [datasource]}]
      ;; The shipped migrations, not a copy of their DDL.
      (migratus/migrate (mig/migratus-config datasource
                                             (filterv #(str/includes? % "workflow")
                                                      (mig/discover-migration-dirs))))
      (reset! test-store (persistence/create-workflow-store datasource))
      (try (test-fn)
           (finally (reset! test-store nil))))))

(use-fixtures :each db-fixture)

;; =============================================================================
;; Test data helpers
;; =============================================================================

(defn- make-instance
  ([]
   (make-instance {}))
  ([overrides]
   (let [now (Instant/now)]
     (merge {:id            (UUID/randomUUID)
             :workflow-id   :order-workflow
             :entity-type   :order
             :entity-id     (UUID/randomUUID)
             :current-state :pending
             :created-at    now
             :updated-at    now}
            overrides))))

(defn- make-audit-entry [instance]
  {:id          (UUID/randomUUID)
   :instance-id (:id instance)
   :workflow-id (:workflow-id instance)
   :entity-type (:entity-type instance)
   :entity-id   (:entity-id instance)
   :transition  :paid
   :from-state  :pending
   :to-state    :paid
   :actor-roles [:admin]
   :occurred-at (Instant/now)})

;; =============================================================================
;; save-instance! / find-instance
;; =============================================================================

(deftest ^:integration save-and-find-instance-test
  (testing "saves and retrieves a workflow instance"
    (let [inst    (make-instance)
          saved   (ports/save-instance! @test-store inst)
          found   (ports/find-instance @test-store (:id inst))]

      (is (= (:id inst) (:id saved)))
      (is (= (:workflow-id inst) (:workflow-id found)))
      (is (= (:entity-type inst) (:entity-type found)))
      (is (= (:entity-id inst) (:entity-id found)))
      (is (= :pending (:current-state found)))
      (is (inst? (:created-at found)))
      (is (inst? (:updated-at found)))))

  (testing "returns nil for unknown instance"
    (is (nil? (ports/find-instance @test-store (UUID/randomUUID)))))

  (testing "saves instance with metadata"
    (let [inst  (make-instance {:metadata {:priority :high :region "eu"}})
          _     (ports/save-instance! @test-store inst)
          found (ports/find-instance @test-store (:id inst))]

      (is (= :high (get-in found [:metadata :priority])))
      (is (= "eu"  (get-in found [:metadata :region]))))))

;; =============================================================================
;; find-instance-by-entity
;; =============================================================================

(deftest ^:integration find-instance-by-entity-test
  (testing "finds instance by entity-type and entity-id"
    (let [entity-id (UUID/randomUUID)
          inst      (make-instance {:entity-type :order :entity-id entity-id})
          _         (ports/save-instance! @test-store inst)
          found     (ports/find-instance-by-entity @test-store :order entity-id)]

      (is (some? found))
      (is (= (:id inst) (:id found)))
      (is (= entity-id (:entity-id found)))))

  (testing "returns nil when entity has no instance"
    (is (nil? (ports/find-instance-by-entity @test-store :order (UUID/randomUUID))))))

;; =============================================================================
;; update-instance-state!
;; =============================================================================

(deftest ^:integration update-instance-state-test
  (testing "updates current-state and returns refreshed instance"
    (let [inst    (make-instance {:current-state :pending})
          _       (ports/save-instance! @test-store inst)
          updated (ports/update-instance-state! @test-store (:id inst) :paid)]

      (is (= :paid (:current-state updated)))
      (is (inst? (:updated-at updated)))))

  (testing "persisted state change is visible on subsequent find"
    (let [inst (make-instance {:current-state :pending})
          _    (ports/save-instance! @test-store inst)
          _    (ports/update-instance-state! @test-store (:id inst) :shipped)
          re-fetched (ports/find-instance @test-store (:id inst))]

      (is (= :shipped (:current-state re-fetched))))))

;; =============================================================================
;; save-audit-entry! / find-audit-log
;; =============================================================================

(deftest ^:integration save-and-find-audit-entry-test
  (testing "saves an audit entry and retrieves it via find-audit-log"
    (let [inst  (make-instance)
          _     (ports/save-instance! @test-store inst)
          entry (make-audit-entry inst)
          saved (ports/save-audit-entry! @test-store entry)
          log   (ports/find-audit-log @test-store (:id inst))]

      (is (= (:id entry) (:id saved)))
      (is (= 1 (count log)))
      (let [e (first log)]
        (is (= (:id inst)      (:instance-id e)))
        (is (= :pending        (:from-state e)))
        (is (= :paid           (:to-state e)))
        (is (= :paid           (:transition e)))
        (is (= [:admin]        (:actor-roles e)))
        (is (inst?             (:occurred-at e))))))

  (testing "returns empty vector when no audit entries exist"
    (let [inst (make-instance)
          _    (ports/save-instance! @test-store inst)]
      (is (empty? (ports/find-audit-log @test-store (:id inst))))))

  (testing "audit entries are ordered chronologically"
    (let [inst  (make-instance)
          _     (ports/save-instance! @test-store inst)
          now   (Instant/now)
          e1    (assoc (make-audit-entry inst)
                       :id (UUID/randomUUID)
                       :from-state :pending :to-state :paid
                       :occurred-at now)
          e2    (assoc (make-audit-entry inst)
                       :id (UUID/randomUUID)
                       :from-state :paid :to-state :shipped
                       :occurred-at (.plusSeconds now 10))
          _     (ports/save-audit-entry! @test-store e1)
          _     (ports/save-audit-entry! @test-store e2)
          log   (ports/find-audit-log @test-store (:id inst))]

      (is (= 2 (count log)))
      (is (= :pending (:from-state (first log))))
      (is (= :paid    (:from-state (second log))))))

  (testing "saves audit entry with optional actor-id and context"
    (let [actor-id (UUID/randomUUID)
          inst     (make-instance)
          _        (ports/save-instance! @test-store inst)
          entry    (assoc (make-audit-entry inst)
                          :actor-id actor-id
                          :context {:reason "payment-received" :amount 99.99})
          _        (ports/save-audit-entry! @test-store entry)
          found    (first (ports/find-audit-log @test-store (:id inst)))]

      (is (= actor-id (:actor-id found)))
      (is (= "payment-received" (get-in found [:context :reason]))))))

;; =============================================================================
;; list-instances
;; =============================================================================

(deftest ^:integration list-instances-test
  (testing "returns all instances when no filters applied"
    (dotimes [_ 3]
      (ports/save-instance! @test-store (make-instance)))
    (let [result (ports/list-instances @test-store {})]
      (is (= 3 (count result)))
      (is (every? #(= :order-workflow (:workflow-id %)) result))))

  (testing "filters by workflow-id"
    (let [other (make-instance {:workflow-id :invoice-workflow})
          _     (ports/save-instance! @test-store other)
          result (ports/list-instances @test-store {:workflow-id :order-workflow})]
      (is (every? #(= :order-workflow (:workflow-id %)) result))))

  (testing "filters by entity-type"
    (let [inv (make-instance {:entity-type :invoice})
          _   (ports/save-instance! @test-store inv)
          result (ports/list-instances @test-store {:entity-type :order})]
      (is (every? #(= :order (:entity-type %)) result))))

  (testing "filters by entity-id (BOU-581)"
    (let [inst   (make-instance)
          _      (ports/save-instance! @test-store inst)
          result (ports/list-instances @test-store {:entity-type (:entity-type inst)
                                                    :entity-id   (:entity-id inst)})]
      (is (= [(:id inst)] (mapv :id result)))))

  (testing "filters by current-state"
    (let [inst (make-instance {:current-state :shipped})
          _    (ports/save-instance! @test-store inst)
          result (ports/list-instances @test-store {:current-state :shipped})]
      (is (= 1 (count result)))
      (is (= :shipped (:current-state (first result))))))

  (testing "respects limit and offset"
    (let [all (ports/list-instances @test-store {})
          page1 (ports/list-instances @test-store {:limit 2 :offset 0})
          page2 (ports/list-instances @test-store {:limit 2 :offset 2})]
      (is (>= (count all) 2))
      (is (= 2 (count page1)))
      (is (not= (:id (first page1)) (:id (first page2))))))

  (testing "sorts by a column it is asked for, either way; ignores one it does not know"
    (let [states #(mapv :current-state (ports/list-instances @test-store %))]
      (is (= (sort (states {})) (states {:sort :current-state})))
      (is (= (reverse (sort (states {}))) (states {:sort :current-state :dir :desc})))
      (is (= (states {}) (states {:sort :id}))))))

;; =============================================================================
;; delete-instance! and the admin's port (BOU-563)
;; =============================================================================

(deftest ^:integration delete-instance-removes-it-and-its-audit-log
  (let [inst  (make-instance)
        other (make-instance)]
    (ports/save-instance! @test-store inst)
    (ports/save-instance! @test-store other)
    (ports/save-audit-entry! @test-store (make-audit-entry inst))
    (is (true? (ports/delete-instance! @test-store (:id inst))))
    (is (nil? (ports/find-instance @test-store (:id inst))))
    (is (empty? (ports/find-audit-log @test-store (:id inst))))
    (is (some? (ports/find-instance @test-store (:id other))) "another instance is untouched")
    (is (false? (ports/delete-instance! @test-store (:id inst))) "a second delete finds nothing")))

(deftest ^:integration the-admin-reads-and-removes-an-entitys-workflows
  (let [entity-id (UUID/randomUUID)
        inst      (make-instance {:entity-type :invoice :entity-id entity-id :current-state :delivered})
        ;; Another workflow: one entity has one instance of each (BOU-581).
        older     (make-instance {:entity-type :invoice :entity-id entity-id :workflow-id :refund-workflow
                                  :created-at (.minusSeconds (Instant/now) 60)})
        port      (admin-adapter/create-entity-workflows @test-store)]
    (ports/save-instance! @test-store older)
    (ports/save-instance! @test-store inst)
    (ports/save-audit-entry! @test-store (make-audit-entry inst))
    (testing "the latest instance, keyed by entity id"
      (is (= {entity-id {:instance-id (:id inst) :workflow-id :order-workflow :state :delivered}}
             (admin-ports/entity-workflows port :invoice [entity-id (UUID/randomUUID)]))))
    (testing "every instance of the entity is removed"
      (is (= 2 (admin-ports/remove-entity-workflows! port nil :invoice entity-id)))
      (is (nil? (ports/find-instance-by-entity @test-store :invoice entity-id))))))

(deftest ^:integration the-admin-reads-a-page-of-workflows-in-one-query
  (let [ids    (vec (repeatedly 4 #(UUID/randomUUID)))
        now    (Instant/now)
        save!  (fn [id state overrides]
                 (:id (ports/save-instance! @test-store (make-instance (merge {:entity-type :app/invoice :entity-id id
                                                                               :current-state state} overrides)))))
        ;; The newest saved first, so the order of the rows can't hide a missing sort
        newest (save! (ids 0) :paid {:created-at now})
        _      (save! (ids 0) :old {:created-at (.minusSeconds now 60) :workflow-id :refund-workflow})
        bare   (save! (ids 1) :queued {:entity-type :invoice})
        _      (save! (ids 2) :other {:entity-type :parcel})
        want   {(ids 0) {:instance-id newest :workflow-id :order-workflow :state :paid}
                (ids 1) {:instance-id bare :workflow-id :order-workflow :state :queued}}
        reads  (atom 0)
        counted (fn [f] (fn [& args] (swap! reads inc) (apply f args)))
        port   (admin-adapter/create-entity-workflows @test-store)]
    (with-redefs [jdbc/execute! (counted jdbc/execute!)
                  jdbc/execute-one! (counted jdbc/execute-one!)]
      (is (= want (admin-ports/entity-workflows port :app/invoice ids)))
      (is (= 1 @reads))
      (is (= {} (admin-ports/entity-workflows port :app/invoice [])))
      (is (= 1 @reads) "no ids, no query"))
    (testing "one timestamp, three workflows: the one find-instance-by-entity picks"
      (let [id (UUID/randomUUID)]
        (doseq [workflow [:a :b :c]]
          (save! id workflow {:workflow-id workflow :created-at now}))
        (is (= (:id (ports/find-instance-by-entity @test-store :app/invoice id))
               (get-in (admin-ports/entity-workflows port :app/invoice [id]) [id :instance-id])))))
    (testing "an app's own store is read through the port, with the same answer"
      (let [own #_{:clj-kondo/ignore [:missing-protocol-method]}
            (reify ports/IWorkflowStore
              (find-instance-by-entity [_ entity-type id]
                (ports/find-instance-by-entity @test-store entity-type id)))]
        (is (= want (admin-ports/entity-workflows (admin-adapter/create-entity-workflows own) :app/invoice ids)))))))

;; =============================================================================
;; A namespaced workflow id (BOU-1156)
;; =============================================================================

(def ^:private invoice-def
  {:id            :app/invoice-workflow
   :initial-state :queued
   :states        #{:queued :charged}
   :transitions   [{:from :queued :to :charged}]})

(def ^:private shipping-def
  {:id            :app/shipping
   :initial-state :ship/ready
   :states        #{:ship/ready :ship/sent}
   :transitions   [{:from :ship/ready :to :ship/sent}]})

(defn- with-definitions [f]
  (registry/clear-registry!)
  (run! registry/register-workflow! [invoice-def shipping-def])
  (try (f (service/create-workflow-service @test-store (registry/create-workflow-registry)))
       (finally (registry/clear-registry!))))

(deftest ^:integration a-namespaced-workflow-id-survives-the-store
  (with-definitions
    (fn [svc]
      (let [entity (UUID/randomUUID)
            {:keys [id]} (ports/start-workflow! svc {:workflow-id :app/invoice-workflow
                                                     :entity-type :app/invoice
                                                     :entity-id   entity})]
        (testing "start, load and transition"
          (is (= [:app/invoice-workflow :app/invoice]
                 ((juxt :workflow-id :entity-type) (ports/find-instance @test-store id))))
          (is (:success? (ports/transition! svc {:instance-id id :transition :charged :actor-roles []})))
          (is (= :charged (:current-state (ports/find-instance @test-store id)))))
        (testing "the audit log keeps the namespace"
          (is (= [[:app/invoice-workflow :app/invoice]]
                 (map (juxt :workflow-id :entity-type) (ports/find-audit-log @test-store id)))))
        (testing "lists and finds by the namespaced values"
          (is (= [id] (map :id (ports/list-instances @test-store {:workflow-id :app/invoice-workflow
                                                                  :entity-type :app/invoice}))))
          (is (= id (:id (ports/find-instance-by-entity @test-store :app/invoice entity)))))))))

(deftest ^:integration namespaced-states-survive-the-store
  (with-definitions
    (fn [svc]
      (let [{:keys [id]} (ports/start-workflow! svc {:workflow-id :app/shipping :entity-type :parcel
                                                     :entity-id (UUID/randomUUID)})]
        (is (:success? (ports/transition! svc {:instance-id id :transition :ship/sent :actor-roles []})))
        (is (= [id] (map :id (ports/list-instances @test-store {:current-state :ship/sent}))))
        (is (= [[:ship/ready :ship/sent]] (map (juxt :from-state :to-state) (ports/find-audit-log @test-store id))))))))

(deftest ^:integration a-row-stored-with-the-bare-name-still-resolves
  (with-definitions
    (fn [svc]
      (let [entity (UUID/randomUUID)
            old    (make-instance {:workflow-id :invoice-workflow :entity-type :invoice
                                   :entity-id entity :current-state :queued})]
        (ports/save-instance! @test-store old)
        (ports/save-audit-entry! @test-store (make-audit-entry old))
        (testing "listed, found and started again without a second instance"
          (is (= [(:id old)] (map :id (ports/list-instances @test-store {:workflow-id :app/invoice-workflow}))))
          (is (= (:id old) (:id (ports/find-instance-by-entity @test-store :app/invoice entity))))
          (is (= (:id old) (:id (ports/start-workflow! svc {:workflow-id :app/invoice-workflow
                                                            :entity-type :app/invoice
                                                            :entity-id   entity}))))
          (is (= 1 (count (ports/list-instances @test-store {:entity-id entity})))))
        (testing "transitioned"
          (is (:success? (ports/transition! svc {:instance-id (:id old) :transition :charged :actor-roles []})))
          (is (= :charged (:current-state (ports/find-instance @test-store (:id old))))))
        (testing "removed with its audit log by the namespaced entity type"
          (is (= 1 (persistence/delete-entity-instances! (:datasource @test-store) :app/invoice entity)))
          (is (nil? (ports/find-instance @test-store (:id old))))
          (is (empty? (ports/find-audit-log @test-store (:id old)))))))))

(deftest ^:unit a-bare-name-finds-only-a-single-namespaced-definition
  (registry/clear-registry!)
  (try
    (registry/register-workflow! invoice-def)
    (is (= invoice-def (registry/get-workflow :invoice-workflow)))
    (registry/register-workflow! (assoc invoice-def :id :other/invoice-workflow))
    (is (nil? (registry/get-workflow :invoice-workflow)) "two of that name: neither is guessed")
    (finally (registry/clear-registry!))))
