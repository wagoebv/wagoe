(ns shop.order.shell.order-item-persistence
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
  #{})

(def ^:private boolean-fields
  "SQLite reads a boolean back as 0 or 1, and 0 is truthy."
  #{})

(def ^:private uuid-fields
  "SQLite reads a UUID back as a string."
  #{:id :order-id :product-id})

(def ^:private inst-fields
  "H2 reads a timestamp back as an OffsetDateTime, SQLite as a string."
  #{:created-at :updated-at :deleted-at})

(def ^:private decimal-fields
  "SQLite reads a decimal back as a double."
  #{:unit-price})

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
  (->entity (db/execute-one! db-ctx {:select [:*] :from [:order_items] :where [:= :id id]})))

(defrecord DatabaseOrderItemRepository [db-ctx]
  ports/IOrderItemRepository
  (create-order-item-entity [_this entity]
    (db/execute-update! db-ctx {:insert-into :order_items :values [(->row entity)]})
    (select-by-id db-ctx (:id entity)))
  (find-order-item-by-id [_this id]
    (select-by-id db-ctx id))
  (find-all-order-items [_this opts]
    (mapv ->entity (db/execute-query! db-ctx {:select [:*]
                                              :from [:order_items]
                                              :order-by [[:created-at :asc] [:id :asc]]
                                              :limit (or (:limit opts) 20)
                                              :offset (or (:offset opts) 0)})))
  (update-order-item-entity [_this entity]
    (let [changes (dissoc entity :id :created-at :updated-at)]
      (when (empty? changes)
        (throw (ex-info "Nothing to update" {:type :validation-error :id (:id entity)})))
      (db/execute-update! db-ctx {:update :order_items
                                  :set (->row (assoc changes :updated-at (Instant/now)))
                                  :where [:= :id (:id entity)]})
      (select-by-id db-ctx (:id entity))))
  (delete-order-item-entity [_this id]
    (db/execute-update! db-ctx {:delete-from :order_items :where [:= :id id]}))
  (transact-order-items [_this f]
    (db/with-transaction* db-ctx (fn [_] (f))))
  (count-order-items-by-order [_this order-id]
    ;; Changes nothing; it holds the order's row until the transaction ends.
    (db/execute-update! db-ctx {:update :orders :set {:id :id} :where [:= :id order-id]})
    (:n (db/execute-one! db-ctx {:select [[:%count.* :n]] :from [:order_items]
                                 :where [:= :order-id order-id]})))
  (find-order-items-by-order-ids [_this order-ids]
    (if (empty? order-ids)
      []
      (mapv ->entity (db/execute-query! db-ctx {:select [:*]
                                                :from [:order_items]
                                                :where [:in :order-id (vec order-ids)]
                                                :order-by [[:created-at :asc] [:id :asc]]})))))

(defn create-repository [db-ctx]
  (->DatabaseOrderItemRepository db-ctx))
