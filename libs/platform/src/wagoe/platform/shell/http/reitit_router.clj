(ns wagoe.platform.shell.http.reitit-router
  "Compiles the application's route data into a Ring handler.

   Modules emit Reitit route data and this namespace hands it to Reitit
   (ADR-037), so what is left here is behaviour rather than translation:
   exception handling, the coercion error shape, the OpenAPI routes, gzip, and
   the interceptor stack each route is decorated with."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.logging :as log]
            [wagoe.core.utils.pii-redaction :as pii]
            [malli.error :as me]
            [muuntaja.core :as m]
            [reitit.coercion.malli :as malli-coercion]
            [reitit.core :as r]
            [reitit.middleware :as middleware]
            [reitit.openapi :as openapi]
            [reitit.ring :as ring]
            [reitit.ring.coercion :as coercion]
            [reitit.ring.middleware.exception :as exception]
            [reitit.ring.middleware.muuntaja :as muuntaja]
            [reitit.ring.middleware.parameters :as parameters]
            [reitit.swagger-ui :as swagger-ui]
            [ring.middleware.cookies :refer [wrap-cookies]]
            [ring.middleware.multipart-params :refer [multipart-params-request]]
            [ring.middleware.content-type :refer [content-type-response]]
            [ring.middleware.not-modified :refer [not-modified-response]]
            [ring.middleware.resource :refer [resource-request]]
            [ring.util.codec :as codec]
            [ring.util.io :as ring-io]
            [ring.util.request :as ring-request]
            [ring.util.response :as ring-response]
            [wagoe.config :as wagoe-config]
            [wagoe.observability.errors.ports :as error-ports]
            [wagoe.platform.core.http.access :as access]
            [wagoe.platform.core.http.errors :as errors]
            [wagoe.platform.core.http.session-cookie :as session-cookie]
            [wagoe.platform.shell.http.flash :as flash]
            [wagoe.platform.shell.http.interceptors :as http-interceptors])
  (:import [java.io ByteArrayInputStream ByteArrayOutputStream]
           [org.apache.commons.fileupload2.core FileUploadException FileUploadSizeException]
           [org.eclipse.jetty.http HttpException]
           [java.security MessageDigest]
           [java.util.regex Matcher]
           [java.util.zip GZIPOutputStream]))

;; =============================================================================
;; Symbol Resolution
;; =============================================================================

(defn- resolve-spec
  "A symbol resolved to its value, or the value itself.

   Handlers no longer come through here — they are vars in the route data, which
   is the point of ADR-037. What remains are interceptor specs and the
   middleware an application can name in its `:wagoe/router` config, both of
   which may still be written as qualified symbols."
  [spec]
  (if (symbol? spec)
    ;; Dereferenced, not the var. `requiring-resolve` hands back a Var, and
    ;; Reitit's IntoMiddleware protocol has no implementation for one — so
    ;; naming middleware by symbol failed with "No implementation of method:
    ;; :into-middleware ... for class: clojure.lang.Var". Nobody had hit it
    ;; because the setting never reached the router at all (BOU-357).
    (wagoe-config/resolve-symbol spec)
    spec))

(defn- resolve-middleware-fns
  "Resolve a vector of middleware specs to functions."
  [specs]
  (mapv resolve-spec (or specs [])))

(defn- resolve-interceptors
  "Resolve vector of interceptor specs to actual interceptor instances.
   
   Interceptor specs can be:
   - Qualified symbols referencing interceptor definitions
   - Functions that return interceptors
   - Interceptor maps directly
   
   Args:
     interceptor-specs - Vector of interceptor specs
     
   Returns:
     Vector of interceptor maps"
  [interceptor-specs]
  (when (seq interceptor-specs)
    (mapv (fn [spec]
            (cond
              ;; Symbol - resolve and call if function
              (symbol? spec)
              (let [resolved (resolve-spec spec)]
                (if (fn? resolved)
                  (resolved)  ; Call function to get interceptor
                  resolved))  ; Already an interceptor map

              ;; Function - call to get interceptor
              (fn? spec)
              (spec)

              ;; Map - assume it's an interceptor
              (map? spec)
              spec

              :else
              (throw (ex-info "Invalid interceptor spec"
                              {:spec spec
                               :type (type spec)}))))
          interceptor-specs)))

(defn- interceptors->middleware
  "Convert vector of HTTP interceptors to a Ring middleware function.
   
   This adapter allows interceptors to be used in Reitit's :middleware chain.
   The middleware function runs the interceptor pipeline and extracts the response.
   
   Args:
     interceptors - Vector of interceptor maps
     system - Observability services map {:logger :metrics-emitter :error-reporter}
     
   Returns:
     Ring middleware function"
  [interceptors system]
  (fn [handler]
    (fn [request]
      ;; Use run-http-interceptors which handles the full pipeline
      (http-interceptors/run-http-interceptors handler interceptors request system))))

;; =============================================================================
;; Route Conversion
;; =============================================================================

;; =============================================================================
;; Router Creation
;; =============================================================================

(defn- field-names-only
  "`{:email [\"invalid\"]}` — which fields, and nothing about why.

   What production returns. `me/humanize` renders the constraints of the schema into
   its messages: an `[:enum \"admin\" \"superuser\" \"internal-auditor\"]` comes back
   as \"should be either admin, superuser or internal-auditor\", so POSTing junk
   to an open endpoint enumerates roles nobody was told about. Bounds and
   regexes go the same way."
  [humanized]
  (when (map? humanized)
    (into {} (map (fn [[k _]] [k ["invalid"]])) humanized)))

(defn- humanize-coercion-errors
  "Field-level messages for a coercion failure — `{:email [\"missing required key\"]}`.

   Built here rather than read off the exception: reitit hands us `:errors`,
   `:schema` and `:value`, and `:errors` carries schema fragments. Malli turns
   the three into a map keyed by the fields the caller got wrong.

   `dev?` decides how much of the why is returned. The keys are what the caller sent
   either way; the messages describe the schema, and that is ours."
  [data dev?]
  (let [humanized (try
                    (me/humanize (select-keys data [:schema :value :errors]))
                    (catch Throwable _ nil))]
    (or (if dev? humanized (field-names-only humanized))
        {})))

(defn- coercion-error-response
  "400 for a request the client got wrong, naming the fields.

   Which fields went wrong is what the caller sent. Why they are wrong is the schema
   talking, so the full message is dev-only — the same gate the WGE block uses."
  [system e request]
  (let [dev  (http-interceptors/dev-error-info system e)
        ;; This response never reaches the interceptor stack — it is produced
        ;; outside it — so the correlation header every other response carries
        ;; has to be set here. Without it a client reporting "your API 400s me"
        ;; has no id to hand to whoever reads the log.
        cid  (or (get-in request [:headers "x-correlation-id"])
                 (str (java.util.UUID/randomUUID)))
        details (humanize-coercion-errors (ex-data e) (some? dev))]
    (errors/response 400 :validation-error "Request validation failed"
                     {:details details :correlation-id cid :dev dev})))

(defn- body-too-large?
  "Whether reading the body hit the server's size limit. Jetty finds a chunked
   body too large only mid-read, inside a decoder (BOU-644)."
  [e]
  (some #(and (instance? HttpException %) (= 413 (.getCode ^HttpException %)))
        (take-while some? (iterate ex-cause e))))

(defn- malformed-body-response
  "400 for a body that does not parse as the Content-Type it claims, 413 for
   one the server stopped reading."
  [e request]
  (let [cid (or (get-in request [:headers "x-correlation-id"])
                (str (java.util.UUID/randomUUID)))]
    (if (body-too-large? e)
      (errors/response 413 :validation-error "Request body too large" {:correlation-id cid})
      (errors/response 400 :malformed-request
                       (str "Malformed " (or (:format (ex-data e)) "request") " body")
                       {:correlation-id cid}))))

(defn- server-error-response
  "A 500 that says nothing but the correlation id. What went wrong goes to the
   log, under that id (BOU-592)."
  [correlation-id]
  (errors/response 500 :internal-error "Internal Server Error"
                   {:correlation-id correlation-id}))

(def ^:private typed-error-interceptors
  "Logged at its status's level, and a 5xx reported (BOU-714), without the
   received/completed lines."
  [http-interceptors/http-correlation-header
   (select-keys http-interceptors/http-request-logging [:name :error])
   (select-keys http-interceptors/http-error-reporting [:name :error])
   http-interceptors/http-error-handler])

(defn- typed-error-response
  "The response the interceptor stack gives a typed ex-info, for one thrown
   where that stack cannot catch it."
  [system e request]
  (http-interceptors/run-http-interceptors
   (fn [_] (throw e))
   typed-error-interceptors
   request system))

(defn- create-exception-middleware
  "Reitit exception middleware, placed between response formatting and request
   decoding.

   Position is the whole point, and it was wrong twice over. Reitit applies a
   `:middleware` vector first-to-outermost, and this sat last — inside
   `coerce-request` — so a request that failed coercion threw past every handler
   and the app answered 500 to a malformed request (BOU-321).

   Outermost would fix that and break something else: outside
   `format-response`, an error body can only be a pre-encoded string, and a
   client asking for transit or EDN would get JSON it cannot read. Sitting just
   inside `format-response` catches request decoding and coercion while its map
   bodies are still negotiated like any other response.

   The typed errors the framework raises are handled by the interceptor stack
   closer to the handler. One thrown outside it, by route middleware, is mapped
   here by that same stack's error handler (BOU-659)."
  [config]
  (let [system (or (:system config) {})
        fail (fn [e request msg]
               (let [cid (access/correlation-id request (str (random-uuid)))]
                 ;; Not the throwable: reitit puts the whole Ring request in
                 ;; the ex-data of a coercion failure — headers, cookies,
                 ;; the match tree — and logging it writes the Authorization
                 ;; header of the caller into the log on every occurrence.
                 (log/error msg
                            {:uri            (pii/redact-uri (:uri request))
                             :method         (some-> (:request-method request) name)
                             :correlation-id cid
                             :exception      (some-> ^Throwable e class .getName)
                             :message        (errors/typed-message e)})
                 (server-error-response cid)))]
    (exception/create-exception-middleware
     (merge
      exception/default-handlers
      {:reitit.coercion/request-coercion
       (fn [e request] (coercion-error-response system e request))

       ;; Reitit's own answer is text/plain.
       :muuntaja/decode
       (fn [e request] (malformed-body-response e request))

       ;; A response that does not match its own schema is a bug in the app, not
       ;; in the request: generic 500, details in the log only.
       :reitit.coercion/response-coercion
       (fn [e request]
         (fail e request "Response coercion failed"))

       ::exception/default
       (fn [e request]
         (if (:type (ex-data e))
           (typed-error-response system e request)
           (fail e request "Unhandled exception at the HTTP boundary")))}))))

(defn- web-error-pages
  "Shows a browser the error bodies answered outside the interceptor stack,
   by an exception handler or by middleware, as a page: inside
   `format-response`, where they are still maps. The stack's own
   `http-web-error-pages` renders the rest, with the signed-in user."
  [config]
  (let [system (:system config)]
    (fn [handler]
      (fn [request]
        (http-interceptors/web-error-page system request (handler request))))))

(def ^:private require-authentication
  "Refuses a request without a `:user`, unless the endpoint is `:public true`.

   Compiled per endpoint from its merged route data, so `:public` may sit on
   the method, the path or a parent route (BOU-568)."
  {:name    ::require-authentication
   :compile (fn [data _opts]
              (when-not (access/public? data)
                (fn [handler]
                  (fn [request]
                    (if (:user request)
                      (handler request)
                      (access/unauthorized-response
                       "Authentication required" request
                       (access/correlation-id request (str (random-uuid)))))))))})

(def ^:private default-multipart-limits
  "Without them any signed-in caller could spool files of any size to disk
   (BOU-641). Size is per part, count is of all parts, fields included;
   `nil` lifts a limit, as in Ring."
  {:max-file-size  (* 10 1024 1024)
   :max-file-count 100})

(defn- limit-exceeded?
  "Whether a failed decode hit a limit rather than a malformed body; Ring's
   own error handler answers 413 for both."
  [e]
  (or (body-too-large? e)
      (some #(or (instance? FileUploadSizeException %)
                 (contains? (ex-data %) :max-file-count))
            (take-while some? (iterate ex-cause e)))))

(defn- with-request-store
  "Call `(f store)` with a temp-file store that records each file before it
   writes to it, then delete them all: when the request ends, refused or not,
   rather than an hour later. Ring's store created the file first and an
   over-size part threw mid-copy, unrecorded (BOU-1087)."
  [f]
  (let [made  (atom [])
        store (fn [{:keys [stream] :as item}]
                (let [file (java.io.File/createTempFile "ring-multipart-" nil)]
                  (swap! made conj file)
                  (io/copy stream file)
                  (-> (select-keys item [:filename :content-type])
                      (assoc :tempfile file :size (.length file)))))]
    (try
      (f store)
      (finally
        (doseq [^java.io.File file @made]
          (.delete file))))))

(defn- multipart-params
  "Decodes multipart bodies, which Reitit does only for routes declaring
   `:parameters :multipart` (BOU-638). Those are skipped, not parsed twice.
   So are `:public` routes: the authentication guard does not cover them.
   A route's `:multipart-limits` narrow or lift the router's (BOU-1087). Temp
   files last as long as the request: a handler reads its file before it
   returns, not from a future it leaves behind."
  [router-limits]
  (let [refuse (fn [limits request e]
                 (let [id (access/correlation-id request (str (random-uuid)))]
                   (if (limit-exceeded? e)
                     (errors/response 413 :validation-error "Upload exceeds the multipart limits"
                                      {:details        (select-keys limits [:max-file-size :max-file-count])
                                       :correlation-id id})
                     (errors/response 400 :validation-error "Malformed multipart body"
                                      {:correlation-id id}))))]
    {:name    ::multipart-params
     :compile (fn [data _opts]
                (when-not (or (access/public? data)
                              (get-in data [:parameters :multipart]))
                  (let [limits (merge default-multipart-limits router-limits (:multipart-limits data))]
                    (fn [handler]
                      (fn [request]
                        (with-request-store
                          (fn [store]
                            (let [decoded (try (multipart-params-request request (assoc limits :store store))
                                               (catch FileUploadException e e)
                                               (catch clojure.lang.ExceptionInfo e e)
                                               (catch RuntimeException e
                                                 (if (body-too-large? e) e (throw e))))]
                              (if (instance? Throwable decoded)
                                (refuse limits request decoded)
                                (handler decoded))))))))))}))

(defn- reset-error-context
  "Outermost, so a report from route middleware, outside the interceptor stack,
   carries nothing of the thread's previous request either (BOU-843), and the
   idle thread keeps nothing of this one (BOU-848)."
  [config]
  (let [error-reporter (get-in config [:system :error-reporter])]
    (fn [handler]
      (if error-reporter
        (fn [request]
          ;; For a context that implements only IErrorContextReset (BOU-843).
          (error-ports/reset-context! error-reporter)
          (error-ports/with-clean-context
            error-reporter
            #(handler (assoc request ::http-interceptors/error-context-reset true))))
        handler))))

(defn- create-default-middleware
  "Create default middleware stack for Reitit router.

  `:authentication` in `config`, when present, is `{:middleware [..]}`: what
  sets `:user`, followed by the default-deny guard, then `:authorization`,
  a vector of middleware deciding what that user may do. All run before the body
  is decoded and coerced, so an anonymous caller is told 401 rather than
  what was wrong with a body it may not send.

  Returns:
    Vector of middleware for Reitit router"
  [config]
  (let [authentication (:authentication config)]
    (-> [(reset-error-context config)
         ;; Query params & form params
         parameters/parameters-middleware
         ;; Content negotiation
         muuntaja/format-negotiate-middleware
         ;; Encoding response body
         muuntaja/format-response-middleware
         (web-error-pages config)
         ;; Exception handling — after response formatting so its bodies are
         ;; negotiated, before request decoding and coercion so their failures are
         ;; caught rather than thrown past everything.
         (create-exception-middleware config)]
        (into (:middleware authentication))
        (into (when authentication [require-authentication]))
        ;; After the guard, so it only ever sees a signed-in caller.
        (into (:authorization config))
        (into [;; Decoding request body — multipart after authentication, so
               ;; an anonymous caller cannot make the server spool an upload
               (multipart-params (:multipart config))
               muuntaja/format-request-middleware
               ;; Coercing request parameters
               coercion/coerce-request-middleware
               ;; Coercing response bodies
               coercion/coerce-response-middleware]))))

;; =============================================================================
;; Route conflicts
;; =============================================================================

(defn- parameter-segment?
  "Whether a path segment is a parameter (`:id`) or a catch-all (`*rest`)."
  [seg]
  (boolean (re-matches #"[:*].*" seg)))

(defn- decided-by-precedence?
  "Whether Reitit resolves this pair deterministically, so it is safe to keep.

   True for the shape every REST router has: a literal segment beside a
   parameter in the same position, like `/web/users/new` and `/web/users/:id`.
   Reitit matches the literal first, always, so which handler runs is not in
   question — the pair is reported only because the paths overlap.

   False when no position pits a literal against a parameter — `/users/:id`
   and `/users/:uid` are the same route written twice, and which one answers
   depends on the order they happened to be concatenated in. That is the case
   worth failing a boot over.

   One such position is enough, and it need not be the last (BOU-392). Reitit
   walks the path a segment at a time and takes the literal branch before the
   parameter one, so `/web/admin/search/:index-id` and `/web/admin/:entity/:id`
   are settled at `search` — that the fourth segments are then two differently
   named parameters cannot reintroduce a choice Reitit has already made. The
   earlier reading asked every segment to be equal-or-literal-beside-parameter,
   which failed that pair and stopped any application running both the admin
   and the search module from booting at all.

   Catch-alls are never treated as decided, wherever they sit: `*path`
   swallows everything below it, so a literal earlier in the path settles
   which branch is entered without settling how much of the request it eats."
  [path-a path-b]
  (let [a (str/split path-a #"/")
        b (str/split path-b #"/")]
    (and (= (count a) (count b))
         (not-any? #(str/starts-with? % "*") (concat a b))
         (boolean
          (some (fn [[x y]]
                  ;; Exactly one side parameterised — the literal wins here,
                  ;; and with it the pair.
                  (and (not= x y)
                       (not= (parameter-segment? x) (parameter-segment? y))))
                (map vector a b))))))

(defn- report-ambiguous-routes
  "Reitit's `:conflicts` handler: throw on pairs precedence does not decide.

   Conflict detection was off entirely — `:conflicts nil` — so two routes that
   could both match a request built a router without complaint and the first
   one silently won (BOU-356). Turning it on wholesale was not an option
   either: the live route table has six overlapping pairs, all of them the
   literal-beside-parameter shape that works correctly, and Reitit's per-route
   `:conflicting true` opt-out has to be set on *both* sides of a pair — which
   would exempt those routes from detection against everything else too.

   So the decision is made here, by shape, and no route has to opt out."
  [conflicts]
  (when-let [ambiguous (seq (for [[route others] conflicts
                                  other others
                                  :let  [a (first route) b (first other)]
                                  :when (not (decided-by-precedence? a b))]
                              [a b]))]
    (throw (ex-info
            (str "Routes that can both match the same request:\n"
                 (str/join "\n" (map (fn [[a b]] (str "  " a "\n  " b)) ambiguous))
                 "\n\nWhich one answers depends on the order the route table was\n"
                 "assembled, which is not something to rely on. Give them distinct\n"
                 "paths, or merge them into one route.")
            {:type   :wagoe/ambiguous-routes
             :routes (mapv (fn [[a b]] {:a a :b b}) ambiguous)}))))

(def ^:private coercions
  "The coercion implementations an application may name in `:wagoe/router`.

   One entry, and that is the honest size of it: Malli is the framework's
   validation vocabulary everywhere else, and a `:spec` entry here would
   promise a second implementation nobody maintains — the shape ADR-037
   removed from routing. The map exists so `:coercion :malli` in a config file
   means something and `:coercion :sepc` says so."
  {:malli malli-coercion/coercion})

(defn- resolve-coercion
  "The coercion for `v`: a name from `coercions`, an instance, or nil.

   `:coercion :malli` sat in every generated config.edn and reached nothing —
   the router built its own options and this component was passed as a
   protocol receiver that ADR-037 then deleted. Making it live means a wrong
   value has to fail rather than be ignored (BOU-357)."
  [v]
  (cond
    (nil? v)         (:malli coercions)
    (keyword? v)     (or (get coercions v)
                         (throw (ex-info
                                 (str "Unknown :coercion " v ". Supported: "
                                      (str/join ", " (sort (keys coercions))) ".")
                                 {:type       :configuration-error
                                  :key        :coercion
                                  :value      v
                                  :supported  (vec (sort (keys coercions)))})))
    :else            v))

(defn- route-interceptors
  "Middleware running an endpoint's interceptors: the framework's default
   stack — security headers, CSRF, rate limiting, metrics, error handling —
   then the route's `:interceptors`, unless it says `:skip-interceptors?`, as
   the health checks do.

   Compiled from the merged route data, so both may sit on the method, the
   path or a parent route; Reitit concatenates `:interceptors` parent first,
   leaving a method's own closest to the handler (BOU-642)."
  [system]
  {:name    ::route-interceptors
   :compile (fn [{:keys [interceptors skip-interceptors?]} _opts]
              (let [own (or (resolve-interceptors interceptors) [])
                    all (if skip-interceptors?
                          own
                          (into (vec http-interceptors/default-http-interceptors) own))]
                (when (seq all)
                  (interceptors->middleware all system))))})

;; =============================================================================
;; OpenAPI Documentation Routes
;; =============================================================================

(def ^:private swagger-schema-keys
  "Swagger 2.0 keys that sit on a parameter and belong under `:schema` in 3.x."
  #{:type :format :items :enum :default :minimum :maximum :exclusiveMinimum
    :exclusiveMaximum :minLength :maxLength :pattern :minItems :maxItems
    :uniqueItems :multipleOf})

(def ^:private swagger-array-styles
  "A 2.0 query array's `:collectionFormat` as 3.x `:style`/`:explode`. 2.0
   defaults to csv, 3.x to exploded, so the default has to be spelled out."
  {"csv"   {:style "form" :explode false}
   "ssv"   {:style "spaceDelimited" :explode false}
   "pipes" {:style "pipeDelimited" :explode false}
   "multi" {:style "form" :explode true}})

(defn- swagger-schema
  "The schema keys of a 2.0 parameter or header. 2.0's boolean
   exclusiveMinimum/Maximum are the bound itself in 3.1."
  [p]
  (let [exclusive (fn [s k bound]
                    (cond
                      (and (true? (get s k)) (contains? s bound))
                      (-> s (assoc k (get s bound)) (dissoc bound))
                      (boolean? (get s k)) (dissoc s k)
                      :else s))]
    (-> (select-keys p swagger-schema-keys)
        (exclusive :exclusiveMinimum :minimum)
        (exclusive :exclusiveMaximum :maximum))))

(defn- swagger-parameter->openapi
  "A 2.0 parameter, or response header, as 3.x."
  [p]
  (let [schema (swagger-schema p)
        style  (when (and (= "query" (:in p)) (= "array" (:type p)))
                 (swagger-array-styles (:collectionFormat p "csv")))]
    (cond-> (apply dissoc p :collectionFormat swagger-schema-keys)
      (seq schema) (assoc :schema schema)
      style        (merge style))))

(defn- swagger->openapi
  "Swagger 2.0 route docs as OpenAPI 3.x: parameters and responses. Body and
   formData parameters are not 3.x parameters and are dropped."
  [{:keys [parameters responses] :as swagger}]
  (let [kept (remove (comp #{"body" "formData"} :in) parameters)]
    (cond-> (dissoc swagger :parameters :responses :consumes :produces)
      (seq kept)
      (assoc :parameters (mapv swagger-parameter->openapi kept))
      responses
      (assoc :responses (update-vals responses
                                     (fn [{:keys [schema headers] :as response}]
                                       (cond-> (dissoc response :schema)
                                         schema  (assoc :content {"application/json" {:schema schema}})
                                         headers (assoc :headers (update-vals headers swagger-parameter->openapi)))))))))

(defn- translate-swagger
  "Route data with `:swagger` docs moved to `:openapi`, so routes written for
   the 2.0 docs keep their parameter inputs. An `:openapi` the route already
   has wins. Method data needs no walk here: reitit.ring runs `:expand` on
   each method too."
  [data]
  (if-let [swagger (and (map? data) (:swagger data))]
    (-> (dissoc data :swagger)
        (assoc :openapi (merge (swagger->openapi swagger) (:openapi data))))
    data))

(defn- create-router-options
  "Create Reitit router options from config.
   
   Args:
     config - Router configuration map with keys:
              :middleware - Additional middleware vector (symbols resolved)
              :coercion - Coercion configuration (defaults to Malli)
              :muuntaja - Muuntaja configuration (defaults to json/edn/transit)
              :conflicts - Conflict handler (defaults to report-ambiguous-routes)
              :multipart - Upload limits, see `default-multipart-limits`
              
   Returns:
     Map of Reitit router options"
  [config]
  (let [default-middleware (create-default-middleware config)
        custom-middleware (resolve-middleware-fns (:middleware config))
        all-middleware (into default-middleware custom-middleware)]
    {:data {:coercion (resolve-coercion (:coercion config))
            :muuntaja (or (:muuntaja config) m/instance)
            :middleware all-middleware}
     ;; On by default since BOU-356. `/users/new` beside `/users/:id` is
     ;; allowed — Reitit matches the literal first — while two routes neither
     ;; precedence nor anything else decides between fail the boot.
     :conflicts (get config :conflicts report-ambiguous-routes)
     ;; Innermost, after the route's own middleware: interceptors see a fully
     ;; prepared request (session, body, coercions) (BOU-331).
     ::middleware/transform #(conj % (route-interceptors (:system config)))
     ;; The OPTIONS Reitit adds to every path inherits the path's data; without
     ;; this a preflight would run its interceptors and the default stack.
     ::ring/default-options-endpoint (assoc ring/default-options-endpoint
                                            :skip-interceptors? true
                                            :interceptors ^:replace [])}))

(defn- create-default-handler
  "Create default handler for routes not matched by router.
  
  Returns:
    Ring handler function"
  [system]
  (let [answer (fn [status type message]
                 ;; Outside muuntaja, so the body goes out already encoded.
                 (fn [request]
                   (let [response (http-interceptors/web-error-page
                                   system request
                                   (errors/response status type message
                                                    {:correlation-id (access/correlation-id request (str (random-uuid)))}))]
                     (cond-> response
                       (map? (:body response))
                       (-> (update :body json/generate-string)
                           (assoc-in [:headers "Content-Type"] "application/json"))))))]
    (ring/create-default-handler
     {:not-found          (answer 404 :not-found "The requested resource was not found")
      :method-not-allowed (answer 405 :method-not-allowed "The HTTP method is not allowed for this resource")
      :not-acceptable     (answer 406 :not-acceptable "The requested content type is not supported")})))

(defn- create-openapi-routes
  "The OpenAPI 3.1 document at /openapi.json and Swagger UI at /api-docs/.

   /swagger.json serves the same document until 2.0, so a
   client pointed at it keeps working.

   `docs-data` is the document's top level (`:info`, `:tags`), from
   `:swagger-data` in the router config."
  [docs-data]
  (let [document {:get {:no-doc true
                        :public true
                        :skip-interceptors? true
                        ;; reitit 0.11 emits 3.2.0 unless told; clients were promised 3.1 (BOU-462)
                        :openapi (merge {:openapi "3.1.0"} docs-data)
                        :handler (openapi/create-openapi-handler)}}]
    [["/openapi.json" document]
     ["/swagger.json" document]
     ["/api-docs/*"
      {:get {:no-doc true
             :public true
             :skip-interceptors? true
             :handler (swagger-ui/create-swagger-ui-handler
                       {:url "/openapi.json"
                        :config {:validatorUrl nil}})}}]]))

;; =============================================================================
;; Gzip Compression Middleware
;; =============================================================================

(defn- accepts-gzip?
  "Returns true when the client advertises gzip support via Accept-Encoding."
  [request]
  (str/includes? (get-in request [:headers "accept-encoding"] "") "gzip"))

(defn- gzip-body
  "Compress a byte-array or String body using gzip.
   Returns a ByteArrayInputStream wrapping the compressed bytes."
  [body]
  (let [out     (ByteArrayOutputStream.)
        bytes   (cond
                  (string? body) (.getBytes ^String body "UTF-8")
                  (bytes? body)  body
                  :else          nil)]
    (when bytes
      (with-open [gzip (GZIPOutputStream. out)]
        (.write gzip ^bytes bytes))
      (ByteArrayInputStream. (.toByteArray out)))))

(defn- wrap-gzip
  "Gzip-compress responses for clients that send Accept-Encoding: gzip.
   Only compresses String or byte-array bodies; other body types pass through."
  [handler]
  (fn [request]
    (let [response (handler request)]
      (if (and response (accepts-gzip? request))
        (if-let [compressed (gzip-body (:body response))]
          (-> response
              (assoc :body compressed)
              (assoc-in [:headers "Content-Encoding"] "gzip")
              (assoc-in [:headers "Vary"] "Accept-Encoding"))
          response)
        response))))

;; =============================================================================
;; Static Asset Caching Middleware
;; =============================================================================

(defn- asset-request?
  "GET/HEAD for a URI with a file extension — the only shape a classpath asset
   can have. Checked before the classloader, so a resource lookup does not
   precede every API call too."
  [request]
  (and (contains? #{:get :head} (:request-method request))
       (str/includes? (or (:uri request) "") ".")))

(defn- digest-stream
  "SHA-256 of everything `in` yields, read in chunks and never held whole.

   Truncated to 16 bytes: this is a cache validator, not a signature. Collisions
   only matter to an attacker who can already write the assets."
  [^java.io.InputStream in]
  (let [md  (MessageDigest/getInstance "SHA-256")
        buf (byte-array 8192)]
    (loop []
      (let [n (.read in buf)]
        (when (pos? n)
          (.update md buf 0 n)
          (recur))))
    (->> (.digest md) (take 16) (map #(format "%02x" (bit-and % 0xff))) (apply str))))

(def ^:private max-cached-digests
  "Ceiling on `packaged-digests`, which is filled from request paths.

   The key is derived the way ring derives it, so the spellings of one asset
   collapse to one entry — but a bound is what makes the size independent of
   anything a caller sends, rather than dependent on having anticipated every
   alias. An application serves tens of assets; past this the map is dropped and
   refills, so the worst case is the hashing cost from before it was cached."
  512)

(def ^:private packaged-digests
  "Digests of resources that cannot change while the process runs.

   A jar entry is fixed once the archive is open, so hashing it again can only
   give the same answer, and a revalidation would otherwise re-read the whole
   asset to answer a 304 that carries no body. Directory-backed resources are
   deliberately absent: those are the ones a developer edits under a running
   server, and a remembered digest there would serve the staleness this whole
   change is about."
  (atom {}))

(defn- remember-digest!
  [path digest]
  (swap! packaged-digests
         (fn [m] (assoc (if (>= (count m) max-cached-digests) {} m) path digest)))
  digest)

(defn- cache-headers
  "Mark a static asset cacheable, with a digest of its bytes as the validator.

   `no-cache` means \"store it, but ask before reusing it\" — not \"do not
   store\". With a validator the ask is a 304 carrying no body, so the bytes
   travel once. A path alone gets no lifetime: `app.css` changes meaning under
   a fixed name. Nor is size-and-mtime the validator — a rebuild producing a
   same-length file in the same second would keep serving the old asset.

   A URL whose `?v=` equals the digest names its content, so it is kept for
   good (BOU-391). `private`: a CDN that ignores the query string would
   otherwise pin one version under every `v`.

   Nothing is held in memory whole. A file is hashed by streaming it, leaving
   ring's own body to be streamed out in turn. Hashing a jar entry consumes the
   stream, so `reopen` repeats the lookup that produced this response — rather
   than rebuilding a path, which would mean re-deriving ring's decoding and
   traversal rules."
  [response path reopen version]
  (let [body    (:body response)
        headers (fn [r d]
                  (-> r
                      (assoc-in [:headers "Cache-Control"]
                                (if (= version d) "private, max-age=31536000, immutable" "no-cache"))
                      (assoc-in [:headers "ETag"] (str "\"" d "\""))))]
    (cond
      (instance? java.io.File body)
      (headers response (with-open [in (io/input-stream ^java.io.File body)]
                          (digest-stream in)))

      (instance? java.io.InputStream body)
      (if-let [cached (and path (get @packaged-digests path))]
        ;; Nothing to read: ring's stream is the body, and the writer closes it.
        (headers response cached)
        (let [d (with-open [^java.io.InputStream in body] (digest-stream in))]
          ;; No path means no key to remember it under — hash it again next time
          ;; rather than let unrelated resources share an entry.
          (when path (remember-digest! path d))
          (when-let [fresh (:body (reopen))]
            (-> response (assoc :body fresh) (headers d)))))

      :else (assoc-in response [:headers "Cache-Control"] "no-cache"))))

(defn- query-version
  "The `v` a versioned asset URL carries, when it has the shape of a digest."
  [request]
  (some->> (:query-string request) (re-find #"(?:^|&)v=([0-9a-f]{32})(?:&|$)") second))

(defn- asset-version
  "The digest the static handler would send as the ETag of `path`, or nil when
   it serves nothing there: the link is then left as it was. Looked up as that
   handler looks it up, under the same key. A file is keyed by its mtime and
   length too, so a page does not rehash it; a stale guess costs only the
   long lifetime, since the handler compares `v` with the bytes it serves."
  [path]
  (try
    (let [k (codec/url-decode path)]
      (or (get @packaged-digests k)
          (let [body (:body (resource-request {:request-method :get :uri path} "public"))]
            (cond
              (instance? java.io.File body)
              (let [fk [k (.lastModified ^java.io.File body) (.length ^java.io.File body)]]
                (or (get @packaged-digests fk)
                    (remember-digest! fk (with-open [in (io/input-stream ^java.io.File body)] (digest-stream in)))))

              (instance? java.io.InputStream body)
              (remember-digest! k (with-open [^java.io.InputStream in body] (digest-stream in)))))))
    (catch Exception _ nil)))

(def ^:private asset-ref
  "A local asset in a <link> or <script> tag, without a query or fragment.
   Only those two: an asset in a body's own HTML, which a user may have
   written and will save again, keeps its URL."
  #"(<(?:link|script)\b[^>]*?\s(?:href|src)=\")(/(?!/)[^\"?#]+\.(?:css|js|png|svg|ico|webp))\"")

(defn- next-index
  "The first index of `s` at or after `i`, or the length of `html`."
  ^long [^String html ^String s ^long i]
  (let [found (.indexOf html s (int i))]
    (if (neg? found) (.length html) found)))

(defn- replace-asset-refs
  "`(str/replace html asset-ref f)`, but the expression is tried only where a
   <link> or <script> starts: over a whole page it cost 8 to 12% of the time of
   an admin list (BOU-1257)."
  ^String [^String html f]
  (let [end     (.length html)
        matcher ^Matcher (re-matcher asset-ref html)
        sb      (StringBuilder. (+ end 512))]
    ;; html up to `copied` is in sb
    (loop [copied 0
           link   (next-index html "<link" 0)
           script (next-index html "<script" 0)]
      (let [at (min link script)]
        (if (= at end)
          (.toString (.append sb html (int copied) (int end)))
          (let [matched? (.lookingAt (.region matcher (int at) (int end)))
                from     (long (if matched? (.end matcher) (inc at)))]
            (when matched?
              (.append sb html (int copied) (int at))
              (.append sb ^String (f (re-groups matcher))))
            (recur (if matched? from copied)
                   (if (< link from) (next-index html "<link" from) link)
                   (if (< script from) (next-index html "<script" from) script))))))))

(defn- wrap-asset-versions
  "Add `?v=<digest>` to the stylesheets, scripts and icons an HTML page links,
   so a changed asset is a new URL and `cache-headers` may let the browser
   keep it for good (BOU-391). Done here, on the rendered page, so every
   layout gets it and core stays pure."
  [handler]
  (fn [request]
    (let [response (handler request)]
      (if (and (string? (:body response))
               (some-> (ring-response/get-header response "Content-Type") (str/includes? "text/html")))
        (update response :body replace-asset-refs
                (fn [[_ attr path]]
                  (str attr path (some->> (asset-version path) (str "?v=")) "\"")))
        response))))

(defn- without-header
  "Drop a header from a request or response map, whatever casing it was written
   in — ring lower-cases request headers, but nothing guarantees a producer did."
  [m header]
  (update m :headers
          (fn [headers]
            (into {} (remove #(.equalsIgnoreCase ^String (name (key %)) header)) headers))))

(defn- drop-body-for-head
  "A HEAD carries no body. Closed before it is dropped: once a path's digest is
   remembered, a packaged asset's stream is handed through untouched, and
   replacing it with nil is the last reference anything holds — so every HEAD
   would leak a jar entry. A File body is not Closeable and `close!` ignores it."
  [response request]
  (if (= :head (:request-method request))
    (do (ring-io/close! (:body response))
        (assoc response :body nil))
    response))

(defn- typed
  "Content-Type from the extension, as `wrap-content-type` sets it, plus
   nosniff: `resource-request` sets neither, and a script without a type is one
   a browser may refuse (BOU-710). The security headers interceptor does not
   reach these, they answer before the router."
  [response path]
  (let [response (content-type-response response {:uri path})
        t        (get-in response [:headers "Content-Type"])]
    (update response :headers assoc
            "Content-Type" (cond-> t (str/starts-with? t "text/") (str "; charset=utf-8"))
            "X-Content-Type-Options" "nosniff")))

(defn- wrap-static-resources
  "Serve classpath resources from resources/public/, with revalidation headers.

   `resource-request` is called directly rather than through `wrap-resource`,
   which answers `(or resource (handler request))` — a hit returns without ever
   calling what it wraps, so a cache middleware placed outside could not run for
   the only responses it was written for. Setting the headers where the resource
   is produced removes the ordering question instead of answering it (BOU-389)."
  [handler]
  (fn [request]
    (or (when (asset-request? request)
          ;; Looked up as a GET even for a HEAD: ring answers a HEAD with a nil
          ;; body, and the validator is a digest of the body, so a HEAD would
          ;; otherwise carry no ETag while the GET it stands in for does.
          (let [lookup #(resource-request (assoc request :request-method :get) "public")
                ;; The path ring itself resolves, derived the way ring derives
                ;; it, so every spelling of one asset lands on one cache entry:
                ;; `/js/forms.js` and `/js/%66orms.js` are the same resource, and
                ;; an unauthenticated caller can mint encodings without limit.
                ;; A malformed escape throws out of the decoder; no key then,
                ;; which costs a rehash rather than a wrong answer.
                path   (try (codec/url-decode (ring-request/path-info request))
                            (catch Exception _ nil))]
            (some-> (lookup)
                    (typed (or path (:uri request)))
                    (cache-headers path lookup (query-version request))
                    ;; The digest decides, so If-Modified-Since gets no vote.
                    ;; Ring resolves a 304 from whichever validators the request
                    ;; carries, and for If-Modified-Since alone that is mtime —
                    ;; a rebuild leaving mtime untouched would answer 304 with
                    ;; the old bytes, and a browser holding an asset cached
                    ;; before any ETag existed revalidates exactly that way.
                    ;; Stripped from the request rather than dropping
                    ;; Last-Modified from the response, which would also deny a
                    ;; 304 to a client sending both validators, ETag included.
                    (not-modified-response (without-header request "if-modified-since"))
                    (drop-body-for-head request))))
        (handler request))))

;; =============================================================================
;; Compiling routes
;; =============================================================================

(defn compile-routes
  "Reitit route data in, a Ring handler out.

   A plain function rather than a protocol method: `IRouter` had one
   implementation and existed to make the normalized format swappable, and both
   are gone (ADR-037). The Reitit router is attached to the handler's metadata
   so devtools can read the route table without unwrapping middleware."
  [route-specs config]
  (let [;; API docs are on unless :swagger-enabled is false.
        docs-enabled? (get config :swagger-enabled true)
        docs-data (or (:swagger-data config)
                      {:info {:title "Wagoe API"
                              :description "Wagoe Framework REST API"
                              :version "0.1.0"}})
        all-routes (if docs-enabled?
                     (into (create-openapi-routes docs-data) route-specs)
                     route-specs)

        legacy-docs (volatile! false)
        router-opts (assoc (create-router-options config)
                           :expand (fn [arg opts]
                                     (let [data (r/expand arg opts)]
                                       (when (and (map? data) (:swagger data))
                                         (vreset! legacy-docs true))
                                       (translate-swagger data))))
        router (ring/router all-routes router-opts)
        _ (when @legacy-docs
            (log/warn "Routes document with :swagger (Swagger 2.0), which is deprecated and translated"
                      "for now; write :openapi instead. See UPGRADING.md."))

          ;; Create default handler for unmatched routes
        default-handler (create-default-handler (:system config))

          ;; Wrap handler with middlewares (outermost last):
          ;; 1. Cookies middleware - parse and set cookies
          ;; 2. Static resource middleware - asset-shaped GET/HEAD requests only
          ;; 3. Flash - inside the static one, so an asset request cannot use it up
          ;; Query/form params are parsed by reitit's parameters-middleware
          ;; (create-default-middleware) — a global wrap-params here would
          ;; parse them a second time for every request.
        handler (-> (ring/ring-handler router default-handler)
                    (flash/wrap-flash {:secure? (get config :secure-cookies? true)})
                    (wrap-asset-versions)
                    (wrap-gzip)
                    (wrap-static-resources)
                    (wrap-cookies)
                    ;; Which session cookie every reader takes (BOU-1137)
                    (as-> h (fn [request] (h (session-cookie/mark request (:secure-cookies? config))))))]

      ;; Store the Reitit router in metadata so devtools can extract route info
      ;; from the wrapped handler without needing to unwrap middleware layers.
    (with-meta handler {:reitit/router router})))

(comment
  ;; Reitit route data in, Ring handler out.
  (def example-routes
    [["/users"
      {:get  {:handler (fn [_] {:status 200 :body []})
              :summary "List users"
              :parameters {:query [:map
                                   [:limit  {:optional true} :int]
                                   [:offset {:optional true} :int]]}}
       :post {:handler (fn [_] {:status 201 :body {}})
              :summary "Create user"}}]])

  (let [handler (compile-routes example-routes {:middleware []})]
    (handler {:request-method :get :uri "/users"})))
