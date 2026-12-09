(ns shop.order.core.order-item-ui
  "Pure UI generation for OrderItem - Hiccup templates."
  (:require [shop.order.schema :as schema]
            [wagoe.shared.ui.core.form :as form]
            [wagoe.shared.ui.core.layout :as layout]))

(defn order-item-list-page
  "Generate order-item listing page."
  [order-items {labels :parents}]
  [:div.page
   [:h1 "Order items"]
   [:p [:a {:href "/web/order-items/new"} "New order item"]]
   [:table.items
    [:thead [:tr [:th "Order id"] [:th "Product id"] [:th "Quantity"] [:th "Unit price"]]]
    [:tbody
     (for [item order-items]
       [:tr
        [:td (let [v (:order-id item)] (get labels v (str v)))]
        [:td (str (:product-id item))]
        [:td (str (:quantity item))]
        [:td (str (:unit-price item))]])]]])

(defn order-item-field
  "One field of the order-item form, with its errors. A change to the field
   posts the form to /validate, which answers with this again."
  [field values errors parents]
  (form/field schema/CreateOrderItemRequest field
              {:value        (form/value values field)
               ;; English: the page is not rendered through wagoe-i18n. With it,
               ;; pass the messages as they are and render with its renderer.
               :errors       (mapv form/plain (get errors field))
               ;; nil without the parent's rows: an input for its id then.
               :options      (when (= :order-id field) parents)
               :validate-url "/web/order-items/validate"}))

(defn order-item-new-page
  "The create form: `values` as submitted, `errors` by field. A plain form
   post, so it works without JavaScript."
  [values errors parents opts]
  (let [fields (form/field-keys schema/CreateOrderItemRequest)]
    (layout/page-layout
     "New order item"
     [:div.page
      [:h1 "New order item"]
      ;; A key the form has no field for, such as a map: its error shows here.
      (when-let [other (not-empty (apply dissoc errors fields))]
        [:div.validation-errors
         (for [[k msgs] other, msg msgs]
           [:p (form/label-text k) ": " (form/plain msg)])])
      (form/form {:method "post" :action "/web/order-items"}
                 (for [field fields]
                   (order-item-field field values errors parents))
                 [:button.button.primary {:type "submit"} "Create"])]
     opts)))
