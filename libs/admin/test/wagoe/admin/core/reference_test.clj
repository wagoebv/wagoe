(ns wagoe.admin.core.reference-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is]]
            [malli.core :as m]
            [wagoe.admin.core.reference :as sut]
            [wagoe.admin.schema :as schema]))

(deftest ^:unit every-key-the-admin-accepts-is-described
  (is (= [] (sut/missing-descriptions))))

(deftest ^:unit a-key-without-a-description-is-reported-with-its-path
  (is (= [[:fields :width]]
         (sut/missing-descriptions
          (m/schema [:map [:fields {:description "Per field"}
                           [:map-of :keyword [:map [:width :int]]]]])
          []))))

(deftest ^:unit every-key-sits-in-one-section-of-the-page
  (let [grouped (mapcat second schema/entity-key-groups)]
    (is (= (sort (map first (m/children (m/schema schema/EntityOverrides))))
           (sort grouped)))))

(deftest ^:unit the-committed-page-is-what-the-schema-generates
  (is (= (sut/page) (slurp (io/file "docs/modules/libraries/pages/admin-config-reference.adoc")))
      "Run bb admin:reference and commit the page."))
