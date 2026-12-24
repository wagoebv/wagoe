(ns wagoe.test.isolation.report-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.test.isolation.report :as report]))

(def ^:private counts {:routes 10 :proven 9 :requests 40 :works 12 :marks 7 :seconds 60})

(def ^:private leak
  {:kind :shows :as :member :what ["bravo <b>bridge</b>"]
   :probe {:method :get :route "/api/v1/projects/:id" :path "/api/v1/projects/7" :query {} :aim :named}})

(defn- both [result]
  [(report/text result) (report/html result {:app "Shop" :version "abc" :at "2027-01-02" :command "wagoe prove"})])

(deftest ^:unit a-leak-is-named
  (doseq [out (both {:leaks [leak (assoc leak :as :admin)] :allowed [] :unproven {} :counts counts})]
    (is (str/includes? out "GET /api/v1/projects/:id"))
    (is (str/includes? out "/api/v1/projects/7") "with a request to repeat it"))
  (is (not (str/includes? (second (both {:leaks [leak] :unproven {} :counts counts})) "<b>bridge")) "and what leaked is escaped"))

(deftest ^:unit what-was-not-proven-is-said
  (testing "a clean result still says what it did not cover"
    (doseq [out (both {:leaks [] :allowed [(assoc leak :why "On purpose.")] :counts counts
                       :unproven {:routes [[:post "/api/v1/odd" 422 "/api/v1/odd" ""]] :work [["nightly" ["it threw"]]] :tables ["public.notes"]}})]
      (is (str/includes? out "it threw"))
      (is (str/includes? out "public.notes"))
      (is (str/includes? out "9 of 10")))))

(deftest ^:unit every-kind-has-words
  (is (every? string? (vals report/kinds)))
  (is (every? report/kinds [:shows :exists :differs :writes :points :copies :opens :everyone :files :tells :rank :takes-over])))
