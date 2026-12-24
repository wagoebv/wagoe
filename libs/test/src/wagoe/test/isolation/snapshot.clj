(ns wagoe.test.isolation.snapshot
  "A PostgreSQL database put back after every probe, and what a probe changed in
   it. Takes a superuser's datasource, apart from the app's own pool."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs])
  (:import [java.sql Connection]))

(def ^:private kept "wagoe_prove")

(defn- query [conn sql & params]
  (jdbc/execute! conn (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- q [ident] (str "\"" (str/replace ident "\"" "\"\"") "\""))

(defn tables
  "{\"public.users\" [column …]} of every table the app keeps, tenant schemas
   included; a generated column is left out, since nobody can write it."
  [conn]
  (->> (query conn "SELECT c.table_schema || '.' || c.table_name AS t, c.column_name AS c
                    FROM information_schema.columns c
                    JOIN information_schema.tables t USING (table_schema, table_name)
                    WHERE t.table_type = 'BASE TABLE' AND c.is_generated = 'NEVER'
                      AND c.table_schema NOT IN ('pg_catalog', 'information_schema', ?)
                    ORDER BY 1, c.ordinal_position" kept)
       (group-by :t)
       (into (sorted-map) (map (fn [[t cs]] [t (mapv :c cs)])))))

(defn- live [table] (str/join "." (map q (str/split table #"\." 2))))
(defn- copy [table] (str kept "." (q table)))
(defn- columns [cs] (str/join ", " (map q cs)))

(defn- row [table json] {:table table :row (json/parse-string json)})

(defn rows
  "Every row of `tables`, in the order it was written."
  [conn tables]
  (vec (for [t (keys tables)
             r (query conn (str "SELECT to_jsonb(x)::text AS r FROM " (live t) " x ORDER BY ctid"))]
         (row t (:r r)))))

(defn- unguarded!
  "Foreign keys and triggers off on `conn`: rows are put back table by table."
  [conn]
  (jdbc/execute! conn ["SET session_replication_role = replica"]))

(defn take!
  "Keep the database as it is now, for `changes` and `restore!`. Returns a
   snapshot on a connection of its own."
  [datasource]
  (let [conn (jdbc/get-connection datasource)
        ts   (tables conn)]
    (unguarded! conn)
    (jdbc/execute! conn [(str "DROP SCHEMA IF EXISTS " kept " CASCADE")])
    (jdbc/execute! conn [(str "CREATE SCHEMA " kept)])
    ;; Who was written to, so a probe costs a look at those tables only. An
    ;; unlogged table: the server never flushes it
    (jdbc/execute! conn [(str "CREATE UNLOGGED TABLE " kept ".touched (t text)")])
    (jdbc/execute! conn [(str "CREATE FUNCTION " kept ".touch() RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER AS $$
                               BEGIN INSERT INTO " kept ".touched VALUES (TG_TABLE_SCHEMA || '.' || TG_TABLE_NAME); RETURN NULL; END $$")])
    (jdbc/execute! conn [(str "GRANT USAGE ON SCHEMA " kept " TO PUBLIC")])
    (doseq [[t cs] ts]
      (jdbc/execute! conn [(str "CREATE TABLE " (copy t) " AS SELECT " (columns cs) " FROM " (live t))])
      (jdbc/execute! conn [(str "CREATE TRIGGER wagoe_prove_touch AFTER INSERT OR UPDATE OR DELETE OR TRUNCATE ON " (live t)
                                " FOR EACH STATEMENT EXECUTE FUNCTION " kept ".touch()")]))
    {:conn conn :tables ts}))

(defn- difference [conn table columns-of]
  (let [cs   (columns (columns-of table))
        side (fn [op from less]
               (format "SELECT '%s' AS op, r FROM (SELECT to_jsonb(x)::text AS r FROM (SELECT %s FROM %s) x EXCEPT ALL SELECT to_jsonb(y)::text FROM (SELECT %s FROM %s) y) d"
                       op cs from cs less))]
    (group-by :op (query conn (str (side "after" (live table) (copy table)) " UNION ALL "
                                   (side "before" (copy table) (live table)))))))

(defn changes
  "What differs from the snapshot: {:table :before :after}, a changed row
   giving both."
  [{:keys [conn tables]}]
  (when-let [touched (seq (query conn (str "SELECT DISTINCT t FROM " kept ".touched")))]
    (doall
     (for [t     (map :t touched)
           :when (contains? tables t)
           :let  [by    (difference conn t tables)
                  index (fn [op] (into {} (map (fn [{:keys [r]}]
                                                 (let [r (json/parse-string r)] [(or (get r "id") (get r "file_key") r) r])))
                                       (by op)))
                  [was is] [(index "before") (index "after")]]
           k     (distinct (concat (keys was) (keys is)))]
       {:table t :before (was k) :after (is k)}))))

(defn restore!
  "Put the tables `changes` names back."
  [{:keys [^Connection conn tables]} changes]
  (jdbc/with-transaction [tx conn]
    (jdbc/execute! tx [(str "DELETE FROM " kept ".touched")])
    (doseq [t (distinct (map :table changes)) :let [cs (columns (tables t))]]
      (jdbc/execute! tx [(str "DELETE FROM " (live t))])
      (jdbc/execute! tx [(str "INSERT INTO " (live t) " (" cs ") OVERRIDING SYSTEM VALUE SELECT " cs " FROM " (copy t))]))))

(defn fill!
  "Give the database at `datasource` exactly `rows`, whatever its boot wrote."
  [datasource rows]
  (with-open [conn (jdbc/get-connection datasource)]
    (unguarded! conn)
    (let [ts (tables conn)]
      (doseq [t (keys ts)] (jdbc/execute! conn [(str "DELETE FROM " (live t))]))
      (doseq [{:keys [table row]} rows :let [cs (columns (ts table))]]
        (jdbc/execute! conn [(str "INSERT INTO " (live table) " (" cs ") OVERRIDING SYSTEM VALUE SELECT " cs
                                  " FROM jsonb_populate_record(NULL::" (live table) ", ?::jsonb)")
                             (json/generate-string row)])))))

(defn close! [{:keys [^Connection conn]}] (.close conn))
