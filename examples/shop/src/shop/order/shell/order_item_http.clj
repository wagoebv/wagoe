(ns shop.order.shell.order-item-http
  "HTTP API for OrderItem, mounted by the order module's routes."
  (:require [shop.order.ports :as ports]
            [shop.order.schema :as schema]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as json-schema]
            [malli.transform :as mt]
            [shop.order.shell.order-item-web-handlers :as order-item-web-handlers]))

;; JSON has no decimal type: Muuntaja reads 9.99 as a Double, and malli
;; has no decoder for decimal?, so without this a decimal field refused both
;; 9.99 and "9.99".
(defn- ->decimal [x]
  (cond (number? x) (bigdec x)
        (string? x) (try (bigdec x) (catch NumberFormatException _ x))
        :else x))

(def ^:private json->data
  (mt/transformer mt/strip-extra-keys-transformer mt/json-transformer
                  {:decoders {'decimal? ->decimal}}))

(def ^:private decode-create (m/decoder schema/CreateOrderItemRequest json->data))
(def ^:private valid-create? (m/validator schema/CreateOrderItemRequest))
(def ^:private decode-update (m/decoder schema/UpdateOrderItemRequest json->data))
(def ^:private valid-update? (m/validator schema/UpdateOrderItemRequest))

;; Thrown, not returned: the platform maps :type to the status and answers
;; in the shape it uses for every error, a missing reference included.
;; `errors` lands in the body's details. Keys are kebab-case: an unknown
;; one, camelCase included, is dropped, and its field reported missing.
(defn- invalid [errors]
  (throw (ex-info "Invalid order-item" {:type :validation-error :errors errors})))

(defn- explain [schema data]
  (me/humanize (m/explain schema data)))

(defn- not-found []
  (throw (ex-info "No such order-item" {:type :not-found})))

(defn- id-of [request]
  (some-> (get-in request [:path-params :id]) parse-uuid))

(def ^:private max-page 100)

(defn- page-of
  "limit and offset from the query string. A missing or malformed value is
   the default, and limit is capped so one request cannot read the table."
  [request]
  (let [n (fn [k default]
            (let [v (get-in request [:query-params k])]
              (or (when (string? v) (parse-long v)) default)))]
    {:limit  (-> (n "limit" 20) (max 1) (min max-page))
     :offset (max 0 (n "offset" 0))}))

;; For the API docs only: the platform coerces no response.
(def ^:private shown
  "The order-item as the API answers it."
  (json-schema/transform schema/OrderItem))

;; Every route requires a signed-in user and answers 401 without one.
;; Generate with --public-api for routes open to anyone.
(def ^:private signed-in ['wagoe.user.shell.http-interceptors/require-authenticated])

(defn api-routes
  "Reitit route data. Paths are relative — the platform mounts them under /api/v1."
  [service]
  [["/order-items"
    {:get  {:summary "List order-items, oldest first"
            :interceptors signed-in
            :openapi {:parameters [{:name "limit" :in "query" :required false :schema {:type "integer"}
                                    :description "Default 20, at most 100"}
                                   {:name "offset" :in "query" :required false :schema {:type "integer"}}]
                      :responses {200 {:description "A page of order-items"
                                       :content {"application/json" {:schema {:type "array" :items shown}}}}}}
            :handler (fn [request]
                       {:status 200 :body (ports/list-order-items service (page-of request))})}
     :post {:summary "Create a order-item"
            :interceptors signed-in
            :handler (fn [request]
                       (let [data (decode-create (:body-params request))]
                         (if (valid-create? data)
                           {:status 201 :body (ports/create-order-item service data)}
                           (invalid (explain schema/CreateOrderItemRequest data)))))}}]
   ["/order-items/:id"
    {:openapi {:parameters [{:name "id" :in "path" :required true :schema {:type "string"}}]}
     :get    {:summary "Get a order-item"
              :interceptors signed-in
              :openapi {:responses {200 {:description "The order-item" :content {"application/json" {:schema shown}}}}}
              :handler (fn [request]
                         (if-let [found (some->> (id-of request) (ports/get-order-item service))]
                           {:status 200 :body found}
                           (not-found)))}
     :put    {:summary "Update a order-item"
              :interceptors signed-in
              :handler (fn [request]
                         (let [id   (id-of request)
                               data (decode-update (:body-params request))]
                           (cond
                             (nil? id)                 (not-found)
                             (empty? data)             (invalid {:body ["no field it knows"]})
                             (not (valid-update? data)) (invalid (explain schema/UpdateOrderItemRequest data))
                             :else (if-let [updated (ports/update-order-item service id data)]
                                     {:status 200 :body updated}
                                     (not-found)))))}
     :delete {:summary "Delete a order-item"
              :interceptors signed-in
              :handler (fn [request]
                         (if-let [id (id-of request)]
                           (do (ports/delete-order-item service id) {:status 204})
                           (not-found)))}}]])

;; Signed-in users only; anyone else is sent to /web/login.
(def ^:private signed-in-page ['wagoe.user.shell.http-interceptors/require-web-authenticated])

(defn web-routes
  "Mounted under /web — do not repeat the prefix here.
   config's :parent-service, which the module's routes pass, fills the
   form's order select."
  [service config]
  [["/order-items"
    {:get {:interceptors signed-in-page
           :handler (order-item-web-handlers/order-item-list-handler service config)}
     :post {:interceptors signed-in-page
            :handler (order-item-web-handlers/order-item-create-handler service config)}}]
   ["/order-items/new"
    {:get {:interceptors signed-in-page
           :handler (order-item-web-handlers/order-item-new-handler service config)}}]
   ["/order-items/validate"
    {:post {:interceptors signed-in-page
            :handler (order-item-web-handlers/order-item-validate-handler service config)}}]])
