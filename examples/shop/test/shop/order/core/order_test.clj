(ns shop.order.core.order-test
  (:require [clojure.test :refer [deftest testing is]]
            [shop.order.core.order :as core])
  (:import [java.time Instant]
           [java.util UUID]))

(deftest ^:unit prepare-new-order-test
  (testing "prepares order for creation"
    (let [data {:name "Test"}
          order-id (UUID/fromString "11111111-1111-1111-1111-111111111111")
          current-time (Instant/parse "2026-01-01T00:00:00Z")
          result (core/prepare-new-order data order-id current-time)]
      (is (= order-id (:id result)))
      (is (= current-time (:created-at result)))
      (is (= current-time (:updated-at result))))))
