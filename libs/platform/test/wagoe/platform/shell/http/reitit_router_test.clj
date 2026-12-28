(ns wagoe.platform.shell.http.reitit-router-test
  "Tests for Reitit router adapter."
  (:require [wagoe.platform.shell.http.reitit-router :as reitit]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.tools.logging]
            [clojure.test :refer [deftest testing is]]
            [reitit.core :as r]
            [reitit.ring.middleware.multipart :as multipart]
            [wagoe.observability.errors.ports :as error-ports]
            [wagoe.observability.errors.shell.adapters.sentry :as sentry-adapter]
            [wagoe.observability.logging.ports :as log-ports]
            [wagoe.platform.core.http.errors :as errors]
            [wagoe.platform.core.http.pages :as pages]
            [ring.util.codec :as codec]
            [ring.util.request :as ring-request]
            [sentry-clj.core :as sentry]))

;; =============================================================================
;; Test Helpers
;; =============================================================================

(defn response-body-as-map
  "Return response body as a Clojure map.

   Error responses no longer set their own Content-Type, so muuntaja encodes
   them like any other body and they arrive as a stream — which is what makes
   an EDN or transit client able to read them, and what stopped Ring being
   handed a raw map on an HTML request (BOU-321)."
  [response]
  (let [body (:body response)]
    (cond
      (string? body)                       (json/parse-string body true)
      (instance? java.io.InputStream body) (json/parse-string (slurp body) true)
      :else                                body)))

;; =============================================================================
;; Test Handlers
;; =============================================================================

(defn test-list-handler
  "Simple handler for listing items."
  [_request]
  {:status 200
   :headers {"Content-Type" "application/json"}
   :body {:items ["item1" "item2"]}})

(defn test-create-handler
  "Simple handler for creating items."
  [_request]
  {:status 201
   :headers {"Content-Type" "application/json"}
   :body {:id "123" :message "Created"}})

(defn test-get-handler
  "Simple handler for getting an item by ID."
  [request]
  (let [id (get-in request [:path-params :id])]
    {:status 200
     :headers {"Content-Type" "application/json"}
     :body {:id id :name "Test Item"}}))

(defn test-delete-handler
  "Simple handler for deleting an item."
  [_request]
  {:status 204})

(defn test-throwing-handler
  "Handler that throws to test default HTTP error handling."
  [_request]
  (throw (ex-info "boom"
                  {:type :validation-error
                   :message "Invalid input"
                   :foo "bar"})))

;; =============================================================================
;; Test Route Specs
;; =============================================================================

(def simple-routes
  "Simple Reitit route data for testing."
  [["/api/items"
    {:get {:handler test-list-handler
           :summary "List items"
           :tags ["items"]}
     :post {:handler test-create-handler
            :summary "Create item"
            :tags ["items"]}}]])

(def nested-routes
  "Nested route specifications for testing."
  ;; Nesting is Reitit's own: [path data & children] (ADR-037). `:coercion`
  ;; becomes `:parameters`, which is what reitit reads.
  [["/api/users"
    [""
     {:get  {:handler test-list-handler
             :summary "List users"
             :tags ["users"]}
      :post {:handler test-create-handler
             :summary "Create user"
             :tags ["users"]}}]
    ["/:id"
     {:get    {:handler test-get-handler
               :summary "Get user by ID"
               :tags ["users"]
               :parameters {:path [:map [:id :string]]}}
      :delete {:handler test-delete-handler
               :summary "Delete user"
               :tags ["users"]
               :parameters {:path [:map [:id :string]]}}}]]])

(defn test-list-products-handler
  "Handler that returns data matching the coercion schema."
  [_request]
  {:status 200
   :headers {"Content-Type" "application/json"}
   ;; Return vector of maps matching schema
   :body [{:id "1" :name "Product 1"}
          {:id "2" :name "Product 2"}]})

(def routes-with-coercion
  "Routes with Malli coercion for testing."
  [["/api/products"
    {:get {:handler test-list-products-handler
           :summary "List products"
           :tags ["products"]
           :parameters {:query [:map
                                [:limit {:optional true} :int]
                                [:offset {:optional true} :int]]}}
     ;; POST without body coercion for simpler testing
     :post {:handler test-create-handler
            :summary "Create product"
            :tags ["products"]}}]])

;; =============================================================================
;; Router Tests
;; =============================================================================

(deftest ^:unit compile-routes-is-a-function-not-a-protocol
  ;; IRouter had one implementation and existed to make the normalized format
  ;; swappable. Both are gone, so this is a function call (ADR-037).
  (is (fn? reitit/compile-routes))
  (is (fn? (reitit/compile-routes simple-routes {}))))

(deftest ^:contract compile-simple-routes-test
  (testing "Can compile simple routes to Ring handler"
    (let [handler (reitit/compile-routes simple-routes {})]
      (is (fn? handler))

      (testing "GET request works"
        (let [response (handler {:request-method :get
                                 :uri "/api/items"})]
          (is (= 200 (:status response)))
          (is (= {:items ["item1" "item2"]} (:body response)))))

      (testing "POST request works"
        (let [response (handler {:request-method :post
                                 :uri "/api/items"})]
          (is (= 201 (:status response)))
          (is (= {:id "123" :message "Created"} (:body response)))))

      (testing "Unknown route returns 404"
        (let [response (handler {:request-method :get
                                 :uri "/api/unknown"})]
          (is (= 404 (:status response))))))))

(deftest ^:contract compile-nested-routes-test
  (testing "Can compile nested routes with path parameters"
    (let [handler (reitit/compile-routes nested-routes {})]

      (testing "Parent route works"
        (let [response (handler {:request-method :get
                                 :uri "/api/users"})]
          (is (= 200 (:status response)))))

      (testing "Child route with path param works"
        (let [response (handler {:request-method :get
                                 :uri "/api/users/123"})]
          (is (= 200 (:status response)))
          (is (= "123" (get-in response [:body :id])))))

      (testing "DELETE on child route works"
        (let [response (handler {:request-method :delete
                                 :uri "/api/users/123"})]
          (is (= 204 (:status response))))))))

(deftest ^:contract compile-routes-with-coercion-test
  (testing "Can compile routes with Malli coercion"
    (let [handler (reitit/compile-routes routes-with-coercion {})]

      (testing "Route with query coercion compiles"
        (let [response (handler {:request-method :get
                                 :uri "/api/products"})]
          (is (= 200 (:status response)))))

      (testing "Route with body coercion compiles"
        (let [response (handler {:request-method :post
                                 :uri "/api/products"})]
          (is (= 201 (:status response))))))))

(deftest ^:contract router-with-middleware-test
  (testing "Can compile routes with custom middleware"
    (let [;; Simple middleware that adds header
          add-header-mw (fn [handler]
                          (fn [request]
                            (let [response (handler request)]
                              (assoc-in response [:headers "X-Custom"] "test"))))
          config {:middleware [add-header-mw]}
          handler (reitit/compile-routes simple-routes config)]

      (testing "Middleware is applied"
        (let [response (handler {:request-method :get
                                 :uri "/api/items"})]
          (is (= 200 (:status response)))
          (is (= "test" (get-in response [:headers "X-Custom"]))))))))

;; =============================================================================
;; Symbol Resolution Tests
;; =============================================================================

(deftest ^:contract symbol-resolution-test
  (testing "Handler symbols are resolved to functions"
    (let [;; Use quoted symbols (will be resolved by adapter)
          routes [["/test"
                   {:get {:handler test-list-handler}}]]
          handler (reitit/compile-routes routes {})]

      (testing "Resolved handler works"
        (let [response (handler {:request-method :get
                                 :uri "/test"})]
          (is (= 200 (:status response)))
          (is (= {:items ["item1" "item2"]} (:body response))))))))

;; =============================================================================
;; Error Handling Tests
;; =============================================================================

(deftest ^:contract method-not-allowed-test
  (testing "Returns 405 for unsupported methods"
    (let [;; Only GET is supported
          routes [["/api/items"
                   {:get {:handler test-list-handler}}]]
          handler (reitit/compile-routes routes {})]
      (is (= 405 (:status (handler {:request-method :post
                                    :uri "/api/items"})))))))

(deftest ^:contract not-found-test
  (testing "Returns 404 for unknown routes"
    (let [handler (reitit/compile-routes simple-routes {})
          response (handler {:request-method :get
                             :uri "/api/nonexistent"})]
      (is (= 404 (:status response)))
      ;; Body may be string or map depending on router implementation
      (is (or (string? (:body response))
              (and (map? (:body response))
                   (contains? (:body response) :error)))))))

(deftest ^:contract redirect-after-action-carries-its-flash-test
  (testing "A flash set on a redirect reaches the page it redirects to, once"
    (let [handler  (reitit/compile-routes
                    [["/web/groups"
                      {:post {:handler (fn [_] {:status 303 :headers {"Location" "/web/groups"}
                                                :flash {:success "Group created"}})}
                       :get  {:handler (fn [req] {:status 200 :body (pr-str (:flash req))})}}]]
                    {})
          set-cookies (fn [response] (get-in response [:headers "Set-Cookie"]))
          posted   (handler {:request-method :post :uri "/web/groups"})
          sent     (first (filter #(str/starts-with? % "wagoe-flash=") (set-cookies posted)))
          followed (handler {:request-method :get :uri "/web/groups"
                             :headers {"cookie" (first (str/split sent #";"))}})]
      (is (= 303 (:status posted)))
      (is (= {:success "Group created"} (read-string (:body followed))))
      (is (some #(str/includes? % "Max-Age=0") (set-cookies followed))
          "the page that showed the flash clears it"))))

(deftest ^:contract an-htmx-redirect-carries-its-flash-test
  (testing "Over htmx the redirect is HX-Redirect and the flash cookie still goes out (BOU-1181)"
    (let [handler (reitit/compile-routes
                   [["/web/groups"
                     {:post {:handler (fn [_] {:status 303 :headers {"Location" "/web/groups"}
                                               :flash {:success "Group created"}})}}]]
                   {})
          posted  (handler {:request-method :post :uri "/web/groups"
                            :headers {"hx-request" "true"}})]
      (is (= 200 (:status posted)))
      (is (= "/web/groups" (get-in posted [:headers "HX-Redirect"])))
      (is (nil? (get-in posted [:headers "Location"])))
      (is (some #(str/starts-with? % "wagoe-flash=") (get-in posted [:headers "Set-Cookie"]))))))

;; =============================================================================
;; HTTP Interceptor Tests
;; =============================================================================

(defn add-request-header-middleware
  "Middleware that adds a marker header to the request."
  [handler]
  (fn [request]
    (handler (update request :headers (fnil assoc {}) "x-from-mw" "yes"))))

(def test-interceptor-sees-middleware
  "Test interceptor that checks if it can see request modifications from middleware."
  {:name :test-sees-middleware
   :enter (fn [ctx]
            (assoc-in ctx [:attrs :saw-mw-header?]
                      (= "yes" (get-in ctx [:request :headers "x-from-mw"]))))
   :leave (fn [ctx]
            (update-in ctx [:response :headers]
                       assoc
                       "x-saw-mw"
                       (if (get-in ctx [:attrs :saw-mw-header?]) "true" "false")))})

(def test-interceptor-enter
  "Test interceptor that modifies request in enter phase."
  {:name :test-enter
   :enter (fn [ctx]
            (update-in ctx [:request :headers] assoc "x-test-enter" "yes"))})

(def test-interceptor-leave
  "Test interceptor that modifies response in leave phase."
  {:name :test-leave
   :leave (fn [ctx]
            (update-in ctx [:response :headers] assoc "x-test-leave" "yes"))})

(def test-interceptor-error
  "Test interceptor that captures errors."
  {:name :test-error
   :error (fn [ctx]
            (assoc ctx :response
                   {:status 500
                    :headers {"Content-Type" "application/json"}
                    :body {:error "Interceptor caught error"
                           :message (ex-message (:exception ctx))}}))})

(defn routes-with-interceptors
  "Route specs with interceptor usage."
  []
  [["/api/intercepted"
    {:get {:handler test-list-handler
           :interceptors [test-interceptor-enter test-interceptor-leave]
           :summary "Route with interceptors"}}]])

(deftest ^:contract compile-routes-with-interceptors-test
  (testing "Can compile routes with interceptors"
    (let [handler (reitit/compile-routes (routes-with-interceptors) {})]

      (is (fn? handler))

      (testing "Interceptors run in correct order"
        (let [response (handler {:request-method :get
                                 :uri "/api/intercepted"})]
          (is (= 200 (:status response)))
          ;; Verify leave interceptor ran
          (is (= "yes" (get-in response [:headers "x-test-leave"]))))))))

(deftest ^:contract mixed-middleware-and-interceptors-test
  (testing "Can use both middleware and interceptors together"
    (let [;; Middleware adds header
          test-middleware (fn [handler]
                            (fn [request]
                              (let [response (handler request)]
                                (assoc-in response [:headers "x-middleware"] "yes"))))
          routes [["/api/mixed"
                   {:get {:handler test-list-handler
                          :middleware [test-middleware]
                          :interceptors [test-interceptor-leave]
                          :summary "Route with both"}}]]
          handler (reitit/compile-routes routes {})]

      (testing "Both middleware and interceptors execute"
        (let [response (handler {:request-method :get
                                 :uri "/api/mixed"})]
          (is (= 200 (:status response)))
          (is (= "yes" (get-in response [:headers "x-middleware"])))
          (is (= "yes" (get-in response [:headers "x-test-leave"]))))))))

;; =============================================================================
;; Default HTTP Interceptor Behavior Tests
;; =============================================================================

(deftest ^:contract default-interceptors-add-correlation-id-test
  (testing "Default interceptors add/propagate X-Correlation-ID header for matched routes"
    (let [handler (reitit/compile-routes simple-routes {})
          correlation-id "test-correlation-id"
          response (handler {:request-method :get
                             :uri "/api/items"
                             :headers {"x-correlation-id" correlation-id}})
          response-correlation-id (or (get-in response [:headers "X-Correlation-ID"])
                                      (get-in response [:headers "x-correlation-id"]))]
      (is (= 200 (:status response)))
      (is (= correlation-id response-correlation-id)))))

(deftest ^:contract default-error-handler-converts-exceptions-test
  (testing "Default interceptors convert exceptions into safe error responses"
    (let [routes [["/api/boom"
                   {:get {:handler test-throwing-handler}}]]
          handler (reitit/compile-routes routes {})
          correlation-id "test-correlation-id"
          response (handler {:request-method :get
                             :uri "/api/boom"
                             :headers {"x-correlation-id" correlation-id}})
          response-correlation-id (or (get-in response [:headers "X-Correlation-ID"])
                                      (get-in response [:headers "x-correlation-id"]))
          body (:error (response-body-as-map response))]
      (is (= 400 (:status response)))
      (is (= correlation-id response-correlation-id))
      (is (= "validation-error" (:type body)))
      (is (= "Invalid input" (:message body)))
      (is (= correlation-id (:correlation-id body)))
      (is (= {:foo "bar"} (:details body))))))

(deftest ^:contract route-middleware-runs-before-interceptors-test
  (testing "Route middleware runs before interceptors (interceptors see modified request)"
    (let [routes-with-middleware
          [["/api/order"
            {:middleware [add-request-header-middleware]
             :get {:handler test-list-handler
                   :interceptors [test-interceptor-sees-middleware]}}]]

          routes-without-middleware
          [["/api/order"
            {:get {:handler test-list-handler
                   :interceptors [test-interceptor-sees-middleware]}}]]

          handler-with-middleware (reitit/compile-routes routes-with-middleware {})
          handler-without-middleware (reitit/compile-routes routes-without-middleware {})

          resp-with-mw (handler-with-middleware {:request-method :get :uri "/api/order"})
          resp-without-mw (handler-without-middleware {:request-method :get :uri "/api/order"})]
      (is (= "true" (get-in resp-with-mw [:headers "x-saw-mw"])))
      (is (= "false" (get-in resp-without-mw [:headers "x-saw-mw"]))))))

;; =============================================================================
;; Coercion failures (BOU-321)
;; =============================================================================

(defn- error-body
  "The `error` of the response body, as data.

   Read through `slurp`: the exception middleware sits inside
   `format-response`, so its bodies are negotiated and encoded like any other
   response — which is the point, and which means the body arrives as a
   stream rather than the map the handler returned."
  [resp]
  (:error (json/parse-string (slurp (:body resp)) true)))

(defn- login-like-handler
  "A route whose body schema requires two fields, wired the way the user module
   wires login."
  [system]
  (reitit/compile-routes [["/auth/login"
                           {:post {:handler    (fn [_] {:status 200 :body {:ok true}})
                                   :parameters {:body [:map {:closed true}
                                                       [:email :string]
                                                       [:password :string]]}}}]]
                         {:system system}))

(deftest ^:unit a-request-that-fails-coercion-is-a-400-not-a-500
  ;; Reitit applies a :middleware vector first-to-outermost, and the exception
  ;; middleware sat last — inside coerce-request. A request missing a required
  ;; field threw past every handler, so the app answered 500 to a malformed
  ;; request and the client learned nothing.
  (let [resp ((login-like-handler {}) {:request-method :post
                                       :uri            "/auth/login"
                                       :headers        {}
                                       :body-params    {}})
        body (error-body resp)]
    (is (= 400 (:status resp)))
    (is (= "validation-error" (:type body)))

    (testing "and it names the fields the caller got wrong"
      (is (= {:email ["invalid"] :password ["invalid"]} (:details body))))

    (testing "but not the schema it checked them against"
      (is (nil? (:schema body))))))

(deftest ^:unit ^:security production-does-not-explain-the-schema-it-rejected-you-with
  ;; me/humanize renders the schema's constraints into its messages, so the
  ;; full text hands an unauthenticated caller every enum member and every
  ;; bound in exchange for one malformed POST. The field names are the
  ;; caller's own input and stay; the why is dev-only.
  (let [handler (reitit/compile-routes [["/users"
                                         {:post {:handler    (fn [_] {:status 201 :body {}})
                                                 :parameters {:body [:map {:closed true}
                                                                     [:role [:enum "admin" "superuser" "internal-auditor"]]
                                                                     [:age [:int {:min 18 :max 120}]]]}}}]]
                                       {})
        raw-for (fn [body-params]
                  (let [resp (handler {:request-method :post :uri "/users" :headers {}
                                       :body-params body-params})]
                    (is (= 400 (:status resp)))
                    (slurp (:body resp))))]
    ;; One request per bound. Malli emits "at least" for a low age and "at most"
    ;; for a high one, so asserting both against a single low-age request looks
    ;; thorough and tests nothing: the phrase it searches for is one that input
    ;; never produced.
    ;;
    ;; The phrases are matched rather than a bare "120", which was here before
    ;; and made this test flaky — the body carries a random correlation-id UUID,
    ;; and roughly one run in a hundred contains those three hex characters by
    ;; coincidence (BOU-377).
    (doseq [[params secrets]
            [[{:role "peasant" :age 4}
              ["superuser" "internal-auditor" "should be at least 18"]]
             [{:role "peasant" :age 200}
              ["superuser" "internal-auditor" "should be at most 120"]]]]
      (let [raw (raw-for params)]
        (doseq [secret secrets]
          (is (not (str/includes? raw secret))
              (str "leaked schema detail for " params ": " secret)))
        (is (= {:role ["invalid"] :age ["invalid"]}
               (get-in (json/parse-string raw true) [:error :details])))))))

(deftest ^:unit dev-gets-the-explanation-production-does-not
  (let [handler (fn [system]
                  (reitit/compile-routes [["/users"
                                           {:post {:handler    (fn [_] {:status 201 :body {}})
                                                   :parameters {:body [:map {:closed true} [:role [:enum "admin"]]]}}}]]
                                         {:system system}))
        details (fn [system]
                  (get-in (json/parse-string
                           (slurp (:body ((handler system) {:request-method :post :uri "/users"
                                                            :headers {} :body-params {}})))
                           true)
                          [:error :details]))]
    (is (= {:role ["missing required key"]}
           (details {:error-enricher (constantly {:code "WGE-201"}) :environment "dev"})))
    (is (= {:role ["invalid"]}
           (details {:error-enricher (constantly {:code "WGE-201"}) :environment "prod"})))))

(deftest ^:unit coercion-failures-carry-the-wge-code-in-dev-only
  (let [enricher (fn [_] {:code "WGE-201" :category :validation})
        body-of  (fn [system]
                   (error-body ((login-like-handler system) {:request-method :post
                                                             :uri            "/auth/login"
                                                             :headers        {}
                                                             :body-params    {}})))]
    (testing "dev"
      (is (= "WGE-201" (get-in (body-of {:error-enricher enricher :environment "development"})
                               [:dev :code]))))

    (testing "production, with the same enricher wired"
      (is (nil? (:dev (body-of {:error-enricher enricher :environment "production"})))))

    (testing "no enricher"
      (is (nil? (:dev (body-of {:environment "development"})))))))

;; =============================================================================
;; Reitit route data, used as-is (ADR-037 / BOU-331)
;; =============================================================================

(defn- stacked?
  "Whether the default interceptor stack answered `uri`: it sets X-Correlation-ID."
  ([handler uri] (stacked? handler :get uri))
  ([handler method uri]
   (some? (get-in (handler {:request-method method :uri uri}) [:headers "X-Correlation-ID"]))))

(deftest ^:unit reitit-data-passes-through-and-still-gets-the-interceptor-stack
  ;; The one thing the normalized format did that Reitit does not: every
  ;; endpoint gets the default interceptor stack — security headers, CSRF, rate
  ;; limiting, metrics — unless it opts out. Collapsing the format must not
  ;; collapse that.
  (let [ok      (fn [_] {:status 200 :body {}})
        handler (reitit/compile-routes
                 [["/users" {:name ::users :get {:handler ok}}]
                  ["/b" {:post {:handler ok} :get {:handler ok}}]
                  ["/health" {:get {:handler ok :skip-interceptors? true}}]
                  ["/internal" {:skip-interceptors? true}
                   ["/probe" {:get {:handler ok}}]]
                  ["/api" {} ["/nested" {:get {:handler ok}}]]
                  ["/shorthand" {:get ok}]]
                 {:system {}})]
    (testing "every endpoint gains the default stack"
      (is (stacked? handler "/users"))
      (is (stacked? handler "/b"))
      (is (stacked? handler :post "/b")))
    (testing "an endpoint that opts out gets none of it"
      (is (= 200 (:status (handler {:request-method :get :uri "/health"}))))
      (is (not (stacked? handler "/health"))))
    (testing "so does every endpoint under a route that opts out"
      (is (not (stacked? handler "/internal/probe"))))
    (testing "nested routes get it too"
      (is (stacked? handler "/api/nested")))
    (testing "named routes are Reitit's, and reverse routing needs them"
      (is (= "/users" (:path (r/match-by-name (:reitit/router (meta handler)) ::users)))))
    (testing "Reitit's bare-handler shorthand gets the stack too"
      ;; Skipping it would serve that endpoint without security headers, CSRF
      ;; or rate limiting — a hole opened by writing less.
      (is (= 200 (:status (handler {:request-method :get :uri "/shorthand"}))))
      (is (stacked? handler "/shorthand")))
    (testing "the API docs serve outside the stack"
      (is (= 200 (:status (handler {:request-method :get :uri "/openapi.json"}))))
      (is (not (stacked? handler "/openapi.json"))))))

(deftest ^:unit the-api-docs-are-openapi-3-1
  (let [ok      (fn [_] {:status 200 :body {}})
        handler (reitit/compile-routes
                 [["/typed" {:get {:handler ok
                                   :parameters {:query [:map [:limit {:optional true} :int]]}}}]
                  ["/raw/:id" {:openapi {:parameters [{:name "id" :in "path" :required true
                                                       :schema {:type "string"}}]}
                               :get {:handler ok}}]
                  ;; Written for the 2.0 docs, before 3.1.
                  ["/legacy/:slug" {:swagger {:parameters [{:name "slug" :in "path" :required true
                                                            :type "string"}]}
                                    :get {:handler ok
                                          :swagger {:parameters [{:name "q" :in "query" :type "integer"
                                                                  :minimum 0 :exclusiveMinimum true}
                                                                 {:name "ids" :in "query" :type "array"
                                                                  :items {:type "integer"}}]
                                                    :responses {200 {:description "found"
                                                                     :schema {:type "object"}
                                                                     :headers {:X-Total {:type "integer"}}}}}}}]]
                 {:system {}})
        doc     (fn [uri] (response-body-as-map (handler {:request-method :get :uri uri})))
        params  (fn [d path] (set (get-in d [:paths path :get :parameters])))
        d       (doc "/openapi.json")]
    (testing "the document is 3.1"
      (is (= "3.1.0" (:openapi d)))
      (is (= "Wagoe API" (get-in d [:info :title]))))
    (testing "a Malli :parameters schema lists its inputs"
      (is (= #{{:in "query" :name "limit" :required false :schema {:type "integer"}}}
             (params d (keyword "/typed")))))
    (testing "a raw :openapi spec lists its inputs"
      (is (= #{{:name "id" :in "path" :required true :schema {:type "string"}}}
             (params d (keyword "/raw/{id}")))))
    (testing "a 2.0 :swagger spec is translated, so the docs UI keeps its inputs"
      (is (= #{{:name "slug" :in "path" :required true :schema {:type "string"}}
               {:name "q" :in "query" :schema {:type "integer" :exclusiveMinimum 0}}
               ;; 2.0 defaults to csv, 3.x to ?ids=1&ids=2.
               {:name "ids" :in "query" :style "form" :explode false
                :schema {:type "array" :items {:type "integer"}}}}
             (params d (keyword "/legacy/{slug}"))))
      (is (= {:description "found"
              :content {:application/json {:schema {:type "object"}}}
              :headers {:X-Total {:schema {:type "integer"}}}}
             (get-in d [:paths (keyword "/legacy/{slug}") :get :responses :200]))))
    (testing "/swagger.json serves the same document, until 2.0"
      (is (= d (doc "/swagger.json"))))
    (testing "the docs UI reads the 3.1 document"
      (let [config (handler {:request-method :get :uri "/api-docs/config.json"})]
        (is (str/includes? (str (:body config)) "\"url\":\"/openapi.json\""))))))

;; ===========================================================================
;; BOU-356: two routes that can both match the same request
;; ===========================================================================

(deftest ^:unit routes-precedence-decides-are-allowed
  ;; The shape every REST router has, and all six overlaps in the live route
  ;; table: a literal beside a parameter. Reitit matches the literal first, so
  ;; which handler runs is not in question.
  (testing "a literal sibling of a parameter"
    (is (some? (reitit/compile-routes
                [["/web/users/new" {:get {:handler identity}}]
                 ["/web/users/:id" {:get {:handler identity}}]]
                {}))))

  (testing "several literals against one parameter"
    (is (some? (reitit/compile-routes
                [["/web/users/new"   {:get {:handler identity}}]
                 ["/web/users/table" {:get {:handler identity}}]
                 ["/web/users/bulk"  {:get {:handler identity}}]
                 ["/web/users/:id"   {:get {:handler identity}}]]
                {}))))

  (testing "and routes that do not overlap at all"
    (is (some? (reitit/compile-routes
                [["/a" {:get {:handler identity}}]
                 ["/b" {:get {:handler identity}}]]
                {}))))

  ;; BOU-392: the literal that settles a pair is not always in the last
  ;; segment. `search` beats `:entity` at the third segment, and once it has,
  ;; what the fourth and fifth segments are named cannot bring the ambiguity
  ;; back — Reitit never reaches them undecided.
  (testing "a literal decides the pair from the segment it appears in"
    (let [answer  (fn [who] {:get {:handler (fn [_] {:status 200 :body {:who who}})}})
          handler (reitit/compile-routes
                   [["/web/admin/search/:index-id"   (answer "search")]
                    ["/web/admin/:entity/:id"        (answer "admin")]
                    ["/web/admin/:entity/:id/:field" (answer "admin-field")]]
                   {})]
      (testing "the pair builds at all"
        (is (some? handler)))

      (testing "and the literal segment is the one that answers"
        (is (= "search" (:who (response-body-as-map
                               (handler {:request-method :get
                                         :uri "/web/admin/search/orders"}))))))

      (testing "while the parameter still takes everything else"
        (is (= "admin" (:who (response-body-as-map
                              (handler {:request-method :get
                                        :uri "/web/admin/users/42"})))))))))

(deftest ^:unit routes-nothing-decides-between-fail-the-boot
  ;; Detection was off entirely, so these built a router and the first one
  ;; silently won. Which one answers depended on the order the route table was
  ;; concatenated in.
  (testing "two parameters in the same position are the same route twice"
    (let [e (try (reitit/compile-routes
                  [["/users/:id"  {:get {:handler identity}}]
                   ["/users/:uid" {:get {:handler identity}}]]
                  {})
                 nil
                 (catch clojure.lang.ExceptionInfo e e))]
      (is (some? e) "an ambiguous pair must not build")
      (is (= :wagoe/ambiguous-routes (:type (ex-data e))))
      (testing "and the message names both paths, since either could be the wrong one"
        (is (str/includes? (ex-message e) "/users/:id"))
        (is (str/includes? (ex-message e) "/users/:uid")))))

  (testing "a catch-all swallowing a sibling is not decided either"
    ;; `*path` matching everything under it is exactly the accident worth
    ;; reporting, so catch-alls are never treated as decided by precedence.
    (is (thrown? clojure.lang.ExceptionInfo
                 (reitit/compile-routes
                  [["/files/*path" {:get {:handler identity}}]
                   ["/files/:name" {:get {:handler identity}}]]
                  {}))))

  (testing "and an earlier deciding literal does not excuse a later catch-all"
    ;; `search` settles the third segment, but `*rest` still swallows whatever
    ;; the other route would have matched below it (BOU-392).
    (is (thrown? clojure.lang.ExceptionInfo
                 (reitit/compile-routes
                  [["/web/admin/search/*rest" {:get {:handler identity}}]
                   ["/web/admin/:entity/:id"  {:get {:handler identity}}]]
                  {})))))

(deftest ^:unit an-application-can-still-choose-its-own-conflict-policy
  ;; :conflicts is config, and nil is Reitit's "do not check" — an application
  ;; that genuinely wants the old behaviour can still ask for it.
  (is (some? (reitit/compile-routes
              [["/users/:id"  {:get {:handler identity}}]
               ["/users/:uid" {:get {:handler identity}}]]
              {:conflicts nil}))))

;; ===========================================================================
;; BOU-357: :wagoe/router settings reach the router, or say why not
;; ===========================================================================

(deftest ^:unit the-coercion-setting-means-something
  (let [options #'reitit/create-router-options]

    (testing "a named coercion resolves to the implementation"
      (is (some? (get-in (options {:coercion :malli}) [:data :coercion]))))

    (testing "absent falls back to Malli rather than to nothing"
      ;; nil here would disable coercion silently, which is the shape of the
      ;; bug this ticket is about.
      (is (some? (get-in (options {}) [:data :coercion])))
      (is (= (get-in (options {}) [:data :coercion])
             (get-in (options {:coercion :malli}) [:data :coercion]))))

    (testing "an instance is passed through untouched"
      (let [sentinel (reify Object)]
        (is (identical? sentinel (get-in (options {:coercion sentinel}) [:data :coercion])))))

    (testing "a name nobody implements fails, and says what exists"
      ;; The whole point: `:coercion :malli` sat in every config and reached
      ;; nothing, so a typo could not have been noticed.
      (let [e (try (options {:coercion :sepc}) nil
                   (catch clojure.lang.ExceptionInfo e e))]
        (is (some? e))
        (is (= :configuration-error (:type (ex-data e))))
        (is (str/includes? (ex-message e) ":sepc"))
        (is (str/includes? (ex-message e) "malli"))))))

(deftest ^:unit an-applications-own-middleware-is-appended-not-substituted
  ;; :middleware in :wagoe/router is the application's, and the framework's
  ;; pipeline still has to run — so it goes after, seeing a request the
  ;; framework has already prepared.
  (let [mine    (fn [h] h)
        options (#'reitit/create-router-options {:middleware [mine]})
        stack   (get-in options [:data :middleware])]
    (is (= mine (last stack)) "the application's middleware runs last")
    (is (< 1 (count stack)) "and the framework's pipeline is still there")))

(def middleware-ran (atom false))

(defn stamping-middleware
  "Named by symbol from config, as an application would."
  [handler]
  (fn [request] (reset! middleware-ran true) (handler request)))

(deftest ^:unit middleware-named-by-symbol-resolves-to-a-function
  ;; EDN can only express a symbol, so this is the only way an application can
  ;; put its own middleware in config. `requiring-resolve` returns a Var, and
  ;; Reitit has no IntoMiddleware implementation for one — this failed with
  ;; "No implementation of method: :into-middleware ... clojure.lang.Var" the
  ;; first time the setting actually reached the router (BOU-357).
  (reset! middleware-ran false)
  (let [handler (reitit/compile-routes
                 [["/ping" {:get {:handler (fn [_] {:status 200 :body "pong"})}}]]
                 {:middleware ['wagoe.platform.shell.http.reitit-router-test/stamping-middleware]})]
    (is (= 200 (:status (handler {:request-method :get :uri "/ping"}))))
    (is (true? @middleware-ran) "middleware named in config must actually run")))

(deftest ^:unit a-symbol-that-resolves-to-nothing-is-a-configuration-error
  ;; Both ways a config symbol can be wrong, because they fail by different
  ;; routes: a missing namespace throws FileNotFoundException out of the
  ;; `require` with no ex-data, a missing var in a namespace that loads just
  ;; returns nil. An earlier version of this test only asserted that something
  ;; was thrown, so the untyped one went unnoticed.
  (doseq [[what sym] [["a namespace that does not exist" 'no.such.namespace/missing]
                      ["a var that does not exist"       'clojure.string/no-such-middleware]]]
    (testing what
      (let [e (try (reitit/compile-routes
                    [["/ping" {:get {:handler identity}}]]
                    {:middleware [sym]})
                   nil
                   (catch Exception e e))]
        (is (some? e) "an unresolvable middleware symbol must not be ignored")
        (is (= :configuration-error (:type (ex-data e)))
            "and must carry the shape the HTTP boundary maps (ADR-022)")
        (is (= sym (:symbol (ex-data e))) "naming the symbol that is wrong")))))

;; ===========================================================================
;; BOU-372: error handling, end to end through the stack that ships
;; ===========================================================================
;;
;; `security_test` covers the mapping and the leak rules by calling the
;; `http-error-handler` interceptor directly. What nothing covered was the whole
;; way through: a handler throws, and what the client receives.
;;
;; `error_handling_integration_test` claimed to, and did not. It assembled its
;; own stack out of `interfaces.http.middleware` — a namespace no application
;; ran — and asserted RFC 7807 (`application/problem+json`, `:title`,
;; `:context`), which this path does not produce. Both are gone.

(defn- throwing-handler-response
  "Response from a compiled route whose handler throws `ex`.

   `:body` is decoded to a string: muuntaja encodes it to a ByteArrayInputStream,
   so asserting over the raw value tests a stream's `toString` and passes
   whatever the body contains — which is how the first version of the leak test
   below passed vacuously."
  [ex & [request]]
  (let [handler (reitit/compile-routes
                 [["/boom" {:get {:handler (fn [_] (throw ex))}}]]
                 {:system {}})
        resp    (handler (merge {:request-method :get :uri "/boom"} request))]
    (cond-> resp
      (instance? java.io.InputStream (:body resp))
      (update :body slurp))))

(deftest ^:unit a-thrown-typed-error-reaches-the-client-as-its-status
  (doseq [[type status] {:validation-error 400
                         :not-found        404
                         :unauthorized     401
                         :forbidden        403
                         :conflict         409}]
    (testing (str type " → " status)
      (is (= status (:status (throwing-handler-response
                              (ex-info "nope" {:type type}))))))))

(deftest ^:unit ^:security an-untyped-throw-is-a-500-that-leaks-nothing
  ;; An untyped throw is caught by the reitit exception middleware rather than
  ;; the interceptor stack, so it answers the `missing-error-type` diagnostic
  ;; rather than the plain "Internal Server Error" `security_test` asserts of
  ;; the interceptor. Either way the client must learn nothing about the cause.
  (let [secret "relation \"users\" does not exist at /var/app/db.clj"
        resp   (throwing-handler-response (RuntimeException. secret))
        body   (:body resp)]
    (is (= 500 (:status resp)))
    (is (string? body) "decoded, so the assertions below read the real content")
    (is (not (str/includes? body secret))
        "the exception message must not reach the client")
    (is (not (str/includes? body "/var/app/db.clj"))
        "nor the path it names")))

(deftest ^:unit an-error-response-carries-the-caller-s-correlation-id
  ;; So a client reporting "your API 500s me" has an id to hand over.
  (let [resp (throwing-handler-response
              (ex-info "nope" {:type :not-found})
              {:headers {"x-correlation-id" "given-by-the-caller"}})]
    (is (= "given-by-the-caller" (get-in resp [:headers "X-Correlation-ID"])))))

(deftest ^:unit a-typed-error-thrown-from-route-middleware-answers-its-status
  ;; Route middleware runs outside the interceptor stack (BOU-659).
  (let [throw-mw (fn [type] (fn [_handler] (fn [_req] (throw (ex-info "nope" {:type type})))))
        ok       (fn [_] {:status 200 :body {}})
        handler  (reitit/compile-routes
                  [["/method" {:get {:handler ok :middleware [(throw-mw :not-found)]}}]
                   ["/path" {:middleware [(throw-mw :forbidden)]
                             :get        {:handler ok}}]]
                  {:system {}})
        call     #(handler {:request-method :get :uri %
                            :headers {"x-correlation-id" "cid-1"}})]
    (testing "on the method"
      (let [resp (call "/method")]
        (is (= 404 (:status resp)))
        (is (= "not-found" (get-in (response-body-as-map resp) [:error :type])))
        (is (= "cid-1" (get-in resp [:headers "X-Correlation-ID"])))))
    (testing "on the path"
      (is (= 403 (:status (call "/path")))))))

(deftest ^:unit a-typed-error-thrown-from-route-middleware-is-logged-once-at-its-level
  ;; It was not logged at all (BOU-714).
  (doseq [[type level] [[:forbidden :warn] [:not-found :info] [:validation-error :info]]]
    (let [entries (atom [])
          logger  #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify log-ports/ILogger
            (log* [_ l m c _] (swap! entries conj [l m (:status c)]))
            (info [_ m c] (swap! entries conj [:info m (:status c)]))
            (warn [_ m c] (swap! entries conj [:warn m (:status c)]))
            (error [_ m c] (swap! entries conj [:error m (:status c)])))
          handler (reitit/compile-routes
                   [["/x" {:get {:handler    (fn [_] {:status 200 :body {}})
                                 :middleware [(fn [_] (fn [_] (throw (ex-info "nope" {:type type}))))]}}]]
                   {:system {:logger logger}})
          status  (:status (handler {:request-method :get :uri "/x" :headers {}}))]
      (is (= [[level "HTTP request refused" status]] @entries) (str type)))))

(deftest ^:unit an-untyped-error-from-route-middleware-logs-its-class-not-a-path
  ;; BOU-1111: a file system exception's message is its absolute path
  (let [logged  (atom [])
        handler (reitit/compile-routes
                 [["/x" {:get {:handler    (fn [_] {:status 200 :body {}})
                               :middleware [(fn [_] (fn [_] (throw (java.nio.file.NoSuchFileException. "/srv/secret/a.txt"))))]}}]]
                 {:system {}})]
    (with-redefs [clojure.tools.logging/log* (fn [_ _ _ message] (swap! logged conj message))]
      (is (= 500 (:status (handler {:request-method :get :uri "/x" :headers {}})))))
    (is (some #(str/includes? % "java.nio.file.NoSuchFileException") @logged) (pr-str @logged))
    (is (not-any? #(str/includes? % "/srv/secret") @logged) (pr-str @logged))))

(deftest ^:unit only-a-typed-server-error-from-route-middleware-is-reported
  ;; A mapped 5xx such as :unavailable is meant, and not reported (BOU-1167)
  (doseq [[type reported] [[:forbidden 0] [:configuration-error 1] [:unavailable 0]]]
    (let [captured (atom 0)
          reporter #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify error-ports/IErrorReporter
            (capture-exception [_ _ _] (swap! captured inc)))
          handler  (reitit/compile-routes
                    [["/x" {:get {:handler    (fn [_] {:status 200 :body {}})
                                  :middleware [(fn [_] (fn [_] (throw (ex-info "nope" {:type type}))))]}}]]
                    {:system {:error-reporter reporter}})]
      (let [resp (handler {:request-method :get :uri "/x" :headers {}})]
        (when (= :unavailable type) (is (= 503 (:status resp)))))
      (is (= reported @captured) (str type)))))

(deftest ^:unit a-report-from-route-middleware-carries-nothing-of-the-request-before
  ;; Route middleware throws before the interceptor stack resets (BOU-843).
  (let [sent (atom [])]
    (with-redefs [sentry/init!      (fn [& _] nil)
                  sentry/send-event #(swap! sent conj %)]
      (let [reporter (sentry-adapter/create-sentry-error-reporting-component
                      {:dsn "https://key@sentry.invalid/1"})
            handler  (reitit/compile-routes
                      [["/a" {:get {:handler (fn [_]
                                               (error-ports/set-user! reporter {:id "user-a"})
                                               {:status 200 :body {}})}}]
                       ["/x" {:get {:handler    (fn [_] {:status 200 :body {}})
                                    :middleware [(fn [_] (fn [_] (throw (ex-info "nope" {:type :configuration-error}))))]}}]]
                      {:system {:error-reporter reporter}})]
        (handler {:request-method :get :uri "/a" :headers {}})
        (handler {:request-method :get :uri "/x" :headers {}})))
    (is (= 1 (count @sent)))
    (is (not (str/includes? (pr-str (dissoc (first @sent) :throwable)) "user-a")))))

(deftest ^:unit a-report-keeps-what-route-middleware-added
  ;; The interceptor stack must not reset again inside route middleware (BOU-843).
  (let [sent (atom [])]
    (with-redefs [sentry/init!      (fn [& _] nil)
                  sentry/send-event #(swap! sent conj %)]
      (let [reporter (sentry-adapter/create-sentry-error-reporting-component
                      {:dsn "https://key@sentry.invalid/1"})
            crumb    (fn [handler]
                       (fn [request]
                         (error-ports/add-breadcrumb! reporter {:message "from-middleware"})
                         (handler request)))
            handler  (reitit/compile-routes
                      [["/x" {:get {:handler    (fn [_] (throw (RuntimeException. "boom")))
                                    :middleware [crumb]}}]]
                      {:system {:error-reporter reporter}})]
        (handler {:request-method :get :uri "/x" :headers {}})))
    (is (= 1 (count @sent)))
    (is (some #{"from-middleware"} (map :message (:breadcrumbs (first @sent)))))))

(deftest ^:unit a-request-leaves-nothing-on-its-thread
  ;; The idle thread kept the last request's user until the next one (BOU-848).
  (with-redefs [sentry/init! (fn [& _] nil)]
    (let [reporter (sentry-adapter/create-sentry-error-reporting-component
                    {:dsn "https://key@sentry.invalid/1"})
          handler  (reitit/compile-routes
                    [["/a" {:get {:handler (fn [_]
                                             (error-ports/set-user! reporter {:id "user-a"})
                                             {:status 200 :body {}})}}]]
                    {:system {:error-reporter reporter}})]
      (handler {:request-method :get :uri "/a" :headers {}})
      (is (empty? (error-ports/current-context reporter))))))

;; =============================================================================
;; Static asset caching (BOU-389)
;; =============================================================================

(defn- static-asset-response
  "Fetch the fixture at public/bou389/asset.js through the full chain."
  ([] (static-asset-response {}))
  ([extra]
   ((reitit/compile-routes simple-routes {})
    (merge {:request-method :get :uri "/bou389/asset.js" :headers {}} extra))))

(deftest ^:contract static-assets-revalidate-rather-than-cache-blind
  ;; No asset carried Cache-Control, so browsers fell back to heuristic caching
  ;; and kept a stale copy for days — a deployed fix did not reach a returning
  ;; user (BOU-389). Two independent reasons, both live: the header was gated on
  ;; the URI containing "/public/", which is a classpath prefix and never
  ;; appears in a request path, and the middleware that set it sat *inside*
  ;; wrap-resource, which returns a resource hit without calling what it wraps.
  (let [resp (static-asset-response)]
    (testing "the fixture is served at all, or the rest asserts nothing"
      (is (= 200 (:status resp))))
    (testing "caching is allowed but must be revalidated"
      ;; Not max-age/immutable: these filenames carry no content hash, so a long
      ;; lifetime makes the next fix unreachable for exactly that long.
      (is (= "no-cache" (get-in resp [:headers "Cache-Control"])))
      (is (not (str/includes? (str (get-in resp [:headers "Cache-Control"])) "immutable"))))
    (testing "and carry a validator, so revalidating costs no body"
      (is (some? (get-in resp [:headers "ETag"]))))))

(deftest ^:contract a-url-naming-its-content-is-cached-for-good
  ;; BOU-391: `?v=` equal to the digest names these bytes, so a change is a new
  ;; URL. Any other `v` must not freeze whatever the path serves today.
  (let [digest  (str/replace (get-in (static-asset-response) [:headers "ETag"]) "\"" "")
        cc      #(get-in (static-asset-response {:query-string %}) [:headers "Cache-Control"])]
    (is (= "private, max-age=31536000, immutable" (cc (str "v=" digest))))
    (is (= "no-cache" (cc (str "v=" (apply str (repeat 32 "0"))))))
    (is (= "no-cache" (cc "v=stale")))))

(deftest ^:contract a-page-links-its-assets-by-content
  ;; BOU-391: every HTML page, whatever layout drew it, links a local asset with
  ;; its digest, and that URL is the one the static handler lets a browser keep.
  (let [page    (str "<html><head><script src=\"/bou389/asset.js\"></script>"
                     "<link rel=\"stylesheet\" href=\"/css/no-such.css\">"
                     "<script src=\"//cdn.example/bou389/asset.js\"></script>"
                     "</head><body><a href=\"/web/admin\">x</a>"
                     "<img src=\"/bou389/asset.js\"></body></html>")
        handler (reitit/compile-routes
                 [["/page" {:get {:handler (fn [_] {:status 200
                                                    :headers {"content-type" "text/html; charset=utf-8"}
                                                    :body page})}}]
                  ["/json" {:get {:handler (fn [_] {:status 200
                                                    :headers {"Content-Type" "application/json"}
                                                    :body page})}}]]
                 {})
        html    (:body (handler {:request-method :get :uri "/page" :headers {}}))
        src     (second (re-find #"src=\"([^\"]+)\"" html))]
    (testing "a shipped asset carries its digest"
      (is (re-matches #"/bou389/asset\.js\?v=[0-9a-f]{32}" src)))
    (testing "and that URL may be kept for good"
      (let [[uri query] (str/split src #"\?")]
        (is (= "private, max-age=31536000, immutable"
               (get-in (handler {:request-method :get :uri uri :query-string query :headers {}})
                       [:headers "Cache-Control"])))))
    (testing "an asset that is not there, another host, a page link and the body's own HTML are left alone"
      (is (str/includes? html "href=\"/css/no-such.css\""))
      (is (str/includes? html "src=\"//cdn.example/bou389/asset.js\""))
      (is (str/includes? html "href=\"/web/admin\""))
      (is (str/includes? html "<img src=\"/bou389/asset.js\">")))
    (testing "only HTML is rewritten"
      (is (= page (:body (handler {:request-method :get :uri "/json" :headers {}})))))))

(deftest ^:unit asset-refs-are-found-as-the-expression-finds-them
  (let [asset-ref @#'reitit/asset-ref
        f         (fn [[_ attr path]] (str attr path "?v=1\""))
        pieces    ["<link href=\"/a.css\">" "<link rel=\"icon\" href=\"/b.svg\" />" "<script defer src=\"/c.js\"></script>"
                   "<link href=\"//cdn/d.css\">" "<script>let a = '<link';</script>" "<linked href=\"/e.css\">" "<LINK href=\"/f.css\">"
                   "<link " "<script" "<link <script src=\"/g.js\">" "<link\nhref=\"/h.css\">" "<img src=\"/i.png\">" "<link href=\"/j.css?x\">"
                   "<link href=\"/$1\\.css\">" "text < é >" ""]]
    (doseq [a pieces, b pieces, c pieces
            :let [html (str a b "<p>" c)]]
      (is (= (str/replace html asset-ref f) (#'reitit/replace-asset-refs html f)) html))
    (is (= "<link href=\"/a.css?v=1\">x<script src=\"/c.js?v=1\">"
           (#'reitit/replace-asset-refs "<link href=\"/a.css\">x<script src=\"/c.js\">" f)))))

(deftest ^:contract a-matching-validator-answers-304-without-a-body
  (let [etag (get-in (static-asset-response) [:headers "ETag"])
        resp (static-asset-response {:headers {"if-none-match" etag}})]
    (is (= 304 (:status resp)))
    (is (nil? (:body resp))))

  (testing "a stale validator gets the bytes"
    (let [resp (static-asset-response {:headers {"if-none-match" "\"not-the-current-one\""}})]
      (is (= 200 (:status resp)))
      (is (some? (:body resp))))))

(deftest ^:contract the-validator-is-derived-from-content-not-metadata
  ;; The ticket first proposed Content-Length + Last-Modified. Both survive a
  ;; rebuild that produces a same-length file in the same second, so the 304
  ;; path would keep serving the old asset. Two payloads of equal length must
  ;; not share a validator.
  (let [digest (fn [^String s]
                 (#'reitit/digest-stream
                  (java.io.ByteArrayInputStream. (.getBytes s "UTF-8"))))]
    (is (not= (digest "console.log(1)") (digest "console.log(2)"))
        "same length, different bytes — the validator must differ")
    (is (= (digest "console.log(1)") (digest "console.log(1)"))
        "and the same bytes must always give the same answer")))

(deftest ^:contract a-metadata-only-revalidation-cannot-win-a-304
  ;; Ring resolves a 304 from whichever validators the request carries, ORing
  ;; the two checks unless both are present — so If-Modified-Since alone is
  ;; decided on mtime and the content digest is never consulted. The population
  ;; that matters is the one this ticket exists to un-stick: a browser holding
  ;; an asset cached before any ETag existed has none to send.
  (let [resp (static-asset-response
              {:headers {"if-modified-since" "Sat, 01 Jan 2050 00:00:00 GMT"}})]
    (is (= 200 (:status resp)) "a far-future If-Modified-Since is not honoured alone")
    (is (some? (:body resp))))

  (testing "sending both validators still resolves on the digest"
    (let [etag (get-in (static-asset-response) [:headers "ETag"])]
      (is (= 304 (:status (static-asset-response
                           {:headers {"if-none-match"     etag
                                      "if-modified-since" "Sat, 01 Jan 2050 00:00:00 GMT"}})))))))

(deftest ^:contract a-head-carries-the-validator-its-get-would
  ;; Ring answers a HEAD with a nil body, and the validator is a digest of the
  ;; body — so a HEAD looked up as a HEAD would carry no ETag at all.
  (let [resp (static-asset-response {:request-method :head})]
    (is (= 200 (:status resp)))
    (is (nil? (:body resp)))
    (is (= (get-in (static-asset-response) [:headers "ETag"])
           (get-in resp [:headers "ETag"])))))

(deftest ^:contract static-assets-carry-their-content-type
  ;; resource-request sets none, and nosniff makes a browser refuse an untyped
  ;; script (BOU-710).
  (doseq [[uri type] {"/bou389/asset.js"     "text/javascript; charset=utf-8"
                      "/bou710/a.css"        "text/css; charset=utf-8"
                      "/bou710/a.svg"        "image/svg+xml"
                      "/bou710/a.woff2"      "font/woff2"
                      "/bou710/a.unknownext" "application/octet-stream"}]
    (testing uri
      (let [resp (static-asset-response {:uri uri})]
        (is (= 200 (:status resp)))
        (is (= type (get-in resp [:headers "Content-Type"])))
        (is (= "nosniff" (get-in resp [:headers "X-Content-Type-Options"])))))))

(deftest ^:contract dynamic-responses-are-left-alone
  ;; The header belongs to assets. A route response must not inherit it.
  (let [resp ((reitit/compile-routes simple-routes {})
              {:request-method :get :uri "/api/items" :headers {}})]
    (is (= 200 (:status resp)))
    (is (nil? (get-in resp [:headers "Cache-Control"])))
    (is (nil? (get-in resp [:headers "ETag"])))))

;; A checkout serves assets as Files, so the packaged (jar) path below is
;; exercised directly rather than through the fixture: in an uberjar
;; `resource-request` hands back an InputStream, and that is where the stream
;; handling and the digest cache live.

(defn- counting-stream
  "A stream that records whether it was closed."
  [^String content closed]
  (proxy [java.io.ByteArrayInputStream] [(.getBytes content "UTF-8")]
    (close [] (reset! closed true) (proxy-super close))))

(defn- packaged [content] {:status 200 :headers {} :body (java.io.ByteArrayInputStream.
                                                          (.getBytes ^String content "UTF-8"))})

(deftest ^:contract hashing-a-packaged-asset-closes-and-reopens-rather-than-buffering
  ;; Reading the entry into a byte array would let each concurrent first request
  ;; for a large asset allocate its full size. And the stream that was hashed is
  ;; not the one served, so nothing else would ever close it — from an uberjar
  ;; that leaks a jar entry handle per request.
  (reset! @#'reitit/packaged-digests {})
  (let [closed   (atom false)
        reopened (java.io.ByteArrayInputStream. (.getBytes "console.log(1)" "UTF-8"))
        resp     (#'reitit/cache-headers
                  {:status 200 :headers {} :body (counting-stream "console.log(1)" closed)}
                  "/bou389/packaged.js"
                  (fn [] {:status 200 :headers {} :body reopened})
                  nil)]
    (is @closed "the stream that was hashed should be closed")
    (is (some? (get-in resp [:headers "ETag"])) "and it should still have produced a digest")
    (is (identical? reopened (:body resp))
        "the body served is the reopened stream, not bytes held from the first read")))

(deftest ^:contract a-remembered-digest-is-not-recomputed
  ;; A jar entry cannot change while the archive is open, so re-reading it to
  ;; answer a revalidation is pure cost — and a 304 carries no body, so without
  ;; this every revalidation costs as much as serving the asset.
  (reset! @#'reitit/packaged-digests {})
  (let [reopens (atom 0)
        fetch   #(#'reitit/cache-headers (packaged "console.log(1)") "/bou389/same.js"
                                         (fn [] (swap! reopens inc) (packaged "console.log(1)")) nil)
        first-etag (get-in (fetch) [:headers "ETag"])
        after-first @reopens
        second-etag (get-in (fetch) [:headers "ETag"])]
    (is (= first-etag second-etag) "the same path keeps the same validator")
    (is (= 1 after-first) "the first request reopens once, for the body")
    (is (= after-first @reopens) "the second must not read the entry again")))

(deftest ^:security ^:unit encoded-spellings-share-one-digest-entry
  ;; The cache is process-wide and filled from request paths. Keyed by the raw
  ;; URI, /js/%66orms.js and /js/forms.js are one asset under two keys, and an
  ;; unauthenticated caller can mint encodings without limit — each a fresh
  ;; entry and a fresh full read.
  (let [decode #(try (codec/url-decode (ring-request/path-info {:uri %})) (catch Exception _ nil))]
    (is (= (decode "/js/forms.js") (decode "/js/%66orms.js") (decode "/js/f%6frms.js"))
        "every spelling must resolve to the one path ring looks the resource up by")))

(deftest ^:security ^:unit the-digest-cache-cannot-grow-without-bound
  ;; Belt and braces for any alias the decoding does not collapse: the map is
  ;; capped, so the worst an attacker gets is the hashing cost that existed
  ;; before the cache did.
  (reset! @#'reitit/packaged-digests {})
  (dotimes [i (+ 50 @#'reitit/max-cached-digests)]
    (#'reitit/cache-headers (packaged "x") (str "/js/" i "-" (random-uuid) ".js")
                            (fn [] (packaged "x")) nil))
  (is (<= (count @@#'reitit/packaged-digests) @#'reitit/max-cached-digests)
      "the cache must stay bounded whatever paths are thrown at it"))

(deftest ^:contract a-head-closes-the-body-it-drops
  (let [closed (atom false)
        resp   (#'reitit/drop-body-for-head
                {:status 200 :headers {} :body (counting-stream "x" closed)}
                {:request-method :head})]
    (is @closed "the dropped stream should be closed")
    (is (nil? (:body resp))))

  (testing "a GET keeps its body, closed by the response writer as usual"
    (let [closed (atom false)
          body   (counting-stream "x" closed)
          resp   (#'reitit/drop-body-for-head {:status 200 :headers {} :body body}
                                              {:request-method :get})]
      (is (not @closed))
      (is (identical? body (:body resp))))))

(deftest ^:contract shipped-nginx-config-does-not-override-the-asset-policy
  ;; The middleware is only half the policy in a real deployment. The reference
  ;; proxy config had a static-extension location setting `expires 30d` and
  ;; `Cache-Control: public, immutable`, and nginx applies both to what it
  ;; proxies — so the header the app had just set was overwritten on the way out
  ;; and a returning browser still held a stale asset for 30 days. Fixing the
  ;; middleware alone would have shipped nothing.
  (let [conf-file (java.io.File. "resources/deploy/nginx/wagoe.conf")]
    (is (.exists conf-file) "the reference nginx config should be where this looks for it")
    (let [;; Comments explain why the policy is absent; only directives count.
          directives (->> (str/split-lines (slurp conf-file))
                          (map str/trim)
                          (remove #(str/starts-with? % "#"))
                          (str/join "\n"))]
      (is (not (re-find #"(?i)expires\s" directives))
          "no expires directive — it replaces the upstream Cache-Control")
      (is (not (re-find #"(?i)immutable" directives))
          "immutable is for content-hashed filenames, which these are not")
      (is (not (re-find #"(?i)add_header\s+Cache-Control" directives))
          "the app owns Cache-Control for its own assets"))))

;; =============================================================================
;; Default-deny (BOU-568)
;; =============================================================================

(defn- guarded-handler
  "Routes compiled the way `:wagoe/http-handler` compiles them: with an
   authentication slot. `authenticate` sets `:user` when the request says so."
  [& [app-middleware]]
  (let [authenticate (fn [h] (fn [req] (h (cond-> req (:signed-in req) (assoc :user {:id 1})))))]
    (reitit/compile-routes
     [["/api/v1/things"
       {:post {:handler    (fn [_] {:status 201 :body {:ok true}})
               :parameters {:body [:map [:name :string]]}}}]
      ["/api/v1/open" {:public true
                       :get    {:handler (fn [_] {:status 200 :body {:ok true}})}}]
      ["/api/v1/mixed" {:get  {:handler (fn [_] {:status 200 :body {}}) :public true}
                        :post {:handler (fn [_] {:status 200 :body {}})}}]
      ["/web/page" {:get {:handler (fn [_] {:status 200 :body "page"})}}]]
     {:swagger-enabled false
      :authentication  {:middleware [authenticate]}
      :middleware      (or app-middleware [])})))

(deftest ^:unit ^:security a-route-without-public-refuses-anonymous-callers
  (let [handler (guarded-handler)]
    (testing "an API route answers 401, in the shape require-authenticated uses, encoded"
      (let [resp (handler {:request-method :post :uri "/api/v1/things"
                           :headers {"accept" "application/json" "x-correlation-id" "c-1"}
                           :body-params {:name "x"}})]
        (is (= 401 (:status resp)))
        (is (= {:error {:type "unauthorized" :message "Authentication required" :correlation-id "c-1"}}
               (json/parse-string (slurp (:body resp)) true)))
        (is (= "c-1" (get-in resp [:headers "X-Correlation-ID"])))))
    (testing "before the body is checked: an anonymous caller is not told what a valid one looks like"
      (is (= 401 (:status (handler {:request-method :post :uri "/api/v1/things"
                                    :body-params {}})))))
    (testing "a web page sends the browser to the login form"
      (let [resp (handler {:request-method :get :uri "/web/page"})]
        (is (= 302 (:status resp)))
        (is (= "/web/login?return-to=%2Fweb%2Fpage" (get-in resp [:headers "Location"])))))
    (testing "a signed-in caller gets through"
      (is (= 201 (:status (handler {:request-method :post :uri "/api/v1/things"
                                    :signed-in true :body-params {:name "x"}})))))))

(deftest ^:unit ^:security public-true-opens-a-route-at-either-level
  (let [handler (guarded-handler)]
    (is (= 200 (:status (handler {:request-method :get :uri "/api/v1/open"}))) "on the path")
    (is (= 200 (:status (handler {:request-method :get :uri "/api/v1/mixed"}))) "on the method")
    (is (= 401 (:status (handler {:request-method :post :uri "/api/v1/mixed"})))
        "and only on that method")))

(deftest ^:unit authentication-runs-before-the-applications-middleware
  ;; Tenant membership enrichment is application middleware and reads
  ;; [:user :id]; authentication has to have run by then (BOU-373).
  (let [seen    (atom nil)
        handler (guarded-handler [(fn [h] (fn [req] (reset! seen (:user req)) (h req)))])]
    (handler {:request-method :get :uri "/api/v1/open" :signed-in true})
    (is (= {:id 1} @seen))))

(defn- multipart-request
  "A POST carrying a text field `path` and a file `file`, encoded as a browser
   would."
  [uri]
  (let [body (str "--XyZ\r\n"
                  "Content-Disposition: form-data; name=\"path\"\r\n\r\n"
                  "products/42\r\n"
                  "--XyZ\r\n"
                  "Content-Disposition: form-data; name=\"file\"; filename=\"a.txt\"\r\n"
                  "Content-Type: text/plain\r\n\r\n"
                  "hello\r\n"
                  "--XyZ--\r\n")
        bytes (.getBytes body "UTF-8")]
    {:request-method :post
     :uri            uri
     :headers        {"content-type"   "multipart/form-data; boundary=XyZ"
                      "content-length" (str (count bytes))}
     :body           (java.io.ByteArrayInputStream. bytes)}))

(deftest ^:unit a-multipart-body-is-decoded-without-declaring-it
  ;; Reitit's multipart middleware compiles to nothing without
  ;; `:parameters :multipart`, so the storage upload handlers read an empty
  ;; `:multipart-params` (BOU-638).
  (let [seen    (atom nil)
        handler (reitit/compile-routes
                 [["/upload" {:post {:handler (fn [req]
                                                (reset! seen (:multipart-params req))
                                                {:status 200 :body {:ok true}})}}]
                  ["/declared" {:post {:handler    (fn [req]
                                                     (reset! seen (get-in req [:parameters :multipart]))
                                                     {:status 200 :body {:ok true}})
                                       :parameters {:multipart [:map [:path :string]]}
                                       :middleware [multipart/multipart-middleware]}}]
                  ["/public" {:post {:handler (fn [req]
                                                (reset! seen (:multipart-params req))
                                                {:status 200 :body {:ok true}})
                                     :public  true}}]]
                 {:system {}})]
    (testing "a route that declares nothing gets the fields and the file"
      (is (= 200 (:status (handler (multipart-request "/upload")))))
      (is (= "products/42" (get @seen "path")))
      (is (= "a.txt" (:filename (get @seen "file")))))

    (testing "a route that declares it is decoded by Reitit, once"
      (is (= 200 (:status (handler (multipart-request "/declared")))))
      (is (= "products/42" (:path @seen))))

    (testing "a public route is not decoded: no guard stops an anonymous upload"
      (is (= 200 (:status (handler (multipart-request "/public")))))
      (is (empty? @seen)))))

(deftest ^:unit ^:security an-upload-over-the-limits-is-a-413
  ;; The test file is 5 bytes; the form has two parts (BOU-641).
  (let [post (fn [limits]
               ((reitit/compile-routes
                 [["/upload" {:post {:handler (fn [_] {:status 200 :body {:ok true}})}}]]
                 {:system {} :multipart limits})
                (multipart-request "/upload")))]
    (testing "within the defaults it is decoded"
      (is (= 200 (:status (post nil)))))

    (testing "a file over :max-file-size is refused, in the one error shape"
      (let [resp (post {:max-file-size 4})]
        (is (= 413 (:status resp)))
        (is (= {:max-file-size 4 :max-file-count 100}
               (:details (error-body resp))))
        (is (some? (get-in resp [:headers "X-Correlation-ID"])))))

    (testing "so is a form with more parts than :max-file-count"
      (is (= 413 (:status (post {:max-file-count 1})))))

    (testing "a malformed body is a 400, not a 413"
      (is (= 400 (:status ((reitit/compile-routes
                            [["/upload" {:post {:handler (fn [_] {:status 200 :body {:ok true}})}}]]
                            {:system {}})
                           (assoc (multipart-request "/upload")
                                  :body (java.io.ByteArrayInputStream.
                                         (.getBytes "--XyZ\r\nno headers" "UTF-8"))))))))

    (testing "nil lifts a limit rather than falling back to the default"
      (is (= {:max-file-size nil :max-file-count 1}
             (:details (error-body (post {:max-file-size nil :max-file-count 1}))))))))

(deftest ^:unit ^:security an-uploads-temp-files-go-when-the-request-ends
  ;; BOU-1087: Ring's store kept them an hour, refused upload or not.
  (let [file    (atom nil)
        handler (reitit/compile-routes
                 [["/upload" {:post {:handler (fn [req]
                                                (reset! file (get-in req [:multipart-params "file" :tempfile]))
                                                (is (.exists ^java.io.File @file) "the handler can read it")
                                                {:status 200 :body {:ok true}})}}]
                  ["/refuse" {:post {:handler (fn [req]
                                                (reset! file (get-in req [:multipart-params "file" :tempfile]))
                                                (throw (ex-info "no" {:type :forbidden})))}}]
                  ["/one-part" {:post {:handler          (fn [_] {:status 200 :body {:ok true}})
                                       :multipart-limits {:max-file-count 1}}}]]
                 {:system {}})]
    (testing "after a handled upload"
      (is (= 200 (:status (handler (multipart-request "/upload")))))
      (is (not (.exists ^java.io.File @file))))
    (testing "after a handler that throws"
      (handler (multipart-request "/refuse"))
      (is (not (.exists ^java.io.File @file))))
    (testing "after a part over :max-file-size, refused mid-copy"
      (let [tmp    (java.io.File. (System/getProperty "java.io.tmpdir"))
            before (set (.list tmp))]
        (is (= 413 (:status ((reitit/compile-routes
                              [["/small" {:post {:handler          (fn [_] {:status 200 :body {}})
                                                 :multipart-limits {:max-file-size 2}}}]]
                              {:system {}})
                             (multipart-request "/small")))))
        (is (empty? (filter #(str/starts-with? % "ring-multipart-") (remove before (.list tmp)))))))
    (testing "a route's own :multipart-limits narrow the router's"
      (is (= 413 (:status (handler (multipart-request "/one-part")))))
      (is (= 200 (:status (handler (multipart-request "/upload"))))))))

(deftest ^:unit interceptors-on-a-path-or-parent-apply-to-its-methods
  ;; Inherited like :public (BOU-568), rather than ignored (BOU-642).
  (let [tag     (fn [t] {:name  (keyword t)
                         :leave #(update-in % [:response :headers "x-tags"] (fnil conj []) t)})
        ok      (fn [_] {:status 200 :body {}})
        handler (reitit/compile-routes
                 [["/api" {:interceptors [(tag "parent")]}
                   ["/path" {:interceptors [(tag "path")]
                             :get  {:handler ok}
                             :post {:handler ok :interceptors [(tag "method")]}}]]]
                 {:system {}})
        tags    #(get-in (handler {:request-method % :uri "/api/path"}) [:headers "x-tags"])]
    (testing "a method declaring none runs its path's and parent's"
      (is (= ["path" "parent"] (tags :get))))
    (testing "a method's own sit closest to the handler"
      (is (= ["method" "path" "parent"] (tags :post))))
    (testing "the OPTIONS Reitit adds runs none of them, nor the default stack"
      (let [resp (handler {:request-method :options :uri "/api/path"})]
        (is (= 200 (:status resp)))
        (is (nil? (get-in resp [:headers "x-tags"])))
        (is (nil? (get-in resp [:headers "X-Correlation-ID"])))))))

;; =============================================================================
;; Error pages on /web (BOU-800)
;; =============================================================================

(defn- web-error-handler
  "Routes under /web and /api that fail in each way, compiled with `system`."
  [system]
  (reitit/compile-routes
   [["/web/missing" {:get {:handler (fn [_] (throw (ex-info "No such widget" {:type :not-found})))}}]
    ["/web/boom" {:get {:handler (fn [_] (throw (RuntimeException. "secret driver detail")))}}]
    ["/web/refused" {:get {:handler (fn [_] (errors/response 422 :unprocessable "Widget is locked"))}}]
    ["/web/coerced" {:get {:handler    (fn [_] {:status 200 :body "ok"})
                           :parameters {:query [:map [:n :int]]}}}]
    ["/api/missing" {:get {:handler (fn [_] (throw (ex-info "No such widget" {:type :not-found})))}}]
    ["/webhooks/missing" {:get {:handler (fn [_] (throw (ex-info "No such widget" {:type :not-found})))}}]]
   {:system system}))

(defn- web-get
  ([handler uri] (web-get handler uri {}))
  ([handler uri headers]
   (let [resp (handler {:request-method :get :uri uri
                        :headers (merge {"x-correlation-id" "cid-800"} headers)})]
     (cond-> resp
       (instance? java.io.InputStream (:body resp)) (update :body slurp)))))

(defn- html? [resp]
  (str/starts-with? (str (get-in resp [:headers "Content-Type"])) "text/html"))

(deftest ^:unit a-web-error-is-a-page-with-the-correlation-id
  (let [handler (web-error-handler {})]
    (doseq [[uri status text] [["/web/missing" 404 "No such widget"]
                               ["/web/refused" 422 "Widget is locked"]
                               ["/web/boom" 500 "Internal Server Error"]
                               ["/web/coerced" 400 "Request validation failed"]
                               ["/web/no-such-page" 404 "The requested resource was not found"]]]
      (testing uri
        (let [resp (web-get handler uri)]
          (is (= status (:status resp)))
          (is (html? resp))
          (is (str/includes? (:body resp) text))
          (is (str/includes? (:body resp) "cid-800"))
          (is (not (str/includes? (:body resp) "secret driver detail"))))))))

(deftest ^:unit the-apps-error-page-renders-it
  (let [seen    (atom nil)
        handler (web-error-handler {:error-page (fn [request error]
                                                  (reset! seen [(:uri request) error])
                                                  "<html>app layout</html>")})
        resp    (web-get handler "/web/missing")]
    (is (= "<html>app layout</html>" (:body resp)))
    (is (= ["/web/missing" {:status 404 :type "not-found" :message "No such widget"
                            :correlation-id "cid-800"}]
           @seen)))
  (testing "it renders as a page does: the layout can ask what is mounted"
    (let [seen    (atom nil)
          handler (web-error-handler {:error-page (fn [_ _]
                                                    (reset! seen (pages/mounted? "/web/not-a-route"))
                                                    "<html></html>")})]
      (web-get handler "/web/missing")
      (is (false? @seen))))
  (testing "one that fails leaves the bare page"
    (let [handler (web-error-handler {:error-page (fn [_ _] (throw (RuntimeException. "layout broke")))})
          resp    (web-get handler "/web/missing")]
      (is (= 404 (:status resp)))
      (is (str/includes? (:body resp) "No such widget")))))

(deftest ^:unit an-htmx-request-gets-a-toast-not-a-page
  (let [resp (web-get (web-error-handler {}) "/web/missing" {"hx-request" "true"})]
    (is (= 404 (:status resp)) "kept, so htmx swaps nothing")
    (is (html? resp))
    (is (= {:showToast {:type "error" :message "No such widget"}}
           (json/parse-string (get-in resp [:headers "HX-Trigger"]) true)))
    (is (not (str/includes? (:body resp) "<html")))))

(deftest ^:unit the-api-and-a-script-asking-for-json-keep-the-error-body
  (let [handler (web-error-handler {})]
    (doseq [[uri headers] [["/api/missing" {}]
                           ["/webhooks/missing" {}]
                           ["/web/missing" {"accept" "application/json"}]]]
      (let [resp (web-get handler uri headers)]
        (is (= 404 (:status resp)))
        (is (= "not-found" (get-in (response-body-as-map resp) [:error :type])) uri)))))

(deftest ^:unit an-error-answered-by-middleware-or-encoded-by-the-handler-is-a-page-too
  (let [handler (reitit/compile-routes
                 [["/web/refused-by-middleware"
                   {:middleware [(fn [_] (fn [_] (errors/response 413 :validation-error "Too large")))]
                    :get        {:handler (fn [_] {:status 200 :body "ok"})}}]
                  ["/web/encoded"
                   {:get {:handler (fn [_] {:status  404
                                            :headers {"Content-Type" "application/json"}
                                            :body    (json/generate-string (errors/body :not-found "Gone"))})}}]]
                 {:system {}})]
    (doseq [[uri status text] [["/web/refused-by-middleware" 413 "Too large"]
                               ["/web/encoded" 404 "Gone"]]]
      (let [resp (web-get handler uri)]
        (is (= status (:status resp)) uri)
        (is (html? resp) uri)
        (is (str/includes? (:body resp) text) uri)))))

(deftest ^:unit an-htmx-history-restore-gets-the-page
  (let [resp (web-get (web-error-handler {}) "/web/missing"
                      {"hx-request" "true" "hx-history-restore-request" "true"})]
    (is (str/includes? (:body resp) "<html"))
    (is (nil? (get-in resp [:headers "HX-Trigger"])))))
