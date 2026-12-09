(ns shop.order.shell.order-repository-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.shell.persistence :as persistence]
            [shop.order.ports :as ports]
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

(deftest ^:integration create-order-test
  (testing "the repository implements its persistence port"
    (is (satisfies? ports/IOrderRepository
                    (persistence/create-repository nil))))
  (testing "a order round-trips through the database"
    (with-database
      (fn [ctx]
        (let [repo    (persistence/create-repository ctx)
              fields  {:number "Test"
                       :customer-email "test@example.com"
                       :total 9.99M
                       :status :placed}
              created (ports/create repo (assoc fields :id (UUID/randomUUID) :created-at (Instant/now)))]
          (is (= fields (select-keys created (keys fields))))
          (is (= created (ports/find-by-id repo (:id created)))))))))
