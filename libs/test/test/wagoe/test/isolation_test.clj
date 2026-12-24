(ns wagoe.test.isolation-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.test.isolation :as isolation]))

(deftest ^:unit ids-of-the-table-a-route-is-named-after-come-first
  ;; Only so many are tried, and an app has more tables than that
  (let [rows (conj (vec (for [n (range 100)] {:table (str "public.t" n) :row {"id" (str "id-" n)}}))
                   {:table "tenant_a.shop_orders" :row {"id" "an-order-1"}} {:table "tenant_a.shop_orders" :row {"id" "an-order-2"}})]
    (is (= "an-order-1" (first (#'isolation/candidates rows "/api/v1/orders/:id" "id"))))
    (is (= ["an-order-1" "id-0"] (take 2 (#'isolation/candidates rows "/api/v1/orders/:order" "order"))) "one per table")))
