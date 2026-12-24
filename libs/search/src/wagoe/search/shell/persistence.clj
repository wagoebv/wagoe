(ns wagoe.search.shell.persistence
  "Database persistence for search documents.

   Implements ISearchStore using next.jdbc + HoneySQL for DML
   and raw parameterized SQL for FTS-specific queries.

   Strategies chosen by the adapter's capabilities (ADR-039):
   - :full-text — to_tsvector/plainto_tsquery + ts_rank + ts_headline, and
     pg_trgm suggestions where it is installed; without it, a LOWER/LIKE fallback
   - :on-conflict — INSERT … ON CONFLICT DO UPDATE; without it, delete and
     insert in one transaction"
  (:require [wagoe.search.ports :as ports]
            [wagoe.search.core.index :as index]
            [wagoe.search.core.query :as qry]
            [wagoe.search.shell.query-sql :as query-sql]
            [wagoe.platform.database :as db]
            [wagoe.platform.ports.database :as db-ports]
            [wagoe.search.shell.trigram :as trigram]
            [cheshire.core :as json]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [honey.sql :as sql]
            [clojure.tools.logging :as log]
            [clojure.edn :as edn])
  (:import [java.util UUID]))

;; =============================================================================
;; Type conversion helpers
;; =============================================================================

(defn- uuid->str [u] (when u (str u)))
(defn- str->uuid [s] (when s (UUID/fromString s)))
(defn- kw->str   [k] (when k (name k)))
(defn- str->kw   [s] (when s (keyword s)))

(defn- stored-filters
  "A filter map as the filters column holds it: snake_case keys, string values;
   of two keys with one spelling, the last wins."
  [filters]
  (into {} (map (fn [[k v]] [(index/filter-key->json-key k) (str v)])) filters))

(defn- filters->json
  "Serialize a filter map to a JSON string with snake_case keys.

   {:tenant-id \"abc\" :status \"active\"} => \"{\\\"tenant_id\\\":\\\"abc\\\",\\\"status\\\":\\\"active\\\"}\"

   Returns nil when filters is nil or empty. A stored value is one string;
   only a query's filter value may be a set."
  [filters]
  (when (seq filters)
    (json/generate-string (stored-filters filters))))

;; =============================================================================
;; Row <-> Entity mapping
;; =============================================================================

(defn- doc->db
  "Convert a SearchDocument map to a DB row map (snake_case strings)."
  [doc]
  {:id          (:id doc)
   :index_id    (kw->str (:index-id doc))
   :entity_type (kw->str (:entity-type doc))
   :entity_id   (uuid->str (:entity-id doc))
   :language    (or (:language doc) "english")
   :weight_a    (or (:weight-a doc) "")
   :weight_b    (or (:weight-b doc) "")
   :weight_c    (or (:weight-c doc) "")
   :weight_d    (or (:weight-d doc) "")
   :content_all (or (:content-all doc) "")
   :metadata    (when-let [m (:metadata doc)] (pr-str m))
   :filters     (filters->json (:filters doc))
   :updated_at  (str (:updated-at doc))})

(defn- db->result
  "Convert a DB row map to a SearchResult map."
  [row]
  (when row
    (cond-> {:entity-type (str->kw (:entity_type row))
             :entity-id   (str->uuid (:entity_id row))
             :rank        (double (or (:score row) 1.0))  ; `rank` is reserved in MySQL (BOU-651)
             :snippet     (:snippet row)}
      (:metadata row)
      (assoc :metadata (edn/read-string (:metadata row))))))

(defn- trigram?
  "Whether to suggest by pg_trgm. `state` is nil until the probe says yes,
   so an extension created after boot is picked up and a failed read is not;
   :unusable, once PostgreSQL could not resolve the operator, is final."
  [state datasource]
  (case @state
    :installed true
    :unusable  false
    (and (trigram/installed? datasource)
         (= :installed (swap! state #(or % :installed))))))

(defn- trigram-suggest
  "Rows suggested by pg_trgm, or nil, and `state` :unusable, when PostgreSQL
   cannot resolve its operator: pg_trgm in a schema off the search_path (BOU-676)."
  [datasource state threshold sql-vec]
  (try
    ;; A savepoint, or the failure below would end the caller's transaction
    (db/in-savepoint
     (db/tx-connection datasource)
     #(jdbc/with-transaction [tx datasource]
        (jdbc/execute! tx (query-sql/build-trigram-threshold-sql threshold))
        (jdbc/execute! tx sql-vec {:builder-fn rs/as-unqualified-lower-maps})))
    (catch java.sql.SQLException e
      (when-not (= "42883" (.getSQLState e)) (throw e))
      (log/warn "pg_trgm is installed but not on the search_path; suggestions use LIKE"
                {:error (.getMessage e)})
      (reset! state :unusable)
      nil)))

(defn- doc-tenant
  "The tenant `doc`'s filters store, or nil when they name none. One the guard
   cannot check, blank or a collection, is a :validation-error (BOU-1121)."
  [{:keys [filters index-id]}]
  (when (some (comp index/tenant-key? key) filters)
    (when-not (index/names-tenant? filters false)
      (throw (ex-info "A search document's :tenant-id must be one tenant"
                      {:type :validation-error :field :tenant-id :index-id index-id})))
    (get (stored-filters filters) "tenant_id")))

(defn- another-tenants
  "Indexing `doc` would replace another tenant's document under its entity id
   (BOU-1121). A :conflict, which HTTP answers with a 409."
  [doc]
  (ex-info "Search document belongs to another tenant"
           {:type      :conflict
            :index-id  (:index-id doc)
            :entity-id (:entity-id doc)
            :message   "Another tenant's search document has this entity id"}))

;; =============================================================================
;; ISearchStore implementation
;; =============================================================================

(defn- on-conflict-upsert!
  "Rows written: none when the document there is another tenant's, which row
   security, where it is on, refuses with 42501 before the guard says so."
  [connectable sql-vec]
  (try
    (db/in-savepoint (db/tx-connection connectable)
                     #(::jdbc/update-count (jdbc/execute-one! connectable sql-vec)))
    (catch java.sql.SQLException e
      (if (= "42501" (.getSQLState e)) 0 (throw e)))))

(defn- content-match
  "The adapter's case-insensitive LIKE on content_all, for the fallback queries."
  [adapter query]
  (db-ports/like adapter :content_all :contains (qry/sanitize-query query)))

;; Through db/connectable-for, so a tenant's search runs in its transaction
(defrecord SearchStore [datasource adapter full-text? on-conflict? trigram-state]
  ports/ISearchStore

  (upsert-document! [_ doc]
    (log/debug "Upserting search document"
               {:index-id (:index-id doc) :entity-id (:entity-id doc)})
    (let [row    (doc->db doc)
          tenant (doc-tenant doc)]
      (if on-conflict?
        ;; Native ON CONFLICT ... DO UPDATE SET ... = EXCLUDED.*, where the
        ;; row is this tenant's or no tenant's; with no tenant, no tenant's.
        (let [[upsert & params] (sql/format
                                 {:insert-into   (if full-text? [:search_documents :d] :search_documents)
                                  :values        [row]
                                  :on-conflict   [:index_id :entity_id]
                                  ;; Every column but the key, so a column added to doc->db is updated too.
                                  :do-update-set (vec (remove #{:id :index_id :entity_id} (keys row)))})
              ;; The guard goes last: DO UPDATE SET ends the statement.
              [guard & guard-params] (query-sql/build-tenant-owner-sql full-text? tenant)
              sql-vec (into [(str upsert " WHERE " guard)] (concat params guard-params))]
          (when (zero? (on-conflict-upsert! (db/connectable-for datasource) sql-vec))
            (throw (another-tenants doc))))
        ;; No ON CONFLICT: delete the row this document may replace, then
        ;; insert, in one transaction. A row left is another tenant's.
        (jdbc/with-transaction [tx (db/connectable-for datasource)]
          (let [deleted (::jdbc/update-count
                         (jdbc/execute-one! tx (query-sql/build-upsert-delete-sql
                                                full-text? (:index_id row) (:entity_id row) tenant)))]
            (when (and (zero? deleted)
                       (jdbc/execute-one! tx (sql/format {:select [1] :from [:search_documents]
                                                          :where  [:and [:= :index_id (:index_id row)]
                                                                   [:= :entity_id (:entity_id row)]]})))
              (throw (another-tenants doc))))
          (jdbc/execute-one! tx (sql/format {:insert-into :search_documents :values [row]})))))
    doc)

  (delete-document! [_ index-id entity-id]
    (log/debug "Deleting search document"
               {:index-id index-id :entity-id entity-id})
    (jdbc/execute-one!
     (db/connectable-for datasource)
     (sql/format {:delete-from :search_documents
                  :where       [:and
                                [:= :index_id (kw->str index-id)]
                                [:= :entity_id (uuid->str entity-id)]]})
     {:builder-fn rs/as-unqualified-lower-maps})
    nil)

  (search-documents [_ index-id entity-type query opts]
    (log/debug "Searching documents"
               {:index-id index-id :entity-type entity-type :query query})
    (let [{:keys [language limit offset highlight? highlight-marks filters]
           :or   {limit 20 offset 0 language "english" highlight? false}} opts
          sql-vec (if full-text?
                    (query-sql/build-postgres-search-sql
                     (kw->str index-id) (kw->str entity-type)
                     language query limit offset (and highlight? (or highlight-marks true)) filters)
                    (query-sql/build-fallback-search-sql
                     (kw->str index-id) (kw->str entity-type)
                     (content-match adapter query) limit offset filters))
          rows (jdbc/execute! (db/connectable-for datasource) sql-vec
                              {:builder-fn rs/as-unqualified-lower-maps})]
      (mapv db->result rows)))

  (count-results [_ entity-type query opts]
    (log/debug "Counting search results"
               {:entity-type entity-type :query query})
    (let [{:keys [language index-id filters] :or {language "english"}} opts
          sql-vec (if full-text?
                    (query-sql/build-postgres-count-sql
                     (kw->str index-id) (kw->str entity-type)
                     language query filters)
                    (query-sql/build-fallback-count-sql
                     (kw->str index-id) (kw->str entity-type)
                     (content-match adapter query) filters))
          row (jdbc/execute-one! (db/connectable-for datasource) sql-vec
                                 {:builder-fn rs/as-unqualified-lower-maps})]
      (int (or (:cnt row) 0))))

  (suggest-documents [_ index-id entity-type query opts]
    (log/debug "Suggesting documents"
               {:index-id index-id :entity-type entity-type :query query})
    (let [{:keys [limit filters]
           :or   {limit 5}} opts
          ;; or, not :or: an explicit nil would reach set_config as '' and fail.
          threshold (or (:threshold opts) 0.3)
          idx     (kw->str index-id)
          et      (kw->str entity-type)
          rows    (or (when (and full-text? (trigram? trigram-state datasource))
                        (trigram-suggest (db/connectable-for datasource) trigram-state threshold
                                         (query-sql/build-postgres-suggest-sql idx et query limit filters)))
                      (let [match (content-match adapter query)]
                        (jdbc/execute! (db/connectable-for datasource)
                                       (if full-text?
                                         (query-sql/build-postgres-like-suggest-sql idx et match limit filters)
                                         (query-sql/build-fallback-suggest-sql idx et match limit filters))
                                       {:builder-fn rs/as-unqualified-lower-maps})))]
      (mapv db->result rows)))

  (count-documents [_ index-id]
    (log/debug "Counting documents" {:index-id index-id})
    (let [row (jdbc/execute-one!
               (db/connectable-for datasource)
               (sql/format {:select [:%count.*]
                            :from   [:search_documents]
                            :where  [:= :index_id (kw->str index-id)]})
               {:builder-fn rs/as-unqualified-lower-maps})]
      (int (or (first (vals row)) 0))))

  ports/ISearchStoreTenantDeletion
  (delete-tenant-document! [_ index-id entity-id tenant-id]
    (log/debug "Deleting tenant search document"
               {:index-id index-id :entity-id entity-id})
    (jdbc/execute-one!
     (db/connectable-for datasource)
     (query-sql/build-tenant-delete-sql full-text? (kw->str index-id) (uuid->str entity-id) tenant-id))
    nil))

(defn create-search-store
  "Create a SearchStore backed by a JDBC datasource.

   Args:
     datasource - javax.sql.DataSource
     adapter    - the database's DBAdapter; its :full-text and :on-conflict
                  capabilities choose the query and upsert strategies

   Returns:
     SearchStore implementing ISearchStore"
  [datasource adapter]
  (->SearchStore datasource
                 adapter
                 (db-ports/capable? adapter :full-text)
                 (db-ports/capable? adapter :on-conflict)
                 (atom nil)))
