(ns shop.order.core.order-item
  "Pure business logic for order-item domain.
   
   All functions in this namespace are pure - they have no side effects,
   don't perform I/O, and always return the same output for the same input."
  (:require [shop.order.schema :as schema]))

;; =============================================================================
;; Entity Creation
;; =============================================================================

(defn prepare-new-order-item
  "Prepare data for creating a new order-item.
   
   Args:
     data - Input data map
     entity-id - UUID supplied by the shell
     current-time - java.time.Instant for timestamps
   
   Returns:
     Prepared order-item entity map
   
   Pure: true"
  [data entity-id current-time]
  (merge data
         {:id entity-id
          :created-at current-time
          :updated-at current-time}))

;; =============================================================================
;; Entity Updates
;; =============================================================================

(defn apply-order-item-update
  "Apply updates to existing order-item entity.
   
   Args:
     existing - Current order-item entity
     updates - Map of fields to update
     current-time - java.time.Instant for updated-at
   
   Returns:
     Updated order-item entity map
   
   Pure: true"
  [existing updates current-time]
  (merge existing
         updates
         {:updated-at current-time}))

;; =============================================================================
;; Validation
;; =============================================================================

(defn validate-order-item
  "Validate order-item entity data.
   
   Args:
     data - order-item data to validate
   
   Returns:
     Vector of [valid? errors data]
   
   Pure: true"
  [data]
  (if (schema/validate-order-item data)
    [true nil data]
    [false (schema/explain-order-item data) nil]))
