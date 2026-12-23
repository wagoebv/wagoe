(ns wagoe.admin.shell.check-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.lint :as lint]
            [wagoe.admin.shell.check :as sut]
            [wagoe.i18n.shell.catalogue :as catalogue]))

(deftest ^:integration the-framework-admin-config-passes
  ;; Columns come from a migrated H2, so a secret column is seen without a
  ;; database running (BOU-905).
  (let [facts (sut/facts :dev)]
    (is (contains? (get-in facts [:columns :auth-users]) :password-hash))
    (is (= #{:users :tenants} (set (keys (:entities facts)))))
    (is (= (:included facts) (set (keys (:files facts)))) "every admin file is included")
    (is (= 0 (sut/exit-code (lint/lint facts))))
    (is (empty? (lint/lint facts)) "the module and the schema say what the files once repeated (BOU-1217)")
    (testing "storage the user module owns, in an app's file without the :owner"
      (is (= [[:ADM-012 [:query-overrides]] [:ADM-012 [:split-table-update]]]
             (map (juxt :rule :path)
                  (lint/lint (update-in facts [:entities :users] dissoc :owner))))))
    (testing "with each column's type and whether a create must set it"
      (is (= {:type "character varying" :required? true} (get-in facts [:column-info :users :name])))
      (is (false? (get-in facts [:column-info :users :id :required?])) "the primary key")
      (is (false? (get-in facts [:column-info :users :avatar-url :required?])) "a nullable column"))
    (testing "with every locale's keys, and the schemas .wagoe/check-admin.edn names"
      (is (= #{:en :nl} (set (keys (:translations facts)))))
      (is (contains? (get-in facts [:translations :nl]) :admin.users/field-email))
      (is (= :map (first (get-in facts [:schemas :users])))))
    (testing "and fails once a secret is shown"
      (let [fs (filter #(= :fail (:severity %))
                       (lint/lint (update-in facts [:entities :users :hide-fields] disj :password-hash)))]
        (is (= [:ADM-001] (map :rule fs)))
        (is (= 1 (sut/exit-code fs)))
        (is (re-find #"FAIL ADM-001  admin/users.edn :users \[:hide-fields\].*add :password-hash to :hide-fields"
                     (sut/line facts (first fs))))))))

(defn- temp-conf-dir [files]
  (let [dir (.toFile (java.nio.file.Files/createTempDirectory
                      "check-admin" (make-array java.nio.file.attribute.FileAttribute 0)))]
    (.mkdirs (io/file dir "admin"))
    (doseq [[n text] files] (spit (io/file dir "admin" n) text))
    dir))

(deftest ^:unit the-admin-files-are-read-as-written
  (let [dir   (temp-conf-dir {"users.edn" "{:users ^{:wagoe/lint-ignore {:ADM-005 \"computed\"}} {:table-name :users}}"
                              "old.edn"   "{:old {}}"
                              "notes.txt" "not edn"})
        facts (sut/file-facts dir "{:entities #merge [#include \"admin/users.edn\"]}"
                              {:users {:table-name :users}})]
    (try
      (is (= {"users.edn" #{:users} "old.edn" #{:old}} (:files facts)))
      (is (= #{"users.edn"} (:included facts)))
      (is (= {:ADM-005 "computed"} (:wagoe/lint-ignore (meta (get-in facts [:entities :users])))))
      (testing "so a file nothing includes is found"
        (is (= [:ADM-002] (map :rule (lint/lint (assoc facts :columns {:users #{:id}}))))))
      (finally (doseq [f (reverse (file-seq dir))] (.delete f))))))

(deftest ^:unit an-owner-that-does-not-resolve-is-a-finding
  ;; Not an exception: the check names every problem (BOU-1217)
  (let [entities (#'sut/owned {:orders {:owner 'no.such/orders :label "Orders"}
                               :users  {:owner 'wagoe.user.shell.admin-entity/users}})]
    (is (= {:owner 'no.such/orders :label "Orders"} (:orders entities)))
    (is (= :users (get-in entities [:users :table-name])))
    (is (= '#{wagoe.user.shell.admin-entity/users wagoe.user.core.rights-ui/detail-tabs}
           (#'sut/resolving-symbols entities)))))

(deftest ^:unit only-a-fail-fails-the-check
  (is (= 0 (sut/exit-code [])))
  (is (= 0 (sut/exit-code [{:severity :warn}])))
  (is (= 1 (sut/exit-code [{:severity :warn} {:severity :fail}])))
  (is (str/starts-with? (sut/line {} {:rule :ADM-002 :severity :fail :message "m" :fix "f"})
                        "  FAIL ADM-002  m — f")))

(deftest ^:unit an-include-counts-only-when-it-is-code
  (is (= #{"a.edn" "b.edn"}
         (#'sut/included-files (str "{:entities #merge [#include \"admin/a.edn\"\n"
                                    "  #include \"./admin/b.edn\"\n"
                                    "  ;; #include \"admin/c.edn\"\n]}")))))

(deftest ^:unit a-schema-or-catalogue-that-is-not-there-is-left-out
  (is (= {} (#'sut/schemas {:x 'no.such.ns/schema})))
  (is (= {} (#'sut/schemas nil)))
  (is (= {} (#'sut/schemas {:x 'clojure.core/inc})) "a var that is no schema")
  (is (nil? (#'sut/translations {})) "no i18n")
  (is (= #{:en :nl} (set (keys (#'sut/translations {:catalogue-paths ["wagoe/i18n/translations"]})))))
  (testing "an app with only English owes no Dutch"
    (with-redefs [catalogue/load-catalogue
                  (fn [paths] (cond-> {} (some #{"wagoe/i18n/translations"} paths) (assoc :en {:a "A"} :nl {:a "A"})
                                      (some #{"app/i18n"} paths) (assoc-in [:en :b] "B")))]
      (is (= {:en #{:a :b}} (#'sut/translations {:catalogue-paths ["wagoe/i18n/translations" "app/i18n"]}))))))
