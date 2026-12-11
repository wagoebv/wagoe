(ns wagoe.shared.ui.core.format
  "One way to show a stored value: a moment, a date, money, a number and a
   code, for app pages and the admin alike (BOU-1162).

   `display` configures them: `:zone-id` and `:server-zone-id` (ZoneIds),
   `:locale`, and the patterns `:date-time-format` and `:date-format`. The
   `->` coercions read whatever a JDBC driver hands back."
  (:require [clojure.string :as str]
            [wagoe.core.utils.text :as text]
            [wagoe.core.utils.type-conversion :as tc])
  (:import (java.math BigDecimal)
           (java.text NumberFormat)
           (java.time DateTimeException Instant LocalDate LocalDateTime ZoneId ZonedDateTime)
           (java.time.format DateTimeFormatter DateTimeParseException)
           (java.util Currency Locale)))

;; The list table showed whatever the database handed back — for a timestamp
;; column that is `2026-08-27T06:12:50.459979Z`, microseconds and all (BOU-382).
;; Patterns are overridable per render because the application configures them;
;; UTC is the fallback zone rather than the machine's, which core may not read.
(def default-instant-format "yyyy-MM-dd HH:mm")
(def default-date-format "yyyy-MM-dd")

(def ^:private utc (ZoneId/of "UTC"))

;; `DateTimeFormatter` is immutable, so the fallbacks are built once at load.
;; A configured pattern is compiled per render rather than cached: a cache here
;; would be process-lifetime mutable state in core, keyed on caller-supplied
;; data, and parsing a pattern costs microseconds against a page of cells.
(def ^:private default-instant-formatter (DateTimeFormatter/ofPattern default-instant-format))
(def default-date-formatter (DateTimeFormatter/ofPattern default-date-format))

(defn display-zone
  ^ZoneId [display]
  (or (:zone-id display) utc))

(defn server-zone
  "The zone the database reads a zone-less timestamp in: the JVM zone, which is
   also the PostgreSQL session zone and H2's. Supplied by the shell — core may
   not read the clock's zone."
  ^ZoneId [display]
  (or (:server-zone-id display) (display-zone display)))

(defn with-locale
  ^DateTimeFormatter [^DateTimeFormatter fmt ^Locale locale]
  (if locale (.withLocale fmt locale) fmt))

(defn compile-formatter
  "An unknown pattern letter yields nil rather than an IllegalArgumentException
   — core must not throw, and a typo in `config.edn` should cost a column its
   formatting rather than 500 the whole list page. A pattern that is not a
   string is not a pattern."
  ^DateTimeFormatter [pattern ^Locale locale]
  (when (string? pattern)
    (try
      (with-locale (DateTimeFormatter/ofPattern pattern) locale)
      (catch IllegalArgumentException _ nil))))

(defn formatters
  "The formatters to try for `pattern-key`, the configured one first. The
   default is kept as a second chance rather than only as a compile-time
   fallback: a pattern can be valid and still be unable to format the value it
   is handed (a zone pattern against a zone-less timestamp), and dropping
   straight to the raw database value there is the bug BOU-382 fixes."
  [display pattern-key ^DateTimeFormatter default]
  (let [locale (:locale display)]
    (remove nil? [(compile-formatter (get display pattern-key) locale)
                  (with-locale default locale)])))

(defn safe-format
  "Format `temporal`, or nil when it is missing, when the pattern asks it for a
   field it does not have (a zone pattern against a zone-less value), or when it
   produces nothing at all.

   Blank output counts as failure: `\"\"` and an optional-only pattern such as
   `[HH:mm]` against a date format successfully and return an empty string, and
   an empty cell hides the value rather than misformatting it."
  [^DateTimeFormatter fmt temporal]
  (when (and fmt temporal)
    (let [formatted (try
                      (.format fmt temporal)
                      (catch DateTimeException _ nil))]
      (when-not (str/blank? formatted)
        formatted))))

(defn ->zoned
  "Coerce a stored timestamp that carries an instant into `zone`."
  ^ZonedDateTime [value ^ZoneId zone]
  (when-let [^Instant inst (tc/string->instant value)]
    (.atZone inst zone)))

(defn ->naive
  "Coerce a zone-less stored timestamp: the LocalDateTime a driver reading
   TIMESTAMP columns as local hands back, the java.sql.Timestamp most drivers
   return for the same column, or the `2026-08-27 06:12:50` string SQLite keeps
   in a TEXT column. Nothing is shifted — a value with no zone is reformatted
   where it stands rather than moved into one.

   java.sql.Timestamp belongs here, not with the instants. A driver builds it
   from the stored wall time in the JVM zone, and `.toLocalDateTime` is the
   exact inverse. Read as an instant it was shifted by the JVM's offset: on an
   Amsterdam server a stored 12:00 reached the edit form as 10:00, and saving
   any other field wrote 10:00 back. The form submits a zone-less string, which
   the database reads as wall time — so wall time is what has to be rendered."
  ^LocalDateTime [value]
  (cond
    (instance? LocalDateTime value) value
    (instance? java.sql.Timestamp value) (.toLocalDateTime ^java.sql.Timestamp value)

    (string? value)
    (try
      (LocalDateTime/parse (str/replace-first value " " "T"))
      (catch DateTimeParseException _ nil))))

(defn epoch-millis->instant
  "SQLite keeps a java.util.Date written through JDBC — a seed's #inst — as
   epoch millis, next to the ISO text the admin writes (BOU-563)."
  ^Instant [value]
  (cond
    (integer? value) (Instant/ofEpochMilli (long value))
    (and (string? value) (re-matches #"-?\d{10,}" value)) (some-> (parse-long value) Instant/ofEpochMilli)))

(defn ->instant
  "Coerce any stored timestamp to the Instant it denotes. Values that carry a
   zone or offset (Instant, OffsetDateTime, `…Z`/`+02:00` strings) and
   java.sql.Timestamp (built by the driver in the JVM zone) convert directly;
   a zone-less value is read in `server-zone`, the zone the database itself
   reads it in (BOU-523)."
  ^Instant [value ^ZoneId server-zone]
  (or (epoch-millis->instant value)
      (when-not (instance? java.sql.Timestamp value)
        (when-let [ldt (when (or (instance? LocalDateTime value) (string? value))
                         (->naive value))]
          (.toInstant (.atZone ^LocalDateTime ldt server-zone))))
      (tc/string->instant value)))

(defn ->local-date
  "Coerce a stored date to a LocalDate. A date carries no zone, so a timestamp
   shape is read at UTC: reading `2026-01-09T00:00Z` in a zone west of
   Greenwich would move it to the 8th."
  ^LocalDate [value]
  (cond
    (instance? LocalDate value)     value
    (instance? LocalDateTime value) (.toLocalDate ^LocalDateTime value)
    (instance? java.sql.Date value) (.toLocalDate ^java.sql.Date value)

    :else
    (or (when (string? value)
          (try
            (LocalDate/parse value)
            (catch DateTimeParseException _ nil)))
        (some-> (->naive value) (.toLocalDate))
        (some-> (->zoned value utc) (.toLocalDate)))))

(defn format-instant
  "Render a stored timestamp for display, in `display`'s zone and pattern.

   The value is whatever JDBC produced — `list-entities` does no read-side
   coercion, so it is a String, java.sql.Timestamp, OffsetDateTime or
   LocalDateTime depending on the driver. Anything unparseable is passed
   through as-is rather than swallowed, so a format nobody anticipated stays
   visible."
  [value display]
  (let [temporal (some-> (->instant value (server-zone display))
                         (.atZone (display-zone display)))]
    (or (some #(safe-format % temporal)
              (formatters display :date-time-format default-instant-formatter))
        (str value))))

(defn format-date
  "Render a stored date for display. Same passthrough rule as `format-instant`."
  [value display]
  (let [temporal (->local-date value)]
    (or (some #(safe-format % temporal)
              (formatters display :date-format default-date-formatter))
        (str value))))

(defn ->decimal
  "A stored number as a BigDecimal, or nil. Drivers hand back BigDecimal,
   Long, Double or — SQLite — a string."
  ^BigDecimal [value]
  (cond
    (instance? BigDecimal value) value
    (integer? value)             (BigDecimal. (biginteger value))
    ;; NaN and the infinities have no BigDecimal
    (number? value)              (let [d (double value)]
                                   (when (Double/isFinite d) (BigDecimal/valueOf d)))
    (string? value)              (try (BigDecimal. (str/trim ^String value))
                                      (catch NumberFormatException _ nil))))

(defn display-locale
  ^Locale [display]
  (or (:locale display) Locale/ENGLISH))

(defn format-money
  "`value` in `currency` (an ISO code) for `display`'s locale: € 1.234,50 in
   Dutch, €1,234.50 in English. An unknown currency code or a value that is
   not a number is shown as it is."
  [value currency display]
  (if-let [d (->decimal value)]
    (let [fmt (NumberFormat/getCurrencyInstance (display-locale display))]
      (try
        (.setCurrency fmt (Currency/getInstance ^String (or currency "EUR")))
        (catch IllegalArgumentException _ nil))
      (.format fmt d))
    (str value)))

(defn format-number
  "`value` with the locale's grouping and decimals: 1.234,5 or 1,234.5."
  [value display]
  (if-let [d (->decimal value)]
    (let [fmt (NumberFormat/getNumberInstance (display-locale display))]
      (.setMaximumFractionDigits fmt (max 0 (min 6 (.scale d))))
      (.format fmt d))
    (str value)))

;; =============================================================================
;; For a page: nil is an em dash
;; =============================================================================

(def blank
  "What an absent value shows as."
  "\u2014")

(defn moment
  "A stored timestamp as `2026-12-10 13:56` in `display`'s zone; nil is `blank`."
  ([value] (moment value nil))
  ([value display] (if (nil? value) blank (format-instant value display))))

(defn date
  "A stored date as `2026-12-10`; nil is `blank`."
  ([value] (date value nil))
  ([value display] (if (nil? value) blank (format-date value display))))

(defn money
  "`value` in `currency` (ISO code, EUR when nil) for `display`'s locale:
   EUR 14,850.00 shows as €14,850.00 in English, € 14.850,00 in Dutch; nil is `blank`."
  ([value currency] (money value currency nil))
  ([value currency display] (if (nil? value) blank (format-money value currency display))))

(defn number
  "`value` with the locale's grouping: 14,850.5; nil is `blank`."
  ([value] (number value nil))
  ([value display] (if (nil? value) blank (format-number value display))))

(defn code
  "A stored code as words: `net30` is `Net 30`, `:past-due` is `Past due`;
   nil is `blank`."
  [value]
  (if (nil? value)
    blank
    (let [words (-> (if (keyword? value) (name value) (str value))
                    (str/replace #"[-_\s]+" " ")
                    (str/replace #"(?<=[A-Za-z])(?=\d)|(?<=\d)(?=[A-Za-z])" " ")
                    str/trim
                    text/lower-case)]
      (if (str/blank? words) blank (str (text/upper-case (subs words 0 1)) (subs words 1))))))
