(ns wagoe.bench.report
  "The arithmetic and the table of `bb bench:app`."
  (:require [clojure.string :as str])
  (:import (java.util Locale)))

(defn median [xs]
  (let [v (vec (sort xs)) n (count v) h (quot n 2)]
    (if (odd? n) (v h) (/ (+ (v h) (v (dec h))) 2.0))))

(defn percentile
  "The smallest of `xs` that at least `p` percent of them do not exceed."
  [p xs]
  (let [v (vec (sort xs))]
    (v (max 0 (dec (long (Math/ceil (* (/ p 100.0) (count v)))))))))

(defn spread
  "How far the runs lie apart, as a percentage of their median."
  [xs]
  (* 100.0 (/ (- (apply max xs) (apply min xs)) (median xs))))

(defn load-summary
  "Of one measurement: the time of each request in nanoseconds, and how long it
   took in seconds."
  [times seconds]
  {:per-second (/ (count times) seconds)
   :p99-ms     (/ (percentile 99 times) 1e6)})

(defn safe-name
  "A version as a file and database name: `origin/main` is `origin_main`. Cut
   short, as PostgreSQL cuts a name at 63 bytes and two would become one."
  [label]
  (let [s (str/lower-case (str/replace label #"\W" "_"))]
    (subs s 0 (min 40 (count s)))))

(defn fmt-count [n]
  (String/format Locale/ROOT "%,d" (object-array [n])))

(defn fmt
  "A number to read: 3.5, 130, 19,802. The same in every locale."
  [x]
  (if (< x 100)
    (String/format Locale/ROOT "%.1f" (object-array [(double x)]))
    (fmt-count (Math/round (double x)))))

(defn table
  "Markdown: a row per measure, a column per version. `results` maps
   [measure version] to the value of each run."
  [measures versions results]
  (let [row  (fn [cells] (str "| " (str/join " | " cells) " |"))
        cell (fn [xs]
               (if (seq xs)
                 (str (fmt (median xs)) " (" (fmt (apply min xs)) " to " (fmt (apply max xs))
                      ", " (Math/round (double (spread xs))) "%)")
                 "-"))]
    (str/join "\n"
              (concat [(row (cons "Median (lowest to highest, spread)" versions))
                       (row (repeat (inc (count versions)) "--"))]
                      (for [m measures]
                        (row (cons m (map #(cell (results [m %])) versions))))))))
