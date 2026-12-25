(ns wagoe.bench.report-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wagoe.bench.report :as report]))

(deftest ^:unit numbers-test
  (testing "median of an odd and an even number of runs"
    (is (= 3 (report/median [5 1 3])))
    (is (= 2.5 (report/median [4 1 2 3]))))
  (testing "the 99th percentile leaves one in a hundred above it"
    (is (= 99 (report/percentile 99 (shuffle (range 1 101)))))
    (is (= 7 (report/percentile 99 [7])))
    (is (= 2 (report/percentile 50 [1 2 3]))))
  (testing "spread is relative to the median"
    (is (= 50.0 (report/spread [100 140 90]))))
  (testing "a load of 200 requests in 4 seconds"
    (is (= {:per-second 50 :p99-ms 198.0}
           (report/load-summary (map #(* % 1000000) (range 1 201)) 4)))))

(deftest ^:unit names-test
  (is (= ["3.5" "130" "19,802"] (map report/fmt [3.5 130 19801.6])))
  (is (= ["1_4_1" "head_1" "origin_main"] (map report/safe-name ["1.4.1" "HEAD~1" "origin/main"])))
  (is (= 40 (count (report/safe-name (apply str (repeat 80 "b")))))))

(deftest ^:unit table-test
  (let [lines (str/split-lines
               (report/table ["Start (s)" "Pages"] ["1.4.1" "checkout"]
                             {["Start (s)" "1.4.1"]    [18.0 14.0 13.0]
                              ["Start (s)" "checkout"] [1.0]
                              ["Pages" "checkout"]     [1300]}))]
    (is (= "| Median (lowest to highest, spread) | 1.4.1 | checkout |" (first lines)))
    (is (= "| Start (s) | 14.0 (13.0 to 18.0, 36%) | 1.0 (1.0 to 1.0, 0%) |" (nth lines 2)))
    (testing "a measure a version does not have is a dash"
      (is (= "| Pages | - | 1,300 (1,300 to 1,300, 0%) |" (nth lines 3))))))
