(ns wagoe.search.shell.query-sql
  "SQL for a search, from what `wagoe.search.core.query` describes.

   Two query paths:
   - PostgreSQL: the stored tsv column + plainto_tsquery + ts_rank + ts_headline
   - Fallback (H2/SQLite/MySQL, PostgreSQL suggest without pg_trgm): the
     database adapter's case-insensitive `like`

   Filter values are matched against the JSON \"filters\" column using
   DB-appropriate syntax. Here rather than in core because the SQL is the
   store's business (BOU-875)."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [honey.sql :as sql]
            [wagoe.search.core.query :as qry]
            [wagoe.search.schema :as schema]))

;; =============================================================================
;; Filter SQL
;; =============================================================================

(defn- filter-sql
  "[sql & params] for the filter terms, each rendered by `term`, which gives
   [sql-fragment & params] for one [key values] pair."
  [term filters]
  (let [parts (map term (qry/filter-terms filters))]
    (into [(str/join " " (map first parts))] (mapcat rest) parts)))

(defn- placeholders [n] (str/join ", " (repeat n "?")))

(defn- postgres-term
  "One filter as a PostgreSQL condition on the JSON filters column:
     AND d.filters::jsonb->>?::text = ?
   or `IN (?, ...)` for a set value; an empty set matches nothing.

   The key is bound, not spliced: it comes from the request body, and a quote
   in it would otherwise end the literal and OR past the tenant filter. A NULL
   filters column or absent key makes the condition NULL, so the document is
   excluded."
  [[k vs]]
  (case (count vs)
    0 ["AND 1 = 0"]
    1 ["AND d.filters::jsonb->>?::text = ?" k (first vs)]
    (into [(str "AND d.filters::jsonb->>?::text IN (" (placeholders (count vs)) ")") k] vs)))

(defn- json-pair
  "\"key\":\"value\" as filters->json stores it, so a quote or backslash in a
   value is escaped on both sides."
  [k v]
  (let [pair (json/generate-string {k v})]
    (subs pair 1 (dec (count pair)))))

(defn- fallback-term
  "One filter as an H2/SQLite/MySQL condition:
     AND INSTR(filters, '\"<key>\":\"<val>\"') > 0
   or an OR group of them for a set value; an empty set matches nothing.

   String containment rather than JSON functions: H2 2.4 does not expose
   JSON_VALUE, JSON_EXTRACT, or ->> via JDBC prepared statements. Reliable
   because `filters->json` emits compact JSON with no spaces, so
   \"key\":\"value\" cannot match inside another key or value."
  [[k vs]]
  (case (count vs)
    0 ["AND 1 = 0"]
    1 ["AND INSTR(filters, ?) > 0" (json-pair k (first vs))]
    (into [(str "AND (" (str/join " OR " (repeat (count vs) "INSTR(filters, ?) > 0")) ")")]
          (map #(json-pair k %))
          vs)))

(defn- build-filter-sql-postgres [filters] (filter-sql postgres-term filters))
(defn- build-filter-sql-fallback [filters] (filter-sql fallback-term filters))

;; =============================================================================
;; PostgreSQL FTS SQL builders
;; =============================================================================

(defn tsvector-sql
  "SQL that builds the weighted tsvector of a row's four weight columns, each
   column named with `prefix` (\"NEW.\" in a trigger). The tsv column holds it,
   kept by a trigger: the regconfig cast is not immutable, so no expression
   index or generated column can (BOU-1113)."
  [prefix]
  ;; ::regconfig: the language is a text column, and to_tsvector takes a
  ;; regconfig; PostgreSQL refused the call (BOU-652).
  (str/join " || " (for [[col w] [["a" "A"] ["b" "B"] ["c" "C"] ["d" "D"]]]
                      (str "setweight(to_tsvector(" prefix "language::regconfig, coalesce(" prefix "weight_" col ",'')), '" w "')"))))

(def default-highlight-marks
  "What ts_headline puts around a match unless the index says otherwise."
  ["<b>" "</b>"])

(defn- headline-options
  "ts_headline's options, bound rather than spliced: the marks come from config.
   A quote or comma in a mark would change the other options, so it is refused."
  [[start stop :as marks]]
  (when-not (and (= 2 (count marks))
                 (every? #(and (string? %) (re-matches schema/highlight-mark-pattern %)) marks))
    (throw (ex-info "Highlight marks must be two strings of 1 to 16 characters, without \" or ,"
                    {:type :configuration-error :highlight-marks marks})))
  (str "MaxWords=20,MinWords=5,StartSel=\"" start "\",StopSel=\"" stop "\""))

(defn build-postgres-search-sql
  "Build a parameterized JDBC SQL vector for PostgreSQL FTS search.

   Matches the stored, GIN-indexed tsv against the tsquery, then ranks
   and optionally highlights results. Uses plainto_tsquery for safe
   handling of arbitrary user input (no FTS syntax required).

   Args:
     index-id    - string (e.g. \"product-search\")
     entity-type - string (e.g. \"product\")
     language    - string FTS config (e.g. \"english\")
     query       - string (user search query)
     limit       - integer
     offset      - integer
     highlight?  - boolean, or the [start stop] marks around a match
     filters     - map of keyword->any (optional, nil treated as empty)

   Returns:
     JDBC SQL vector [sql & params]"
  [index-id entity-type language query limit offset highlight? filters]
  (let [marks        (when highlight? (if (vector? highlight?) highlight? default-highlight-marks))
        snippet-expr (if marks
                       "ts_headline(d.language::regconfig, d.content_all, q.tsq, ?) AS snippet"
                       "NULL AS snippet")
        [filter-sql & filter-params] (build-filter-sql-postgres filters)
        ;; The CTE is inlined, so tsv @@ below can use its GIN index.
        sql (str "WITH docs AS ("
                 "  SELECT entity_type, entity_id, metadata, content_all, language, filters, tsv "
                 "  FROM search_documents "
                 "  WHERE index_id = ? AND entity_type = ? "
                 "), "
                 "q AS (SELECT plainto_tsquery(?::regconfig, ?) AS tsq) "
                 "SELECT d.entity_type, d.entity_id, d.metadata, "
                 "  ts_rank(d.tsv, q.tsq) AS score, "
                 snippet-expr " "
                 "FROM docs d, q "
                 "WHERE d.tsv @@ q.tsq "
                 filter-sql " "
                 "ORDER BY score DESC "
                 "LIMIT ? OFFSET ?")]
    (into [sql index-id entity-type language query]
          (concat (when marks [(headline-options marks)]) filter-params [limit offset]))))

(defn build-postgres-count-sql
  "Build a parameterized JDBC SQL vector for counting PostgreSQL FTS results.

   Args:
     index-id    - string
     entity-type - string
     language    - string
     query       - string
     filters     - map of keyword->any (optional, nil treated as empty)

   Returns:
     JDBC SQL vector [sql & params]"
  [index-id entity-type language query filters]
  (let [[filter-sql & filter-params] (build-filter-sql-postgres filters)
        sql (str "WITH docs AS ("
                 "  SELECT filters, tsv "
                 "  FROM search_documents "
                 "  WHERE index_id = ? AND entity_type = ? "
                 "), "
                 "q AS (SELECT plainto_tsquery(?::regconfig, ?) AS tsq) "
                 "SELECT count(*) AS cnt "
                 "FROM docs d, q "
                 "WHERE d.tsv @@ q.tsq "
                 filter-sql)]
    (into [sql index-id entity-type language query] filter-params)))

(defn build-trigram-threshold-sql
  "Set pg_trgm.word_similarity_threshold, which `<%` compares against, for the
   current transaction. Run it in the transaction of build-postgres-suggest-sql."
  [threshold]
  ["SELECT set_config('pg_trgm.word_similarity_threshold', ?, true)" (str threshold)])

(defn build-postgres-suggest-sql
  "Build a parameterized SQL vector for trigram similarity suggestions.

   Requires pg_trgm. word_similarity, not similarity: a prefix scored against a
   whole document stays under any useful threshold (BOU-661). The `<%` operator
   rather than a word_similarity comparison, so the trigram index on content_all
   can serve it; its threshold comes from build-trigram-threshold-sql (BOU-676).

   Args:
     index-id    - string
     entity-type - string
     query       - string (partial user input)
     limit       - integer
     filters     - map of keyword->any (optional)

   Returns:
     JDBC SQL vector [sql & params]"
  [index-id entity-type query limit filters]
  (let [[filter-sql & filter-params] (build-filter-sql-postgres filters)
        sql (str "SELECT entity_type, entity_id, metadata, "
                 "  word_similarity(?, content_all) AS score, "
                 "  NULL AS snippet "
                 "FROM search_documents d "
                 "WHERE index_id = ? AND entity_type = ? "
                 "  AND ? <% content_all "
                 filter-sql " "
                 "ORDER BY score DESC "
                 "LIMIT ?")]
    (-> [sql query index-id entity-type query]
        (into filter-params)
        (conj limit))))

;; =============================================================================
;; Fallback SQL builders (H2 / SQLite / MySQL, and PostgreSQL without pg_trgm)
;; =============================================================================
;;
;; `match` is the HoneySQL condition the database adapter's `like` builds for
;; content_all, e.g. (db-ports/like adapter :content_all :contains query).
;; The adapter lowers both sides in SQL; lowering the query here would fold it
;; with the JVM's locale, and a Turkish one turns "ID" into "ıd" (BOU-608).

(defn- fallback-sql
  "The LIKE fallback query: `select` columns, `match` and the filter in the
   WHERE clause, then `tail`. The filter and tail are [sql & params]."
  [select index-id entity-type match [filter-sql & filter-params] [tail & tail-params]]
  (let [[match-sql & match-params] (sql/format-expr match)]
    (-> [(str "SELECT " select " FROM search_documents d "
              "WHERE index_id = ? AND entity_type = ? AND " match-sql " "
              filter-sql tail)
         index-id entity-type]
        (into match-params)
        (into filter-params)
        (into tail-params))))

(def ^:private result-columns "entity_type, entity_id, metadata, NULL AS snippet, ")
(def ^:private search-columns (str result-columns "1.0 AS score"))
(def ^:private suggest-columns (str result-columns "0.5 AS score"))

(defn build-fallback-search-sql
  "Build a parameterized JDBC SQL vector for LIKE-based fallback search.
   Returns a static rank of 1.0, no snippet.

   Args:
     index-id    - string
     entity-type - string
     match       - the adapter's `like` condition on content_all
     limit       - integer
     offset      - integer
     filters     - map of keyword->any (optional, nil treated as empty)

   Returns:
     JDBC SQL vector [sql & params]"
  [index-id entity-type match limit offset filters]
  (fallback-sql search-columns index-id entity-type match
                (build-filter-sql-fallback filters)
                [" ORDER BY updated_at DESC LIMIT ? OFFSET ?" limit offset]))

(defn build-fallback-count-sql
  "Build a parameterized count SQL for fallback search.

   Args:
     index-id    - string
     entity-type - string
     match       - the adapter's `like` condition on content_all
     filters     - map of keyword->any (optional, nil treated as empty)

   Returns:
     JDBC SQL vector [sql & params]"
  [index-id entity-type match filters]
  (fallback-sql "count(*) AS cnt" index-id entity-type match
                (build-filter-sql-fallback filters) [""]))

(defn- like-suggest-sql
  [build-filter-sql index-id entity-type match limit filters]
  (fallback-sql suggest-columns index-id entity-type match
                (build-filter-sql filters)
                [" ORDER BY updated_at DESC LIMIT ?" limit]))

(defn build-fallback-suggest-sql
  "Build a LIKE-based fallback suggest query for H2, SQLite and MySQL.

   Args:
     index-id    - string
     entity-type - string
     match       - the adapter's `like` condition on content_all
     limit       - integer
     filters     - map of keyword->any (optional)

   Returns:
     JDBC SQL vector [sql & params]"
  ([index-id entity-type match limit]
   (build-fallback-suggest-sql index-id entity-type match limit nil))
  ([index-id entity-type match limit filters]
   (like-suggest-sql build-filter-sql-fallback index-id entity-type match limit filters)))

(defn build-postgres-like-suggest-sql
  "The LIKE suggest query with PostgreSQL's filter SQL, for a database without
   pg_trgm (BOU-661). Same arguments as build-fallback-suggest-sql."
  [index-id entity-type match limit filters]
  (like-suggest-sql build-filter-sql-postgres index-id entity-type match limit filters))

(defn- tenant-filter-sql
  "The search's filter SQL for one tenant, [\"AND <condition>\" & params]."
  [full-text? tenant-id]
  (if full-text?
    (build-filter-sql-postgres {:tenant-id tenant-id})
    (build-filter-sql-fallback {:tenant-id tenant-id})))

(defn- delete-sql
  "DELETE of one document, when `condition` [\"AND ...\" & params] holds.
   Only PostgreSQL takes the `d` alias its filter names; SQLite refuses one
   in a DELETE."
  [full-text? index-id entity-id [condition & params]]
  (into [(str "DELETE FROM search_documents" (when full-text? " d")
              " WHERE index_id = ? AND entity_id = ? " condition)
         index-id entity-id]
        params))

(defn build-tenant-delete-sql
  "DELETE of one document only when its tenant_id filter is `tenant-id`, with
   the filter SQL a search uses (BOU-1114)."
  [full-text? index-id entity-id tenant-id]
  (delete-sql full-text? index-id entity-id (tenant-filter-sql full-text? tenant-id)))

(defn build-tenant-owner-sql
  "Condition [sql & params]: the rows an upsert of `tenant-id`'s document may
   replace, its own and those naming no tenant (BOU-1121); with no `tenant-id`,
   only those naming none (BOU-1124). A row written before its index had a
   tenant filter is claimed, not refused, so a reindex can move it into a
   tenant. PostgreSQL's names the row `d`."
  [full-text? tenant-id]
  (let [no-tenant (if full-text?
                    "d.filters::jsonb->>'tenant_id' IS NULL"
                    "filters IS NULL OR INSTR(filters, '\"tenant_id\":') = 0")]
    (if tenant-id
      (let [[filter-sql & params] (tenant-filter-sql full-text? tenant-id)]
        ;; filter-sql opens with the AND that joins it to a WHERE.
        (into [(str "(" no-tenant " OR " (str/replace-first filter-sql #"^AND " "") ")")] params))
      [(str "(" no-tenant ")")])))

(defn build-upsert-delete-sql
  "The delete of an upsert without ON CONFLICT: the document's row, when
   `build-tenant-owner-sql` lets it be replaced."
  [full-text? index-id entity-id tenant-id]
  (let [[condition & params] (build-tenant-owner-sql full-text? tenant-id)]
    (delete-sql full-text? index-id entity-id (into [(str "AND " condition)] params))))
