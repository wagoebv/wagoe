(ns shop.order.core.ui
  "Pure UI generation for order module - Hiccup templates."
  (:require [shop.order.schema :as schema]
            [wagoe.shared.ui.core.form :as form]
            [wagoe.shared.ui.core.layout :as layout]))

(defn order-list-page
  "Generate order listing page."
  [orders _opts]
  [:div.page
   [:h1 "Orders"]
   [:p [:a {:href "/web/orders/new"} "New order"]]
   [:table.items
    [:thead [:tr [:th "Number"] [:th "Customer email"] [:th "Total"] [:th "Status"]]]
    [:tbody
     (for [item orders]
       [:tr
        [:td (str (:number item))]
        [:td (str (:customer-email item))]
        [:td (str (:total item))]
        [:td (str (:status item))]])]]])

(defn order-field
  "One field of the order form, with its errors. A change to the field
   posts the form to /validate, which answers with this again."
  [field values errors]
  (form/field schema/CreateOrderRequest field
              {:value        (form/value values field)
               ;; English: the page is not rendered through wagoe-i18n. With it,
               ;; pass the messages as they are and render with its renderer.
               :errors       (mapv form/plain (get errors field))
               :validate-url "/web/orders/validate"}))

(defn order-new-page
  "The create form: `values` as submitted, `errors` by field. A plain form
   post, so it works without JavaScript."
  [values errors opts]
  (let [fields (form/field-keys schema/CreateOrderRequest)]
    (layout/page-layout
     "New order"
     [:div.page
      [:h1 "New order"]
      ;; A key the form has no field for, such as a map: its error shows here.
      (when-let [other (not-empty (apply dissoc errors fields))]
        [:div.validation-errors
         (for [[k msgs] other, msg msgs]
           [:p (form/label-text k) ": " (form/plain msg)])])
      (form/form {:method "post" :action "/web/orders"}
                 (for [field fields]
                   (order-field field values errors))
                 [:button.button.primary {:type "submit"} "Create"])]
     opts)))
