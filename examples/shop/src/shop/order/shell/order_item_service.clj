(ns shop.order.shell.order-item-service
  "Service layer for order module."
  (:require [shop.order.ports :as ports]
            [shop.order.core.order-item :as core])
  (:import [java.time Instant]
           [java.util UUID]))

(defn- current-time []
  (Instant/now))

(defn- generate-order-item-id []
  (UUID/randomUUID))

(defn- keeping-minimum
  "Call `f` in one transaction, refusing first when it would leave the order
   with fewer than 1 order-items. The count holds the order's row, so two
   deletes at once cannot both pass. No order-id, no check."
  [repository order-id f]
  (ports/transact-order-items repository
   (fn []
     (when (and order-id (<= (ports/count-order-items-by-order repository order-id) 1))
       ;; 409, as the admin answers it: a valid request the order's state refuses.
       (throw (ex-info "Every order keeps at least 1 of its order-items"
                       {:type :conflict
                        :errors {:order-items ["every order keeps at least 1"]}})))
     (f))))

(defrecord OrderItemService [repository]
  ports/IOrderItemService
  (create-order-item [_this data]
    (let [prepared (core/prepare-new-order-item data (generate-order-item-id) (current-time))]
      (ports/create-order-item-entity repository prepared)))
  (get-order-item [_this id]
    (ports/find-order-item-by-id repository id))
  (list-order-items [_this opts]
    (ports/find-all-order-items repository opts))
  (update-order-item [_this id data]
    (let [row (when (contains? data :order-id) (ports/find-order-item-by-id repository id))]
      (keeping-minimum repository (when (and row (not= (:order-id row) (:order-id data))) (:order-id row))
                       #(ports/update-order-item-entity repository (assoc data :id id)))))
  (delete-order-item [_this id]
    (keeping-minimum repository (:order-id (ports/find-order-item-by-id repository id))
                               #(ports/delete-order-item-entity repository id))))

(defn create-service [repository]
  (->OrderItemService repository))

(defn create-row
  "The row alone, as the order's create makes it inside its transaction."
  [{:keys [repository]} data]
  (ports/create-order-item-entity repository (core/prepare-new-order-item data (generate-order-item-id) (current-time))))

(defn find-rows
  "The rows of any of `order-ids`, as the order's GET shows them."
  [{:keys [repository]} order-ids]
  (ports/find-order-items-by-order-ids repository order-ids))
