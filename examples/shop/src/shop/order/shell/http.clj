(ns shop.order.shell.http
  "HTTP routes for order module."
  (:require [shop.order.ports :as ports]
            [shop.order.schema :as schema]
            [malli.core :as m]
            [malli.error :as me]
            [malli.json-schema :as json-schema]
            [malli.transform :as mt]
            [wagoe.core.http.access :as access]
            [shop.order.shell.web-handlers :as web-handlers]))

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

(def ^:private decode-create (m/decoder schema/CreateOrderRequest json->data))
(def ^:private valid-create? (m/validator schema/CreateOrderRequest))
(def ^:private decode-update (m/decoder schema/UpdateOrderRequest json->data))
(def ^:private valid-update? (m/validator schema/UpdateOrderRequest))

;; Thrown, not returned: the platform maps :type to the status and answers
;; in the shape it uses for every error, a missing reference included.
;; `errors` lands in the body's details. Keys are kebab-case: an unknown
;; one, camelCase included, is dropped, and its field reported missing.
(defn- invalid [errors]
  (throw (ex-info "Invalid order" {:type :validation-error :errors errors})))

(defn- explain [schema data]
  (me/humanize (m/explain schema data)))

(defn- not-found []
  (throw (ex-info "No such order" {:type :not-found})))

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
  "The order as the API answers it."
  (json-schema/transform schema/Order))

(def ^:private includable
  "What ?include= may name: the children schema/Order shows."
  (into (sorted-set) (keep (fn [[k _ s]] (when (= :vector (m/type s)) k))) (m/children schema/Order)))

(defn- include-of
  "The children ?include= names, comma-separated. One the order does not have
   is a 400."
  [request]
  (let [named   (some->> (get-in request [:query-params "include"]) (re-seq #"[^,\s]+") (map keyword) set)
        unknown (remove includable named)]
    (if (seq unknown)
      (invalid {:include (mapv #(str (name %) " is not a child of the order") unknown)})
      named)))

;; Every route requires a signed-in user and answers 401 without one.
;; Generate with --public-api for routes open to anyone.
(def ^:private signed-in ['wagoe.user.shell.http-interceptors/require-authenticated])

(defn api-routes
  "Reitit route data. Paths are relative — the platform mounts them under /api/v1."
  [service]
  [["/orders"
    {:get  {:summary "List orders, oldest first"
            :interceptors signed-in
            :openapi {:parameters (cond-> [{:name "limit" :in "query" :required false :schema {:type "integer"}
                                            :description "Default 20, at most 100"}
                                           {:name "offset" :in "query" :required false :schema {:type "integer"}}]
                                    (seq includable)
                                    (conj {:name "include" :in "query" :required false :schema {:type "string"}
                                           :description (apply str "Children to embed, comma-separated: "
                                                               (interpose ", " (map name includable)))}))
                      :responses {200 {:description "A page of orders"
                                       :content {"application/json" {:schema {:type "array" :items shown}}}}}}
            :handler (fn [request]
                       {:status 200 :body (ports/list-orders service (assoc (page-of request) :include (include-of request)))})}
     :post {:summary "Create a order"
            :interceptors signed-in
            :handler (fn [request]
                       (let [data (decode-create (:body-params request))]
                         (if (valid-create? data)
                           {:status 201 :body (ports/create-order service data)}
                           (invalid (explain schema/CreateOrderRequest data)))))}}]
   ["/orders/:id"
    {:openapi {:parameters [{:name "id" :in "path" :required true :schema {:type "string"}}]}
     :get    {:summary "Get a order, with its children and its workflow"
              :interceptors signed-in
              :openapi {:responses {200 {:description "The order" :content {"application/json" {:schema shown}}}}}
              :handler (fn [request]
                         (if-let [found (some->> (id-of request) (ports/get-order service))]
                           {:status 200 :body found}
                           (not-found)))}
     :put    {:summary "Update a order"
              :interceptors signed-in
              :handler (fn [request]
                         (let [id   (id-of request)
                               data (decode-update (:body-params request))]
                           (cond
                             (nil? id)                 (not-found)
                             (empty? data)             (invalid {:body ["no field it knows"]})
                             (not (valid-update? data)) (invalid (explain schema/UpdateOrderRequest data))
                             :else (if-let [updated (ports/update-order service id data)]
                                     {:status 200 :body updated}
                                     (not-found)))))}
     :delete {:summary "Delete a order"
              :interceptors signed-in
              :handler (fn [request]
                         (if-let [id (id-of request)]
                           (do (ports/delete-order service id) {:status 204})
                           (not-found)))}}]
   ;; The one way to change status: a body of {"transition": "<state>"}.
   ["/orders/:id/transition"
    {:openapi {:parameters [{:name "id" :in "path" :required true :schema {:type "string"}}]}
     :post {:summary "Move a order's status along its workflow"
            :interceptors signed-in
            :handler (fn [request]
                       (let [id         (id-of request)
                             transition (some-> (get-in request [:body-params :transition]) keyword)]
                         (cond
                           (nil? id)         (not-found)
                           (nil? transition) (invalid {:transition ["missing"]})
                           :else
                           (let [result (ports/transition-order service id transition
                                                                (assoc (:user request) :roles (access/roles-here request)))]
                             (cond
                               (nil? result)      (not-found)
                               (:success? result) {:status 200 :body (:order result)}
                               ;; Not a move the workflow makes from where it is.
                               :else              {:status 422 :body {:error (:error result)}})))))}}]])

;; Signed-in users only; anyone else is sent to /web/login.
(def ^:private signed-in-page ['wagoe.user.shell.http-interceptors/require-web-authenticated])

(defn web-routes
  "Mounted under /web — do not repeat the prefix here."
  [service config]
  [["/orders"
    {:get {:interceptors signed-in-page
           :handler (web-handlers/order-list-handler service config)}
     :post {:interceptors signed-in-page
            :handler (web-handlers/order-create-handler service config)}}]
   ["/orders/new"
    {:get {:interceptors signed-in-page
           :handler (web-handlers/order-new-handler service config)}}]
   ["/orders/validate"
    {:post {:interceptors signed-in-page
            :handler (web-handlers/order-validate-handler service config)}}]])

(defn order-routes
  "This module's contribution to the application's route table.

   :api    versioned, mounted under /api/v1
   :web    mounted under /web
   :static mounted as written"
  [service config]
  {:api    (api-routes service)
   :web    (web-routes service config)
   :static []})

