(ns wagoe.test.isolation.rows-test
  (:require [cheshire.core :as json]
            [clojure.test :refer [deftest is testing]]
            [wagoe.test.isolation.rows :as rows]))

(def ^:private world
  {:tenant-column "tenant_id" :tenants-table "public.tenants" :shared #{"both-id"}
   :by-schema {"tenant_a" "a" "tenant_b" "b"}})

(defn- parse [s] (try (json/parse-string s) (catch Exception _ nil)))

(def ^:private all
  [{:table "public.tenants"   :row {"id" "a" "name" "Alpha Works"}}
   {:table "public.tenants"   :row {"id" "b" "name" "Bravo Works"}}
   {:table "public.projects"  :row {"id" "pa" "tenant_id" "a" "name" "alpha bridge" "kind" "shared kind"}}
   {:table "public.projects"  :row {"id" "pb" "tenant_id" "b" "name" "bravo bridge" "kind" "shared kind"}}
   {:table "public.notes"     :row {"id" "nb" "project" "pb" "extra" "{\"quote\":\"bravo in json\"}"}}
   {:table "public.links"     :row {"id" "l" "x" "pa" "y" "pb"}}
   {:table "public.users"     :row {"id" "both-id" "tenant_id" "b"}}
   {:table "tenant_b.flows"   :row {"id" "fb"}}
   {:table "public.documents" :row {"id" "db" "filters" "{\"tenant_id\":\"b\"}"}}])

(deftest ^:unit whose-a-row-is
  (let [owner-of (rows/ownership world all)
        owner    #(rows/owner world owner-of %)]
    (is (= ["a" "b" "a" "b" "b" nil nil "b" "b"] (map owner all))
        "by its column, its schema, a JSON column or what it points at; nobody's when it points at both or is shared")))

(deftest ^:unit what-only-one-tenant-says
  (let [marks (rows/marks world parse (rows/ownership world all) all "b")]
    (is (contains? marks "bravo bridge"))
    (is (contains? marks "bravo in json") "a JSON text is read")
    (testing "a value both hold, and one too short to tell, is no mark"
      (is (not (contains? marks "shared kind")))
      (is (not (contains? marks "pb"))))))

(deftest ^:unit the-same-field-of-the-other-tenant
  (is (= {"pa" "pb" "a" "b" "alpha bridge" "bravo bridge" "Alpha Works" "Bravo Works"}
         (rows/counterparts world (rows/ownership world all) all "a" "b")))
  (is (= ["bravo bridge"] (get (rows/columns [(nth all 3)]) "name"))))
