(ns wagoe.platform.shell.system.wiring
  "Integrant system lifecycle management for Wagoe application.
   
   This namespace defines init-key and halt-key! multimethods for all
   system components, providing proper lifecycle management and dependency
   injection for the entire application.
   
   Components:
   - :wagoe/db-context - Database connection pool and adapter
   - :wagoe/user-repository - User data persistence
   - :wagoe/session-repository - Session data persistence
   - :wagoe/user-service - User business logic orchestration
   - :wagoe/logging - Structured logging and audit trails
   - :wagoe/metrics - Application and business metrics collection
   - :wagoe/error-reporting - Error tracking and alerting
   - :wagoe/http-handler - HTTP request routing and handling
   - :wagoe/http-server - Jetty HTTP server
   
   Usage:
     (require '[wagoe.config :as config])
     (require '[wagoe.system-config :as sys-config])   ; your application's
     (require '[integrant.core :as ig])
     (def cfg (sys-config/ig-config (config/load-config)))
     (def system (ig/init cfg))
     (ig/halt! system)"
  (:require [wagoe.config :as wagoe-config]
            [wagoe.core.utils.secret-keys :as secret-keys]
            [wagoe.platform.shell.adapters.database.factory :as db-factory]
            [wagoe.platform.shell.database.migrations :as migrations]
            [wagoe.observability.logging.shell.adapters.no-op :as logging-no-op]
            [wagoe.observability.metrics.shell.adapters.no-op :as metrics-no-op]
            [wagoe.observability.metrics.shell.adapters.datadog :as metrics-datadog]
            [wagoe.observability.metrics.shell.adapters.prometheus :as metrics-prometheus]
            [wagoe.observability.metrics.shell.adapters.otlp :as metrics-otlp]
            [wagoe.observability.metrics.ports :as metrics-ports]
            [wagoe.observability.tracing.shell.adapters.no-op :as tracing-no-op]
            [wagoe.observability.tracing.shell.adapters.logging :as tracing-logging]
            [wagoe.observability.tracing.shell.adapters.otlp :as tracing-otlp]
            [wagoe.observability.logging.shell.adapters.stdout :as logging-stdout]
            [wagoe.observability.logging.shell.adapters.slf4j :as logging-slf4j]
            ;; Loaded for its effect: every clojure.tools.logging call writes
            ;; its throwable redacted (BOU-634).
            [wagoe.observability.logging.shell.redacting-factory]
            [wagoe.observability.errors.shell.adapters.no-op :as error-reporting-no-op]
            [wagoe.observability.errors.shell.adapters.sentry :as error-reporting-sentry]
            [wagoe.platform.shell.http.reitit-router :as reitit-router]
            [wagoe.platform.shell.http.interceptors :as http-interceptors]
            [wagoe.platform.core.http.client-ip :as client-ip]
            [wagoe.platform.core.http.nav :as nav]
            [wagoe.platform.shell.http.pages :as shell-pages]
            [wagoe.platform.shell.http.versioning :as http-versioning]
            [wagoe.platform.shell.utils.port-manager :as port-manager]
            [wagoe.platform.shell.rpc.server :as rpc-server]
            [wagoe.platform.shell.privacy :as privacy]
            [wagoe.platform.core.authorization :as authorization-core]
            [wagoe.platform.shell.authorization :as authorization]
            [wagoe.platform.ports.authorization :as ports.authorization]
            [reitit.core]
            ;; NOTE: no module-wiring is required here any more (BOU-131). Each
            ;; was a static require, so every consumer of platform had to ship
            ;; every module's jar whether or not it used it — a missing one is a
            ;; FileNotFoundException at load. zzp-guard could not drop
            ;; wagoe-payments after deleting all its payment code for exactly
            ;; this reason.
            ;;
            ;; The rule is the one the rest of the codebase already follows: the
            ;; layer that emits an Integrant key registers it. cache, payments
            ;; and i18n are emitted by wagoe.config, which now requires them.
            ;; realtime was emitted by nothing here at all.
            ;; NOTE: user module-wiring is loaded by the application entry point
            ;; (wagoe.main), NOT here — platform must not depend on the user
            ;; feature lib (BOU-171: dissolves the platform<->user cycle).
            ;; NOTE: feature-module module-wiring (admin/workflow/search/tenant/user)
            ;; is loaded by the application entry point (wagoe.main), NOT here —
            ;; platform must not statically depend on the feature libs
            ;; (BOU-192/BOU-198: dissolves the platform<->feature cycles).
            ;; NOTE: external module-wiring is loaded by the application entry
            ;; point (wagoe.main), NOT here — platform required it without
            ;; declaring it in deps.edn, the last entry in check:deps'
            ;; allowlist. Loading it here also made the SMTP/IMAP/Twilio
            ;; adapters a mandatory dependency of the framework's HTTP layer,
            ;; which is the same coupling BOU-171/192/198 removed for user and
            ;; the feature modules.
            [cheshire.core]
            [wagoe.platform.core.http.errors :as errors]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [integrant.core :as ig]
            [ring.adapter.jetty :as jetty]))

;; =============================================================================
;; Application Settings
;; =============================================================================

;; :wagoe/settings is the application's own settings block, and components take
;; a ref to it. The init-key used to be written into each application's
;; namespace by `wagoe new`; this repository never wrote one, so emitting the
;; key here failed the boot with "No such namespace: wagoe" (BOU-326).
(defmethod ig/init-key :wagoe/settings [_ config] config)

(defmethod ig/halt-key! :wagoe/settings [_ _config] nil)

;; =============================================================================
;; Database Context
;; =============================================================================

(defmethod ig/init-key :wagoe/db-context
  [_ config]
  (log/info "Initializing database context" {:adapter (:adapter config)})
  (let [ctx (cond-> (db-factory/db-context config)
              ;; So code handed only the context, a tenant migration among
              ;; it, knows which modules are on.
              (:enabled-libraries config) (assoc :enabled-libraries (:enabled-libraries config)))]
    ;; `:migrate-on-start?` here rather than as its own component: Integrant
    ;; orders by refs, so a sibling that also refs :wagoe/db-context gives no
    ;; guarantee it runs before the repositories do. Migrating inside this
    ;; init means everything that refs the context sees a migrated schema.
    ;;
    ;; Off unless asked, so no existing application starts migrating on deploy
    ;; because it upgraded. Generated dev and test configs set it, which is
    ;; what makes a fresh project — and the `test` profile's in-memory H2, which
    ;; no separate `clojure -M:migrate up` can reach — have tables at all
    ;; (BOU-485).
    ;;
    ;; Rethrown, not swallowed: an application whose schema did not apply fails
    ;; on its first query instead, with an error far from the cause. Closed
    ;; first, because Integrant only halts the components that finished
    ;; initialising — this one did not, so its context never reaches Integrant
    ;; and `halt-key!` is never called for it. The Hikari pool, its threads and
    ;; any SQLite file lock would outlive the failed boot (BOU-485).
    (when (:migrate-on-start? config)
      (try
        (migrations/migrate-datasource! (:datasource ctx) (:enabled-libraries config))
        (catch Throwable t
          (log/error t "Boot migration failed; closing the database context")
          ;; Its own try: a pool that fails to close must not replace the
          ;; migration error with itself, which is the one the operator needs.
          (try
            (db-factory/close-db-context! ctx)
            (catch Throwable close-error
              (log/error close-error "Closing the database context failed too")))
          (throw t))))
    (log/info "Database context initialized successfully"
              {:adapter (:adapter config)})
    ctx))

(defmethod ig/halt-key! :wagoe/db-context
  [_ ctx]
  (log/info "Halting database context")
  (db-factory/close-db-context! ctx)
  (log/info "Database context halted"))

;; =============================================================================
;; User and Session Repositories
;;
;; NOTE: The actual Integrant wiring for :wagoe/user-repository and
;; :wagoe/session-repository lives in
;; `wagoe.user.shell.module-wiring` to avoid system wiring depending
;; directly on user shell namespaces.
;; =============================================================================

;; =============================================================================
;; HTTP Router Adapter
;; =============================================================================

(defmethod ig/init-key :wagoe/router
  [_ config]
  ;; Router settings, not an adapter instance. This used to dispatch on
  ;; `:adapter` to one of three routers, two of which were comments — the
  ;; abstraction ADR-037 removed. Reitit is the router; what an application
  ;; configures here is coercion and its own middleware.
  (log/info "HTTP router configured" {:coercion (:coercion config :malli)})
  config)

(defmethod ig/halt-key! :wagoe/router
  [_ _router]
  (log/info "HTTP router adapter halted"))

;; =============================================================================
;; HTTP Handler
;; =============================================================================

(def ^:private default-web-prefix
  "Where a module's `:web` routes mount when it does not say.

   `/web` is the ordinary answer; admin, workflow and search mount under
   `/web/admin` and say so themselves. Platform used to hold that fact for all
   six modules, which is why a seventh could not contribute routes without
   editing this file (BOU-330)."
  "/web")

(defn- mount-web-routes
  "Prefix a module's web routes and settle their doc visibility.

   Web UI routes do not belong in the API documentation, so `:no-doc` defaults
   to true; a module that wants one listed says so.

   A route is `[path data & children]`; the prefix goes on the path."
  [prefix routes]
  (mapv (fn [[path data & children]]
          (into [(str prefix path)
                 (if (map? data) (merge {:no-doc true} data) data)]
                children))
        routes))

(defn- segment-kind
  "0 for a literal segment, 1 for a parameter, 2 for a catch-all."
  [seg]
  (cond
    (str/starts-with? seg "*") 2
    (str/starts-with? seg ":") 1
    :else                      0))

(defn- specificity
  "A sort key that puts the route matching fewest requests first.

   Only routes with the same number of segments can both match a request, and
   for those the vector of segment kinds decides: a literal beats a parameter
   at the first position where they differ, which is the order Reitit's
   segment router would apply on its own.

   Catch-alls are the exception — they match at every depth below their prefix,
   so segment count does not separate them from a deeper literal route. They go
   last, deepest first. `report-ambiguous-routes` refuses such a pair outright,
   so this only decides an order the boot never reaches."
  [path]
  (let [segs       (str/split path #"/")
        kinds      (mapv segment-kind segs)
        catch-all? (boolean (some #{2} kinds))]
    [(if catch-all? 1 0)
     (if catch-all? (- (count segs)) (count segs))
     kinds]))

(defn- by-specificity
  "`routes` ordered most specific first, ties keeping the order they came in.

   Reitit prefers a literal segment over a parameter only in its
   `:segment-router`. As soon as any pair of routes conflicts it builds a
   `:quarantine-router`, which matches the quarantined set linearly, in
   declaration order — so the module that happened to be folded first answered
   for the ones after it. Three modules mount under `/web/admin`, admin
   contributes `/:entity`, and `/web/admin/workflows` reached admin as an
   unknown entity while the workflow module's own UI was unreachable (BOU-477).

   Sorting here rather than leaving it to the router makes the route table say
   what it means, whatever router Reitit picks for it."
  [routes]
  (vec (sort-by (comp specificity first) routes)))

(defn- tag-routes
  "`routes` with `:wagoe/module` in each one's route data, which its children
   inherit."
  [module routes]
  (mapv (fn [[path & more]]
          (let [data (first more)]
            (if (or (nil? data) (sequential? data))
              (into [path {:wagoe/module module}] more)
              ;; A handler fn or a route name is data too; expanded, or it
              ;; would be read as a child route.
              (into [path (assoc (reitit.core/expand data nil) :wagoe/module module)] (rest more)))))
        routes))

(defn- tagged-contribution
  "`entry` as a contribution, its routes tagged with their module when it
   came as `modules/module-routes-ref`. Nil when a service dropped its ref."
  [entry]
  (if-let [module (:wagoe/module entry)]
    (let [c (:contribution entry)]
      (if (map? c)
        (update-vals c #(if (sequential? %) (tag-routes module %) %))
        c))
    entry))

(defn shell-assets
  "Every contribution's `:shell-assets` as one `{:css [..] :js [..]}`, in
   module order; nil for none."
  [contributions]
  (not-empty (apply merge-with into {} (keep :shell-assets contributions))))

(defn- set-brand
  "`brand`'s name and logo that are not blank; nil for none."
  [brand]
  (not-empty (into {} (remove (comp str/blank? val)) (select-keys brand [:name :logo-url]))))

(defn shell-brand
  "The app's `{:name .. :logo-url ..}`: `configured`, `:wagoe/settings :brand`,
   when it sets anything, else the first `:shell-brand` that does, such as
   the admin's `:theme`. One app, one brand, never a mix of two (BOU-886,
   BOU-1212). A blank name or logo is none."
  ([contributions] (shell-brand contributions nil))
  ([contributions configured]
   (some set-brand (cons configured (map :shell-brand contributions)))))

(defn module-route-contributions
  "Fold every module's routes into {:static [..] :web [..] :api [..]}.

   A contribution is what a module's `:wagoe/<name>-routes` component returns:

     {:static     [..]   mounted as-is
      :web        [..]   mounted under :web-prefix
      :api        [..]   versioned by the caller
      :web-prefix \"/web/admin\"   optional, defaults to \"/web\"
      :extra-web  [..]   already-pathed routes, appended after the prefixed ones}

   `:extra-web` exists for admin's slash redirect: `/web/admin/` is the module's
   `/` route once prefixed, and the un-slashed `/web/admin` that people type
   matched nothing and 404'd on a feature that works (BOU-229). That route is
   admin's, is already absolutely pathed, and must not be prefixed again.

   `:web` and `:api` come back ordered most specific first, so which handler
   answers a request does not depend on which module was folded first — see
   `by-specificity`. Contribution order still decides between routes of equal
   specificity, and `:static` is left alone: it is mounted as written.

   An entry may be `{:wagoe/module k :contribution c}`, as the platform hands
   them over; every route of `c` is then tagged `:wagoe/module k`.
   Public so a test can drive it without an Integrant system."
  [contributions]
  (-> (reduce (fn [acc {:keys [static web api web-prefix extra-web]}]
                (-> acc
                    (update :static into (or static []))
                    (update :web into (mount-web-routes (or web-prefix default-web-prefix)
                                                        (or web [])))
                    (update :web into (or extra-web []))
                    (update :api into (or api []))))
              {:static [] :web [] :api []}
              (keep tagged-contribution contributions))
      (update :web by-specificity)
      (update :api by-specificity)))

(defn- build-test-reset-routes
  "Return a one-element vector containing the POST /test/reset reitit route
   when :test/reset-endpoint-enabled? is true in `config`, otherwise nil.

   Loudly throws at startup if the flag is enabled in a non-test/non-dev
   profile — this is a production safety net, not graceful degradation.

   The handler is looked up via `requiring-resolve` so that libs/platform
   does NOT have a compile-time dependency on the monolith test-support
   namespace (which would reverse the library dependency direction)."
  [{:keys [config user-service tenant-service db-context]}]
  (when (true? (:test/reset-endpoint-enabled? config))
    (let [profile (:wagoe/profile config)]
      (when-not (contains? #{:test :dev} profile)
        (throw (ex-info "test/reset endpoint cannot be enabled outside :test/:dev"
                        {:type    :configuration-error
                         :profile profile
                         :flag    :test/reset-endpoint-enabled?}))))
    ;; Resolved rather than required: wagoe.test-support lives in the
    ;; application, not in any library, so platform cannot declare it and a
    ;; downstream project has nothing to resolve. That is only survivable
    ;; because this whole branch is behind a flag that throws outside :test and
    ;; :dev. It is the same shape wagoe.config had before BOU-306, and the
    ;; honest fix is the same: a small published library, or the application
    ;; passing its own handler in.
    (let [make-handler (requiring-resolve 'wagoe.test-support.shell.handler/make-reset-handler)
          truncate!    (requiring-resolve 'wagoe.test-support.shell.reset/truncate-all!)
          seed!        (requiring-resolve 'wagoe.test-support.shell.reset/seed-baseline!)
          fixtures!    (requiring-resolve 'wagoe.test-support.shell.reset/create-fixture-tables!)
          datasource   (:datasource db-context)
          _            (fixtures! datasource)
          deps         {:user-service   user-service
                        :tenant-service tenant-service
                        :datasource     datasource
                        :truncate!      (fn [_] (truncate! datasource))
                        :seed!          (fn [d] (seed! d))}
          handler      (make-handler deps)]
      (log/warn "Mounting /test/reset endpoint — test-profile only, DO NOT enable in production")
      [["/test/reset"
        {:post {:handler handler
                :summary "Playwright e2e reset + seed endpoint"
                :no-doc  true
                :public  true
                :skip-interceptors? true}}]])))

(defn- interceptor-services
  "What the HTTP interceptors are handed.

   The standard HTTP metrics are registered once here rather than per request:
   some adapters reset a counter when it is re-registered."
  [{:keys [logger metrics-emitter tracer error-reporter error-enricher cache config
           csrf-config rate-limit-config error-page]}]
  (cond-> {:logger          logger
           :metrics-emitter metrics-emitter
           :metrics-handles (http-interceptors/register-http-metrics! metrics-emitter)
           :tracer          tracer
           :error-reporter  error-reporter
           :csrf            csrf-config
           :rate-limit      rate-limit-config
           :cache           cache}
    ;; Optional, dev-only: a fn from exception to {:code :category :fix},
    ;; supplied by devtools via :wagoe/dev-error-enricher. Injected rather than
    ;; resolved here — platform must not know the name of an optional library
    ;; (BOU-131, BOU-321). Absent rather than nil, so an app that wired none is
    ;; byte-identical to one built before this existed.
    error-enricher (assoc :error-enricher error-enricher)

    ;; The profile the app booted with. Interceptors decide what an error may
    ;; say by environment, and they were reading only WAG_ENV and a `:config`
    ;; key nothing put here — so a project that sets no WAG_ENV (every generated
    ;; one) read as development wherever it ran. The config knows; pass it
    ;; (BOU-321). Absent rather than nil when there is no profile, so the
    ;; detector falls through to `wagoe.config/active-profile`.
    (:wagoe/profile config) (assoc :environment (name (:wagoe/profile config)))

    ;; (fn [request error] html), a module's, for the page a browser sees
    ;; instead of an error body; the bare one without.
    error-page (assoc :error-page error-page)))

(defn- flat [module-middleware]
  ;; `sequential?`, not `fn?`: a var or multimethod is a middleware too.
  (mapcat #(if (or (nil? %) (sequential? %)) % [%]) module-middleware))

(def ^:private runs-before-rights?
  "Whether a module marked this middleware as deciding whose rights count: the
   request's tenant. It then runs right after sign-in, before the rights are read."
  (comp :wagoe/before-rights meta))

(defn- before-rights [module-middleware]
  (filter runs-before-rights? (flat module-middleware)))

(defn- request-middleware
  "The middleware every request passes through, outermost first.

   `module-middleware` holds each module's `:extra-middleware` — a middleware
   fn or a seq of them — framework modules first, then the application's, each
   group in module-key order. Tenant resolution arrives this way, which is why
   platform does not require the tenant library (BOU-200). `extra-middleware`,
   a seq of `(fn [handler] ...)` an application wires by hand, runs after them.

   One marked `:wagoe/before-rights` is not here: it runs before the rights are read.
   Authentication is not here either: it runs earlier, ahead of body decoding, with
   the default-deny guard — see `:authentication` in the router config. It
   still precedes the tenant middleware, which reads `[:user :id]` (BOU-373,
   BOU-568)."
  [{:keys [module-middleware extra-middleware i18n i18n-middleware]}]
  (let [;; `:i18n` is still accepted. An app that upgrades platform without
        ;; regenerating its config still passes the component under that key —
        ;; the documented input until now — and dropping it would take the
        ;; translation middleware out of the pipeline without erroring:
        ;; handlers read `(get request :i18n/t identity)`, so every marker would
        ;; render as its own keyword and the page would just look wrong. The
        ;; resolve is dynamic and only runs when an app supplied the component,
        ;; which means it already ships the lib, so this reintroduces no static
        ;; dependency.
        i18n-mw (or i18n-middleware
                    (when i18n
                      (log/warn (str "Deprecated: :wagoe/http-handler received :i18n. "
                                     "Wire :wagoe/i18n-http-middleware from the i18n "
                                     "module and pass it as :i18n-middleware instead "
                                     "(BOU-131). Building the middleware here for now."))
                      (let [wrap (requiring-resolve 'wagoe.i18n.shell.middleware/wrap-i18n)]
                        (fn [handler] (wrap handler i18n)))))]
    (concat
     (remove runs-before-rights? (flat module-middleware))
     (or extra-middleware [])
     (when i18n-mw [i18n-mw])
     [http-interceptors/wrap-nav-request])))

(defn- security-config
  "CSRF, rate-limit and trusted-proxy settings, and the guards that refuse to
   boot without them.

   Both are opt-in: a framework upgrade must not start 403-ing or 429-ing an
   application that was working. What is not optional is failing loudly when the
   configuration cannot do what it claims — an enabled CSRF interceptor with no
   secret fails OPEN, and rate limiting without a shared cache is a per-process
   counter wearing a global limit's name.

   Lifted out of `:wagoe/http-handler` whole, guards included, so that init-key
   is about assembling a handler and this is about refusing to build a unsafe
   one (BOU-330)."
  [{:keys [config cache]}]
  (let [        ;; CSRF config consumed by http-csrf-protection interceptor.
        ;; Opt-in: disabled by default so a framework upgrade cannot 403 consumers
        ;; that don't yet emit tokens. Each app enables it (after emitting tokens in
        ;; its /web forms) via :wagoe/http :security :csrf :enabled? true. Secret
        ;; prefers a dedicated CSRF_SECRET, falling back to JWT_SECRET so existing
        ;; deployments keep working while allowing key separation. Config overrides.
        csrf-config (merge {:enabled?     false
                            :secret       (or (System/getenv "CSRF_SECRET")
                                              (System/getenv "JWT_SECRET"))
                            :exempt-paths []
                            ;; For the pre-session cookie: Secure, and its __Host- name (BOU-819, BOU-1127).
                            :secure-cookies? (get-in config [:active :wagoe/settings :secure-cookies?] true)}
                           (get-in config [:active :wagoe/http :security :csrf]))
        ;; Fail-loud guard: an enabled CSRF interceptor with no secret cannot validate
        ;; (the interceptor short-circuits to a no-op — fail OPEN). Refuse to boot rather
        ;; than start an app that silently accepts unvalidated state-changing requests.
        _ (when (and (:enabled? csrf-config) (str/blank? (:secret csrf-config)))
            (throw (ex-info (str "CSRF protection is enabled but no secret is configured. "
                                 "An enabled interceptor with a blank secret fails OPEN — "
                                 "state-changing requests would NOT be CSRF-validated. "
                                 "Set CSRF_SECRET or JWT_SECRET, or :wagoe/http :security :csrf :secret.")
                            {:type :configuration-error :csrf/enabled? true :csrf/secret-present? false})))
        ;; A short or example secret lets anyone forge the token (BOU-1021)
        _ (when (:enabled? csrf-config)
            (when-let [problem (secret-keys/weak-secret "The CSRF secret (:wagoe/http :security :csrf :secret, else CSRF_SECRET, else JWT_SECRET)"
                                                        (:secret csrf-config)
                                                        (wagoe-config/dev-like? (:wagoe/profile config)))]
              (throw (ex-info problem {:type :configuration-error :csrf/enabled? true}))))
        ;; Off stays the default so an upgrade cannot 403 an app; said out loud so
        ;; it is a choice (BOU-940).
        _ (when-not (or (:enabled? csrf-config) (= :test (:wagoe/profile config)))
            (log/warn (str "CSRF protection is off: state-changing web requests are not "
                           "token-checked. Set :wagoe/http :security :csrf :enabled? true.")))

        ;; Rate-limit config consumed by the http-rate-limit-protection interceptor.
        ;; Opt-in like CSRF: disabled by default so a framework upgrade cannot start
        ;; 429-ing consumers. When enabled with a cache present, limiting is shared
        ;; across replicas via Redis; without a cache it falls back to a per-process
        ;; counter (single-node only — NOT a global limit). Config keys override.
        rate-limit-config (merge {:enabled?  false
                                  :limit     100
                                  :window-ms 60000}
                                 (get-in config [:active :wagoe/http :rate-limit]))
        ;; Fail-loud in :prod, warn elsewhere. In production a per-process fallback
        ;; is almost never intended (multi-replica → effective limit is limit x N,
        ;; i.e. not a real limit), so refuse to boot rather than provide a false
        ;; sense of protection. dev/test/acc are single-node by default, so a warn
        ;; is enough there.
        _ (when (and (:enabled? rate-limit-config) (nil? cache))
            (if (= :prod (:wagoe/profile config))
              (throw (ex-info (str "Rate limiting is enabled in the :prod profile but no "
                                   ":wagoe/cache (Redis) is active. Without a shared cache the "
                                   "limiter falls back to a per-process counter — across replicas the "
                                   "effective global limit is limit x N, so it is NOT a real limit. "
                                   "Fix: move :wagoe/cache from :inactive to :active in "
                                   "resources/conf/prod/config.edn and set REDIS_HOST, or set "
                                   "HTTP_RATE_LIMIT_ENABLED=false. `wagoe doctor --env prod` "
                                   "catches this before a deploy.")
                              {:type :configuration-error
                               :rate-limit/enabled? true :cache/present? false :profile :prod}))
              (log/warn (str "Rate limiting is enabled but no cache is configured — "
                             "falling back to a per-process counter. This is correct on a "
                             "single node only; across replicas each instance counts "
                             "independently, so the effective global limit is limit x N. "
                             "Configure :wagoe/cache (Redis) for a shared limit."))))

        ;; An unparseable entry would trust nothing, or the wrong peer; refuse.
        {cidrs :cidrs proxies-error :error} (client-ip/parse-trusted-proxies
                                             (get-in config [:active :wagoe/http :trusted-proxies]))
        _ (when proxies-error
            (throw (ex-info (:message proxies-error) proxies-error)))]

    {:csrf csrf-config :rate-limit rate-limit-config :trusted-proxies cidrs}))

(defn- served-paths
  "Every path `routes` serves, flattened by Reitit as the real router reads
   them: nested vectors, a \"\" root and nil entries all mount, so none of
   them may throw here."
  [routes]
  (into #{} (map first)
        (reitit.core/routes (reitit.core/router (vec (remove nil? routes)) {:conflicts nil}))))

(defn- without-claimed
  "`routes` minus the ones `default?` picks whose path is in `taken`: an app's
   own route wins over a platform default, and the boot does not fail on the
   conflict. Used for the `/` redirect and the unversioned `/api/...` redirects."
  [routes default? taken]
  (remove #(and (default? %) (taken (first %))) routes))

(defn- get-and-head
  "Route data answering GET and HEAD with `data`: uptime checkers send HEAD and
   read a 405 as down (BOU-1094). Jetty drops a HEAD's body and keeps the GET's
   Content-Length, so the handler must not."
  [data]
  {:get data :head data})

(defn- platform-routes
  "The endpoints every Wagoe application serves, whoever it is.

   Health, readiness, liveness and the `/` redirect, which a module's
   `:static` route at `/` replaces.
   `:skip-interceptors?` and `:public` on all of them: a liveness probe that
   needs a session is not a liveness probe. HEAD on all of them, too.

   Reitit route data, used as-is — handlers are vars and functions rather than
   quoted symbols resolved at boot, so a typo is a lint error (ADR-037)."
  [{:keys [config db-context cache]}]
  (require 'wagoe.platform.shell.interfaces.http.common)
  (let [health-fn      (ns-resolve 'wagoe.platform.shell.interfaces.http.common 'health-check-handler)
        readiness-fn   (ns-resolve 'wagoe.platform.shell.interfaces.http.common 'readiness-handler)
        health-handler (health-fn
                        (get-in config [:active :wagoe/settings :name] "wagoe")
                        (get-in config [:active :wagoe/settings :version] "unknown")
                        nil)
        ready-handler  (readiness-fn db-context cache)
        internal       {:no-doc true :skip-interceptors? true :public true}]
    [["/" (get-and-head (merge internal
                               {:handler (fn [request]
                                           ;; Signed in or not decides where "/" goes.
                                           (if (:user request)
                                             {:status 302 :headers {"Location" "/web/users"}}
                                             {:status 302 :headers {"Location" "/web/login"}}))
                                :summary "Home page (redirects to login or users)"}))]
     ["/health" (get-and-head (merge internal {:handler health-handler
                                               :summary "Health check endpoint"}))]
     ["/health/ready" (get-and-head (merge internal {:handler ready-handler
                                                     :summary "Readiness check with dependency health"}))]
     ["/health/live" (get-and-head (merge internal
                                          {:handler (fn [_] {:status 200
                                                             :headers {"Content-Type" "application/json"}
                                                             :body (cheshire.core/generate-string {:status "alive"})})
                                           :summary "Liveness check"}))]]))

(defn- authorization-mode
  "`:wagoe/authorization :mode`, `:off` when unset. Throws on any other value:
   a typo must not switch checks off."
  [config]
  (let [mode (or (get-in config [:active :wagoe/authorization :mode]) :off)]
    (if (contains? authorization-core/modes mode)
      mode
      (throw (ex-info (str ":wagoe/authorization :mode is " (pr-str mode) "; it takes :off, :report or :enforce.")
                      {:type :configuration-error :key :wagoe/authorization :value mode})))))

(defmethod ig/init-key :wagoe/http-handler
  [_ {:keys [module-routes logger metrics-emitter tracer error-reporter error-enricher config tenant-service db-context cache i18n i18n-middleware user-service request-capture? auth-middleware module-middleware extra-middleware router permission-registry rights error-page]}]
  (log/info "Initializing top-level HTTP handler")
  (when (empty? auth-middleware)
    (log/warn (str "No authentication middleware is wired (no user module?). "
                   "Every route that is not :public true answers 401.")))
  (require 'wagoe.platform.shell.interfaces.http.common)
  (let [platform-routes (platform-routes {:config          config
                                          :db-context      db-context
                                          :cache           cache})

        ;; Every module's routes, framework and scaffolded alike, arrive as a
        ;; collection. Six named slots used to live in this destructuring —
        ;; user, admin, tenant, membership, workflow, search — each with its own
        ;; copy of the same prefix-and-normalise block, so a seventh library
        ;; could not contribute a route without editing this file. Middleware
        ;; was given this treatment in BOU-131; routes get it here (BOU-330).
        {module-static :static
         module-web    :web
         module-api    :api} (module-route-contributions module-routes)

        ;; Combine all API routes (unversioned at this point)
        all-api-routes module-api

        ;; Apply API versioning to all API routes
        ;; This wraps routes with /api/v1 prefix and creates backward compatibility redirects
        versioned-api-routes (if (seq all-api-routes)
                               (http-versioning/apply-versioning all-api-routes config)
                               [])

        ;; Conditionally build /test/reset route (test profile only).
        ;; Deliberately NOT routed through apply-versioning — we want the
        ;; literal path /test/reset, not /api/v1/test/reset.
        test-reset-routes (build-test-reset-routes
                           {:config         config
                            :user-service   user-service
                            :tenant-service tenant-service
                            :db-context     db-context})

        static-paths (served-paths module-static)

        ;; Combine all routes: platform, static, web, and versioned API
        all-routes (concat (without-claimed platform-routes #(= "/" (first %)) static-paths)
                           module-static
                           module-web
                           (without-claimed versioned-api-routes http-versioning/redirect-route?
                                            (into static-paths (served-paths module-web)))
                           (or test-reset-routes []))

        {csrf-config :csrf
         rate-limit-config :rate-limit
         trusted-proxies :trusted-proxies} (security-config {:config config :cache cache})

        system (interceptor-services
                {:logger            logger
                 :metrics-emitter   metrics-emitter
                 :tracer            tracer
                 :error-reporter    error-reporter
                 :error-enricher    error-enricher
                 :cache             cache
                 :config            config
                 :csrf-config       csrf-config
                 :rate-limit-config rate-limit-config
                 ;; Through the i18n middleware: a request answered outside
                 ;; the router's middleware, an unknown path, has no catalogue.
                 :error-page        (if (and error-page i18n-middleware)
                                      (fn [request error]
                                        ((i18n-middleware #(error-page % error)) request))
                                      error-page)})

        ;; i18n middleware is built by the i18n lib and injected
        ;; (:wagoe/i18n-http-middleware), the shape BOU-200 established for
        ;; tenant. Platform no longer requires wagoe.i18n.shell.middleware, so
        ;; a consumer that translates nothing need not ship the jar (BOU-131).
        ;; Kept as its own injection point rather than folded into
        ;; extra-middleware so the pipeline position does not change.
        ;;
        ;; `:wagoe/router` settings, which reached the router for the first
        ;; time in BOU-357. They had sat in every generated config.edn since
        ;; the beginning: this map was always built fresh, and the component
        ;; was passed only as the receiver for a protocol ADR-037 deleted. A
        ;; key that looks configurable and is not is worse than no key.
        ;;
        ;; `map?` because the component is only a settings map in a real
        ;; system; tests hand this key a placeholder, and `contains?` on a
        ;; keyword throws.
        settings      (if (map? router) router {})
        mode          (authorization-mode config)
        _             (when (and (not= :off mode) (nil? permission-registry))
                        (throw (ex-info (str ":wagoe/authorization is " mode " but no permission registry is wired;"
                                             " nothing would be checked.")
                                        {:type :configuration-error :key :wagoe/authorization :value mode})))
        _             (when (and (not= :off mode) (nil? rights))
                        (log/warn (str ":wagoe/authorization is " mode " but no module supplies rights"
                                       " (no user module?); only a platform admin holds a permission.")))
        router-config (merge {;; The application's own global middleware runs
                              ;; after the framework's pipeline, so it sees a
                              ;; request the framework has already prepared.
                              :middleware (into (vec (request-middleware
                                                      {:module-middleware module-middleware
                                                       :extra-middleware extra-middleware
                                                       :i18n             i18n
                                                       :i18n-middleware  i18n-middleware}))
                                                (:middleware settings))
                              :system system
                              ;; For the flash cookie, as the user module's auth cookies
                              :secure-cookies? (get-in config [:active :wagoe/settings :secure-cookies?] true)
                              ;; Every route requires a signed-in user unless
                              ;; it is `:public true` (BOU-568). Installed
                              ;; here, not per module, so none can forget it.
                              :authentication {:middleware (vec auth-middleware)}
                              :authorization  (into (vec (before-rights module-middleware))
                                                    (when (not= :off mode)
                                                      [(authorization/authorization-middleware
                                                        permission-registry rights {:mode mode})]))}
                             ;; select-keys keeps a key set to nil: Reitit reads `:conflicts nil` as
                             ;; "do not check" (BOU-356).
                             (select-keys settings [:coercion :muuntaja :multipart :conflicts]))
        handler (reitit-router/compile-routes all-routes router-config)
        ;; A :permission no module declares, or a :scope naming no declared key,
        ;; fails the boot, not the request.
        ;; Checked on the router's flattened routes, where data is inherited.
        _ (when-let [router (and permission-registry (:reitit/router (meta handler)))]
            (authorization/assert-route-permissions! permission-registry (reitit.core/routes router)))
        _ (when-let [router (and (not= :off mode) (:reitit/router (meta handler)))]
            (when-let [unruled (seq (authorization-core/unruled-routes (reitit.core/routes router)))]
              (log/warn "Routes no authorization rule covers; :enforce refuses them to all but a platform admin"
                        {:mode mode :routes (vec unruled)})))

        ;; Wrap handler with version headers middleware
        versioned-handler (http-versioning/wrap-handler-with-version-headers handler config)

        ;; Conditionally wrap with request capture middleware (dev only).
        ;; Uses requiring-resolve to avoid hard dependency on devtools from platform.
        ;; Guarded with try/catch because devtools may not be on the classpath
        ;; in non-REPL dev boots (e.g. WAG_ENV=development clojure -M -m wagoe.main).
        final-handler (if request-capture?
                        (try
                          (let [wrap-fn (requiring-resolve 'wagoe.devtools.shell.dashboard.middleware/wrap-request-capture)]
                            (wrap-fn versioned-handler))
                          (catch Exception _
                            (log/debug "Request capture middleware not available, skipping")
                            versioned-handler))
                        versioned-handler)
        ;; Every module's :nav, so a page needs no module to render the sidebar.
        ;; Asked of the router once: what is mounted does not change.
        ;; A contribution that is a function (the admin's entities) is asked
        ;; per page; otherwise the groups are collected once.
        final-handler (let [contributions (keep (comp :nav tagged-contribution) module-routes)
                            collect       #(nav/collect contributions
                                                        (get-in config [:active :wagoe/settings :nav-order])
                                                        (partial shell-pages/mounted?
                                                                 {:reitit.core/router (:reitit/router (meta handler))}))]
                        (http-interceptors/wrap-nav
                         final-handler
                         (if (some fn? contributions) collect (constantly (collect)))
                         (shell-assets (keep tagged-contribution module-routes))
                         (shell-brand (keep tagged-contribution module-routes)
                                      (get-in config [:active :wagoe/settings :brand]))))
        ;; Outermost, so everything downstream reads the same client address.
        final-handler (http-interceptors/wrap-client-ip final-handler trusted-proxies)]

    (log/info "Top-level HTTP handler initialized successfully"
              {;; Counts rather than six named modules: this line named the
               ;; same six the destructuring did, so a seventh library's routes
               ;; were invisible in the boot log as well as unwireable.
               :module-contributions (count (keep tagged-contribution module-routes))
               :module-routes {:static (count module-static)
                               :web    (count module-web)
                               :api    (count module-api)}
               :versioned-api-routes (count versioned-api-routes)
               :total-routes (count all-routes)
               :system-services (keys system)
               :api-versioning-enabled true
               :request-capture-enabled (boolean request-capture?)})
    ;; The router, for whoever reads the route table off the system.
    (vary-meta final-handler assoc
               :reitit/router (:reitit/router (meta handler))
               :wagoe/authorization-mode mode)))

(defmethod ig/halt-key! :wagoe/http-handler
  [_ _handler]
  (log/info "HTTP handler halted"))

;; =============================================================================
;; Logging Component
;; =============================================================================

(defn- unknown-provider
  "`(fallback config)` for no `:provider`, or an unknown one in dev, test or
   local; elsewhere an unknown one refuses to boot. A typo in prod booted
   without metrics or error reports, with only a warning nobody read (BOU-1094)."
  [component {:keys [provider] :wagoe/keys [profile] :as config} fallback]
  (when-not (or (nil? provider) (wagoe-config/dev-like? profile))
    (throw (ex-info (str component " :provider " (pr-str provider) " is unknown.")
                    {:type :unknown-provider :key component :provider provider :profile profile})))
  (when provider
    (log/warn "Unknown provider, falling back to no-op" {:component component :provider provider}))
  (fallback config))

(defmethod ig/init-key :wagoe/logging
  [_ config]
  (log/info "Initializing logging component" {:provider (:provider config)})
  (let [logger (case (:provider config)
                 :no-op (logging-no-op/create-logging-component config)
                 :stdout (logging-stdout/create-logging-component config)
                 ;; Applied to Logback too, or `:level` reaches only this
                 ;; adapter and nothing clojure.tools.logging writes (BOU-528).
                 :slf4j (vary-meta (logging-slf4j/create-logging-component config)
                                   assoc ::previous-levels (logging-slf4j/apply-level! config))
                 (unknown-provider :wagoe/logging config logging-no-op/create-logging-component))]
    (log/info "Logging component initialized" {:provider (:provider config)})
    logger))

(defmethod ig/halt-key! :wagoe/logging
  [_ logger]
  (logging-slf4j/restore-levels! (::previous-levels (meta logger)))
  (log/info "Logging component halted"))

;; =============================================================================
;; Metrics Component
;; =============================================================================

(defn- start-scrape-server
  "Serves `metrics`' text format at `:path` on `:host`:`:port`, loopback unless
   `:host` says otherwise; nil without `:port`. On the app port it was public
   (BOU-1094)."
  [metrics {:keys [host port path]}]
  ;; `or`, not `:or`: `:host #env X` with X unset is nil, and Jetty binds nil to
  ;; every interface.
  (when port
    (let [host (or host "127.0.0.1")
          path (or path "/metrics")]
      (jetty/run-jetty (fn [{:keys [uri]}]
                         (if (= uri path)
                           {:status  200
                            :headers {"Content-Type" "text/plain; version=0.0.4; charset=utf-8"}
                            :body    (metrics-ports/export-metrics metrics :prometheus)}
                           {:status 404}))
                       {:host host :port port :join? false}))))

(defmethod ig/init-key :wagoe/metrics
  [_ config]
  (log/info "Initializing metrics component" {:provider (:provider config)})
  (let [metrics (case (:provider config)
                  :no-op          (metrics-no-op/create-metrics-component config)
                  :datadog-statsd (metrics-datadog/create-datadog-metrics-component config)
                  :prometheus     (let [c (metrics-prometheus/create-metrics-component config)]
                                    (vary-meta c assoc ::scrape-server (start-scrape-server c config)))
                  :otlp           (metrics-otlp/create-metrics-component config)
                  (unknown-provider :wagoe/metrics config metrics-no-op/create-metrics-component))]
    (log/info "Metrics component initialized" {:provider (:provider config)})
    metrics))

(defmethod ig/halt-key! :wagoe/metrics
  [_ metrics]
  (some-> ^org.eclipse.jetty.server.Server (::scrape-server (meta metrics)) .stop)
  (log/info "Metrics component halted"))

;; =============================================================================
;; Tracing Component
;; =============================================================================

(defmethod ig/init-key :wagoe/tracing
  [_ config]
  (log/info "Initializing tracing component" {:provider (:provider config)})
  (let [tracer (case (:provider config)
                 :no-op   (tracing-no-op/create-tracing-component config)
                 :logging (tracing-logging/create-tracing-component config)
                 :otlp    (tracing-otlp/create-tracing-component config)
                 (unknown-provider :wagoe/tracing config tracing-no-op/create-tracing-component))]
    (log/info "Tracing component initialized" {:provider (:provider config)})
    tracer))

(defmethod ig/halt-key! :wagoe/tracing
  [_ tracer]
  ;; OTLP tracer owns an OpenTelemetry SDK with a batch processor — flush + shut
  ;; it down so buffered spans are exported before the process exits.
  (when (instance? wagoe.observability.tracing.shell.adapters.otlp.OtlpTracer tracer)
    (tracing-otlp/shutdown! tracer))
  (log/info "Tracing component halted"))

;; =============================================================================
;; Error Reporting Component
;; =============================================================================

(defmethod ig/init-key :wagoe/error-reporting
  [_ config]
  (log/info "Initializing error reporting component" {:provider (:provider config)})
  (let [error-reporter (case (:provider config)
                         :no-op (error-reporting-no-op/create-error-reporting-component config)
                         :sentry (error-reporting-sentry/create-sentry-error-reporting-component config)
                         (unknown-provider :wagoe/error-reporting config
                                           error-reporting-no-op/create-error-reporting-component))]
    (log/info "Error reporting component initialized" {:provider (:provider config)})
    error-reporter))

(defmethod ig/halt-key! :wagoe/error-reporting
  [_ _error-reporter]
  (log/info "Error reporting component halted"))

;; =============================================================================
;; Handler Atom (runtime handler swapping)
;; =============================================================================

(def ^:private active-handler-atom
  "Atom holding the handler atom for the most recently started HTTP server.
   Each init-key creates a fresh atom so multiple systems in the same JVM
   don't share a single mutable pointer. halt-key! only nils its own atom."
  (atom nil))

(defn- make-dispatch-handler
  "Create a dispatch function closed over a specific handler atom.
   Jetty holds this stable reference; the atom underneath can be swapped."
  [handler-atom]
  (fn [request]
    (if-let [handler @handler-atom]
      (handler request)
      ;; Jetty's own handler: nothing encodes this body but us.
      {:status 503
       :headers {"Content-Type" "application/json"}
       :body (cheshire.core/generate-string
              (errors/body :unavailable "Handler not initialized"))})))

(defn current-handler
  "Return the current live HTTP handler, or nil if not initialized."
  []
  (when-let [ha @active-handler-atom]
    @ha))

(defn swap-handler!
  "Replace the live HTTP handler. Called by devtools for router rebuilds."
  [new-handler]
  (when-let [ha @active-handler-atom]
    (reset! ha new-handler)))

;; =============================================================================
;; HTTP Server (Jetty)
;; =============================================================================

(defn- configure-graceful-shutdown!
  "Enable Jetty graceful shutdown on the given server.

   Wraps the configured handler in a GracefulHandler and sets the server's
   stop timeout. On (.stop server) Jetty then stops accepting new connections,
   rejects new requests with 503, and waits up to drain-timeout-ms for in-flight
   requests to complete before forcing the shutdown. A nil/0 timeout is a no-op."
  [^org.eclipse.jetty.server.Server s drain-timeout-ms]
  (when (and drain-timeout-ms (pos? drain-timeout-ms))
    (.setStopTimeout s (long drain-timeout-ms))
    (let [existing (.getHandler s)
          graceful (org.eclipse.jetty.server.handler.GracefulHandler.)]
      (.setHandler graceful existing)
      (.setHandler s graceful))))

(def ^:private default-max-request-body
  "Bytes. Above a 10 MB upload plus its fields, below what a decoded JSON body
   should hold in memory (BOU-644)."
  (* 32 1024 1024))

(defn- limit-request-body!
  "Answer 413 to a body over `max-bytes`, any content type, before a decoder
   reads it. nil lifts the limit."
  [^org.eclipse.jetty.server.Server s max-bytes]
  (when max-bytes
    (let [limiter (org.eclipse.jetty.server.handler.SizeLimitHandler. (long max-bytes) -1)]
      (.setHandler limiter (.getHandler s))
      (.setHandler s limiter))))

(defn- virtual-thread-pool
  "nil unless `on?`, which run-jetty reads as: build the platform pool.
   `max-threads` caps concurrent requests, SSE streams included; absent keeps
   Jetty's 200. A value that is not a positive integer fails the boot, even with
   virtual threads off."
  [on? pool-name max-threads]
  (when (and (some? max-threads) (not (and (pos-int? max-threads) (<= max-threads Integer/MAX_VALUE))))
    (throw (ex-info (str "WGE-108: :max-virtual-threads must be a positive integer, not "
                         (pr-str max-threads))
                    {:type :configuration-error :wagoe/error-code "WGE-108"
                     :max-virtual-threads max-threads})))
  (when (and max-threads (not on?))
    (log/warn "Ignoring :max-virtual-threads: the listener runs on Jetty's platform pool without :virtual-threads? true"
              {:pool pool-name :max-virtual-threads max-threads}))
  (when on?
    (doto (if max-threads
            (org.eclipse.jetty.util.thread.VirtualThreadPool. (int max-threads))
            (org.eclipse.jetty.util.thread.VirtualThreadPool.))
      (.setName pool-name))))

;; A listener serving one module's protocol to the rest of the deployment.
;;
;; Its own port, not the application's. The endpoint invokes port methods
;; directly, so it belongs on a listener reachable from inside the deployment
;; and nowhere else — and mounting it on the app's router is not possible
;; anyway, since every route slot rewrites the path (BOU-90).
;;
;; `:protocol` is a symbol so the service catalogue stays plain data; it is
;; resolved here, where a name that no longer exists fails the boot rather than
;; the first call.
(defmethod ig/init-key :wagoe/rpc-server
  [_ {:keys [protocol implementation port host service-key auth max-request-body virtual-threads?
             max-virtual-threads]
      :or   {max-request-body default-max-request-body}}]
  (let [protocol-var (or (requiring-resolve protocol)
                         (throw (ex-info (str "RPC protocol not found: " protocol)
                                         {:type :configuration-error})))
        app          (rpc-server/rpc-app @protocol-var implementation
                                         (cond-> {}
                                           service-key (assoc :service-key service-key)
                                           auth        (assoc :auth auth)))
        ;; Limited too: the body is decoded before the service key is checked.
        server       (jetty/run-jetty app {:port         port
                                           :host         (or host "0.0.0.0")
                                           :join?        false
                                           :thread-pool  (virtual-thread-pool virtual-threads? "wagoe-rpc" max-virtual-threads)
                                           :configurator #(limit-request-body! % max-request-body)})]
    (log/info "RPC endpoint started"
              {:protocol (str protocol) :port port :path rpc-server/default-path})
    server))

(defmethod ig/halt-key! :wagoe/rpc-server
  [_ server]
  (when server
    (log/info "Stopping RPC endpoint")
    (.stop server)))

(defmethod ig/init-key :wagoe/http-server
  [_ {:keys [handler port host join? config drain-timeout-ms max-request-body virtual-threads?
             max-virtual-threads]
      :or   {max-request-body default-max-request-body}}]
  (let [http-config (or config {})
        port-allocation (port-manager/allocate-port port http-config)
        allocated-port (:port port-allocation)]

    (port-manager/log-port-allocation port allocated-port http-config "HTTP Server")

    (let [ha (atom handler)
          _  (reset! active-handler-atom ha)
          server (jetty/run-jetty (make-dispatch-handler ha)
                                  {:port allocated-port
                                   :host host
                                   :join? (or join? false)
                                   :thread-pool (virtual-thread-pool virtual-threads? "wagoe-http" max-virtual-threads)
                                   ;; Store the handler atom on the server so
                                   ;; halt-key! can clear the right one, and
                                   ;; enable graceful connection draining.
                                   :configurator (fn [s]
                                                   (.setAttribute s "handler-atom" ha)
                                                   (limit-request-body! s max-request-body)
                                                   (configure-graceful-shutdown! s drain-timeout-ms))})]
      (log/info "HTTP server started successfully"
                {:requested-port port
                 :port allocated-port
                 :host host
                 :url (str "http://" host ":" allocated-port)
                 :drain-timeout-ms drain-timeout-ms
                 :virtual-threads? (boolean virtual-threads?)
                 :allocation-message (:message port-allocation)})
      server)))

(defmethod ig/halt-key! :wagoe/http-server
  [_ server]
  (log/info "Stopping HTTP server")
  (when server
    ;; Clear only this server's handler atom
    (when-let [ha (.getAttribute server "handler-atom")]
      (reset! ha nil)
      ;; If this was the active server, clear the active reference
      (compare-and-set! active-handler-atom ha nil))
    (.stop server)
    (log/info "HTTP server stopped")))

;; =============================================================================
;; REPL Utilities
;; =============================================================================

(defonce ^:private system-state (atom nil))

;; The Integrant config the running system was built from. Kept beside the
;; system because introspection tools need both: the dashboard's Config Editor
;; renders the component configs, and read them only from
;; `integrant.repl.state/config` — which a `(go)` fills and `wagoe.main` does
;; not, so every non-REPL start showed "No config available" (BOU-508).
(defonce ^:private started-config-state (atom nil))

(declare stop!)

(defn start!
  "Start the system from `ig-cfg` and remember it, halting any running one.

   Takes the Integrant config rather than building it. Which components an
   application runs is the application's decision — this used to resolve
   `wagoe.config/ig-config` at runtime, so a library reached into the
   composition root of whatever project happened to be on the classpath
   (BOU-306).

   Example:
     (start! (wagoe.system-config/ig-config (wagoe.config/load-config)))"
  [ig-cfg]
  (when @system-state
    (log/warn "System already started, halting existing system first")
    (stop!))
  (log/info "Starting Wagoe system")
  (let [system (ig/init ig-cfg)]
    (reset! system-state system)
    (reset! started-config-state ig-cfg)
    (log/info "Wagoe system started successfully")
    system))

(defn stop!
  "Stop the running system.
   
   Returns:
     nil
   
   Example:
     (stop!)"
  []
  (when-let [system @system-state]
    (log/info "Stopping Wagoe system")
    (ig/halt! system)
    (reset! system-state nil)
    (reset! started-config-state nil)
    (log/info "Wagoe system stopped"))
  nil)

(defn restart!
  "Restart the system from `ig-cfg` (stop then start).

   Takes the config for the same reason `start!` does.

   Example:
     (restart! (wagoe.system-config/ig-config (wagoe.config/load-config)))"
  [ig-cfg]
  (stop!)
  (start! ig-cfg))

(defn system
  "The running system map, or nil when nothing was started through `start!`.

   Introspection tools read `integrant.repl.state/system`, which only a REPL
   `(go)` fills. A server started by `wagoe.main` is just as running and just
   as worth inspecting, so this is where that answer lives (BOU-400)."
  []
  @system-state)

(defn started-config
  "The Integrant config the running system was built from, or nil.

   The companion to `system`, for the same reason: a tool that wants to show
   what the application is configured to run should not have to have been
   started from a REPL to find out (BOU-508)."
  []
  @started-config-state)

;; =============================================================================
;; Data export and retention
;; =============================================================================

;; :contributed is what modules contribute under :data-export / :retention.
(defmethod ig/init-key :wagoe/data-export
  [_ {:keys [contributed]}]
  (log/info "Data export: exporters" {:exporters (vec (sort (keys contributed)))})
  (privacy/create-data-export contributed))

;; Returns the job handler map the job registry takes. system-config checked
;; the policies against every module; one missing here belongs to a module this
;; service launch does not run.
(defmethod ig/init-key :wagoe/retention
  [_ {:keys [policies contributed]}]
  (let [plan (privacy/retention-plan! (select-keys policies (keys contributed)) contributed)]
    (privacy/assert-runnable! plan contributed)
    (log/info "Retention: policies" {:policies (update-vals plan str)
                                     :not-run  (vec (remove contributed (keys policies)))})
    {privacy/retention-job-type (privacy/retention-job-handler plan contributed)}))

;; =============================================================================
;; Permission registry
;; =============================================================================

;; :declarations is what every enabled module declares under :authorization.
(defmethod ig/init-key :wagoe/permission-registry
  [_ {:keys [declarations]}]
  (let [registry (authorization/create-registry declarations)]
    (log/info "Permission registry" {:permissions (count (ports.authorization/permissions registry))
                                     :roles       (count (ports.authorization/roles registry))})
    registry))

;; =============================================================================
;; Integrant REPL Setup
;; =============================================================================

(comment
  ;; For use with integrant.repl
  ;; In your user.clj or REPL, set up integrant.repl:
  ;;
  ;; (require '[integrant.repl :as ig-repl])
  ;; (require '[wagoe.config :as config])
  ;; (require '[wagoe.system-config :as sys-config])
  ;; (ig-repl/set-prep! #(sys-config/ig-config (config/load-config)))
  ;; (ig-repl/go)     ; Start system
  ;; (ig-repl/reset)  ; Reload and restart
  ;; (ig-repl/halt)   ; Stop system

  ;; Or use the convenience functions, passing your application's config:
  ;;   (start!   (sys-config/ig-config (config/load-config)))
  ;;   (restart! (sys-config/ig-config (config/load-config)))
  (stop!)

  ;; Check system state
  @system-state

  ...)
