(ns wagoe.shared.ui.core.format-test
  (:require [clojure.test :refer [deftest is testing]]
            [wagoe.shared.ui.core.format :as fmt])
  (:import (java.time Instant LocalDate ZoneId)
           (java.util Locale)))

(def ^:private amsterdam {:zone-id (ZoneId/of "Europe/Amsterdam")})

(deftest ^:unit a-moment-shows-in-the-configured-zone
  (is (= "2026-12-10 13:56" (fmt/moment (Instant/parse "2026-12-10T12:56:30Z") amsterdam)))
  (is (= "2026-12-10 12:56" (fmt/moment "2026-12-10T12:56:30.123456Z")) "UTC without a zone")
  (is (= "—" (fmt/moment nil))))

(deftest ^:unit a-date-shows-as-a-date
  (is (= "2026-12-10" (fmt/date (LocalDate/of 2026 12 10))))
  (is (= "2026-12-10" (fmt/date "2026-12-10")))
  (is (= "—" (fmt/date nil))))

(deftest ^:unit money-and-numbers-follow-the-locale
  (is (= "€14,850.00" (fmt/money 14850M "EUR" {:locale Locale/ENGLISH})))
  (is (= "€14,850.00" (fmt/money "14850" nil)) "EUR by default, from a string as SQLite gives")
  (is (re-find #"14\.850,00" (fmt/money 14850M "EUR" {:locale (Locale/forLanguageTag "nl-NL")})))
  (is (= "14,850.5" (fmt/number 14850.5M)))
  (is (= "—" (fmt/money nil "EUR")))
  (is (= "—" (fmt/number nil))))

(deftest ^:unit a-code-reads-as-words
  (doseq [[in out] [["net30" "Net 30"] [:past-due "Past due"] ["NET_30" "Net 30"]
                    ["paid" "Paid"] ["3ds" "3ds"] ["b2b" "B2b"] ["x509" "X 509"] ["café2" "Café 2"]]]
    (testing (pr-str in) (is (= out (fmt/code in)))))
  (is (= "—" (fmt/code nil)))
  (is (= "—" (fmt/code ""))))

(deftest ^:unit the-display-patterns-and-server-zone-apply
  (is (= "10 Dec 2026 13:56" (fmt/moment (Instant/parse "2026-12-10T12:56:00Z")
                                         (assoc amsterdam :date-time-format "dd MMM yyyy HH:mm" :locale Locale/ENGLISH))))
  (is (= "10/12/2026" (fmt/date "2026-12-10" {:date-format "dd/MM/yyyy"})))
  (is (= "2026-12-10" (fmt/date "2026-12-10" {:date-format "not a QQQQQQ pattern"})) "a bad pattern falls back")
  (testing "a timestamp stored without a zone is read in the server's"
    (is (= "2026-12-10 07:56" (fmt/moment "2026-12-10 12:56:00" {:zone-id (ZoneId/of "America/New_York")
                                                                 :server-zone-id (ZoneId/of "UTC")})))))

(deftest ^:unit what-cannot-be-read-is-shown-as-it-is
  (is (= "n/a" (fmt/number "n/a")))
  (is (= "n/a" (fmt/money "n/a" "EUR")))
  (is (re-find #"14,850\.00" (fmt/money 14850M "XXZ" {:locale Locale/ENGLISH})) "an unknown currency keeps the amount")
  (is (= "\u2014" (fmt/code "  ")))
  (is (= "42" (fmt/code 42))))
