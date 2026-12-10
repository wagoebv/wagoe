(ns wagoe.admin.core.ui.drawer-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.admin.core.ui.drawer :as drawer]))

(deftest ^:unit a-partial-field-order-orders-the-drawer-fields
  (is (= [:name :amount :code]
         (drawer/fields {:primary-key :id
                         :fields      {:id {} :code {} :name {} :amount {}}
                         :field-order [:name]}))))
