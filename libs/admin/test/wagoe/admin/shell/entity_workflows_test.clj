(ns wagoe.admin.shell.entity-workflows-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.admin.ports :as admin-ports]
            [wagoe.admin.shell.entity-workflows :as sut]
            [wagoe.platform.ports.admin :as contributed]))

(deftest ^:unit the-admin-takes-either-port
  ;; BOU-880: modules implement the port in core; the admin's own still works.
  (testing "the port in core"
    (let [w (reify contributed/IEntityWorkflows
              (entity-workflows [_ t ids] {:core [t ids]})
              (remove-entity-workflows! [_ _ _ _] 1))]
      (is (= {:core [:invoice [1]]} (sut/states w :invoice [1])))
      (is (= 1 (sut/remove! w nil :invoice 1)))))
  (testing "the deprecated admin port"
    (let [w (reify #_{:clj-kondo/ignore [:deprecated-var]} admin-ports/IEntityWorkflows
              (entity-workflows [_ t ids] {:admin [t ids]})
              (remove-entity-workflows! [_ _ _ _] 2))]
      (is (= {:admin [:invoice [1]]} (sut/states w :invoice [1])))
      (is (= 2 (sut/remove! w nil :invoice 1))))))
