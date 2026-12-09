(ns shop.order.shell.persistence
  "Persistence layer for order module."
  (:require [shop.order.ports :as ports]
            [wagoe.core.utils.type-conversion :as tc]
            [wagoe.platform.database :as db])
  (:import [java.time Instant LocalDate]))

(defn- date->iso
  "A DATE column as the schema's YYYY-MM-DD. Drivers return java.sql.Date,
   whose JSON form depends on the JVM's time zone."
  [v]
  (cond (instance? java.sql.Date v) (str (.toLocalDate ^java.sql.Date v))
        (instance? LocalDate v) (str v)
        :else v))

(def ^:private enum-fields
  "Keywords in Clojure, strings in the database."
  #{:status})

(def ^:private boolean-fields
  "SQLite reads a boolean back as 0 or 1, and 0 is truthy."
  #{})

(def ^:private uuid-fields
  "SQLite reads a UUID back as a string."
  #{:id})

(def ^:private inst-fields
  "H2 reads a timestamp back as an OffsetDateTime, SQLite as a string."
  #{:created-at :updated-at :deleted-at})

(def ^:private decimal-fields
  "SQLite reads a decimal back as a double."
  #{:total})

(defn- coerce [m ks read? f]
  (reduce (fn [m k] (cond-> m (read? (get m k)) (update k f))) m ks))

(defn- ->row [entity]
  (coerce entity enum-fields keyword? name))

(defn- ->entity [row]
  (some-> row
          (update-vals date->iso)
          (coerce enum-fields string? keyword)
          (coerce boolean-fields number? (complement zero?))
          (coerce uuid-fields string? parse-uuid)
          (coerce inst-fields some? #(or (tc/string->instant %) %))
          (coerce decimal-fields number? bigdec)))

(defn- select-by-id [db-ctx id]
  (->entity (db/execute-one! db-ctx {:select [:*] :from [:orders] :where [:= :id id]})))

(defrecord DatabaseOrderRepository [db-ctx]
  ports/IOrderRepository
  (create [_this entity]
    (db/execute-update! db-ctx {:insert-into :orders :values [(->row entity)]})
    (select-by-id db-ctx (:id entity)))
  (find-by-id [_this id]
    (select-by-id db-ctx id))
  (find-all [_this opts]
    (mapv ->entity (db/execute-query! db-ctx {:select [:*]
                                              :from [:orders]
                                              :order-by [[:created-at :asc] [:id :asc]]
                                              :limit (or (:limit opts) 20)
                                              :offset (or (:offset opts) 0)})))
  (update-entity [_this entity]
    (let [changes (dissoc entity :id :created-at :updated-at)]
      (when (empty? changes)
        (throw (ex-info "Nothing to update" {:type :validation-error :id (:id entity)})))
      (db/execute-update! db-ctx {:update :orders
                                  :set (->row (assoc changes :updated-at (Instant/now)))
                                  :where [:= :id (:id entity)]})
      (select-by-id db-ctx (:id entity))))
  (delete [_this id]
    (db/execute-update! db-ctx {:delete-from :orders :where [:= :id id]}))
  (transact [_this f]
    (db/with-transaction* db-ctx (fn [_] (f)))))

(defn create-repository [db-ctx]
  (->DatabaseOrderRepository db-ctx))
