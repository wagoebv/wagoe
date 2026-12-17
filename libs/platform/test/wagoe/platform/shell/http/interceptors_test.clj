(ns wagoe.platform.shell.http.interceptors-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [wagoe.observability.errors.ports :as error-ports]
            [wagoe.observability.errors.shell.adapters.sentry :as sentry-adapter]
            [wagoe.observability.logging.ports :as log-ports]
            [wagoe.observability.tracing.ports :as tracing-ports]
            [wagoe.platform.shell.http.interceptors :as http-interceptors]
            [wagoe.platform.core.http.nav :as nav]
            [wagoe.config :as config]
            [sentry-clj.core :as sentry]))

;; ==============================================================================
;; Mock System (simplified)
;; ==============================================================================

(defn create-mock-system
  "Creates a minimal mock system for testing."
  []
  {:system {}})

;; ==============================================================================
;; HTTP Context Tests
;; ==============================================================================

(deftest ^:unit create-http-context-test
  (testing "creates basic HTTP context"
    (let [request {:request-method :get
                   :uri "/api/users"
                   :headers {}
                   :query-params {:limit "10"}}
          system {}
          ctx (http-interceptors/create-http-context request system)]

      (is (= request (:request ctx)))
      (is (nil? (:response ctx)))
      (is (= {:limit "10"} (:query-params ctx)))
      (is (= system (:system ctx)))
      (is (some? (:correlation-id ctx)))
      (is (some? (:started-at ctx)))))

  (testing "uses correlation ID from request header"
    (let [request {:headers {"x-correlation-id" "test-123"}}
          system {}
          ctx (http-interceptors/create-http-context request system)]

      (is (= "test-123" (:correlation-id ctx)))))

  (testing "includes route data when provided"
    (let [request {:uri "/api/users/123"}
          system {}
          route-data {:path "/api/users/:id" :name :get-user}
          ctx (http-interceptors/create-http-context request system route-data)]

      (is (= route-data (:route ctx))))))

(deftest ^:unit extract-response-test
  (testing "extracts response from context"
    (let [response {:status 200 :body "OK"}
          ctx {:response response}]
      (is (= response (http-interceptors/extract-response ctx)))))

  (testing "returns safe error response when no response"
    (let [ctx {:correlation-id "test-123"}
          response (http-interceptors/extract-response ctx)]
      (is (= 500 (:status response)))
      (is (= "test-123" (get-in response [:body :error :correlation-id]))))))

(deftest ^:unit set-response-test
  (testing "sets response in context"
    (let [ctx {}
          response {:status 200 :body "OK"}
          updated (http-interceptors/set-response ctx response)]
      (is (= response (:response updated))))))

(deftest ^:unit merge-response-headers-test
  (testing "merges headers into response"
    (let [ctx {:response {:headers {"Content-Type" "application/json"}}}
          updated (http-interceptors/merge-response-headers ctx {"X-Custom" "value"})]
      (is (= {"Content-Type" "application/json"
              "X-Custom" "value"}
             (get-in updated [:response :headers]))))))

;; ==============================================================================
;; HTTP Interceptor Runner Tests
;; ==============================================================================

(deftest ^:unit run-http-interceptors-happy-path-test
  (testing "runs interceptors and handler successfully"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] {:status 200 :body "OK"})
          request {:request-method :get :uri "/api/users"}

          enter-called (atom [])
          leave-called (atom [])

          test-interceptor {:name :test
                            :enter (fn [ctx]
                                     (swap! enter-called conj :enter)
                                     ctx)
                            :leave (fn [ctx]
                                     (swap! leave-called conj :leave)
                                     ctx)}

          response (http-interceptors/run-http-interceptors
                    handler
                    [test-interceptor]
                    request
                    system)]

      (is (= 200 (:status response)))
      (is (= "OK" (:body response)))
      (is (= [:enter] @enter-called))
      (is (= [:leave] @leave-called)))))

(deftest ^:unit run-http-interceptors-error-handling-test
  (testing "catches handler exceptions and runs error phase"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] (throw (ex-info "Handler error" {:type :validation-error})))
          request {:request-method :get :uri "/api/users"}

          error-called (atom [])

          test-interceptor {:name :test
                            :error (fn [ctx]
                                     (swap! error-called conj :error)
                                     ctx)}

          response (http-interceptors/run-http-interceptors
                    handler
                    [test-interceptor http-interceptors/http-error-handler]
                    request
                    system)]

      (is (= 400 (:status response)))
      (is (= [:error] @error-called)))))

(deftest ^:unit run-http-interceptors-ordering-test
  (testing "executes enter in forward order, leave in reverse"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] {:status 200 :body "OK"})
          request {:request-method :get :uri "/api/users"}

          execution-order (atom [])

          interceptor-1 {:name :first
                         :enter (fn [ctx] (swap! execution-order conj :first-enter) ctx)
                         :leave (fn [ctx] (swap! execution-order conj :first-leave) ctx)}

          interceptor-2 {:name :second
                         :enter (fn [ctx] (swap! execution-order conj :second-enter) ctx)
                         :leave (fn [ctx] (swap! execution-order conj :second-leave) ctx)}

          _ (http-interceptors/run-http-interceptors
             handler
             [interceptor-1 interceptor-2]
             request
             system)]

      (is (= [:first-enter :second-enter :second-leave :first-leave]
             @execution-order)))))

(deftest ^:unit run-http-interceptors-context-propagation-test
  (testing "context changes propagate through pipeline"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] {:status 200 :body "OK"})
          request {:request-method :get :uri "/api/users"}

          add-attr-interceptor {:name :add-attr
                                :enter (fn [ctx]
                                         (assoc-in ctx [:attrs :user-id] 123))}

          check-attr-interceptor {:name :check-attr
                                  :leave (fn [ctx]
                                           (is (= 123 (get-in ctx [:attrs :user-id])))
                                           ctx)}

          _ (http-interceptors/run-http-interceptors
             handler
             [add-attr-interceptor check-attr-interceptor]
             request
             system)])))

;; ==============================================================================
;; Middleware Wrapper Tests
;; ==============================================================================

(deftest ^:unit wrap-http-interceptors-test
  (testing "wraps handler with interceptors as middleware"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] {:status 200 :body "OK"})

          test-interceptor {:name :test
                            :enter (fn [ctx]
                                     (assoc-in ctx [:attrs :test] true))}

          wrapped-handler (http-interceptors/wrap-http-interceptors
                           handler
                           [test-interceptor]
                           system)

          response (wrapped-handler {:request-method :get :uri "/test"})]

      (is (= 200 (:status response)))
      (is (= "OK" (:body response))))))

(deftest ^:unit interceptor-middleware-test
  (testing "creates middleware function from interceptors"
    (let [{:keys [system]} (create-mock-system)
          handler (fn [_req] {:status 200 :body "OK"})

          test-interceptor {:name :test
                            :leave (fn [ctx]
                                     (assoc-in ctx [:response :headers "X-Test"] "true"))}

          middleware-fn (http-interceptors/interceptor-middleware
                         [test-interceptor]
                         system)

          wrapped-handler (middleware-fn handler)
          response (wrapped-handler {:request-method :get :uri "/test"})]

      (is (= "true" (get-in response [:headers "X-Test"]))))))

(deftest ^:unit http-error-handler-test
  (testing "converts validation error to 400"
    (let [exception (ex-info "Invalid input" {:type :validation-error})
          ctx {:exception exception :correlation-id "test-123"}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 400 (get-in result [:response :status])))
      (is (= "validation-error" (get-in result [:response :body :error :type])))))

  (testing "converts not-found to 404"
    (let [exception (ex-info "Not found" {:type :not-found})
          ctx {:exception exception :correlation-id "test-123"}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 404 (get-in result [:response :status])))))

  (testing "converts unauthorized to 401"
    (let [exception (ex-info "Unauthorized" {:type :unauthorized})
          ctx {:exception exception :correlation-id "test-123"}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 401 (get-in result [:response :status])))))

  (testing "defaults to 500 for unknown errors"
    (let [exception (Exception. "Unknown error")
          ctx {:exception exception :correlation-id "test-123"}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 500 (get-in result [:response :status])))))

  (testing "includes correlation ID in response"
    (let [exception (ex-info "Error" {})
          ctx {:exception exception :correlation-id "test-123"}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= "test-123" (get-in result [:response :body :error :correlation-id]))))))

(deftest ^:unit http-correlation-header-test
  (testing "adds correlation header on leave"
    (let [ctx {:correlation-id "test-123"
               :response {:headers {}}}
          result ((:leave http-interceptors/http-correlation-header) ctx)]
      (is (= "test-123" (get-in result [:response :headers "X-Correlation-ID"])))))

  (testing "adds correlation header on error"
    (let [ctx {:correlation-id "test-123"
               :response {:headers {}}}
          result ((:error http-interceptors/http-correlation-header) ctx)]
      (is (= "test-123" (get-in result [:response :headers "X-Correlation-ID"]))))))

(defn- stub-enricher
  "Stands in for devtools: platform must not depend on it, and the interceptor
   only ever calls `(enrich ex)`."
  [_exception]
  {:code "WGE-201" :category :validation :fix "Add the missing field" :docs-url "https://x/WGE-201"})

(deftest ^:unit dev-error-enrichment-test
  (let [validation (ex-info "Validation failed" {:type :validation-error :errors {:title "required"}})
        boom       (ex-info "connection refused: postgres://user:hunter2@db" {:type :internal-error})
        respond    (fn [system ex] ((:error http-interceptors/http-error-handler)
                                    {:exception ex
                                     :correlation-id "cid-1"
                                     :request {:uri "/api/v1/notes" :request-method :post}
                                     :system system}))]

    (testing "a dev project that wired an enricher gets the code and the fix"
      (let [body (get-in (respond {:error-enricher stub-enricher :environment "development"} validation)
                         [:response :body :error])]
        (is (= "WGE-201" (get-in body [:dev :code])))
        (is (= "Add the missing field" (get-in body [:dev :fix])))
        (testing "and the rest of the response is unchanged"
          (is (= "validation-error" (:type body)))
          (is (= {:errors {:title "required"}} (:details body))))))

    (testing "a 5xx in dev says what went wrong, and still not what the message was"
      (let [body (get-in (respond {:error-enricher stub-enricher :environment "dev"} boom)
                         [:response :body :error])]
        (is (= "WGE-201" (get-in body [:dev :code])))
        (is (= "Internal Server Error" (:message body)))
        (is (not (str/includes? (pr-str body) "hunter2")))))

    (testing "production says nothing extra, even with an enricher wired"
      ;; The environment check is the second gate. A dev config copied to a
      ;; server is exactly the accident it exists for.
      (doseq [env ["production" "prod" "staging"]]
        (let [body (get-in (respond {:error-enricher stub-enricher :environment env} validation)
                           [:response :body :error])]
          (is (nil? (:dev body)) (str "leaked WGE info in " env)))))

    (testing "without a boot profile, active-profile decides (BOU-686)"
      (with-redefs [config/active-profile (constantly :prod)]
        (is (nil? (get-in (respond {:error-enricher stub-enricher} validation) [:response :body :error :dev]))))
      (with-redefs [config/active-profile (constantly :dev)]
        (is (= "WGE-201" (get-in (respond {:error-enricher stub-enricher} validation)
                                 [:response :body :error :dev :code])))))

    (testing "no enricher wired, no :dev key"
      (is (nil? (get-in (respond {:environment "development"} validation) [:response :body :error :dev]))))

    (testing "an enricher that throws does not replace the error being reported"
      (let [body (get-in (respond {:error-enricher (fn [_] (throw (RuntimeException. "enricher bug")))
                                   :environment "development"}
                                  validation)
                         [:response :body :error])]
        (is (= "validation-error" (:type body)))
        (is (nil? (:dev body)))))

    (testing "an enricher with nothing to say adds nothing"
      (is (nil? (get-in (respond {:error-enricher (constantly nil) :environment "development"} validation)
                        [:response :body :error :dev]))))))

;; ==============================================================================
;; Error Type Enforcement Tests
;; ==============================================================================

(deftest ^:unit http-error-handler-enforcement-test
  (testing "detects missing :type in dev environment"
    (let [exception (ex-info "Validation error" {:field "name" :value ""})
          ctx {:exception exception
               :correlation-id "test-123"
               :request {:uri "/api/users" :request-method :post}
               :system {}}
          result ((:error http-interceptors/http-error-handler) ctx)]
      ;; In dev mode (default), should respond with missing-error-type
      (is (= 500 (get-in result [:response :status])))
      (is (= "missing-error-type" (get-in result [:response :body :error :type])))))

  (testing "allows missing :type when enforcement is disabled"
    ;; Set environment to production-like to skip enforcement
    (let [exception (ex-info "Validation error" {:field "name"})
          ctx {:exception exception
               :correlation-id "test-123"
               :request {:uri "/api/users"}
               :system {:environment "production"}}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 500 (get-in result [:response :status])))
      (is (= "internal-error" (get-in result [:response :body :error :type])))))

  (testing "handles plain exceptions without ex-data gracefully"
    (let [exception (Exception. "Something went wrong")
          ctx {:exception exception
               :correlation-id "test-123"
               :request {:uri "/api/users"}
               :system {}}
          result ((:error http-interceptors/http-error-handler) ctx)]
      ;; Plain exceptions don't have ex-data, so no enforcement check
      (is (= 500 (get-in result [:response :status])))
      (is (= "internal-error" (get-in result [:response :body :error :type])))))

  (testing "preserves explicit :type when provided"
    (let [exception (ex-info "Auth failed" {:type :unauthorized :reason "Invalid token"})
          ctx {:exception exception
               :correlation-id "test-123"
               :request {:uri "/api/users"}
               :system {}}
          result ((:error http-interceptors/http-error-handler) ctx)]
      (is (= 401 (get-in result [:response :status])))
      (is (= "unauthorized" (get-in result [:response :body :error :type])))
      (is (= "Invalid token" (get-in result [:response :body :error :details :reason]))))))

;; ==============================================================================
;; Error log levels (BOU-704)
;; ==============================================================================

(defn- recording-logger [entries]
  (reify log-ports/ILogger
    (log* [_ l m c _] (swap! entries conj {:level l :event m :data c}))
    (trace [_ _] nil) (trace [_ _ _] nil)
    (debug [_ _] nil) (debug [_ _ _] nil)
    (info [_ _] nil) (info [_ m c] (swap! entries conj {:level :info :event m :data c}))
    (warn [_ _] nil) (warn [_ m c] (swap! entries conj {:level :warn :event m :data c}))
    (error [_ _] nil) (error [_ m c] (swap! entries conj {:level :error :event m :data c}))
    (fatal [_ _] nil) (fatal [_ _ _] nil) (fatal [_ _ _ _] nil)))

(defn- error-log-entries
  "What the default stack logs, besides the received line, for a request whose
   handler throws `ex`."
  [ex]
  (let [entries (atom [])]
    (http-interceptors/run-http-interceptors
     (fn [_] (throw ex))
     http-interceptors/default-http-interceptors
     {:request-method :get :uri "/x" :headers {"x-correlation-id" "cid-704"}}
     {:logger (recording-logger entries)})
    (remove #(= "HTTP request received" (:event %)) @entries)))

(deftest ^:unit a-typed-client-error-is-logged-once-below-error
  (doseq [[type status level] [[:validation-error 400 :info]
                               [:forbidden 403 :warn]
                               [:not-found 404 :info]
                               [:conflict 409 :info]]]
    (testing (str type)
      (let [[entry :as entries] (error-log-entries (ex-info "nope" {:type type}))]
        (is (= 1 (count entries)))
        (is (= level (:level entry)))
        (is (= {:status status :error-type type :correlation-id "cid-704"}
               (select-keys (:data entry) [:status :error-type :correlation-id])))))))

(deftest ^:unit a-redirect-is-logged-as-one
  (let [[entry :as entries] (error-log-entries
                             (ex-info "go" {:type :redirect :location "/login"}))]
    (is (= 1 (count entries)))
    (is (= [:info "HTTP request redirected" 302]
           [(:level entry) (:event entry) (get-in entry [:data :status])]))))

(deftest ^:unit a-server-error-is-logged-at-error
  (doseq [ex [(RuntimeException. "boom")
              (ex-info "boom" {:type :internal-error})]]
    (testing (str ex)
      (let [entries (error-log-entries ex)]
        (is (seq entries))
        (is (every? #(= :error (:level %)) entries))
        (is (some #(and (= "HTTP request failed" (:event %))
                        (= "cid-704" (get-in % [:data :correlation-id])))
                  entries))))))

(deftest ^:unit ^:security a-path-in-an-exception-message-is-not-logged
  (let [entries (error-log-entries (java.nio.file.NoSuchFileException. "/srv/secret/uploads/a.txt"))
        failed  (first (filter #(= "HTTP request failed" (:event %)) entries))]
    (is (not-any? #(str/includes? (pr-str %) "/srv/secret") entries))
    (is (= "java.nio.file.NoSuchFileException" (get-in failed [:data :error-class])) "the cause, not its wrapper"))
  (testing "nor a cause's message in the ex-data of a typed 5xx (BOU-1165)"
    (let [entries (error-log-entries (ex-info "Failed to store file"
                                              {:type  :internal-error
                                               :error "/srv/secret/a.txt"
                                               :cause (java.io.IOException. "/srv/secret/b.txt")
                                               :underlying (java.io.IOException. "/srv/secret/c.txt")
                                               :original-error "/srv/secret/d.txt"
                                               :body "provider text /srv/secret/e"
                                               :key   "docs/*.txt"}))
          logged  (some #(get-in % [:data :ex-data]) entries)]
      (is (not-any? #(str/includes? (pr-str %) "/srv/secret") entries))
      (is (= {:type :internal-error :key "docs/*.txt"} logged) "the rest stays")))
  (testing "a typed ex-info keeps its message"
    (is (some #(= "nope" (get-in % [:data :error]))
              (error-log-entries (ex-info "nope" {:type :not-found}))))))

;; ==============================================================================
;; Error tracking and span status (BOU-714)
;; ==============================================================================

(defn- reported-and-traced
  "What the default stack sends the error tracker, and records on the span, for
   a request whose handler throws `ex`."
  [ex]
  (let [reported (atom [])
        spans    (atom [])
        reporter #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify
          error-ports/IErrorReporter
          (capture-exception [_ e _] (swap! reported conj e))
          error-ports/IErrorContext
          (add-breadcrumb! [_ _] nil))
        tracer   #_{:clj-kondo/ignore [:missing-protocol-method]}
        (reify tracing-ports/ITracer
          (start-span! [_ n _] n)
          (end-span! [_ _] nil)
          (set-attributes! [_ _ a] (swap! spans conj [:attrs a]))
          (record-exception! [_ _ _] (swap! spans conj [:error])))]
    (http-interceptors/run-http-interceptors
     (fn [_] (throw ex))
     http-interceptors/default-http-interceptors
     {:request-method :get :uri "/x" :headers {}}
     {:error-reporter reporter :tracer tracer})
    {:reported @reported :spans @spans}))

(deftest ^:unit a-typed-client-error-is-not-reported-nor-a-span-error
  (doseq [[type status] [[:validation-error 400] [:forbidden 403]
                         [:not-found 404] [:conflict 409]]]
    (testing (str type)
      (let [{:keys [reported spans]} (reported-and-traced (ex-info "nope" {:type type}))]
        (is (empty? reported))
        (is (= [[:attrs {:http.response.status_code status}]] spans))))))

(deftest ^:unit a-request-reports-nothing-from-the-one-before-it
  ;; Both on this thread, as on a pooled one (BOU-843).
  (let [sent (atom [])]
    (with-redefs [sentry/init!      (fn [& _] nil)
                  sentry/send-event #(swap! sent conj %)]
      (let [reporter (sentry-adapter/create-sentry-error-reporting-component
                      {:dsn "https://key@sentry.invalid/1"})
            run      (fn [uri handler]
                       (http-interceptors/run-http-interceptors
                        handler http-interceptors/default-http-interceptors
                        {:request-method :get :uri uri :headers {}}
                        {:error-reporter reporter}))]
        (run "/a" (fn [_]
                    (error-ports/set-user! reporter {:id "user-a"})
                    (error-ports/set-tags! reporter {:tag-a "a"})
                    (error-ports/set-extra! reporter {:extra-a "a"})
                    {:status 200 :body "ok"}))
        (run "/b" (fn [_] (throw (RuntimeException. "boom"))))
        (testing "and leaves nothing on its thread (BOU-848)"
          (is (empty? (error-ports/current-context reporter))))))
    (let [[event & more] @sent
          text           (pr-str (dissoc event :throwable))]
      (is (nil? more))
      (is (= ["/b"] (map #(get-in % [:data :uri]) (:breadcrumbs event))))
      (doseq [a ["/a" "user-a" ":tag-a" ":extra-a"]]
        (is (not (str/includes? text a)) a)))))

(deftest ^:unit a-server-error-is-reported-and-a-span-error
  (doseq [ex [(RuntimeException. "boom")
              (ex-info "boom" {:type :internal-error})]]
    (testing (str ex)
      (let [{:keys [reported spans]} (reported-and-traced ex)]
        (is (= 1 (count reported)))
        (is (= [[:attrs {:http.response.status_code 500}] [:error]] spans))))))

(deftest ^:unit a-mapped-server-error-is-meant-and-not-reported
  ;; BOU-1167: a dependency that is down is an outcome, not a defect
  (doseq [[type status] [[:unavailable 503] [:not-supported 501]]]
    (testing (str type)
      (let [{:keys [reported spans]} (reported-and-traced (ex-info "down" {:type type}))]
        (is (empty? reported))
        (is (= [[:attrs {:http.response.status_code status}] [:error]] spans)
            "the span is still an error: a 5xx on a server span")
        (let [logged (error-log-entries (ex-info "down" {:type type}))]
          (is (seq logged) "logged")
          (is (every? #(= :error (:level %)) logged) "at error"))))))

(deftest ^:unit each-newly-mapped-type-answers-its-status-and-names-itself
  ;; BOU-1167: these answered a 500 internal-error
  (doseq [[type status] [[:method-not-allowed 405] [:unprocessable 422] [:not-supported 501] [:unavailable 503]]]
    (let [result ((:error http-interceptors/http-error-handler)
                  {:exception (ex-info "x" {:type type}) :correlation-id "c"})]
      (is (= [status (name type)]
             [(get-in result [:response :status]) (get-in result [:response :body :error :type])])
          (str type))))
  (testing "a mapped 5xx says its title, nothing of the exception"
    (is (= "Service Unavailable"
           (get-in ((:error http-interceptors/http-error-handler)
                    {:exception (ex-info "db-host-7 refused" {:type :unavailable}) :correlation-id "c"})
                   [:response :body :error :message])))))

(deftest ^:unit ^:security a-session-token-in-the-path-reaches-no-log-line
  ;; BOU-1015: GET /api/v1/sessions/<token> logged the token; the tracer and
  ;; the error reporter see the same path
  (doseq [ex [(ex-info "nope" {:type :not-found}) (ex-info "untyped" {}) (RuntimeException. "boom")]]
    (let [seen     (atom [])
          reporter #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify
            error-ports/IErrorReporter
            (capture-exception [_ _ ctx] (swap! seen conj ctx))
            error-ports/IErrorContext
            (add-breadcrumb! [_ b] (swap! seen conj b)))
          tracer   #_{:clj-kondo/ignore [:missing-protocol-method]}
          (reify tracing-ports/ITracer
            (start-span! [_ n a] (swap! seen conj [n a]) n)
            (end-span! [_ _] nil)
            (set-attributes! [_ _ a] (swap! seen conj a))
            (record-exception! [_ _ _] nil))]
      (http-interceptors/run-http-interceptors
       (fn [_] (throw ex))
       http-interceptors/default-http-interceptors
       {:request-method :get :uri "/api/v1/sessions/live-token-123" :headers {}}
       {:logger (recording-logger seen) :error-reporter reporter :tracer tracer})
      (is (seq @seen))
      (is (not (re-find #"live-token-123" (pr-str @seen))) (ex-message ex))
      (is (re-find #"/api/v1/sessions/\[REDACTED\]" (pr-str @seen))))))

(deftest ^:unit wrap-nav-binds-the-modules-assets
  ;; BOU-1200
  (let [request {:uri "/web/x"}
        h       (fn [_] nav/*nav*)
        bound   ((http-interceptors/wrap-nav h (constantly [{:id :g}]) {:css ["/a.css"]}) request)]
    (is (nil? (:request bound)) "not the request as it came in: its tenant is not resolved yet")
    (is (= {:css ["/a.css"]} (:assets bound)))
    (is (= "/web/x" (:uri bound)))
    (is (= [{:id :g}] @(:groups bound)))
    (is (nil? (:assets ((http-interceptors/wrap-nav h (constantly [])) request))) "no assets without them")))

(deftest ^:unit wrap-nav-request-puts-the-request-its-middleware-hands-on
  ;; BOU-1200
  (let [request {:uri "/web/x" :tenant {:id 1}}
        h       (fn [_] nav/*nav*)]
    (is (nil? ((http-interceptors/wrap-nav-request h) request)) "no nav outside wrap-nav")
    (let [bound ((http-interceptors/wrap-nav (http-interceptors/wrap-nav-request h) (constantly []) {:css ["/a.css"]})
                 request)]
      (is (identical? request (:request bound)))
      (is (= {:css ["/a.css"]} (:assets bound)) "the rest kept"))))
