(ns myapp.billing.shell.module-wiring
  "The example in the guide `own-routes.adoc`, as an application would write
   it: `:wagoe/billing` in config, this namespace under the app's `:base-ns`.
   Kept in step with the guide by `route-contribution-test` (BOU-1161)."
  (:require [integrant.core :as ig]
            [wagoe.platform.core.http.nav :as nav]))

(def seen
  "What the last request to each route carried: what the test asserts on."
  (atom {}))

(def require-api-key
  "Refuses a request without the right `x-api-key`: a route-specific
   interceptor, as BOU-1166 asks for."
  {:name  ::require-api-key
   :enter (fn [ctx]
            (if (= "secret" (get-in ctx [:request :headers "x-api-key"]))
              ctx
              (assoc ctx :response {:status 401 :body "no key"})))})

(defmethod ig/init-key :wagoe/billing [_ settings] settings)
(defmethod ig/halt-key! :wagoe/billing [_ _] nil)

(defmethod ig/init-key :wagoe/billing-routes
  [_ _]
  {:web-prefix "/web/billing"
   :web        [["/invoices" {:public true
                              :get {:handler (fn [req]
                                               (swap! seen assoc :page {:request req :nav nav/*nav*})
                                               {:status 200 :body "invoices"})}}]]
   :api        [["/billing/webhook" {:public       true
                                     :interceptors [require-api-key]
                                     :post {:handler (fn [req]
                                                       (swap! seen assoc :webhook req)
                                                       {:status 200 :body {}})}}]]
   :nav        {:billing {:label "Billing" :icon :file-text
                          :items [{:href "/web/billing/invoices" :label "Invoices" :icon :file-text}]}}
   :shell-assets {:css ["/css/billing.css"]}})

(defmethod ig/halt-key! :wagoe/billing-routes [_ _] nil)

(defn ig-config
  [settings _ctx]
  {:components {:wagoe/billing        settings
                :wagoe/billing-routes {}}
   :routes     [(ig/ref :wagoe/billing-routes)]})
