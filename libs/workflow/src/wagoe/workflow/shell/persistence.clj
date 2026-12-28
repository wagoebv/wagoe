(ns wagoe.workflow.shell.persistence
  "Database persistence for workflow instances and audit trail.

   Implements IWorkflowStore using next.jdbc + HoneySQL.
   Applies snake_case <-> kebab-case conversion at the DB boundary only."
  (:require [wagoe.workflow.ports :as ports]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set :as rs]
            [honey.sql :as sql]
            [wagoe.platform.database :as db]
            [wagoe.workflow.shell.tables :as tables]
            [clojure.tools.logging :as log]
            [clojure.edn :as edn])
  (:import [java.util Date UUID]
           [java.sql SQLException Timestamp]
           [java.time Instant LocalDateTime OffsetDateTime ZoneOffset]))

;; =============================================================================
;; Type conversion helpers
;; =============================================================================

(defn- str->uuid [s] (when s (UUID/fromString s)))
(defn- uuid->str [u] (when u (str u)))

(defn- instant->db [^Instant i] (when i (Timestamp/from i)))

(defn- db->instant
  "What each driver hands back for a TIMESTAMP WITH TIME ZONE column, as an
   Instant. SQLite has no such type and returns epoch millis — as text in a
   table created before BOU-502, where the column is still TEXT."
  [v]
  (condp instance? v
    Instant        v
    OffsetDateTime (.toInstant ^OffsetDateTime v)
    ;; MySQL's DATETIME, written and read in UTC (BOU-652).
    LocalDateTime  (.toInstant ^LocalDateTime v ZoneOffset/UTC)
    Date           (.toInstant ^Date v)
    Number         (Instant/ofEpochMilli (long v))
    String         (if-let [ms (parse-long v)]
                     (Instant/ofEpochMilli ms)
                     (Instant/parse v))
    nil))
(defn- kw->str
  "The whole keyword, namespace included: `name` dropped it, and a stored
   `:app/flow` came back as `:flow`, which no registered definition has (BOU-1156)."
  [k]
  (when k (if (keyword? k) (subs (str k) 1) (str k))))

(defn- str->kw [s] (when s (keyword s)))

(defn- stored-as
  "Matches `k` in `col`: written whole now, but a row written before BOU-1156
   holds only the name."
  [col k]
  (let [whole (kw->str k) bare (name k)]
    (if (= whole bare) [:= col whole] [:in col [whole bare]])))

;; =============================================================================
;; workflow_instances  — row <-> entity mapping
;; =============================================================================

(defn- instance->db
  "Convert a WorkflowInstance map to a DB row map (snake_case strings)."
  [instance]
  {:id           (uuid->str (:id instance))
   :workflow_id  (kw->str (:workflow-id instance))
   :entity_type  (kw->str (:entity-type instance))
   :entity_id    (uuid->str (:entity-id instance))
   :current_state (kw->str (:current-state instance))
   :created_at   (instant->db (:created-at instance))
   :updated_at   (instant->db (:updated-at instance))
   :metadata     (when-let [m (:metadata instance)]
                   (pr-str m))})

(defn- db->instance
  "Convert a DB row map to a WorkflowInstance map (kebab-case keywords)."
  [row]
  (when row
    (cond-> {:id            (str->uuid (:id row))
             :workflow-id   (str->kw (:workflow_id row))
             :entity-type   (str->kw (:entity_type row))
             :entity-id     (str->uuid (:entity_id row))
             :current-state (str->kw (:current_state row))
             :created-at    (db->instant (:created_at row))
             :updated-at    (db->instant (:updated_at row))}
      (:metadata row)
      (assoc :metadata (edn/read-string (:metadata row))))))

;; =============================================================================
;; workflow_audit  — row <-> entry mapping
;; =============================================================================

(defn- entry->db
  "Convert an AuditEntry map to a DB row map."
  [entry]
  {:id           (uuid->str (:id entry))
   :instance_id  (uuid->str (:instance-id entry))
   :workflow_id  (kw->str (:workflow-id entry))
   :entity_type  (kw->str (:entity-type entry))
   :entity_id    (uuid->str (:entity-id entry))
   :transition   (kw->str (:transition entry))
   :from_state   (kw->str (:from-state entry))
   :to_state     (kw->str (:to-state entry))
   :actor_id     (uuid->str (:actor-id entry))
   :actor_roles  (when-let [r (:actor-roles entry)] (pr-str r))
   :context      (when-let [c (:context entry)] (pr-str c))
   :occurred_at  (instant->db (:occurred-at entry))})

(defn- db->entry
  "Convert a DB row map to an AuditEntry map."
  [row]
  (when row
    (cond-> {:id          (str->uuid (:id row))
             :instance-id (str->uuid (:instance_id row))
             :workflow-id (str->kw (:workflow_id row))
             :entity-type (str->kw (:entity_type row))
             :entity-id   (str->uuid (:entity_id row))
             :transition  (str->kw (:transition row))
             :from-state  (str->kw (:from_state row))
             :to-state    (str->kw (:to_state row))
             :occurred-at (db->instant (:occurred_at row))}
      (:actor_id row)    (assoc :actor-id (str->uuid (:actor_id row)))
      (:actor_roles row) (assoc :actor-roles (edn/read-string (:actor_roles row)))
      (:context row)     (assoc :context (edn/read-string (:context row))))))

;; =============================================================================
;; IWorkflowStore implementation
;; =============================================================================

(defn delete-entity-instances!
  "Delete every instance of the entity, with its audit log, on `connectable`
   and without a transaction of its own: the caller's, when there is one,
   decides (BOU-563). Returns the number of instances deleted."
  [connectable entity-type entity-id]
  (let [by-entity [:and
                   (stored-as :entity_type entity-type)
                   [:= :entity_id (uuid->str entity-id)]]]
    (jdbc/execute! connectable (sql/format {:delete-from :workflow_audit :where by-entity}))
    (:next.jdbc/update-count
     (jdbc/execute-one! connectable (sql/format {:delete-from :workflow_instances :where by-entity})))))

(defn- unique-violation?
  "SQLState 23505 (PostgreSQL, H2), MySQL's 1062, or SQLite's result code,
   which it reports only in the message."
  [^SQLException e]
  (or (= "23505" (.getSQLState e))
      (= 1062 (.getErrorCode e))
      (boolean (re-find #"SQLITE_CONSTRAINT_UNIQUE|UNIQUE constraint failed" (str (ex-message e))))))

(defn- connectable
  "What the store runs a statement on: `db/connectable-for`, refused when tenant
   work would reach public's tables (`tables/refuse-shared-tables!`)."
  [datasource]
  (doto (db/connectable-for datasource) tables/refuse-shared-tables!))

(defn latest-instances
  "The newest instance of each of `entity-ids` that has one, by entity id, in one
   query. Without the metadata: a list doesn't show it."
  [datasource entity-type entity-ids]
  (if (empty? entity-ids)
    {}
    (let [by-text (into {} (map (juxt uuid->str identity)) entity-ids)]
      ;; Newest first, and the first of an entity stays: as find-instance-by-entity
      (reduce (fn [found row]
                (update found (by-text (:entity_id row)) #(or % (db->instance row))))
              {}
              (jdbc/execute! (connectable datasource)
                             (sql/format {:select   [:id :workflow_id :entity_type :entity_id
                                                     :current_state :created_at :updated_at]
                                          :from     [:workflow_instances]
                                          :where    [:and
                                                     (stored-as :entity_type entity-type)
                                                     [:in :entity_id (keys by-text)]]
                                          :order-by [[:created_at :desc]]})
                             {:builder-fn rs/as-unqualified-lower-maps})))))

(def ^:private sort-columns
  "What `list-instances` sorts by: its :sort keys and their columns."
  {:workflow-id   :workflow_id
   :entity-type   :entity_type
   :current-state :current_state
   :created-at    :created_at
   :updated-at    :updated_at})

(defrecord WorkflowStore [datasource]
  ports/ITransactionalWorkflowStore

  (store-in-tx [_ tx]
    (if-let [conn (db/tx-connection tx)]
      (->WorkflowStore conn)
      (throw (ex-info "A workflow store joins an open transaction, not a datasource"
                      {:type    :validation-error
                       :message "Pass the transaction from with-transaction; a datasource would autocommit"}))))

  ports/IWorkflowStore

  (save-instance! [_ instance]
    (log/debug "Saving workflow instance" {:id (:id instance)})
    (let [row    (instance->db instance)
          conn   (connectable datasource)
          insert #(jdbc/execute-one! conn
                                     (sql/format {:insert-into :workflow_instances
                                                  :values      [row]})
                                     {:return-keys true
                                      :builder-fn  rs/as-unqualified-lower-maps})]
      (try
        ;; In a caller's transaction, a savepoint: the engine reads the winning
        ;; instance after a conflict.
        (db/in-savepoint (db/tx-connection conn) insert)
        (catch SQLException e
          (throw (if (unique-violation? e)
                   (ex-info "The entity already has an instance of this workflow"
                            {:type        :conflict
                             :workflow-id (:workflow-id instance)
                             :entity-type (:entity-type instance)
                             :entity-id   (:entity-id instance)}
                            e)
                   e)))))
    instance)

  (find-instance [_ instance-id]
    (log/debug "Finding workflow instance" {:id instance-id})
    (let [row (jdbc/execute-one! (connectable datasource)
                                 (sql/format {:select [:*]
                                              :from   [:workflow_instances]
                                              :where  [:= :id (uuid->str instance-id)]})
                                 {:builder-fn rs/as-unqualified-lower-maps})]
      (db->instance row)))

  (find-instance-by-entity [_ entity-type entity-id]
    (log/debug "Finding workflow instance by entity"
               {:entity-type entity-type :entity-id entity-id})
    (let [row (jdbc/execute-one! (connectable datasource)
                                 (sql/format {:select   [:*]
                                              :from     [:workflow_instances]
                                              :where    [:and
                                                         (stored-as :entity_type entity-type)
                                                         [:= :entity_id   (uuid->str entity-id)]]
                                              :order-by [[:created_at :desc]]
                                              :limit    1})
                                 {:builder-fn rs/as-unqualified-lower-maps})]
      (db->instance row)))

  (update-instance-state! [_ instance-id new-state]
    (log/debug "Updating workflow instance state"
               {:id instance-id :new-state new-state})
    (let [conn (connectable datasource)]
      (jdbc/execute-one! conn
                         (sql/format {:update :workflow_instances
                                      :set    {:current_state (kw->str new-state)
                                               :updated_at    (instant->db (Instant/now))}
                                      :where  [:= :id (uuid->str instance-id)]})
                         {:builder-fn rs/as-unqualified-lower-maps})
      ;; Re-fetch and return updated instance
      (db->instance (jdbc/execute-one! conn
                                       (sql/format {:select [:*]
                                                    :from   [:workflow_instances]
                                                    :where  [:= :id (uuid->str instance-id)]})
                                       {:builder-fn rs/as-unqualified-lower-maps}))))

  (save-audit-entry! [_ entry]
    (log/debug "Saving audit entry" {:id (:id entry)})
    (let [row (entry->db entry)]
      (jdbc/execute-one! (connectable datasource)
                         (sql/format {:insert-into :workflow_audit
                                      :values      [row]})
                         {:return-keys true
                          :builder-fn  rs/as-unqualified-lower-maps}))
    entry)

  (find-audit-log [_ instance-id]
    (log/debug "Fetching audit log" {:instance-id instance-id})
    (let [rows (jdbc/execute! (connectable datasource)
                              (sql/format {:select   [:*]
                                           :from     [:workflow_audit]
                                           :where    [:= :instance_id (uuid->str instance-id)]
                                           :order-by [[:occurred_at :asc]]})
                              {:builder-fn rs/as-unqualified-lower-maps})]
      (mapv db->entry rows)))

  (list-instances [_ opts]
    (log/debug "Listing workflow instances" opts)
    (let [{:keys [workflow-id entity-type entity-id current-state limit offset sort dir]
           :or {limit 50 offset 0}} opts
          sort-column (get sort-columns sort)
          conditions (cond-> []
                       workflow-id   (conj (stored-as :workflow_id workflow-id))
                       entity-type   (conj (stored-as :entity_type entity-type))
                       entity-id     (conj [:= :entity_id (uuid->str entity-id)])
                       current-state (conj (stored-as :current_state current-state)))
          query (cond-> {:select   [:*]
                         :from     [:workflow_instances]
                         :order-by (if sort-column
                                     [[sort-column (if (= :desc dir) :desc :asc)] [:updated_at :desc]]
                                     [[:updated_at :desc]])
                         :limit    limit
                         :offset   offset}
                  (seq conditions)
                  (assoc :where (if (= 1 (count conditions))
                                  (first conditions)
                                  (into [:and] conditions))))
          rows (jdbc/execute! (connectable datasource)
                              (sql/format query)
                              {:builder-fn rs/as-unqualified-lower-maps})]
      (mapv db->instance rows)))

  (delete-instance! [_ instance-id]
    (log/debug "Deleting workflow instance" {:id instance-id})
    (let [delete! (fn [tx]
                    ;; The audit rows reference the instance.
                    (jdbc/execute! tx (sql/format {:delete-from :workflow_audit
                                                   :where       [:= :instance_id (uuid->str instance-id)]}))
                    (-> (jdbc/execute-one! tx (sql/format {:delete-from :workflow_instances
                                                           :where       [:= :id (uuid->str instance-id)]}))
                        :next.jdbc/update-count
                        pos?))
          conn    (connectable datasource)]
      ;; On a caller's transaction, that one decides.
      (if (db/tx-connection conn)
        (delete! conn)
        (jdbc/with-transaction [tx conn] (delete! tx))))))

(defn create-workflow-store
  "Create a WorkflowStore backed by a JDBC datasource.

   Args:
     datasource - javax.sql.DataSource (from db-context)

   Returns:
     WorkflowStore implementing IWorkflowStore"
  [datasource]
  (->WorkflowStore datasource))
