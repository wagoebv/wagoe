(ns shop.order.ports
  "Order module port definitions (abstract interfaces).")

;; =============================================================================
;; Repository Ports
;; =============================================================================

(defprotocol IOrderRepository
  "Repository interface for order persistence operations."

  (find-by-id [this id]
    "The order with this UUID, or nil.")

  (find-all [this options]
    "A page of orders, oldest first: by :created-at, then by id. `options`
     holds :limit (default 20) and :offset (default 0).")

  (create [this entity]
    "Store a new order, its :id and :created-at already set, and return it
     as stored. An id or unique field already taken is a :conflict.")

  ;; `update-entity`, not `update-<entity>`: the service protocol below declares
  ;; `update-<entity>` too, and defprotocol interns its methods as vars in this
  ;; namespace — so the second silently overwrote the first, leaving
  ;; ports/update-<entity> with the service arity [this id data]. Nor `update`,
  ;; which would shadow clojure.core/update. The repository's other methods are
  ;; already generic (create, delete), so this matches its own family. (BOU-267)
  (update-entity [this entity]
    "Change the fields `entity` carries besides :id, stamp :updated-at, and
     return the order as stored; nil when there is no such order. No field to
     change is a :validation-error.")

  (delete [this id]
    "Delete the order with this id. An unknown id is not an error.")

  (transact [this f]
    "Call `f` as one unit of work, and return what it returns. When `f`
     throws, none of its writes remain."))

;; =============================================================================
;; Service Ports
;; =============================================================================

(defprotocol IOrderService
  "Order service interface for business operations."

  (get-order [this id]
    "Get order by ID.")

  (list-orders [this options]
    "List orders with pagination.")

  (create-order [this data]
    "Create new order.")

  (update-order [this id data]
    "Update order.")

  (delete-order [this id]
    "Delete order.")

  (transition-order [this id transition actor]
    "Move the order's status along its workflow. The result, with
     the order as it is now on success, its :workflow saying what the actor
     may do next; nil when there is no such order. `actor` is the user, with
     :roles, those held where the request runs."))

(defprotocol IOrderWorkflow
  "The order's status workflow, as the service drives it."

  (start-order-workflow! [this id]
    "Start the workflow of a new order, unless it has one.")

  (order-workflow-state [this id]
    "The state of the order's workflow, started if it has none.")

  (order-workflow-instance [this id]
    "The order's workflow instance, or nil. Starts nothing: a GET reads it.")

  (remove-order-workflow! [this id]
    "Remove the workflow of a deleted order.")

  (transition-order-workflow! [this id transition actor]
    "Run `transition` as `actor`, its :roles those held where the request runs,
     starting the workflow if it has none. On success the result carries
     :available-transitions, the actor's next."))

;; =============================================================================
;; OrderItem
;; =============================================================================

(defprotocol IOrderItemRepository
  "Repository interface for order-item persistence operations."

  (find-order-item-by-id [this id]
    "The order-item with this UUID, or nil.")

  (find-all-order-items [this options]
    "A page of order-items, oldest first: by :created-at, then by id. `options`
     holds :limit (default 20) and :offset (default 0).")

  (create-order-item-entity [this entity]
    "Store a new order-item, its :id and :created-at already set, and return it
     as stored. An id or unique field already taken is a :conflict.")

  (update-order-item-entity [this entity]
    "Change the fields `entity` carries besides :id, stamp :updated-at, and
     return the order-item as stored; nil when there is no such order-item. No field to
     change is a :validation-error.")

  (delete-order-item-entity [this id]
    "Delete the order-item with this id. An unknown id is not an error.")

  (transact-order-items [this f]
    "Call `f` as one unit of work, and return what it returns. When `f`
     throws, none of its writes remain.")

  (count-order-items-by-order [this order-id]
    "How many order-items the order has. In a transaction, it
     holds the order's row until the end, so two deletes cannot both count
     the same children.")

  (find-order-items-by-order-ids [this order-ids]
    "The order-items of any of these orders, in one query."))

(defprotocol IOrderItemService
  "OrderItem service interface for business operations."

  (get-order-item [this id]
    "Get order-item by ID.")

  (list-order-items [this options]
    "List order-items with pagination.")

  (create-order-item [this data]
    "Create new order-item.")

  (update-order-item [this id data]
    "Update order-item.")

  (delete-order-item [this id]
    "Delete order-item."))
