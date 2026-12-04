(ns wagoe.tools.check-admin-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.tools.check-admin :as sut]))

(deftest ^:unit the-monorepo-runs-with-its-db-alias
  ;; H2 is in the monorepo's :db alias and a generated app's :deps (BOU-905)
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M:db" "-m" "wagoe.admin.shell.check" "test"]
         (sut/command true "/tmp/l.xml" "test")))
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M" "-m" "wagoe.admin.shell.check"]
         (sut/command false "/tmp/l.xml" nil))))
