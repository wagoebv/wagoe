(ns wagoe.admin.shell.explain-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.shell.explain :as sut]))

(deftest ^:integration admin-explain-shows-where-the-users-fields-come-from
  ;; The framework's users config on a migrated H2, with the schema
  ;; .wagoe/check-admin.edn names (BOU-903)
  (let [lines (:lines (sut/explanation :users :dev))
        after (fn [heading] (take-while #(str/starts-with? % "    ")
                                        (rest (drop-while #(not= heading %) lines))))]
    (is (= ":users" (first lines)))
    (is (= "  Columns from the migrations on an in-memory H2; schema from .wagoe/check-admin.edn :schemas."
           (second lines)))
    (is (some #{"  :label [:t :admin.users/title]  (config)"} lines))
    (testing "the role's options come from the config, not the schema, which allows only :admin"
      (is (some #{"  :role  schema: [:maybe [:enum :admin]]"} lines))
      (is (some #(and (str/starts-with? % "    :options [[:admin [:t :common/role-admin]] [:user")
                      (str/ends-with? % "(config; schema says [[:admin \"Admin\"]])"))
                (after "  :role  schema: [:maybe [:enum :admin]]")))
      (is (some #{"    :type :enum  (schema; database says :string)"}
                (after "  :role  schema: [:maybe [:enum :admin]]"))))
    (testing "the module's half of the config counts as config"
      (is (some #{"  :owner wagoe.user.shell.admin-entity/users  (config)"} lines))
      (is (some #{"  :soft-delete true  (config)"} lines)))
    (testing "a field of the second table is read from that table"
      (let [email (take-while #(str/starts-with? % "    ")
                              (rest (drop-while #(not (str/starts-with? % "  :email ")) lines)))]
        (is (some #{"    :type :string  (schema)"} email))
        (is (some #{"    :widget :email-input  (schema)"} email) "the schema's widget")))
    (testing "a schema's enum sets the widget, its options lose to the config's"
      (let [theme (after "  :theme  schema: [:enum :light :dark :auto]")]
        (is (some #{"    :widget :select  (schema; database says :text-input)"} theme))
        (is (some #(str/includes? % "(config; schema says [[:light \"Light\"] [:dark \"Dark\"] [:auto \"Auto\"]])") theme))))))

(deftest ^:integration admin-explain-explains-the-tenants-too
  (let [lines (:lines (sut/explanation :tenants :dev))]
    (is (= ":tenants" (first lines)))
    (is (some #{"  :primary-key :id  (derived)"} lines))
    (is (some #(str/starts-with? % "  :status") lines))))

(deftest ^:integration an-unknown-entity-names-the-known-ones
  (is (= {:ok? false :lines ["No admin entity :nope in profile dev; known: [:tenants :users]"]}
         (sut/explanation :nope :dev))))
