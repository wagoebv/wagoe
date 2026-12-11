(ns wagoe.shared.ui.core.format
  "One way to show a stored value on a page: a moment, a date, money, a number
   and a code, as the admin shows them (BOU-1162). Each takes whatever the
   database driver returned, and shows nil as an em dash.

   `display` configures them: `:zone-id` and `:server-zone-id` (ZoneIds),
   `:locale`, and the patterns `:date-time-format` and `:date-format`."
  (:require [clojure.string :as str]
            [wagoe.core.utils.text :as text]
            [wagoe.shared.ui.core.stored :as stored]))

;; =============================================================================
;; For a page: nil is an em dash
;; =============================================================================

(def blank
  "What an absent value shows as."
  "\u2014")

(defn moment
  "A stored timestamp as `2026-12-10 13:56` in `display`'s zone; nil is `blank`."
  ([value] (moment value nil))
  ([value display] (if (nil? value) blank (stored/format-instant value display))))

(defn date
  "A stored date as `2026-12-10`; nil is `blank`."
  ([value] (date value nil))
  ([value display] (if (nil? value) blank (stored/format-date value display))))

(defn money
  "`value` in `currency` (ISO code, EUR when nil) for `display`'s locale:
   EUR 14,850.00 shows as €14,850.00 in English, € 14.850,00 in Dutch; nil is `blank`."
  ([value currency] (money value currency nil))
  ([value currency display] (if (nil? value) blank (stored/format-money value currency display))))

(defn number
  "`value` with the locale's grouping: 14,850.5; nil is `blank`."
  ([value] (number value nil))
  ([value display] (if (nil? value) blank (stored/format-number value display))))

(defn code
  "A stored code as words: `net30` is `Net 30`, `:past-due` is `Past due`,
   `b2b` is `B2b`; nil is `blank`."
  [value]
  (if (nil? value)
    blank
    (let [words (-> (if (keyword? value) (name value) (str value))
                    (str/replace #"[-_\s]+" " ")
                    ;; Only a trailing number: net30 splits, b2b and 3ds stay whole (BOU-1162)
                    (str/replace #"(?<=\p{L})(?=\d+$)" " ")
                    str/trim
                    text/lower-case)]
      (if (str/blank? words) blank (str (text/upper-case (subs words 0 1)) (subs words 1))))))
