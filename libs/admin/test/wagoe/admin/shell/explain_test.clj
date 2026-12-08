(ns wagoe.admin.shell.explain-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.shell.explain :as sut]))

(deftest ^:integration admin-explain-shows-where-the-users-fields-come-from
  ;; The framework's users config on a migrated H2, with the schema
  ;; .wagoe/check-admin.edn names (BOU-903)
  (let [lines (vec (sut/explanation :users :dev))
        after (fn [heading] (take-while #(str/starts-with? % "    ")
                                        (rest (drop-while #(not= heading %) lines))))]
    (is (= ":users" (first lines)))
    (is (some #{"  :label [:t :admin.users/title]  (config)"} lines))
    (testing "the role's options come from the config, not the schema, which allows only :admin"
      (is (some #{"  :role  schema: [:maybe [:enum :admin]]"} lines))
      (is (some #(and (str/starts-with? % "    :options [[:admin [:t :common/role-admin]] [:user")
                      (str/ends-with? % "(config)"))
                (after "  :role  schema: [:maybe [:enum :admin]]")))
      (is (some #{"    :type :enum  (config; database says :string)"}
                (after "  :role  schema: [:maybe [:enum :admin]]"))))
    (testing "a field of the second table is explained too"
      (is (some #(str/starts-with? % "  :email") lines)))))

(deftest ^:integration an-unknown-entity-names-the-known-ones
  (is (= ["No admin entity :nope in profile dev; known: [:tenants :users]"]
         (sut/explanation :nope :dev))))
