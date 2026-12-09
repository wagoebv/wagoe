(ns shop.order.shell.order-item-service-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.shell.order-item-service :as service]
            [shop.order.ports :as ports]))

(deftest ^:unit create-order-item-test
  (testing "creates order-item via service"
    (let [mock-repo (reify ports/IOrderItemRepository
                      (create-order-item-entity [_ entity] entity)
                      (find-order-item-by-id [_ _id] nil)
                      (find-all-order-items [_ _opts] [])
                      (update-order-item-entity [_ entity] entity)
                      (delete-order-item-entity [_ _id] nil)
                      (transact-order-items [_ f] (f))
                      (count-order-items-by-order [_ _id] 0)
                      (find-order-items-by-order-ids [_ _ids] []))
          svc (service/create-service mock-repo)
          result (ports/create-order-item svc {:name "Test"})]
      (is (some? result)))))
