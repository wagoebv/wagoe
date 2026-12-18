(ns wagoe.admin.core.ui.list-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.ui.list :as list]))

(def ^:private config
  {:label  "Invoices"
   :facet  :status
   :fields {:status {:type    :enum
                     :label   "Status"
                     :options [[:draft "Draft"] [:sent "Sent"] [:paid "Paid"]]
                     :tones   {:sent :info :paid :success}}}})

(defn- tabs
  "The facet tabs' links, by their label, for `counts` and `filters`."
  [counts filters]
  (let [bar (list/facet-tabs :invoices config {} filters {:overview {:facets {:status counts}}})]
    [bar (into {} (for [node (tree-seq coll? seq bar)
                        :when (and (vector? node) (= :a (first node)))]
                    [(let [l (nth node 2)] (if (vector? l) (second l) l)) node]))]))

(deftest ^:unit facet-tabs-are-a-counted-tab-bar-into-the-filter-container
  ;; BOU-1193: built on table-ui/tab-bar, the markup as before
  (let [[bar by-label] (tabs {"sent" 2 "draft" 0 "paid" 1} {:status "sent"})
        all  (get by-label :admin/facet-all)
        sent (get by-label "Sent")]
    (is (= "Status" (:aria-label (second bar))))
    (is (= [:span {:class "facet-count"} "3"] (last all)) "All counts the whole filtered set")
    (is (= "facet-tab" (:class (second all))) "All has no tone")
    (is (= "facet-tab tone-info active" (:class (second sent))))
    (is (= "page" (:aria-current (second sent))))
    (is (= [sent] (filter #(:aria-current (second %)) (vals by-label))) "one tab active")
    (is (every? #(= "#filter-table-container" (:hx-target (second %))) (vals by-label)))
    (is (every? #(= (:href (second %)) (:hx-get (second %))) (vals by-label)))
    (is (not (contains? by-label "Draft")) "a value with none, not chosen, is left out")
    (is (str/includes? (:href (second sent)) "status=sent")))
  (testing "the chosen value stays with none"
    (let [[_ by-label] (tabs {"sent" 2 "draft" 0} {:status "draft"})]
      (is (= [:span {:class "facet-count"} "0"] (last (get by-label "Draft")))))))
