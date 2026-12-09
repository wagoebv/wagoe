(ns shop.order.shell.web-handlers
  "Web UI handlers for order module."
  (:require [shop.order.core.ui :as ui]
            [shop.order.ports :as ports]
            [shop.order.schema :as schema]
            [wagoe.shared.ui.core.components :as components]
            [wagoe.shared.ui.core.form :as form]))

(defn- html [status page]
  {:status  status
   :headers {"Content-Type" "text/html; charset=utf-8"}
   :body    (components/render-html page)})

(defn order-list-handler [service _config]
  (fn [_request]
    (let [items (ports/list-orders service {})]
      (html 200 (ui/order-list-page items {})))))

(defn order-new-handler [_service _config]
  (fn [request]
    (html 200 (ui/order-new-page {} {} {:user (:user request)}))))

(defn order-create-handler
  "The form, posted. A rejected form comes back with its errors and a 422."
  [service _config]
  (fn [request]
    (let [params (:form-params request)
          {:keys [data errors]} (form/validate schema/CreateOrderRequest params)]
      (if errors
        (html 422 (ui/order-new-page params errors {:user (:user request)}))
        (do (ports/create-order service data)
            {:status 303 :headers {"Location" "/web/orders"}})))))

(defn order-validate-handler
  "The field named `__field`, checked as the whole form would be, for htmx
   to swap over the one on the page. Nothing is written."
  [_service _config]
  (fn [request]
    (let [params (:form-params request)]
      (if-let [field (form/field-key schema/CreateOrderRequest (get params "__field"))]
        (let [{:keys [errors]} (form/validate schema/CreateOrderRequest params)]
          (html 200 (ui/order-field field params errors)))
        {:status 400 :headers {"Content-Type" "text/plain"} :body "No such field"}))))
