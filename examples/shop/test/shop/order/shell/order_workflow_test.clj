(ns shop.order.shell.order-workflow-test
  (:require [clojure.test :refer [deftest testing is]]
            [integrant.core :as ig]
            [shop.order.shell.persistence :as persistence]
            [shop.order.shell.service :as service]
            [shop.order.ports :as ports]
            [shop.order.shell.order-workflow :as order-workflow]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]
            [wagoe.platform.shell.database.migrations :as migrations]
            [wagoe.workflow.core.transitions :as transitions]
            [wagoe.workflow.shell.module-wiring])
  (:import [java.util UUID]))

(defn- allowed? [from to]
  (:allowed? (transitions/can-transition? order-workflow/definition from to nil nil nil)))

(deftest ^:unit the-status-only-moves-forward
  (is (allowed? :placed :paid))
  (is (allowed? :paid :shipped))
  (is (allowed? :shipped :delivered))
  (is (not (allowed? :placed :shipped)) "no skipping")
  (is (not (allowed? :paid :placed)) "no going back"))

(defn- with-service
  "Call `f` with the order service on a fresh H2 database, its workflow installed."
  [f]
  (let [ctx (db-factory/db-context {:adapter :h2
                                    :database-path (str "mem:" (UUID/randomUUID))
                                    :pool {:minimum-idle 1 :maximum-pool-size 2}})]
    (try
      (migrations/migrate-datasource! (:datasource ctx))
      (ig/init-key :wagoe/workflow-db-schema {:ctx ctx})
      (let [component  (ig/init-key :wagoe/workflow {:db-ctx ctx :db-schema {} :guard-registry {}})
            repository (persistence/create-repository ctx)]
        (f (service/create-service repository (order-workflow/install! component repository nil))))
      (finally (db-factory/close-db-context! ctx)))))

(deftest ^:integration the-status-follows-the-workflow
  (with-service
    (fn [svc]
      (let [created (ports/create-order svc {:number "Test"
                                    :customer-email "test@example.com"
                                    :total 9.99M})
            move    #(ports/transition-order svc (:id created) % {:role :user})]
        (is (= :placed (:status created)))
        (testing "a move the workflow does not make is refused, and the status stays"
          (is (false? (:success? (move :placed))))
          (is (= :placed (:status (ports/get-order svc (:id created))))))
        (testing "each step forward moves the status with it"
          (is (= :paid (:status (:order (move :paid)))))
          (is (= :shipped (:status (:order (move :shipped)))))
          (is (= :delivered (:status (:order (move :delivered))))))))))
