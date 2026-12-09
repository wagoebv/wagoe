(ns shop.order.schema
  "Schema definitions for order module."
  (:require [malli.core :as m]))

;; =============================================================================
;; Domain Entity Schemas
;; =============================================================================

(def Order
  "Schema for Order entity."
  [:map {:title "Order"}
   [:id :uuid]
   [:number :string]
   [:customer-email [:re #:error{:message "Invalid email format"} #"^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9]+([.-][a-zA-Z0-9]+)*\.[a-zA-Z]{2,}$"]]
   [:total {:optional true} decimal?]
   [:status [:enum :placed :paid :shipped :delivered]]
   [:created-at inst?]
   [:updated-at {:optional true} [:maybe inst?]]
   [:deleted-at {:optional true} [:maybe inst?]]
   ;; On GET: the workflow instance, which the workflow API takes, and its state;
   ;; null before its first transition when a row has none yet. A transition
   ;; adds what the caller may do next, as the workflow API answers it.
   [:workflow {:optional true} [:maybe [:map [:instance-id :uuid] [:state :keyword]
                                       [:available-transitions {:optional true} [:vector :map]]]]]
   [:order-items {:optional true} [:vector [:map [:id :uuid] [:order-id :uuid] [:product-id :uuid] [:quantity :int] [:unit-price {:optional true} decimal?] [:created-at inst?] [:updated-at {:optional true} [:maybe inst?]]]]]])

;; =============================================================================
;; API Request Schemas
;; =============================================================================

(def CreateOrderRequest
  "Schema for create order API requests."
  [:map {:title "Create Order Request"}
   [:number :string]
   [:customer-email [:re #:error{:message "Invalid email format"} #"^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9]+([.-][a-zA-Z0-9]+)*\.[a-zA-Z]{2,}$"]]
   [:total {:optional true} decimal?]
   [:order-items [:vector {:min 1 :max 500} [:map [:product-id :uuid] [:quantity {:optional true} :int] [:unit-price {:optional true} decimal?]]]]])

(def UpdateOrderRequest
  "Schema for update order API requests."
  [:map {:title "Update Order Request"}
   [:number {:optional true} :string]
   [:customer-email {:optional true} [:re #:error{:message "Invalid email format"} #"^[a-zA-Z0-9._%+-]+@[a-zA-Z0-9]+([.-][a-zA-Z0-9]+)*\.[a-zA-Z]{2,}$"]]
   [:total {:optional true} decimal?]])

;; =============================================================================
;; Validation Functions
;; =============================================================================

(def ^:private order-validator (m/validator Order))
(def ^:private order-explainer (m/explainer Order))

(defn validate-order
  "Validates a order entity against the Order schema."
  [order-data]
  (order-validator order-data))

(defn explain-order
  "Provides detailed validation errors for order data."
  [order-data]
  (order-explainer order-data))

;; =============================================================================
;; OrderItem
;; =============================================================================

(def OrderItem
  "Schema for OrderItem entity."
  [:map {:title "OrderItem"}
   [:id :uuid]
   [:order-id :uuid]
   [:product-id :uuid]
   [:quantity :int]
   [:unit-price {:optional true} decimal?]
   [:created-at inst?]
   [:updated-at {:optional true} [:maybe inst?]]
   [:deleted-at {:optional true} [:maybe inst?]]])

(def CreateOrderItemRequest
  "Schema for create order-item API requests."
  [:map {:title "Create OrderItem Request"}
   [:order-id :uuid]
   [:product-id :uuid]
   [:quantity {:optional true} :int]
   [:unit-price {:optional true} decimal?]])

(def UpdateOrderItemRequest
  "Schema for update order-item API requests."
  [:map {:title "Update OrderItem Request"}
   [:order-id {:optional true} :uuid]
   [:product-id {:optional true} :uuid]
   [:quantity {:optional true} :int]
   [:unit-price {:optional true} decimal?]])

(def ^:private order-item-validator (m/validator OrderItem))
(def ^:private order-item-explainer (m/explainer OrderItem))

(defn validate-order-item
  "Validates a order-item entity against the OrderItem schema."
  [order-item-data]
  (order-item-validator order-item-data))

(defn explain-order-item
  "Provides detailed validation errors for order-item data."
  [order-item-data]
  (order-item-explainer order-item-data))
