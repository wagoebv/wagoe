(ns shop.order.core.order-item-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.core.order-item :as core])
  (:import [java.time Instant]
           [java.util UUID]))

(deftest ^:unit prepare-new-order-item-test
  (testing "prepares order-item for creation"
    (let [data {:name "Test"}
          order-item-id (UUID/fromString "11111111-1111-1111-1111-111111111111")
          current-time (Instant/parse "2026-01-01T00:00:00Z")
          result (core/prepare-new-order-item data order-item-id current-time)]
      (is (= order-item-id (:id result)))
      (is (= current-time (:created-at result)))
      (is (= current-time (:updated-at result))))))
