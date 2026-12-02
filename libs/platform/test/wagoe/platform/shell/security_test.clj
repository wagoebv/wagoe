(ns wagoe.platform.shell.security-test
  "Security-focused tests covering error mapping, CSRF routing logic,
   Hiccup XSS escaping, SQL parameterization, and sensitive field stripping.

   All tests are tagged ^:security ^:unit."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.java.io :as io]
            [wagoe.platform.core.csrf :as csrf]
            [wagoe.platform.core.http.problem-details :as problem-details]
            [wagoe.platform.shell.http.interceptors :as interceptors]
            [wagoe.platform.shell.http.reitit-router :as reitit-router]
            [wagoe.platform.shell.system.wiring]
            [wagoe.admin.core.schema-introspection :as schema-intro]
            [buddy.core.nonce :as nonce]
            [honey.sql :as sql]
            [hiccup2.core :as h]))

;; =============================================================================
;; Error-type → HTTP status mapping
;; =============================================================================

(deftest ^:security ^:unit error-type-http-status-mapping-test
  (testing "default-error-mappings contains expected status codes"
    (let [m problem-details/default-error-mappings]
      (is (= 400 (first (m :validation-error))))
      (is (= 404 (first (m :not-found))))
      (is (= 401 (first (m :unauthorized))))
      (is (= 403 (first (m :forbidden))))
      (is (= 409 (first (m :conflict))))))

  (testing "error handler interceptor maps types to correct status codes"
    (let [error-handler (:error interceptors/http-error-handler)
          make-ctx (fn [error-type]
                     {:exception      (ex-info "test" {:type error-type})
                      :correlation-id "test-corr-id"
                      :system         {}})]
      (is (= 400 (get-in (error-handler (make-ctx :validation-error)) [:response :status])))
      (is (= 404 (get-in (error-handler (make-ctx :not-found)) [:response :status])))
      (is (= 401 (get-in (error-handler (make-ctx :unauthorized)) [:response :status])))
      (is (= 403 (get-in (error-handler (make-ctx :forbidden)) [:response :status])))
      (is (= 409 (get-in (error-handler (make-ctx :conflict)) [:response :status])))))

  (testing "unknown error type falls back to 500"
    (let [error-handler (:error interceptors/http-error-handler)
          ctx {:exception      (ex-info "test" {:type :unknown-type})
               :correlation-id "test-corr-id"
               :system         {}}]
      (is (= 500 (get-in (error-handler ctx) [:response :status]))))))

(deftest ^:security ^:unit error-500-does-not-leak-internals-test
  (let [error-handler (:error interceptors/http-error-handler)]
    (testing "a raw exception's message/class never reach the client on 500"
      (let [secret "relation \"users\" does not exist at /var/app/db.clj"
            ctx    {:exception (RuntimeException. secret) :correlation-id "corr-500" :system {}}
            resp   (:response (error-handler ctx))
            body   (get-in resp [:body :error])]
        (is (= 500 (:status resp)))
        (is (= "Internal Server Error" (:message body)))
        (is (= "corr-500" (:correlation-id body)))
        (is (nil? (:details body)) "no ex-data details on a 500")
        (is (not (str/includes? (pr-str body) secret)) "raw exception message must not leak")
        (is (not (str/includes? (pr-str body) "RuntimeException")))))

    (testing "a typed :internal-error does not leak its ex-data"
      (let [ctx  {:exception (ex-info "boom" {:type :internal-error :sql "SELECT secret" :path "/etc/passwd"})
                  :correlation-id "corr-501" :system {}}
            body (get-in (error-handler ctx) [:response :body :error])]
        (is (= "Internal Server Error" (:message body)))
        (is (nil? (:details body)))
        (is (not (str/includes? (pr-str body) "/etc/passwd")))
        (is (not (str/includes? (pr-str body) "SELECT secret")))))

    (testing "typed 4xx still returns its intended domain message and details"
      (let [ctx  {:exception (ex-info "Email is required" {:type :validation-error :field :email})
                  :correlation-id "corr-400" :system {}}
            resp (:response (error-handler ctx))]
        (is (= 400 (:status resp)))
        (is (= "Email is required" (get-in resp [:body :error :message])))
        (is (= {:field :email} (get-in resp [:body :error :details])))))))

;; =============================================================================
;; CSRF interceptor routing logic
;; =============================================================================

(def ^:private csrf-secret "test-secret-at-least-32-chars-long!!")
(def ^:private csrf-session "session-token-xyz")

(defn- valid-csrf-token
  "A token bound to csrf-session, as the UI layer would emit."
  []
  (csrf/generate-token csrf-secret csrf-session (nonce/random-bytes 16)))

(defn- run-csrf
  "Run the CSRF interceptor :enter with the given csrf config and request.
   Returns the resulting context."
  [csrf-config request]
  ((:enter interceptors/http-csrf-protection)
   {:request request :system {:csrf csrf-config}}))

(defn- session-request
  "A request carrying a session cookie, optionally with a CSRF token form field."
  [method uri & {:keys [token]}]
  (cond-> {:request-method method
           :uri uri
           :cookies {"__Host-session-token" {:value csrf-session}}}
    token (assoc :form-params {"__anti-forgery-token" token})))

(deftest ^:security ^:unit csrf-interceptor-protection-test
  (let [cfg {:enabled? true :secret csrf-secret :exempt-paths ["/api/v1/payments/webhook"]}]

    (testing "session POST to /web without a token is rejected with 403"
      (is (= 403 (get-in (run-csrf cfg (session-request :post "/web/profile/update"))
                         [:response :status]))))

    (testing "session POST to /web with a valid token passes through"
      (is (nil? (:response (run-csrf cfg (session-request :post "/web/profile/update"
                                                          :token (valid-csrf-token)))))))

    (testing "session POST to /web with an invalid token is rejected"
      (is (= 403 (get-in (run-csrf cfg (session-request :post "/web/profile/update"
                                                        :token "bogus.token"))
                         [:response :status]))))

    (testing "token presented via X-CSRF-Token header is accepted"
      (let [req (-> (session-request :post "/web/profile/update")
                    (assoc-in [:headers "x-csrf-token"] (valid-csrf-token)))]
        (is (nil? (:response (run-csrf cfg req))))))

    (testing "/web/admin is now protected (no token → 403)"
      (is (= 403 (get-in (run-csrf cfg (session-request :post "/web/admin/users"))
                         [:response :status]))))

    (testing "session-authenticated /api route is protected (no token → 403)"
      (is (= 403 (get-in (run-csrf cfg (session-request :post "/api/v1/users"))
                         [:response :status]))))

    (testing "token-auth API request without a session cookie is skipped"
      (is (nil? (:response (run-csrf cfg {:request-method :post :uri "/api/v1/users"})))))

    (testing "exempt path (webhook) is skipped even with a session cookie"
      (is (nil? (:response (run-csrf cfg (session-request :post "/api/v1/payments/webhook"))))))

    (testing "GET / HEAD / OPTIONS are never checked"
      (doseq [m [:get :head :options]]
        (is (nil? (:response (run-csrf cfg (session-request m "/web/profile"))))
            (str m " must skip CSRF"))))

    (testing "PUT/DELETE/PATCH with a session and no token are rejected"
      (doseq [m [:put :delete :patch]]
        (is (= 403 (get-in (run-csrf cfg (session-request m "/web/profile/update"))
                           [:response :status]))
            (str m " should be checked as state-changing"))))

    (testing "disabled config skips all checks"
      (is (nil? (:response (run-csrf {:enabled? false :secret csrf-secret}
                                     (session-request :post "/web/profile/update"))))))

    (testing "wildcard exempt matches on a path-segment boundary, not bare prefix"
      (let [wild {:enabled? true :secret csrf-secret :exempt-paths ["/api/hooks/*"]}]
        ;; under the exempt subtree -> skipped
        (is (nil? (:response (run-csrf wild (session-request :post "/api/hooks/stripe")))))
        (is (nil? (:response (run-csrf wild (session-request :post "/api/hooks")))))
        ;; sibling path sharing the prefix but not the boundary -> still protected
        (is (= 403 (get-in (run-csrf wild (session-request :post "/api/hooks-evil"))
                           [:response :status])))))))

(deftest ^:security ^:unit csrf-skips-a-bearer-only-web-write
  ;; BOU-952: a browser never sends Authorization cross-site, so a bearer write
  ;; with no session cookie cannot be forged. One with the cookie still can.
  (let [cfg    {:enabled? true :secret csrf-secret}
        bearer {"authorization" "Bearer some.jwt.token"}]
    (testing "a /web write with a bearer token and no session cookie is not checked"
      (is (nil? (:response (run-csrf cfg {:request-method :post :uri "/web/admin/users" :headers bearer})))))
    (testing "the same write with a session cookie is checked"
      (is (= 403 (get-in (run-csrf cfg (assoc (session-request :post "/web/admin/users") :headers bearer))
                         [:response :status]))))
    (testing "a scheme the auth middleware does not read as bearer is checked"
      (is (= 403 (get-in (run-csrf cfg {:request-method :post :uri "/web/admin/users"
                                        :headers {"authorization" "bearer some.jwt.token"}})
                         [:response :status]))))
    (testing "a /web write with neither is checked"
      (is (= 403 (get-in (run-csrf cfg {:request-method :post :uri "/web/admin/users"})
                         [:response :status]))))))

(deftest ^:security ^:unit csrf-skips-a-header-session-write
  ;; BOU-1015: a cross-site page cannot set X-Session-Token, as with a bearer
  (let [cfg {:enabled? true :secret csrf-secret}]
    (is (nil? (:response (run-csrf cfg {:request-method :delete :uri "/api/v1/session"
                                        :headers {"x-session-token" "tok"}}))))
    (is (= 403 (get-in (run-csrf cfg (assoc-in (session-request :delete "/api/v1/session")
                                               [:headers "x-session-token"] "tok"))
                       [:response :status]))
        "with the session cookie as well, it is checked")))

(deftest ^:security ^:unit csrf-default-is-opt-in-test
  (testing "a :csrf map with a secret but NO :enabled? key is a no-op (opt-in, default off)"
    (let [cfg {:secret csrf-secret :exempt-paths []} ; note: no :enabled? key
          ctx (run-csrf cfg (session-request :post "/web/profile/update"))]
      (is (nil? (:response ctx)) "missing :enabled? must default to off — no 403")
      (is (nil? (get-in ctx [:request :anti-forgery-token]))
          "default-off must not run the issuance path either"))))

(defn- run-csrf-full
  "Run both :enter and :leave so pre-session cookie effects are observable."
  [csrf-config request]
  (let [enter (:enter interceptors/http-csrf-protection)
        leave (:leave interceptors/http-csrf-protection)]
    (leave (enter {:request request :system {:csrf csrf-config}}))))

(deftest ^:security ^:unit csrf-pre-session-test
  (let [cfg {:enabled? true :secret csrf-secret :exempt-paths []}]

    (testing "unauthenticated /web page GET mints a pre-session cookie and a token"
      (let [ctx (run-csrf-full cfg {:request-method :get :uri "/web/login"})
            cookie (get-in ctx [:response :cookies "__Host-csrf-session"])]
        (is (string? (get-in ctx [:request :anti-forgery-token])) "form token issued")
        (is (string? (:value cookie)) "pre-session cookie set")
        (is (= :strict (:same-site cookie)))
        (is (true? (:http-only cookie)))
        (is (true? (:secure cookie)) "Secure unless :secure-cookies? false")))

    (testing "login POST with a token bound to the pre-session cookie passes"
      ;; The GET mints the binding (delivered as the __Host-csrf-session cookie); a token
      ;; bound to that value, submitted with the cookie, validates on POST.
      (let [get-ctx   (run-csrf-full cfg {:request-method :get :uri "/web/login"})
            cookie-id (get-in get-ctx [:response :cookies "__Host-csrf-session" :value])
            token     (csrf/generate-token csrf-secret cookie-id (nonce/random-bytes 16))
            post      {:request-method :post :uri "/web/login"
                       :cookies {"__Host-csrf-session" {:value cookie-id}}
                       :form-params {"__anti-forgery-token" token}}]
        (is (string? cookie-id))
        (is (nil? (:response (run-csrf cfg post))))))

    (testing "with the session cookie present, a pre-session-bound token still passes (BOU-1126)"
      ;; The login page was opened from another app: SameSite kept the session
      ;; cookie away, so the form's token is bound to the pre-session cookie.
      (let [token (csrf/generate-token csrf-secret "pre-1" (nonce/random-bytes 16))
            post  {:request-method :post :uri "/web/login"
                   :reitit.core/match {:data {:public true}}
                   :cookies {"__Host-session-token" {:value csrf-session} "__Host-csrf-session" {:value "pre-1"}}
                   :form-params {"__anti-forgery-token" token}}]
        (is (nil? (:response (run-csrf cfg post))))
        (is (= 403 (get-in (run-csrf cfg (assoc-in post [:cookies "__Host-csrf-session" :value] "pre-2"))
                           [:response :status]))
            "but not one bound to another pre-session")
        (is (= 403 (get-in (run-csrf cfg (assoc post :uri "/web/admin/users" :reitit.core/match {:data {}}))
                           [:response :status]))
            "nor on an endpoint that is not public")))

    (testing "a GET with the session cookie, as a SameSite=Lax link from another app sends, is served signed in (BOU-1126)"
      (let [ctx (run-csrf-full cfg {:request-method :get :uri "/web/admin"
                                    :headers {"sec-fetch-site" "cross-site"}
                                    :cookies {"__Host-session-token" {:value csrf-session}}})]
        (is (csrf/valid-token? csrf-secret csrf-session (get-in ctx [:request :anti-forgery-token]))
            "the page's token is bound to the session")
        (is (nil? (get-in ctx [:response :cookies "__Host-csrf-session"])) "no pre-session minted")))

    (testing "under secure cookies the unprefixed cookie no longer binds (BOU-1127)"
      ;; A sibling subdomain can plant it. A form open across the upgrade posts once with a 403.
      (let [token (csrf/generate-token csrf-secret "pre-1" (nonce/random-bytes 16))
            post  {:request-method :post :uri "/web/login"
                   :cookies {"csrf-session" {:value "pre-1"}}
                   :form-params {"__anti-forgery-token" token}}]
        (is (= 403 (get-in (run-csrf cfg post) [:response :status])))
        (is (nil? (:response (run-csrf (assoc cfg :secure-cookies? false) post))) "without secure cookies it is the name")))

    (testing "login POST without a token is rejected"
      (is (= 403 (get-in (run-csrf cfg {:request-method :post :uri "/web/login"
                                        :cookies {"__Host-csrf-session" {:value "abc"}}})
                         [:response :status]))))

    (testing "login POST with a token bound to a different pre-session is rejected"
      (let [token (csrf/generate-token csrf-secret "other-pre-session" (nonce/random-bytes 16))]
        (is (= 403 (get-in (run-csrf cfg {:request-method :post :uri "/web/login"
                                          :cookies {"__Host-csrf-session" {:value "abc"}}
                                          :form-params {"__anti-forgery-token" token}})
                           [:response :status])))))

    (testing "unauthenticated /web POST with no session and no pre-session cookie fails closed"
      (is (= 403 (get-in (run-csrf cfg {:request-method :post :uri "/web/login"})
                         [:response :status]))))))

(deftest ^:security ^:unit csrf-token-bound-during-render-test
  (testing "csrf/*token* is bound to the issued token while the handler renders"
    (let [captured (atom :unset)
          handler  (fn [_req] (reset! captured (csrf/current-token)) {:status 200})
          _resp    (interceptors/run-http-interceptors
                    handler
                    [interceptors/http-csrf-protection]
                    {:request-method :get :uri "/web/login" :cookies {}}
                    {:csrf {:enabled? true :secret csrf-secret}})]
      (is (string? @captured) "handler observed a bound CSRF token")
      (is (= 2 (count (str/split @captured #"\."))) "token has nonce.mac form")))

  (testing "no token is bound for a session-less, non-web request"
    (let [captured (atom :unset)
          handler  (fn [_req] (reset! captured (csrf/current-token)) {:status 200})]
      (interceptors/run-http-interceptors
       handler [interceptors/http-csrf-protection]
       {:request-method :get :uri "/api/v1/ping" :cookies {}}
       {:csrf {:enabled? true :secret csrf-secret}})
      (is (nil? @captured)))))

;; =============================================================================
;; CSRF through the real router (regression for the :no-doc interceptor-skip bug:
;; /web routes are :no-doc true, and previously :no-doc dropped the default
;; interceptor stack, so CSRF never ran on the web UI it is meant to protect.)
;; =============================================================================

(defn- compile-web-handler
  "Compile a single route through the real reitit router with CSRF on."
  [route]
  (reitit-router/compile-routes
   [route]
   {:swagger-enabled false
    :system {:csrf {:enabled? true :secret csrf-secret :exempt-paths ["/web/hook"]}}}))

(defn- req
  "Build a request for the compiled handler. Cookies/token go through real headers
   because the router's wrap-cookies/wrap-params reparse them from the raw request."
  [method uri & {:keys [session? token]}]
  (cond-> {:request-method method :uri uri :headers {}}
    session? (assoc-in [:headers "cookie"] (str "__Host-session-token=" csrf-session))
    token    (assoc-in [:headers "x-csrf-token"] token)))

(deftest ^:security ^:unit a-planted-session-token-cookie-is-no-session-under-secure-cookies
  ;; A sibling subdomain can set session-token, so the router reads only
  ;; __Host-session-token unless :secure-cookies? is false (BOU-1137).
  (let [route   ["/web/profile/update" {:no-doc true :post {:handler (fn [_] {:status 200 :body "ok"})}}]
        token   (csrf/generate-token csrf-secret csrf-session (nonce/random-bytes 16))
        planted (fn [secure? & [cookie]]
                  (let [handler (reitit-router/compile-routes
                                 [route] {:swagger-enabled false :secure-cookies? secure?
                                          :system {:csrf {:enabled? true :secret csrf-secret}}})]
                    (:status (handler {:request-method :post :uri "/web/profile/update"
                                       :headers {"cookie" (str (or cookie "session-token") "=" csrf-session)
                                                 "x-csrf-token" token}}))))]
    (is (= 403 (planted true)) "no session, so the session-bound token does not pass")
    (is (= 200 (planted false)) "the plain name is the session over plain HTTP")
    (is (= 200 (planted true "__Host-session-token")) "the prefixed name is")
    (is (= 403 (planted true "(__Host-session-token"))
        "a name Ring reads as the prefixed one, which a sibling subdomain can set")))

(deftest ^:security ^:unit csrf-runs-on-web-routes-through-router-test
  (let [web-route ["/web/profile/update"
                   {:no-doc true                       ; as wiring marks every /web route
                    :post {:handler (fn [_] {:status 200 :body "ok"})}
                    :get  {:handler (fn [_] {:status 200 :body "ok"})}}]
        handler   (compile-web-handler web-route)]

    (testing "session POST to a :no-doc /web route WITHOUT a token is blocked (regression)"
      (is (= 403 (:status (handler (req :post "/web/profile/update" :session? true))))))

    (testing "session POST with a valid token passes the router stack"
      (let [token (csrf/generate-token csrf-secret csrf-session (nonce/random-bytes 16))]
        (is (= 200 (:status (handler (req :post "/web/profile/update"
                                          :session? true :token token)))))))

    (testing "GET to the same route is not blocked"
      (is (= 200 (:status (handler (req :get "/web/profile/update" :session? true))))))

    (testing "session-less /web POST with no pre-session cookie fails closed (403)"
      (is (= 403 (:status (handler (req :post "/web/profile/update"))))))

    (testing "session-less non-web POST is skipped (token-auth API, not CSRF-vulnerable)"
      (let [api ((compile-web-handler ["/api/v1/things"
                                       {:post {:handler (fn [_] {:status 200 :body "ok"})}}])
                 (req :post "/api/v1/things"))]
        (is (= 200 (:status api)))))))

(deftest ^:security ^:unit csrf-token-in-the-url-is-refused-test
  ;; A URL leaks through Referer, history and access logs (BOU-1138). Reitit's
  ;; :params has string keys, so this path was never open; it guards a regression.
  ;; csrf-middleware-test covers the keywordized :params that was.
  (let [handler (compile-web-handler ["/web/profile/update"
                                      {:no-doc true
                                       :post {:handler (fn [_] {:status 200 :body "ok"})}}])
        token   (csrf/generate-token csrf-secret csrf-session (nonce/random-bytes 16))
        post    (fn [m] (handler (merge-with merge (req :post "/web/profile/update" :session? true) m)))]
    (is (= 403 (:status (post {:query-string (str "__anti-forgery-token=" token)}))))
    (is (= 200 (:status (post {:headers {"content-type" "application/x-www-form-urlencoded"}
                               :body    (java.io.ByteArrayInputStream.
                                         (.getBytes (str "__anti-forgery-token=" token) "UTF-8"))})))
        "the same token as a form field passes")))

(deftest ^:security ^:unit csrf-session-cookie-follows-secure-cookies-test
  ;; It went out without Secure even behind HTTPS with :secure-cookies? true (BOU-819).
  (let [security-config #'wagoe.platform.shell.system.wiring/security-config
        set-cookie      (fn [secure-cookies?]
                          (let [csrf    (:csrf (security-config
                                                {:config {:active {:wagoe/settings {:secure-cookies? secure-cookies?}
                                                                   :wagoe/http {:security {:csrf {:enabled? true
                                                                                                  :secret csrf-secret}}}}}}))
                                handler (reitit-router/compile-routes
                                         [["/web/login" {:no-doc true :get {:handler (fn [_] {:status 200 :body "ok"})}}]]
                                         {:swagger-enabled false :system {:csrf csrf}})]
                            (->> (get-in (handler (-> (req :get "/web/login")
                                                      (assoc :scheme :https)
                                                      (assoc-in [:headers "x-forwarded-proto"] "https")))
                                         [:headers "Set-Cookie"])
                                 (filter #(re-find #"csrf-session=" %))
                                 first)))]
    (is (re-find #"(?i);\s*Secure" (set-cookie true)))
    (is (not (re-find #"(?i);\s*Secure" (set-cookie false))) "dev over plain HTTP")
    ;; A sibling subdomain cannot set a __Host- cookie: Secure, Path=/, no Domain (BOU-1127).
    (is (str/starts-with? (set-cookie true) "__Host-csrf-session="))
    (is (re-find #"(?i);\s*Path=/(;|$)" (set-cookie true)))
    (is (not (re-find #"(?i)Domain=" (set-cookie true))))
    (is (str/starts-with? (set-cookie false) "csrf-session=") "a __Host- cookie needs Secure")))

(deftest ^:security ^:unit csrf-a-method-override-cannot-skip-the-check-test
  ;; A _method=get override turned a POST into a GET before the CSRF check; the
  ;; override never re-routed, so it is gone (BOU-1139).
  (let [handler (reitit-router/compile-routes
                 [["/web/profile/update" {:no-doc true
                                          :post {:handler (fn [_] {:status 200 :body "ok"})}}]]
                 {:swagger-enabled false
                  :middleware      (#'wagoe.platform.shell.system.wiring/request-middleware {})
                  :system          {:csrf {:enabled? true :secret csrf-secret}}})
        post    (fn [& {:keys [query form token]}]
                  (:status (handler (cond-> (req :post "/web/profile/update" :session? true :token token)
                                      query (assoc :query-string query)
                                      form  (-> (assoc-in [:headers "content-type"] "application/x-www-form-urlencoded")
                                                (assoc :body (java.io.ByteArrayInputStream. (.getBytes ^String form "UTF-8"))))))))
        token   (csrf/generate-token csrf-secret csrf-session (nonce/random-bytes 16))]
    (is (= 403 (post :query "_method=get")) "in the query")
    (is (= 403 (post :form "_method=get")) "in the body")
    (is (= 200 (post :form "_method=get" :token token)) "a token still passes")))

(deftest ^:security ^:unit csrf-skip-interceptors-flag-test
  (testing ":skip-interceptors? routes bypass the stack (health/internal endpoints)"
    (let [route   ["/health"
                   {:no-doc true
                    :post {:skip-interceptors? true
                           :handler (fn [_] {:status 200 :body "ok"})}}]
          handler (compile-web-handler route)]
      ;; A session POST with no token would be 403 if CSRF ran; skip flag lets it pass.
      (is (= 200 (:status (handler (req :post "/health" :session? true))))))))

;; =============================================================================
;; Hiccup XSS escaping
;; =============================================================================

(deftest ^:security ^:unit hiccup-xss-escaping-test
  (testing "Script tags in text content are escaped"
    (let [malicious "<script>alert('xss')</script>"
          html (str (h/html [:p malicious]))]
      (is (not (str/includes? html "<script>")))
      (is (str/includes? html "&lt;script&gt;"))))

  (testing "HTML entities in attribute values are escaped"
    (let [malicious "\" onmouseover=\"alert('xss')\""
          html (str (h/html [:div {:title malicious} "content"]))]
      ;; Quotes must be escaped to &quot; preventing attribute breakout.
      ;; Hiccup 2 renders: <div title="&quot; onmouseover=&quot;alert(...)&quot;">
      ;; The escaped quotes prevent the attribute value from breaking out.
      (is (str/includes? html "&quot;")
          "Double quotes should be escaped to &quot;")
      ;; Verify the title attribute is properly closed — no unescaped " before onmouseover
      (is (not (re-find #"title=\"[^\"]*\"\s+onmouseover" html))
          "Attribute breakout should be prevented by quote escaping"))))

;; =============================================================================
;; SQL parameterization
;; =============================================================================

(deftest ^:security ^:unit sql-parameterization-test
  (testing "HoneySQL produces parameterized queries, not interpolated SQL"
    (let [user-input "Robert'; DROP TABLE users;--"
          query {:select [:id :name]
                 :from   [:users]
                 :where  [:= :name user-input]}
          [sql-str & params] (sql/format query)]
      ;; SQL string uses ? placeholder
      (is (str/includes? sql-str "?"))
      ;; Malicious input is in params, not in the SQL string
      (is (not (str/includes? sql-str user-input)))
      (is (= user-input (first params)))))

  (testing "Multiple parameters are all parameterized"
    (let [query {:select [:id]
                 :from   [:users]
                 :where  [:and
                          [:= :email "test@example.com"]
                          [:= :role "admin"]]}
          [sql-str & params] (sql/format query)]
      (is (= 2 (count params)))
      (is (not (str/includes? sql-str "test@example.com")))
      (is (not (str/includes? sql-str "admin"))))))

;; =============================================================================
;; Sensitive field stripping
;; =============================================================================

(deftest ^:security ^:unit sensitive-field-stripping-test
  (testing "should-be-hidden? returns true for known sensitive fields"
    (doseq [field [:password-hash :secret :token :api-key :private-key :salt :hash]]
      (is (true? (schema-intro/should-be-hidden? field))
          (str field " should be hidden"))))

  (testing "should-be-hidden? returns false for safe fields"
    (doseq [field [:email :name :id :role :created-at]]
      (is (false? (schema-intro/should-be-hidden? field))
          (str field " should not be hidden")))))

;; =============================================================================
;; Security response headers (BOU-168)
;; =============================================================================

(defn- apply-security-headers
  "Run the http-security-headers interceptor :leave over a bare 200 response."
  []
  (let [interceptor (interceptors/http-security-headers)
        ctx         {:response {:status 200 :headers {} :body ""}}]
    (get-in ((:leave interceptor) ctx) [:response :headers])))

(deftest ^:security ^:unit security-response-headers-test
  (let [headers (apply-security-headers)]
    (testing "clickjacking + framing protection"
      (is (= "DENY" (get headers "X-Frame-Options")))
      (is (str/includes? (get headers "Content-Security-Policy") "frame-ancestors 'none'")))
    (testing "transport security (HSTS forces HTTPS for a year, with preload)"
      (is (= "max-age=31536000; includeSubDomains; preload"
             (get headers "Strict-Transport-Security"))))
    (testing "MIME-sniffing protection"
      (is (= "nosniff" (get headers "X-Content-Type-Options"))))
    (testing "CSP restricts default + object sources"
      (let [csp (get headers "Content-Security-Policy")]
        (is (str/includes? csp "default-src 'self'"))
        (is (str/includes? csp "object-src 'none'"))
        (is (str/includes? csp "base-uri 'self'"))))
    (testing "script-src is 'self' alone: no inline script, no eval (BOU-898)"
      (let [script-src (->> (str/split (get headers "Content-Security-Policy") #";")
                            (map str/trim)
                            (filter #(str/starts-with? % "script-src")))]
        (is (= ["script-src 'self'"] script-src))))
    (testing "referrer, cross-origin isolation, and feature policy are locked down"
      (is (= "strict-origin-when-cross-origin" (get headers "Referrer-Policy")))
      (is (= "same-origin" (get headers "Cross-Origin-Opener-Policy")))
      (is (= "geolocation=(), microphone=(), camera=()" (get headers "Permissions-Policy")))))
  (testing "the interceptor is actually mounted on the router stack, not just callable in isolation"
    (let [handler (compile-web-handler ["/web/headers-probe"
                                        {:no-doc  true
                                         :get {:handler (fn [_] {:status 200 :body "ok"})}}])
          resp    (handler (req :get "/web/headers-probe"))]
      (is (= "DENY" (get-in resp [:headers "X-Frame-Options"]))
          "a routed response carries the security headers → interceptor is wired in")
      (is (some? (get-in resp [:headers "Strict-Transport-Security"]))))))

(deftest ^:security ^:unit no-inline-script-in-ui-source-test
  ;; script-src 'self' blocks these in the browser, silently. The devtools
  ;; dashboard is its own server without the header, so it may.
  (let [inline #"[\":]hx-on|[\":]on(click|dblclick|change|submit|input|load|error|key\w+|mouse\w+|focus|blur)[\s\"]|\[:script\s+(\(|\"|\{[^}]*\}\s+[\"(])|\"<script|\"javascript:"
        files  (for [f     (file-seq (io/file "libs"))
                     :let  [path (str f)]
                     :when (and (re-find #"/src/.*\.cljc?$" path)
                                (not (str/includes? path "libs/devtools/")))]
                 f)
        hits   (for [f        files
                     [n line] (map-indexed vector (str/split-lines (slurp f)))
                     :when    (re-find inline line)]
                 (str f ":" (inc n)))]
    (is (seq files) "run from the repo root")
    (is (empty? hits) "use a data-* attribute that components.js handles")))
