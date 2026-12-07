(ns wagoe.admin.core.reference-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [wagoe.admin.core.reference :as sut]
            [wagoe.admin.schema :as schema]
            [wagoe.admin.shell.reference :as writer]))

(deftest ^:unit every-key-the-admin-accepts-is-described
  (is (= [] (sut/missing-descriptions))))

(deftest ^:unit a-key-without-a-description-is-reported-under-every-wrapper
  (doseq [[wrapper value] {"map"        [:map [:width :int]]
                           "map-of"     [:map-of :keyword [:map [:width :int]]]
                           "sequential" [:sequential [:map [:width :int]]]
                           "vector"     [:vector [:map [:width :int]]]
                           "set"        [:set [:map [:width :int]]]
                           "or"         [:or :boolean [:map [:width :int]]]
                           "maybe"      [:maybe [:map [:width :int]]]
                           "and"        [:and [:map [:width :int]] map?]
                           "or, then sequential" [:or :symbol [:sequential [:map [:width :int]]]]}]
    (testing wrapper
      (is (= [[:fields :width]]
             (sut/missing-descriptions
              (m/schema [:map [:fields {:description "Per field"} value]])
              []))))))

(deftest ^:unit the-real-schema-walk-reaches-nested-keys
  (let [described (fn described [s path]
                    (mapcat (fn [[k _ child]]
                              (let [p (conj path k)]
                                (cons p (when-let [inner (#'sut/inner-map child)]
                                          (described inner p)))))
                            (m/children s)))
        paths (set (described (m/schema schema/EntityOverrides) []))]
    (is (every? paths [[:fields :urgency :warn-days] [:detail-tabs :href]
                       [:field-groups :id] [:permissions :delete] [:workflow :entity-type]]))))

(deftest ^:unit the-page-escapes-what-asciidoc-would-read-and-marks-required-keys
  (let [page (sut/page [:map [:tabs {:optional true :description "a | b, {id}"} [:map-of :keyword :string]]
                        [:href {:description "{:status [:paid]}"} :string]]
                       [["Tabs" [:tabs :href]]])]
    (is (str/includes? page "|`:tabs` |`+{keyword string}+` |a \\| b, \\{id}\n"))
    (is (str/includes? page "|`:href` (required) |`+string+` |{:status [:paid]}\n")
        "a brace that is no attribute stays as it is")
    (is (str/includes? page "\n== Tabs\n"))))

(deftest ^:unit every-key-sits-in-one-section-of-the-page
  (let [grouped (mapcat second schema/entity-key-groups)]
    (is (= (sort (map first (m/children (m/schema schema/EntityOverrides))))
           (sort grouped)))))

(deftest ^:unit the-committed-page-is-what-the-schema-generates
  (let [f (io/file writer/path)]
    (is (.exists f) "Run bb admin:reference and commit the page.")
    (when (.exists f)
      (is (= (sut/page) (slurp f)) "Run bb admin:reference and commit the page."))))
