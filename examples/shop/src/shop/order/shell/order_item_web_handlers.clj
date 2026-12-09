(ns shop.order.shell.order-item-web-handlers
  "Web UI handlers for OrderItem."
  (:require [shop.order.core.order-item-ui :as ui]
            [shop.order.ports :as ports]
            [shop.order.schema :as schema]
            [wagoe.shared.ui.core.components :as components]
            [wagoe.shared.ui.core.form :as form]))

(defn- html [status page]
  {:status  status
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body    (components/render-html page)})

(defn- parent-options
  "[id label] for each order the form may choose, or nil without the
   order service. The first 500: a select of more is no use to anyone."
  [config]
  (when-let [svc (:parent-service config)]
    (mapv (juxt :id #(str (or (:number %) (:id %))))
          (ports/list-orders svc {:limit 500}))))

(defn order-item-list-handler [service config]
  (fn [_request]
    (let [items (ports/list-order-items service {})]
      (html 200 (ui/order-item-list-page items {:parents (into {} (parent-options config))})))))

(defn order-item-new-handler [_service config]
  (fn [request]
    (html 200 (ui/order-item-new-page {} {} (parent-options config) {:user (:user request)}))))

(defn order-item-create-handler
  "The form, posted. A rejected form comes back with its errors and a 422."
  [service config]
  (fn [request]
    (let [params (:form-params request)
          {:keys [data errors]} (form/validate schema/CreateOrderItemRequest params)]
      (if errors
        (html 422 (ui/order-item-new-page params errors (parent-options config) {:user (:user request)}))
        (do (ports/create-order-item service data)
            {:status 303 :headers {"Location" "/web/order-items"}})))))

(defn order-item-validate-handler
  "The field named `__field`, checked as the whole form would be, for htmx
   to swap over the one on the page. Nothing is written."
  [_service config]
  (fn [request]
    (let [params (:form-params request)]
      (if-let [field (form/field-key schema/CreateOrderItemRequest (get params "__field"))]
        (let [{:keys [errors]} (form/validate schema/CreateOrderItemRequest params)]
          (html 200 (ui/order-item-field field params errors (when (= :order-id field) (parent-options config)))))
        {:status 400 :headers {"Content-Type" "text/plain"} :body "No such field"}))))
