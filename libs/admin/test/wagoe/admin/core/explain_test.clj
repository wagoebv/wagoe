(ns wagoe.admin.core.explain-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.explain :as sut]))

(defn- row [rows field k]
  (first (filter #(and (= field (:field %)) (= k (:key %))) rows)))

(deftest ^:unit each-field-key-names-the-source-that-set-it
  (let [rows (sut/field-rows
              {:config    {:role {:options [[:admin "A"] [:user "U"]] :type :enum}}
               :schema    {:role {:options [[:admin "Admin"]] :widget :select}}
               :database  {:role {:type :string :widget :text-input :label "Role"}
                           :lang {:type :string :widget :text-input}}
               :effective {:role {:options [[:admin "A"] [:user "U"]] :type :enum
                                  :widget :select :label "Role"}
                           :lang {:type :enum :widget :select}}})]
    (testing "the config over the schema, saying what the schema says"
      (is (= {:from :config :over {:schema [[:admin "Admin"]]}}
             (select-keys (row rows :role :options) [:from :over]))))
    (testing "the config over the table"
      (is (= {:from :config :over {:database :string}}
             (select-keys (row rows :role :type) [:from :over]))))
    (testing "the schema over the table"
      (is (= {:from :schema :over {:database :text-input}}
             (select-keys (row rows :role :widget) [:from :over]))))
    (testing "the table alone"
      (is (= {:from :database :over {}} (select-keys (row rows :role :label) [:from :over]))))
    (testing "a value no source gave is derived, and every source that differs is named"
      (is (= {:from :derived :over {:database :string}} (select-keys (row rows :lang :type) [:from :over])))
      (is (= {:from :derived :over {:database :text-input}} (select-keys (row rows :lang :widget) [:from :over]))))
    (testing "only keys the effective config sets"
      (is (nil? (row rows :lang :options))))))

(deftest ^:unit an-entity-key-is-configured-or-derived
  (is (= [{:key :label :value "Users" :from :config :over {}}
          {:key :primary-key :value :id :from :derived :over {}}
          {:key :hide-fields :value #{:deleted-at :password-hash} :from :derived
           :over {:config #{:deleted-at}}}]
         (sut/entity-rows {:label "Users" :primary-key :id :hide-fields #{:deleted-at :password-hash}}
                          {:label "Users" :hide-fields #{:deleted-at}}))
      "a detected secret added to the configured :hide-fields is the admin's doing"))

(deftest ^:unit the-schema-form-of-each-field
  (is (= {:role [:maybe [:enum :admin]] :name :string}
         (sut/schema-forms [:map {:closed true} [:role {:optional true} [:maybe [:enum :admin]]] [:name :string]])))
  (is (nil? (sut/schema-forms :string))))

(deftest ^:unit the-text-groups-rows-under-their-field-with-its-schema
  (is (= [":users"
          "  Columns from the migrations on an in-memory H2; schema from .wagoe/check-admin.edn :schemas."
          "  :label \"Users\"  (config)"
          ""
          "Fields: each key, its value, and where it comes from"
          "  :role  schema: [:enum :admin]"
          "    :options [[:admin \"A\"]]  (config; schema says [[:admin \"Admin\"]])"
          "  :x"
          "    :type :int  (database)"]
         (sut/text :users
                   [{:key :label :value "Users" :from :config :over {}}]
                   [{:field :role :key :options :value [[:admin "A"]] :from :config :over {:schema [[:admin "Admin"]]}}
                    {:field :x :key :type :value :int :from :database :over {}}]
                   {:role [:enum :admin]}))))

(deftest ^:unit the-text-says-when-no-schema-is-named
  (is (= "  Columns from the migrations on an in-memory H2; no schema: none named in .wagoe/check-admin.edn :schemas."
         (second (sut/text :orders [] [] nil)))))
