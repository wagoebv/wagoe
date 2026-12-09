(ns shop.order.shell.order-item-repository-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.shell.order-item-persistence :as persistence]
            [shop.order.ports :as ports]
            [wagoe.platform.database :as db]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]
            [wagoe.platform.shell.database.migrations :as migrations])
  (:import [java.time Instant]
           [java.util UUID]))

(defn- with-database
  "Call `f` with a context on a fresh in-memory H2 database, migrated."
  [f]
  (let [ctx (db-factory/db-context {:adapter :h2
                                    :database-path (str "mem:" (UUID/randomUUID))
                                    :pool {:minimum-idle 1 :maximum-pool-size 2}})]
    (try
      (migrations/migrate-datasource! (:datasource ctx))
      (f ctx)
      (finally (db-factory/close-db-context! ctx)))))

(deftest ^:integration create-order-item-test
  (testing "the repository implements its persistence port"
    (is (satisfies? ports/IOrderItemRepository
                    (persistence/create-repository nil))))
  (testing "a order-item round-trips through the database"
    (with-database
      (fn [ctx]
        ;; The rows it refers to are not what this tests.
        (db/execute-ddl! ctx "SET REFERENTIAL_INTEGRITY FALSE")
        (let [repo    (persistence/create-repository ctx)
              fields  {:order-id (UUID/randomUUID)
                       :product-id (UUID/randomUUID)
                       :quantity 1
                       :unit-price 9.99M}
              created (ports/create-order-item-entity repo (assoc fields :id (UUID/randomUUID) :created-at (Instant/now)))]
          (is (= fields (select-keys created (keys fields))))
          (is (= created (ports/find-order-item-by-id repo (:id created)))))))))
