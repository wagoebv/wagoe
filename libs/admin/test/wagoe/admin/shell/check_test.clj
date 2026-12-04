(ns wagoe.admin.shell.check-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.admin.core.lint :as lint]
            [wagoe.admin.shell.check :as sut]))

(deftest ^:integration the-framework-admin-config-passes
  ;; Columns come from a migrated H2, so a secret column is seen without a
  ;; database running (BOU-905).
  (let [facts (sut/facts :dev)]
    (is (contains? (get-in facts [:columns :auth-users]) :password-hash))
    (is (= #{:users :tenants} (set (keys (:entities facts)))))
    (is (empty? (lint/lint facts)))))
