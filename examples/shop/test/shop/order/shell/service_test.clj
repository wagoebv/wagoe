(ns shop.order.shell.service-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.shell.service :as service]
            [shop.order.ports :as ports]))

(deftest ^:unit create-order-test
  (testing "creates order via service"
    (let [mock-repo (reify ports/IOrderRepository
                      (create [_ entity] entity)
                      (find-by-id [_ _id] nil)
                      (find-all [_ _opts] [])
                      (update-entity [_ entity] entity)
                      (delete [_ _id] nil)
                      (transact [_ f] (f)))
          started (atom [])
          workflow (reify ports/IOrderWorkflow
                     (start-order-workflow! [_ id] (swap! started conj id))
                     (order-workflow-state [_ _id] nil)
                     (order-workflow-instance [_ _id] nil)
                     (remove-order-workflow! [_ _id] nil)
                     (transition-order-workflow! [_ _id _transition _actor] nil))
          svc (service/create-service mock-repo workflow)
          result (ports/create-order svc {:name "Test"})]
      (is (some? result))
      (is (= [(:id result)] @started) "its workflow is started"))))
