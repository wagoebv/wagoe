(ns wagoe.platform.shell.system.wiring-test
  (:require [wagoe.platform.shell.system.wiring :as wiring]
            [wagoe.platform.shell.http.interceptors :as http-interceptors]
            [wagoe.platform.ports.http]
            [wagoe.platform.shell.http.reitit-router]
            [wagoe.platform.shell.http.versioning]
            [wagoe.platform.shell.interfaces.http.common]
            [wagoe.observability.logging.shell.adapters.no-op]
            [wagoe.observability.metrics.shell.adapters.no-op]
            [wagoe.observability.metrics.ports :as metrics-ports]
            [wagoe.observability.tracing.ports :as tracing-ports]
            [wagoe.observability.errors.shell.adapters.no-op]
            [aero.core :as aero]
            [cheshire.core]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [integrant.core :as ig])
  (:import [ch.qos.logback.classic Level Logger LoggerContext]
           [ch.qos.logback.classic.joran JoranConfigurator]
           [ch.qos.logback.classic.util ContextInitializer]
           [ch.qos.logback.core.read ListAppender]
           [org.slf4j LoggerFactory]))

(deftest ^:unit the-router-component-is-settings-not-an-adapter
  ;; It used to dispatch on :adapter to one of three routers, two of which were
  ;; comments. Reitit is the router; this key is what an application configures
  ;; about it (ADR-037).
  (is (= {:coercion :malli} (ig/init-key :wagoe/router {:coercion :malli})))
  (is (= {} (ig/init-key :wagoe/router {}))))

(deftest ^:unit http-handler-includes-membership-routes-and-optional-middleware
  (let [captured-routes (atom nil)
        captured-config (atom nil)
        compiled-handler (fn [request] {:status 200 :body request})
        config {:active {:wagoe/settings {:name "Wagoe"
                                          :version "1.2.3"}}}
        ;; Tenant/membership middleware now arrives via :extra-middleware, built
        ;; by the tenant lib's :wagoe/tenant-http-middleware component (BOU-200);
        ;; platform's http-handler no longer constructs it. Two stand-in wrappers.
        extra-middleware [(fn [h] (fn [request] (h (assoc request :tenant true))))
                          (fn [h] (fn [request] (h (assoc request :membership true))))]
        i18n-middleware  (fn [h] (fn [request] (h (assoc request :i18n true))))
        handler (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                              (fn [routes router-config]
                                (reset! captured-routes routes)
                                (reset! captured-config router-config)
                                compiled-handler)
                              wagoe.platform.shell.interfaces.http.common/health-check-handler
                              (fn [_app-name _version _details]
                                (fn [_request] {:status 200}))
                              wagoe.platform.shell.http.versioning/apply-versioning
                              (fn [routes _config] (vec routes))
                              wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                              (fn [wrapped-handler _config] wrapped-handler)]
                  (ig/init-key :wagoe/http-handler
                               {;; One collection, not a slot per module — a
                                ;; module platform has never heard of
                                ;; contributes the same way (BOU-330).
                                :module-routes
                                [{:api [["/users" {:get {:handler identity}}]]}
                                 {:api [["/tenants" {:get {:handler identity}}]]}
                                 {:api [["/tenants/:tenant-id/memberships"
                                         {:get {:handler identity}}]]}]
                                :router ::router
                                :logger ::logger
                                :metrics-emitter ::metrics
                                :tracer ::tracer
                                :error-reporter ::error-reporter
                                :config config
                                :tenant-service ::tenant-service
                                :db-context ::db-context
                                :extra-middleware extra-middleware
                                ;; i18n middleware is built by the i18n lib and
                                ;; injected, like tenant's (BOU-131). Platform
                                ;; no longer requires wagoe.i18n.shell.middleware,
                                ;; so there is nothing to redef above — the seam
                                ;; is this argument.
                                :i18n-middleware i18n-middleware}))]
    (testing "the compiled route set includes membership endpoints"
      (is (some #(= "/tenants/:tenant-id/memberships" (first %)) @captured-routes))
      (is (some #(= "/tenants" (first %)) @captured-routes))
      (is (some #(= "/users" (first %)) @captured-routes)))

    (testing "router config receives the injected extra middleware and i18n"
      (is (= 4 (count (:middleware @captured-config))) "and the nav request, innermost")
      (is (= http-interceptors/wrap-nav-request (last (:middleware @captured-config)))
          "after tenant resolution, so a nav badge counts what the page may")
      (is (= {:logger ::logger
              :metrics-emitter ::metrics
              :tracer ::tracer
              :error-reporter ::error-reporter}
             (dissoc (:system @captured-config) :csrf :rate-limit :cache :metrics-handles)))
      ;; CSRF enforcement is opt-in: with no :csrf config block the wiring default is off.
      (is (false? (get-in @captured-config [:system :csrf :enabled?])))
      ;; Rate limiting is opt-in too: with no :rate-limit config block it defaults off.
      (is (false? (get-in @captured-config [:system :rate-limit :enabled?]))))

    (testing "the returned handler is the compiled handler after wrapping"
      (is (= {:status 200 :body {:request-method :get :client-ip nil}}
             (handler {:request-method :get}))))))

(deftest ^:unit http-handler-normalizes-web-routes-and-skips-optional-middleware-when-disabled
  (let [captured-routes (atom nil)
        captured-config (atom nil)
        compiled-handler (fn [request] {:status 200 :body request})
        handler (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                              (fn [routes router-config]
                                (reset! captured-routes routes)
                                (reset! captured-config router-config)
                                compiled-handler)
                              wagoe.platform.shell.interfaces.http.common/health-check-handler
                              (fn [_app-name _version _details]
                                (fn [_request] {:status 200}))
                              wagoe.platform.shell.http.versioning/apply-versioning
                              (fn [routes _config] (vec routes))
                              wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                              (fn [wrapped-handler _config] wrapped-handler)]
                  (ig/init-key :wagoe/http-handler
                               {;; The prefixes are the modules' own now: user
                                ;; mounts at /web, admin/workflow/search under
                                ;; /web/admin, and each says so (BOU-330).
                                :module-routes
                                [{:web [["/profile" {:middleware [:user-mw]
                                                     :get {:handler identity}}]]}
                                 {:web-prefix "/web/admin"
                                  :web [["/users" {:middleware [:admin-mw]
                                                   :get {:handler identity}}]]}
                                 {:web-prefix "/web/admin"
                                  :web [["/workflow" {:middleware [:workflow-mw]
                                                      :get {:handler identity}}]]}
                                 {:web-prefix "/web/admin"
                                  :web [["/search" {:middleware [:search-mw]
                                                    :get {:handler identity}}]]}]
                                :router ::router
                                :logger ::logger
                                :metrics-emitter ::metrics
                                :tracer ::tracer
                                :error-reporter ::error-reporter
                                :config {:active {:wagoe/settings {:name "Wagoe"
                                                                   :version "1.2.3"}}}}))]
    (testing "web routes are prefixed, keep their data, and stay out of the docs"
      (let [mounted (into {} (map (juxt first second)) @captured-routes)]
        (doseq [[path mw] {"/web/profile"         [:user-mw]
                           "/web/admin/users"     [:admin-mw]
                           "/web/admin/workflow"  [:workflow-mw]
                           "/web/admin/search"    [:search-mw]}]
          (is (= mw (:middleware (mounted path))) (str path " lost its middleware"))
          (is (true? (:no-doc (mounted path))) (str path " would show up in the API docs")))))

    (testing "no middleware is configured when tenant, membership, and i18n are absent"
      ;; The _method override is gone: it never re-routed (BOU-1139).
      (is (= [http-interceptors/wrap-nav-request] (:middleware @captured-config))
          "only the nav request")
      (is (= {:logger ::logger
              :metrics-emitter ::metrics
              :tracer ::tracer
              :error-reporter ::error-reporter}
             (dissoc (:system @captured-config) :csrf :rate-limit :cache :metrics-handles)))
      ;; CSRF enforcement is opt-in: with no :csrf config block the wiring default is off.
      (is (false? (get-in @captured-config [:system :csrf :enabled?])))
      ;; Rate limiting is opt-in too: with no :rate-limit config block it defaults off.
      (is (false? (get-in @captured-config [:system :rate-limit :enabled?]))))

    (testing "the handler passes a request through"
      (is (= {:status 200 :body {:request-method :get :client-ip nil}}
             (handler {:request-method :get}))))))

(deftest ^:security ^:unit http-handler-fails-loud-when-csrf-enabled-without-secret
  (testing "CSRF enabled with a blank secret throws at startup (fail closed, not fail open)"
    ;; :secret "" forces a blank secret regardless of the ambient JWT_SECRET env var,
    ;; so the guard trips deterministically.
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"CSRF protection is enabled but no secret is configured"
         (ig/init-key :wagoe/http-handler
                      {:router ::router
                       :logger ::logger
                       :metrics-emitter ::metrics
                       :error-reporter ::error-reporter
                       :config {:active {:wagoe/http {:security {:csrf {:enabled? true
                                                                        :secret ""}}}}}})))))

(deftest ^:security ^:unit csrf-refuses-a-short-or-example-secret
  ;; BOU-1021: either lets anyone forge the token
  (let [boot (fn [profile secret]
               (try (ig/init-key :wagoe/http-handler
                                 {:router ::router :logger ::logger :metrics-emitter ::metrics
                                  :error-reporter ::error-reporter
                                  :config {:wagoe/profile profile
                                           :active {:wagoe/http {:security {:csrf {:enabled? true :secret secret}}}}}})
                    nil
                    (catch clojure.lang.ExceptionInfo e (ex-message e))))]
    (is (re-find #"at least 32" (str (boot :prod "too-short"))))
    (is (re-find #"example value" (str (boot :prod "change-me-to-a-32-char-random-csrf-secret"))))
    (is (not (re-find #"CSRF" (str (boot :dev "change-me-to-a-32-char-random-csrf-secret"))))
        "dev keeps its example")))

(deftest ^:security ^:unit rate-limit-fails-loud-in-prod-without-cache
  (testing "rate limiting enabled in :prod with no cache throws at startup (no false protection)"
    (is (thrown-with-msg?
         clojure.lang.ExceptionInfo
         #"(?s)Rate limiting is enabled in the :prod profile but no.*move :wagoe/cache from :inactive to :active"
         (ig/init-key :wagoe/http-handler
                      {:router ::router
                       :logger ::logger
                       :metrics-emitter ::metrics
                       :error-reporter ::error-reporter
                       ;; no :cache -> cache is nil
                       :config {:wagoe/profile :prod
                                :active {:wagoe/http {:rate-limit {:enabled? true}}}}})))))

(defn- root-routes
  "The routes at / that the handler built from `module-routes` mounts."
  [module-routes]
  (let [captured (atom nil)]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [routes _] (reset! captured routes) identity)]
      (ig/init-key :wagoe/http-handler
                   {:module-routes   module-routes
                    :router          ::router
                    :logger          ::logger
                    :metrics-emitter ::metrics
                    :error-reporter  ::error-reporter
                    :config {:active {:wagoe/settings {:name "Wagoe" :version "1.2.3"}}}}))
    (filter #(= "/" (first %)) @captured)))

(defn- location [route request]
  (get-in ((get-in route [1 :get :handler]) request) [:headers "Location"]))

(deftest ^:unit a-modules-root-route-replaces-the-platform-redirect
  (testing "unclaimed, / is the platform's redirect"
    (let [[route & more] (root-routes [])]
      (is (empty? more))
      (is (= "/web/login" (location route {})))
      (is (= "/web/users" (location route {:user {:id 1}})))))
  (testing "claimed by a module's :static route, only the module's is mounted"
    (let [mine  ["/" {:public true
                      :get {:handler (fn [_] {:status 302 :headers {"Location" "/web/welkom"}})}}]
          routes (root-routes [{:static [mine]}])]
      (is (= [mine] routes))))
  (testing "claimed by a nested static route, the platform's / is not mounted"
    (let [mine ["/" {:get {:handler (fn [_] {:status 200})}}]]
      (is (empty? (root-routes [{:static [["" [mine]]]}]))))))

(deftest ^:unit a-static-route-claims-its-unversioned-redirect
  ;; Mounted as an app writes :static routes: nil, nested and "" rooted.
  (let [captured (atom nil)
        mine     ["/api/things" {:get {:handler (fn [_] {:status 200})}}]]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [routes _] (reset! captured routes) identity)]
      (ig/init-key :wagoe/http-handler
                   {:module-routes   [{:api    [["/things" {:get {:handler (fn [_] {:status 200})}}]]
                                       :static [nil [["" [mine]]]]}]
                    :router          ::router
                    :logger          ::logger
                    :metrics-emitter ::metrics
                    :error-reporter  ::error-reporter
                    :config {:active {:wagoe/settings {:name "Wagoe" :version "1.2.3"}}}}))
    (let [at (fn [p] (filter #(= p (first %)) @captured))]
      (is (seq (at "/api/v1/things")))
      (is (empty? (at "/api/things")) "the redirect yields to the app's route"))))

(deftest ^:security ^:unit invalid-trusted-proxies-fail-the-boot
  (is (thrown-with-msg?
       clojure.lang.ExceptionInfo
       #"trusted-proxies .* \[\"10.0.0.0/33\"\]"
       (ig/init-key :wagoe/http-handler
                    {:router ::router
                     :logger ::logger
                     :metrics-emitter ::metrics
                     :error-reporter ::error-reporter
                     :config {:active {:wagoe/http {:trusted-proxies ["10.0.0.0/33"]}}}}))))

(deftest ^:security ^:unit the-handler-resolves-the-client-ip-outermost
  (let [handler (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                              (fn [_routes _router-config] (fn [request] {:status 200 :body request}))]
                  (ig/init-key :wagoe/http-handler
                               {:router ::router
                                :logger ::logger
                                :metrics-emitter ::metrics
                                :error-reporter ::error-reporter
                                :config {:active {:wagoe/http {:trusted-proxies ["10.0.0.0/8"]}}}}))
        seen    (fn [peer] (get-in (handler {:request-method :get :uri "/x" :remote-addr peer
                                             :headers {"x-forwarded-for" "198.51.100.7"}})
                                   [:body :client-ip]))]
    (is (= "198.51.100.7" (seen "10.1.2.3")) "behind a trusted proxy: the forwarded client")
    (is (= "203.0.113.9" (seen "203.0.113.9")) "from anyone else: the peer, header ignored")
    (let [body (:body (handler {:request-method :get :uri "/x" :remote-addr "10.1.2.3"
                                :headers {"x-forwarded-for" "unknown"}}))]
      (is (and (contains? body :client-ip) (nil? (:client-ip body)))
          "an unnamed client is nil, not the proxy (BOU-695)"))))

(deftest ^:unit component-init-falls-back-to-no-op-providers-for-unknown-adapters
  (with-redefs [wagoe.observability.logging.shell.adapters.no-op/create-logging-component
                (fn [config] [:logging-no-op config])
                wagoe.observability.metrics.shell.adapters.no-op/create-metrics-component
                (fn [config] [:metrics-no-op config])
                wagoe.observability.errors.shell.adapters.no-op/create-error-reporting-component
                (fn [config] [:errors-no-op config])]
    (let [c {:provider :mystery :wagoe/profile :test}]
      (is (= [:logging-no-op c] (ig/init-key :wagoe/logging c)))
      (is (= [:metrics-no-op c] (ig/init-key :wagoe/metrics c)))
      (is (= [:errors-no-op c] (ig/init-key :wagoe/error-reporting c))))))

(deftest ^:unit ^:security an-unknown-provider-refuses-to-boot-outside-dev
  ;; BOU-1094: `:provider :wire` ran prod without metrics or error reports.
  (doseq [k [:wagoe/logging :wagoe/metrics :wagoe/tracing :wagoe/error-reporting]
          profile [:prod :acc]]
    (is (= :unknown-provider
           (try (ig/init-key k {:provider :wire :wagoe/profile profile})
                nil
                (catch clojure.lang.ExceptionInfo e (:type (ex-data e)))))
        (pr-str k profile)))
  (testing "no :provider is no-op, as prod's logging config has none"
    (is (some? (ig/init-key :wagoe/logging {:level :info :wagoe/profile :prod})))))

(defn- logged-after-init
  "Initialises :wagoe/logging with `config` on Logback with its root at
   `root-level` and nothing else configured, then logs `level` on `logger-name`.
   Returns the messages that reached the root. Restores this classpath's
   logback configuration afterwards."
  [config root-level [level logger-name]]
  (let [^LoggerContext ctx (LoggerFactory/getILoggerFactory)
        root     (.getLogger ctx Logger/ROOT_LOGGER_NAME)
        appender (ListAppender.)]
    (try
      (.reset ctx)
      (.setLevel root root-level)
      (ig/init-key :wagoe/logging config)
      (doto appender (.setContext ctx) (.start))
      (.addAppender root appender)
      (let [l (LoggerFactory/getLogger ^String logger-name)]
        (case level
          :debug (.debug l "the line")
          :info  (.info l "the line")))
      (mapv #(.getFormattedMessage ^ch.qos.logback.classic.spi.ILoggingEvent %)
            (.-list appender))
      (finally
        (.reset ctx)
        (.autoConfig (ContextInitializer. ctx))))))

(deftest ^:integration configured-level-governs-every-logger
  ;; A generated project booted with `:level :info` logged 753 DEBUG lines,
  ;; mostly Jetty's: the level reached only Wagoe's own adapter, never the root
  ;; logger, which Logback leaves at DEBUG when no logback.xml is found (BOU-528).
  (testing ":info silences a third-party DEBUG line"
    (is (= [] (logged-after-init {:provider :slf4j :level :info} Level/DEBUG
                                 [:debug "org.eclipse.jetty.server.Server"]))))
  (testing "and keeps its INFO"
    (is (= ["the line"] (logged-after-init {:provider :slf4j :level :info} Level/DEBUG
                                           [:info "org.eclipse.jetty.server.Server"]))))
  (testing ":debug is honoured over a quieter bootstrap level"
    (is (= ["the line"] (logged-after-init {:provider :slf4j :level :debug} Level/INFO
                                           [:debug "wagoe.anything"]))))
  (testing ":debug keeps a third-party DEBUG line out"
    (is (= [] (logged-after-init {:provider :slf4j :level :debug} Level/DEBUG
                                 [:debug "org.eclipse.jetty.server.Server"]))))
  (testing "unless :root-level asks for it"
    (is (= ["the line"] (logged-after-init {:provider :slf4j :level :debug :root-level :debug} Level/INFO
                                           [:debug "org.eclipse.jetty.server.Server"])))))

(defn- levels-under
  "Configures Logback from `logback-xml` alone, initialises :wagoe/logging with
   `:wagoe/logging` from `config-edn` read under `profile`, and returns the
   effective level of each of `names` — after init, and after halt. Restores
   this classpath's logback configuration afterwards."
  [logback-xml config-edn profile names]
  (let [^LoggerContext ctx (LoggerFactory/getILoggerFactory)
        config (get-in (aero/read-config (io/file config-edn) {:profile profile})
                       [:active :wagoe/logging])
        levels #(into {} (for [n names]
                           [n (str (.getEffectiveLevel (.getLogger ctx ^String n)))]))]
    (try
      (.reset ctx)
      (doto (JoranConfigurator.) (.setContext ctx) (.doConfigure (io/file logback-xml)))
      (let [logger (ig/init-key :wagoe/logging config)
            after  (levels)]
        (ig/halt-key! :wagoe/logging logger)
        {:init after :halt (levels)})
      (finally
        (.reset ctx)
        (.autoConfig (ContextInitializer. ctx))))))

(deftest ^:integration a-generated-projects-config-governs-its-logging
  ;; Its config.edn had no :provider, so :wagoe/logging fell back to the no-op
  ;; adapter and `:level` changed nothing (BOU-528). examples/shop is wagoe new
  ;; output, kept in sync by `bb example:regen --check`.
  (let [names ["wagoe.platform.core" "org.eclipse.jetty.server.Server" "shop.core"]]
    (testing "dev, :level :debug: Wagoe's own DEBUG, nobody else's"
      (is (= {"wagoe.platform.core" "DEBUG" "org.eclipse.jetty.server.Server" "INFO" "shop.core" "INFO"}
             (:init (levels-under "examples/shop/resources/logback.xml"
                                  "examples/shop/resources/conf/dev/config.edn" :dev names)))))
    (testing "test keeps INFO: the bound port is logged there, and the smoke reads it"
      (is (= {"wagoe.platform.core" "INFO" "org.eclipse.jetty.server.Server" "INFO" "shop.core" "INFO"}
             (:init (levels-under "examples/shop/resources/logback.xml"
                                  "examples/shop/resources/conf/test/config.edn" :test names)))))))

(deftest ^:integration debug-in-monorepo-dev-shows-wagoe-not-jetty
  ;; Dev's :level :debug went to the root, flooding every unpinned library,
  ;; while resources/logback.xml pins `wagoe` at INFO, so Wagoe's own DEBUG
  ;; stayed hidden (BOU-528).
  (let [names ["wagoe.user.core" "org.eclipse.jetty.server.Server" "com.zaxxer.hikari.pool"
               "org.flywaydb.core" "ROOT"]
        {:keys [init halt]} (levels-under "resources/logback.xml" "resources/conf/dev/config.edn"
                                          :dev names)]
    (is (= {"wagoe.user.core" "DEBUG" "org.eclipse.jetty.server.Server" "WARN"
            "com.zaxxer.hikari.pool" "WARN" "org.flywaydb.core" "INFO" "ROOT" "INFO"}
           init))
    (testing "halt puts back what logback.xml set"
      (is (= {"wagoe.user.core" "INFO" "org.eclipse.jetty.server.Server" "WARN"
              "com.zaxxer.hikari.pool" "WARN" "org.flywaydb.core" "INFO" "ROOT" "INFO"}
             halt)))))

(deftest ^:integration halt-restores-the-root-level
  (let [ctx (LoggerFactory/getILoggerFactory)
        root (.getLogger ^LoggerContext ctx Logger/ROOT_LOGGER_NAME)
        before (.getLevel root)]
    (try
      (.setLevel root Level/ERROR)
      (ig/halt-key! :wagoe/logging (ig/init-key :wagoe/logging {:provider :slf4j :level :info}))
      (is (= Level/ERROR (.getLevel root)))
      (finally (.setLevel root before)))))

;; =============================================================================
;; Prometheus metrics provider + /metrics endpoint (BOU-174)
;; =============================================================================

(deftest ^:unit metrics-component-selects-prometheus-provider
  (testing ":provider :prometheus wires the Prometheus adapter, and it exports"
    (let [c (ig/init-key :wagoe/metrics {:provider :prometheus})]
      (is (satisfies? metrics-ports/IMetricsExporter c))
      (let [h (metrics-ports/register-counter! c :requests_total "Total requests" {})]
        (metrics-ports/inc-counter! c h))
      (let [out (metrics-ports/export-metrics c :prometheus)]
        (is (re-find #"# TYPE requests_total counter" out))
        (is (re-find #"requests_total\S* 1" out))))))

(deftest ^:unit ^:security the-app-port-serves-no-metrics
  ;; BOU-1094: /metrics was :public on the app port.
  (let [captured-routes (atom nil)]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [routes _cfg] (reset! captured-routes routes) (fn [_] {:status 200}))
                  wagoe.platform.shell.interfaces.http.common/health-check-handler
                  (fn [_ _ _] (fn [_] {:status 200}))
                  wagoe.platform.shell.http.versioning/apply-versioning (fn [routes _] (vec routes))
                  wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers (fn [hh _] hh)]
      (ig/init-key :wagoe/http-handler
                   {:module-routes [] :router ::r :logger ::l :metrics-emitter ::m
                    :error-reporter ::e :config {:active {:wagoe/settings {:name "B" :version "1"}}}}))
    (is (seq @captured-routes))
    (is (not-any? #(= "/metrics" (first %)) @captured-routes))
    (is (nil? (:wagoe.platform.shell.system.wiring/scrape-server
               (meta (ig/init-key :wagoe/metrics {:provider :prometheus}))))
        "without :port nothing serves it")))

(deftest ^:unit health-routes-answer-head
  ;; BOU-1094: uptime checkers send HEAD, and a 405 read as down.
  (let [captured-routes (atom nil)]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [routes _cfg] (reset! captured-routes routes) (fn [_] {:status 200}))
                  wagoe.platform.shell.http.versioning/apply-versioning (fn [routes _] (vec routes))
                  wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers (fn [hh _] hh)]
      (ig/init-key :wagoe/http-handler
                   {:module-routes [] :router ::r :logger ::l :metrics-emitter ::m
                    :error-reporter ::e :config {:active {:wagoe/settings {:name "B" :version "1"}}}}))
    (let [route (into {} (map (juxt first second)) @captured-routes)
          call  (fn [path method] ((get-in route [path method :handler]) {:request-method method :uri path}))]
      ;; The body is the server's to drop: Jetty keeps the GET's Content-Length.
      (doseq [path ["/" "/health" "/health/live"]]
        (is (= (:status (call path :get)) (:status (call path :head))) path)))))

(deftest ^:unit ^:security prometheus-scrapes-on-its-own-loopback-port
  (let [port    (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s))
        ;; :host nil, as `#env` gives for an unset variable, is still loopback.
        metrics (ig/init-key :wagoe/metrics {:provider :prometheus :port port :host nil})]
    (try
      (metrics-ports/inc-counter! metrics (metrics-ports/register-counter! metrics :http_requests_total "reqs" {}))
      (let [conn ^java.net.HttpURLConnection (.openConnection (java.net.URL. (str "http://127.0.0.1:" port "/metrics")))]
        (is (= 200 (.getResponseCode conn)))
        (is (re-find #"text/plain" (.getContentType conn)))
        (is (re-find #"http_requests_total" (slurp (.getInputStream conn)))))
      (is (= 404 (.getResponseCode ^java.net.HttpURLConnection
                  (.openConnection (java.net.URL. (str "http://127.0.0.1:" port "/other"))))))
      (is (= "127.0.0.1" (.getHost ^org.eclipse.jetty.server.ServerConnector
                          (first (.getConnectors ^org.eclipse.jetty.server.Server
                                  (:wagoe.platform.shell.system.wiring/scrape-server (meta metrics)))))))
      (finally (ig/halt-key! :wagoe/metrics metrics)))))

(deftest ^:unit tracing-component-selects-provider
  (testing ":no-op, :logging, and an unknown provider (falls back to no-op) all satisfy ITracer"
    (is (satisfies? tracing-ports/ITracer (ig/init-key :wagoe/tracing {:provider :no-op})))
    (is (satisfies? tracing-ports/ITracer (ig/init-key :wagoe/tracing {:provider :logging})))
    (is (satisfies? tracing-ports/ITracer (ig/init-key :wagoe/tracing {:provider :mystery})))))

(deftest ^:unit tracing-component-selects-otlp-provider
  (testing ":provider :otlp builds an OpenTelemetry tracer (no collector needed to construct)"
    (let [tracer (ig/init-key :wagoe/tracing
                              {:provider :otlp :endpoint "http://localhost:4318"
                               :service-name "wiring-test"})]
      (is (satisfies? tracing-ports/ITracer tracer))
      (let [span (tracing-ports/start-span! tracer "probe")]
        (is (re-matches #"[0-9a-f]{32}" (:trace-id (tracing-ports/span-context tracer span))))
        (tracing-ports/end-span! tracer span))
      ;; halt flushes + shuts the SDK down (no dangling batch thread)
      (ig/halt-key! :wagoe/tracing tracer))))

(deftest ^:unit metrics-component-selects-otlp-provider
  (testing ":provider :otlp builds an OTLP metrics component that emits without error"
    (let [c (ig/init-key :wagoe/metrics
                         {:provider :otlp :endpoint "http://localhost:4318"
                          :service-name "wiring-test" :interval-ms 60000})]
      (is (satisfies? metrics-ports/IMetricsEmitter c))
      (let [h (metrics-ports/register-counter! c :requests_total "reqs" {})]
        (is (nil? (metrics-ports/inc-counter! c h))))
      (is (nil? (metrics-ports/flush! c)))
      (ig/halt-key! :wagoe/metrics c))))

;; =============================================================================
;; Platform must not require any module's wiring (BOU-131)
;; =============================================================================

(deftest ^:unit platform-requires-no-module-wiring
  ;; These were static requires, so every consumer of platform had to ship
  ;; every module's jar whether it used one or not — a missing one is a
  ;; FileNotFoundException at load. zzp-guard could not drop wagoe-payments
  ;; after deleting all its payment code for exactly this reason.
  ;;
  ;; Measured before: requiring platform's wiring with payments, realtime or
  ;; i18n off the classpath failed. After: all three load.
  (let [src (or (some #(when (.exists (io/file %)) (slurp %))
                      ["libs/platform/src/wagoe/platform/shell/system/wiring.clj"
                       "src/wagoe/platform/shell/system/wiring.clj"])
                (throw (ex-info "wiring.clj not found — cannot check"
                                {:cwd (System/getProperty "user.dir")})))
        ;; Requires only: a `[wagoe.<lib>.shell.module-wiring]` vector, not the
        ;; word in a comment.
        required (map second (re-seq #"(?m)^\s*\[(wagoe\.[a-z0-9-]+\.shell\.module-wiring)\]" src))]

    (testing "the source was read — otherwise this passes vacuously"
      (is (str/includes? src "wagoe/http-handler")))

    (testing "no module-wiring is required"
      (is (empty? required)
          (str "platform requires " (pr-str required)
               " — every consumer must then ship those jars. The layer that "
               "emits a key registers it: put the require in wagoe.config.")))

    (testing "and no module's shell namespace is reached into"
      ;; ports are the seam and are fine; shell is not.
      (let [shells (map second (re-seq #"\[(wagoe\.(?!platform)[a-z0-9-]+\.shell\.[a-z0-9.-]+)\s" src))]
        (is (empty? shells)
            (str "platform requires another module's shell: " (pr-str shells)))))))

;; =============================================================================
;; The legacy :i18n input still works (BOU-131 upgrade path)
;; =============================================================================

(deftest ^:unit legacy-i18n-key-still-produces-middleware
  ;; An app that upgrades platform without regenerating its config still passes
  ;; the i18n component as :i18n — the documented input until BOU-131. Ignoring
  ;; it would not error: handlers read `(get request :i18n/t identity)`, so
  ;; every marker would resolve to its own keyword and the page would merely
  ;; look wrong. Silent, and therefore worth a test.
  (let [captured-config (atom nil)
        compiled-handler (fn [_] {:status 200})
        config {:active {:wagoe/settings {:name "test" :version "0.0.1"}}}
        build (fn [extra-keys]
                (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                              (fn [_routes router-config]
                                (reset! captured-config router-config)
                                compiled-handler)
                              wagoe.platform.shell.interfaces.http.common/health-check-handler
                              (fn [_ _ _] (fn [_] {:status 200}))
                              wagoe.platform.shell.http.versioning/apply-versioning
                              (fn [routes _] (vec routes))
                              wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                              (fn [h _] h)]
                  (ig/init-key :wagoe/http-handler
                               (merge {:module-routes []
                                       :router ::router :logger ::logger
                                       :metrics-emitter ::metrics :tracer ::tracer
                                       :error-reporter ::error-reporter :config config
                                       :db-context ::db-context}
                                      extra-keys))
                  @captured-config))]

    (testing "the new :i18n-middleware key is used as given"
      (let [mw (fn [h] h)]
        (is (= [mw http-interceptors/wrap-nav-request] (:middleware (build {:i18n-middleware mw}))))))

    (testing "the legacy :i18n key still contributes middleware"
      ;; A real i18n component shape; wrap-i18n is resolved dynamically.
      (let [component {:catalogue {} :default-locale :en :dev? false}
            mws (:middleware (build {:i18n component}))]
        (is (= 2 (count mws))
            "an app passing :i18n lost its translation middleware")))

    (testing "neither key means no i18n middleware, and no error"
      (is (= [http-interceptors/wrap-nav-request] (:middleware (build {})))))))

(deftest ^:unit ^:security the-profile-reaches-the-interceptors-that-gate-on-environment
  ;; Interceptors decide what an error may say by environment, and they read it
  ;; from the system map they are given. Nothing put it there: the detector fell
  ;; through to WAG_ENV, which a generated project never sets, so every
  ;; deployment read as development wherever it ran (BOU-321).
  (let [captured (atom nil)
        build    (fn [config]
                   (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                                 (fn [_routes router-config]
                                   (reset! captured router-config)
                                   (fn [_] {:status 200}))
                                 wagoe.platform.shell.interfaces.http.common/health-check-handler
                                 (fn [_ _ _] (fn [_] {:status 200}))
                                 wagoe.platform.shell.http.versioning/apply-versioning
                                 (fn [routes _] (vec routes))
                                 wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                                 (fn [handler _] handler)]
                     (ig/init-key :wagoe/http-handler
                                  {:module-routes [] :router ::router :logger ::logger
                                   :metrics-emitter ::metrics :tracer ::tracer
                                   :error-reporter ::error-reporter :db-context ::db-context
                                   :config config})
                     (get-in @captured [:system :environment])))]

    (is (= "prod" (build {:wagoe/profile :prod :active {}})))
    (is (= "dev"  (build {:wagoe/profile :dev  :active {}})))

    (testing "an app with no profile leaves the key absent, as before"
      ;; Absent, not nil: the detector then falls through to
      ;; `wagoe.config/active-profile`.
      (is (nil? (build {:active {}}))))))

(deftest ^:unit an-application-can-switch-conflict-detection-off-from-config
  ;; BOU-356 made an ambiguous route table fail the boot. An application that
  ;; has to ship before untangling its routes says so in config.
  (let [captured (atom nil)
        compiled (fn [_ _] identity)]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [_routes cfg] (reset! captured cfg) compiled)
                  wagoe.platform.shell.interfaces.http.common/health-check-handler
                  (fn [_ _ _] (fn [_] {:status 200}))
                  wagoe.platform.shell.http.versioning/apply-versioning
                  (fn [routes _] (vec routes))
                  wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                  (fn [h _] h)]

      (testing "unset — the router keeps its own default"
        (ig/init-key :wagoe/http-handler
                     {:module-routes [] :config {:active {:wagoe/settings {:name "t"}}}
                      :router {}})
        (is (not (contains? @captured :conflicts))
            "nothing passed means the router decides, not the wiring"))

      (testing ":conflicts nil reaches the router"
        (ig/init-key :wagoe/http-handler
                     {:module-routes [] :config {:active {:wagoe/settings {:name "t"}}}
                      :router {:conflicts nil}})
        (is (contains? @captured :conflicts))
        (is (nil? (:conflicts @captured)))))))

(defn- router-config-from
  "The options `:wagoe/http-handler` hands the router, for arbitrary handler
   opts. Captured at the seam the settings have to cross."
  [opts]
  (let [captured (atom nil)]
    (with-redefs [wagoe.platform.shell.http.reitit-router/compile-routes
                  (fn [_routes cfg] (reset! captured cfg) identity)
                  wagoe.platform.shell.interfaces.http.common/health-check-handler
                  (fn [_ _ _] (fn [_] {:status 200}))
                  wagoe.platform.shell.http.versioning/apply-versioning
                  (fn [routes _] (vec routes))
                  wagoe.platform.shell.http.versioning/wrap-handler-with-version-headers
                  (fn [h _] h)]
      (ig/init-key :wagoe/http-handler
                   (merge {:module-routes []
                           :config {:active {:wagoe/settings {:name "t"}}}}
                          opts))
      @captured)))

(defn- router-config-for
  "The router options for a given `:wagoe/router` component — the seam BOU-357
   was about."
  [router]
  (router-config-from {:router router}))

(deftest ^:unit every-wagoe-router-setting-reaches-the-router
  ;; The whole surface, not a sample. `:wagoe/router` shipped in every
  ;; generated config.edn with four keys and passed none of them: the handler
  ;; built its options fresh and the component was only the receiver for a
  ;; protocol ADR-037 deleted (BOU-357). A key that is silently ignored is the
  ;; failure mode, so the test is per-key.
  (let [muuntaja (reify Object)
        mine     (fn [h] h)]
    (doseq [[k v present?] [[:coercion :malli   #(= :malli (:coercion %))]
                            [:muuntaja muuntaja #(identical? muuntaja (:muuntaja %))]
                            [:conflicts nil     #(contains? % :conflicts)]
                            [:multipart {:max-file-size 1} #(= {:max-file-size 1} (:multipart %))]
                            [:middleware [mine] #(= mine (last (:middleware %)))]]]
      (testing (str k " set in config reaches the router")
        (is (present? (router-config-for {k v}))))
      ;; :middleware is excluded: the wiring always passes a stack, because the
      ;; framework's own pipeline lives there. Its "unset" case is the test
      ;; below, which checks the app added nothing to it.
      (when-not (= :middleware k)
        (testing (str k " unset leaves the router's own default alone")
          (let [cfg (router-config-for {})]
            (is (not (contains? cfg k))
                (str "nothing passed for " k " means the router decides, not the wiring"))))))))

(deftest ^:unit an-applications-middleware-does-not-displace-the-frameworks
  ;; :middleware is the one key where "reaches the router" is not the whole
  ;; contract — the framework's own pipeline still has to be there, and the
  ;; application's has to run after it, on a request the framework prepared.
  ;; Counted, not compared: request-middleware closes over its arguments, so
  ;; two calls give equal-length stacks of non-identical functions.
  (let [mine      (fn [h] h)
        ;; i18n stands in for the framework's pipeline, which is empty without it.
        with-i18n #(:middleware (router-config-from {:router % :i18n-middleware (fn [h] h)}))
        stack     (with-i18n {:middleware [mine]})
        framework (with-i18n {})]
    (is (= mine (last stack)))
    (is (= (inc (count framework)) (count stack))
        "the app's middleware is appended to the framework's pipeline, not substituted for it")
    (is (pos? (count framework)) "and that pipeline is not empty")))

(deftest ^:unit authentication-middleware-gets-its-own-slot
  ;; :auth-middleware is its own injection point rather than part of
  ;; :extra-middleware: position in the pipeline is platform's decision, not a
  ;; consequence of which module sorted first. The router runs it, and the
  ;; default-deny guard, ahead of every other middleware in the app's stack —
  ;; tenant membership enrichment reads [:user :id] (BOU-373, BOU-568).
  (let [auth   (fn [h] h)
        tenant (fn [h] h)
        cfg    (router-config-from {:auth-middleware  [auth]
                                    :extra-middleware [tenant]})]
    (is (= [auth] (get-in cfg [:authentication :middleware])))
    (is (some #{tenant} (:middleware cfg)))
    (is (not-any? #{auth} (:middleware cfg)) "and it is not run twice"))

  (testing "with no authentication wired, the guard is still installed"
    (is (= [] (get-in (router-config-from {}) [:authentication :middleware])))))

(deftest ^:unit module-middleware-runs-before-the-apps-own
  ;; Each module contributes a middleware fn or a seq of them; tenant's is a seq.
  (let [tenant (fn [h] h)
        guard  (fn [h] h)
        mine   (fn [h] h)
        stack  (:middleware (router-config-from {:module-middleware [[tenant] guard #'identity]
                                                 :extra-middleware  [mine]}))]
    (is (= [tenant guard #'identity mine] (take 4 stack)) "a var is one middleware, not a seq")))

(deftest ^:unit what-decides-the-tenant-runs-before-the-rights-are-read
  ;; Rights read first are those a user holds in their own tenant, not in the request's.
  (let [tenant (with-meta (fn [h] h) {:wagoe/before-rights true})
        schema (fn [h] h)
        cfg    (router-config-from {:module-middleware [[tenant schema]]})]
    (is (= [tenant] (take 1 (:authorization cfg))))
    (is (= [schema] (take 1 (:middleware cfg))) "and not twice")))

(defmethod ig/init-key ::probe [_ v] (assoc v :started true))
(defmethod ig/halt-key! ::probe [_ _] nil)

(deftest ^:unit the-running-system-is-readable-without-a-repl
  ;; Introspection used to read `integrant.repl.state/system`, which only a
  ;; REPL `(go)` fills, so a server started by `wagoe.main` was invisible to it
  ;; — the dev dashboard reported three components for a system of forty-three
  ;; (BOU-400). `start!` already kept the system; this is the way to ask.
  (let [wiring (requiring-resolve 'wagoe.platform.shell.system.wiring/system)
        start! (requiring-resolve 'wagoe.platform.shell.system.wiring/start!)
        stop!  (requiring-resolve 'wagoe.platform.shell.system.wiring/stop!)]
    (stop!)
    (is (nil? (wiring)) "nothing started, nothing to read")

    (testing "a started system is readable, and is the one that was started"
      (let [started (start! {::probe {}})]
        (try
          (is (= started (wiring)))
          (is (contains? (wiring) ::probe))
          (finally (stop!)))))

    (testing "and stopping clears it, so nothing reads a torn-down system"
      (is (nil? (wiring))))))

(deftest ^:unit a-server-with-no-handler-yet-answers-the-one-error-shape
  ;; It answered text/plain "Handler not initialized" (BOU-586).
  (let [r ((#'wagoe.platform.shell.system.wiring/make-dispatch-handler (atom nil)) {})]
    (is (= 503 (:status r)))
    (is (= "application/json" (get-in r [:headers "Content-Type"])))
    (is (= {:error {:type "unavailable" :message "Handler not initialized"}}
           (cheshire.core/parse-string (:body r) true)))))

(deftest ^:unit shell-assets-merge-in-module-order
  ;; BOU-1200
  (is (nil? (wiring/shell-assets [{:web []} {:nav {}}])))
  (is (= {:css ["/a.css" "/b.css"] :js ["/a.js"]}
         (wiring/shell-assets
          [{:shell-assets {:css ["/a.css"] :js ["/a.js"]}} {} {:shell-assets {:css ["/b.css"]}}]))))
