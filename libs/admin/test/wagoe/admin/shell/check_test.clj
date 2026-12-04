(ns wagoe.admin.shell.check-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.admin.core.lint :as lint]
            [wagoe.admin.shell.check :as sut]))

(deftest ^:integration the-framework-admin-config-passes-with-warnings
  ;; Columns come from a migrated H2, so a secret column is seen without a
  ;; database running (BOU-905).
  (let [facts (sut/facts :dev)]
    (is (contains? (get-in facts [:columns :auth-users]) :password-hash))
    (is (= #{:users :tenants} (set (keys (:entities facts)))))
    (is (= (:included facts) (set (keys (:files facts)))) "every admin file is included")
    (is (= 0 (sut/exit-code (lint/lint facts))))
    (testing "and warns what BOU-904 removes: enums the schema says, a :field-order the groups say, an untranslated label"
      (let [warned (set (map (juxt :rule :entity :path) (lint/lint facts)))]
        (is (contains? warned [:ADM-009 :users [:fields :theme :options]]))
        (is (contains? warned [:ADM-010 :users [:field-order]]))
        (is (contains? warned [:ADM-011 :users [:label]]))))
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

