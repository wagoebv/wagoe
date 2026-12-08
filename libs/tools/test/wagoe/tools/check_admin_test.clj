(ns wagoe.tools.check-admin-test
  (:require [clojure.test :refer [deftest is]]
            [wagoe.tools.check-admin :as sut]))

(deftest ^:unit the-monorepo-runs-with-its-db-alias
  ;; H2 is in the monorepo's :db alias and a generated app's :deps (BOU-905)
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M:db" "-m" "wagoe.admin.shell.check" "test"]
         (sut/command true "/tmp/l.xml" "wagoe.admin.shell.check" ["test"])))
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M" "-m" "wagoe.admin.shell.check"]
         (sut/command false "/tmp/l.xml" "wagoe.admin.shell.check" [nil]))))

(deftest ^:unit only-a-declared-admin-dependency-counts
  ;; The generated deps.edn names wagoe-admin in a comment as well
  (is (true? (sut/admin-dependency? "{:deps {com.wagoe/wagoe-admin {:mvn/version \"1\"}}}")))
  (is (false? (sut/admin-dependency? ";; arrived through wagoe-admin\n{:deps {com.wagoe/wagoe-user {:mvn/version \"1\"}}}"))))

(deftest ^:unit admin-explain-runs-its-own-namespace-with-the-entity
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M:db" "-m" "wagoe.admin.shell.explain" "users" "test"]
         (sut/command true "/tmp/l.xml" "wagoe.admin.shell.explain" ["users" "test"])))
  (is (= ["clojure" "-J-Dlogback.configurationFile=/tmp/l.xml" "-M" "-m" "wagoe.admin.shell.explain" "users"]
         (sut/command false "/tmp/l.xml" "wagoe.admin.shell.explain" ["users"]))
      "no profile: the explain defaults to dev"))
