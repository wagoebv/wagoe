(ns wagoe.search.shell.fts
  "The tsv column full-text search matches on PostgreSQL, with its GIN index.
   A trigger keeps it, since the regconfig cast is not immutable and so cannot
   be in an expression index or a generated column (BOU-1113)."
  (:require [next.jdbc :as jdbc]
            [wagoe.platform.database :as db]
            [wagoe.search.shell.query-sql :as query-sql]))

(def index-name "idx_search_documents_tsv")

(defn up
  "Migratus entry point: add tsv, fill it, keep it, index it."
  [config]
  (let [conn (db/migration-connectable config)]
    (when (= :postgresql (db/engine-of conn))
      (doseq [sql ["ALTER TABLE search_documents ADD COLUMN IF NOT EXISTS tsv tsvector"
                   (str "CREATE OR REPLACE FUNCTION search_documents_tsv() RETURNS trigger"
                        " LANGUAGE plpgsql AS $$ BEGIN NEW.tsv := " (query-sql/tsvector-sql "NEW.")
                        "; RETURN NEW; END $$")
                   "DROP TRIGGER IF EXISTS search_documents_tsv ON search_documents"
                   (str "CREATE TRIGGER search_documents_tsv BEFORE INSERT OR UPDATE OF"
                        " language, weight_a, weight_b, weight_c, weight_d ON search_documents"
                        " FOR EACH ROW EXECUTE PROCEDURE search_documents_tsv()")
                   (str "UPDATE search_documents SET tsv = " (query-sql/tsvector-sql ""))
                   (str "CREATE INDEX IF NOT EXISTS " index-name " ON search_documents USING GIN (tsv)")]]
        (jdbc/execute! conn [sql])))))

(defn down
  "Migratus entry point."
  [config]
  (let [conn (db/migration-connectable config)]
    (when (= :postgresql (db/engine-of conn))
      (doseq [sql [(str "DROP INDEX IF EXISTS " index-name)
                   "DROP TRIGGER IF EXISTS search_documents_tsv ON search_documents"
                   "DROP FUNCTION IF EXISTS search_documents_tsv()"
                   "ALTER TABLE search_documents DROP COLUMN IF EXISTS tsv"]]
        (jdbc/execute! conn [sql])))))
