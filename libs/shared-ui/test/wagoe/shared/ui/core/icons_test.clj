(ns wagoe.shared.ui.core.icons-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.shared.ui.core.icons :as icons]))

(deftest ^:unit an-unknown-icon-key-is-named-with-its-closest-known-ones
  (testing "a key the set lacks, with known keys spelled like it (BOU-1164)"
    (let [unknown (icons/unknown-icons [:home :userz :activity])]
      (is (= #{:userz :activity} (set (keys unknown))))
      (is (some #{:users} (:userz unknown)))
      (is (= :home (first (icons/closest-icons :hom))) "nearest first")
      (is (= 3 (count (:activity unknown))))))

  (testing "all known: nothing to report"
    (is (= {} (icons/unknown-icons [:home :users])))))

(deftest ^:unit an-unknown-icon-renders-nothing-and-is-tapped
  (let [seen (promise)
        f    #(when (:wagoe/unknown-icon %) (deliver seen %))]
    (add-tap f)
    (try
      (is (vector? (icons/icon :home)) "a known key still renders")
      (is (nil? (icons/icon nil)) "nil renders nothing and does not throw")
      (is (nil? (icons/icon :no-such-icon)))
      (let [v (deref seen 2000 nil)]
        (is (= :no-such-icon (:wagoe/unknown-icon v)))
        (is (seq (:closest v))))
      (finally (remove-tap f)))))
