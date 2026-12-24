(ns wagoe.test.isolation.seed
  "Rows for one tenant in every table that has none, made up from the table's
   own columns, keys and checks, so an app needs no seed of its own to start."
  (:require [clojure.string :as str]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]))

(defn- query [conn sql & params]
  (jdbc/execute! conn (into [sql] params) {:builder-fn rs/as-unqualified-lower-maps}))

(defn- q [ident] (str "\"" (str/replace ident "\"" "\"\"") "\""))

(defn- columns [conn schema]
  (group-by :t (query conn "SELECT table_name AS t, column_name AS c, udt_name AS type, is_nullable = 'YES' AS nullable,
                                   column_default IS NOT NULL OR is_identity = 'YES' OR is_generated = 'ALWAYS' AS filled,
                                   is_generated = 'ALWAYS' OR is_identity = 'YES' AS fixed, character_maximum_length AS len
                            FROM information_schema.columns
                            JOIN information_schema.tables USING (table_schema, table_name)
                            WHERE table_schema = ? AND table_type = 'BASE TABLE' ORDER BY ordinal_position" schema)))

(defn- foreign-keys
  "[table column] -> [schema table column] it points at, single-column keys."
  [conn schema]
  (into {} (for [{:keys [t c pn pt pc]}
                 (query conn "SELECT r.relname AS t, a.attname AS c, fn.nspname AS pn, f.relname AS pt, fa.attname AS pc
                              FROM pg_constraint k JOIN pg_class r ON r.oid = k.conrelid JOIN pg_namespace n ON n.oid = r.relnamespace
                              JOIN pg_class f ON f.oid = k.confrelid JOIN pg_namespace fn ON fn.oid = f.relnamespace
                              JOIN pg_attribute a ON a.attrelid = r.oid AND a.attnum = k.conkey[1]
                              JOIN pg_attribute fa ON fa.attrelid = f.oid AND fa.attnum = k.confkey[1]
                              WHERE k.contype = 'f' AND n.nspname = ? AND array_length(k.conkey, 1) = 1" schema)]
             [[t c] [pn pt pc]])))

(defn- checks
  "[table column] -> a value its CHECK … IN or enum type accepts."
  [conn schema]
  (merge
   (into {} (for [{:keys [t def]} (query conn "SELECT r.relname AS t, pg_get_constraintdef(k.oid) AS def FROM pg_constraint k
                                                JOIN pg_class r ON r.oid = k.conrelid JOIN pg_namespace n ON n.oid = r.relnamespace
                                                WHERE k.contype = 'c' AND n.nspname = ?" schema)
                  :let [[_ c v] (re-find #"\(+\"?(\w+)\"?\)?(?:::\w+)? = ANY \(+ARRAY\['([^']*)'" def)] :when c]
              [[t c] v]))
   (into {} (for [{:keys [t c v]} (query conn "SELECT c.table_name AS t, c.column_name AS c, min(e.enumlabel) AS v
                                                FROM information_schema.columns c JOIN pg_type ty ON ty.typname = c.udt_name
                                                JOIN pg_enum e ON e.enumtypid = ty.oid WHERE c.table_schema = ? GROUP BY 1, 2" schema)]
              [[t c] v]))))

(defn made-up
  "A text for column `c` of type `type`, as PostgreSQL would read it, or nil."
  [word n {:keys [t c type len]}]
  (let [text (cond
               ;; A list kept as text, read back as JSON or EDN
               (re-find #"(permissions|preferences|settings|options|scopes|roles|tags|codes|items|metadata)$" c) "[]"
               (re-find #"email" c)          (str word "-" t "-" n "@" word ".example.com")
               (re-find #"url|link|uri" c)   (str "https://" word ".example.com/" t "/" n)
               :else                         (str word " " (str/replace c "_" " ") " " n))]
    (case type
      ("varchar" "text" "bpchar" "citext") (cond-> text (and len (< len (count text))) (subs 0 len))
      "uuid"                               (str (random-uuid))
      ("int2" "int4" "int8")               (str n)
      ("numeric" "float4" "float8" "money") (str n ".5")
      "bool"                               "false"
      ("timestamp" "timestamptz" "date")   "now"
      ("time" "timetz")                    "12:00"
      ("json" "jsonb")                     "{}"
      "bytea"                              ""
      (when (str/starts-with? type "_")    "{}"))))

(defn- mine
  "The ids this tenant has in the parent, to point at."
  [conn tenant-id ids [schema table column]]
  (or (seq (ids table))
      (let [cs (set (map :c (query conn "SELECT column_name AS c FROM information_schema.columns WHERE table_schema = ? AND table_name = ?" schema table)))]
        (when (or (cs "tenant_id") (not= schema "public"))
          (map :v (query conn (str "SELECT " (q column) "::text AS v FROM " (q schema) "." (q table)
                                   (when (cs "tenant_id") (str " WHERE tenant_id::text = '" tenant-id "'")) " LIMIT 2")))))))

(defn- insert! [conn schema table row types]
  (jdbc/execute! conn (into [(str "INSERT INTO " (q schema) "." (q table) " (" (str/join ", " (map q (keys row))) ") VALUES ("
                                  (str/join ", " (for [c (keys row)] (str "?::text::" (q (types c))))) ")")]
                            (vals row))))

(defn fill!
  "Two rows of `tenant-id` in every table of `schema` that can say it is that
   tenant's and holds none of its rows. `ids` are parents to point at,
   {\"users\" [id]}. Returns {table reason} for those it could not fill."
  [datasource {:keys [schema tenant-id word ids per-tenant?]}]
  (with-open [conn (jdbc/get-connection datasource)]
    (let [tables (columns conn schema)
          fks    (foreign-keys conn schema)
          ok     (checks conn schema)
          todo   (for [[t cs] tables
                       :when (not (str/ends-with? t "schema_migrations"))
                       :when (or per-tenant? (some #(= "tenant_id" (:c %)) cs))
                       :when (empty? (query conn (str "SELECT 1 FROM " (q schema) "." (q t)
                                                      (when-not per-tenant? (str " WHERE tenant_id::text = '" tenant-id "'")) " LIMIT 1")))]
                   t)
          one!   (fn [t n]
                   (let [cs  (tables t)
                         row (into {} (for [{:keys [c nullable filled fixed] :as col} cs
                                            :when (not fixed)
                                            :let [parent (fks [t c])
                                                  v (cond
                                                      (= "tenant_id" c)  (str tenant-id)
                                                      parent             (let [vs (mine conn tenant-id ids parent)] (nth vs (dec n) (first vs)))
                                                      (ok [t c])         (ok [t c])
                                                      (re-find #"deleted|expires|revoked|locked" c) (when-not (or nullable filled) (made-up word n col))
                                                      ;; A default is what most rows have; a text says whose the row is
                                                      (and filled (not (#{"varchar" "text"} (:type col)))) nil
                                                      (and filled (:len col) (< (:len col) 30)) nil
                                                      :else              (made-up word n col))]
                                            :when v]
                                        [c v]))]
                     (insert! conn schema t row (into {} (map (juxt :c :type)) cs))))]
      ;; Parents come first by trying again: a child fails until its parent is there
      (loop [left (set todo), rounds 5]
        (let [failed (into {} (for [t left
                                    :let [e (try (one! t 1) (try (one! t 2) (catch Exception _ nil)) nil
                                                 (catch Exception e (first (str/split-lines (ex-message e)))))]
                                    :when e]
                                [t e]))]
          (if (or (empty? failed) (zero? rounds) (= (count failed) (count left)))
            failed
            (recur (set (keys failed)) (dec rounds))))))))
