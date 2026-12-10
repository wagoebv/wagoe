(ns wagoe.admin.core.ui.drawer-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.admin.core.ui.drawer :as drawer]))

(def ^:private cfg
  {:primary-key :id
   :title-field :name
   :fields      {:id {} :code {} :name {} :amount {} :secret {}}
   :hide-fields [:secret]})

(deftest ^:unit a-partial-field-order-orders-the-drawer-fields
  (is (= [:code :amount] (drawer/fields (assoc cfg :field-order [:code]))))
  (is (= [:code :amount] (drawer/fields (assoc cfg :field-order [:secret :name :code])))
      "hidden and title fields stay out")
  (is (= [:amount :code] (drawer/fields (assoc cfg :detail-fields [:code :amount]
                                               :field-order [:amount :id :other])))
      "the detail fields are the set, :field-order only orders them"))
