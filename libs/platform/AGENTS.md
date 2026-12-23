# Platform Library — Development Guide

> For general conventions, testing commands, and architecture patterns, see the [root AGENTS.md](../../AGENTS.md).

## Purpose

Infrastructure layer for HTTP routing/interceptors, database integration, CLI/runtime wiring, and shared platform adapters used by feature modules.

## Key Namespaces

| Namespace | Purpose |
|-----------|---------|
| `wagoe.platform.shell.http.interceptors` | HTTP-specific interceptor pipeline execution |
| `wagoe.platform.shell.interceptors` | Universal cross-cutting interceptors (logging, metrics, error) |
| `wagoe.platform.shell.http.reitit-router` | Compiles module route contributions into the Ring handler |
| `wagoe.platform.ports.http` | `IHttpServer` protocol |

The database, lease and transit namespaces ship in [wagoe-platform-sql](../platform-sql/AGENTS.md)
under the same names; platform depends on it (BOU-871).

---

## HTTP Interceptor Architecture

### Interceptor Shape

Every interceptor is a map with three optional phase functions:

```clojure
{:name   :my-interceptor
 :enter  (fn [context] ...)  ; Process request, modify context
 :leave  (fn [context] ...)  ; Process response, modify context
 :error  (fn [context] ...)} ; Handle exceptions, produce safe response
```

### HTTP Context Model

The context map threaded through all interceptors:

```clojure
{:request        ; Ring request map
 :response       ; Ring response map (built up by handlers/interceptors)
 :route          ; Route metadata from Reitit match
 :path-params    ; Extracted path parameters
 :query-params   ; Extracted query parameters
 :system         ; Observability services {:logger :metrics-emitter :error-reporter}
 :attrs          ; Additional attributes set by interceptors
 :correlation-id ; Unique request ID
 :started-at}    ; Request start timestamp (for latency metrics)
```

### Built-in HTTP Interceptors

From `wagoe.platform.shell.http.interceptors`:

| Interceptor | Phase | What it does |
|-------------|-------|--------------|
| `http-request-logging` | enter + leave | Logs request entry and completion with timing |
| `http-request-metrics` | enter + leave | Collects timing and status code metrics |
| `http-request-tracing` | enter + leave | One span per request on `:wagoe/tracing` (see `libs/observability/AGENTS.md`) |
| `http-web-error-pages` | error | Renders an error page or htmx toast for `/web` callers |
| `http-error-reporting` | error | Captures exceptions to error tracking service |
| `http-correlation-header` | leave | Adds correlation ID to response headers |
| `http-error-handler` | error | Converts `:type` in ex-data to HTTP status codes |
| `(http-security-headers)` | leave | Adds CSP, HSTS, X-Frame-Options, etc.; takes optional header overrides |
| `http-csrf-protection` | enter + leave | Validates CSRF tokens, issues tokens, mints pre-session cookie (see [CSRF Protection](#csrf-protection)) |
| `http-rate-limit-protection` | enter + leave | Config-driven fixed-window rate limiting in the default stack; reads `(:rate-limit system)` + `(:cache system)`. Opt-in (default off). See [Rate Limiting](#rate-limiting) |
| `http-rate-limit(limit, window-ms, cache?)` | enter + leave | Fixed-limit form for explicit per-route use / standalone wiring (Redis or in-process) |

### Universal Cross-Cutting Interceptors

From `wagoe.platform.shell.interceptors`:

| Interceptor | Purpose |
|-------------|---------|
| `context-interceptor` | Adds correlation-id, now timestamp, ensures `:op` present |
| `logging-start` / `logging-complete` / `logging-error` | Operation logging with timing |
| `op-metrics` | Attempt, success/error, failure and latency per op, on `:metrics-emitter`. Built from `metrics-start` / `-complete` / `-error` |
| `error-capture` | Captures exceptions in error reporting system |
| `error-normalize` | Maps error types to HTTP status codes |
| `error-response-converter` | Converts failed contexts into HTTP error responses |
| `effects-dispatch` | Executes side effects from core function results |
| `response-shape-http` | Shapes results into HTTP responses (201 for creates) |
| `response-shape-cli` | Shapes results into CLI format with exit codes |

### Pipeline Templates

```clojure
;; Pre-built pipelines for common scenarios
base-observability-pipeline   ; context, logging, metrics, error-capture
error-handling-pipeline       ; error-normalize, error-response-converter
http-response-pipeline        ; error-handling + response-shape-http
cli-response-pipeline         ; error-handling + response-shape-cli

;; Create custom pipelines
(create-http-pipeline & custom-interceptors)   ; Complete HTTP pipeline
(create-cli-pipeline & custom-interceptors)    ; Complete CLI pipeline
(add-error-handling pipeline)                  ; Add error handling to any pipeline
```

---

## CSRF Protection

`http-csrf-protection` (in the default interceptor stack) protects session-cookie
authenticated, state-changing requests. Pure token functions live in
`wagoe.platform.core.csrf`; the interceptor (shell) does validation, issuance,
and pre-session cookie minting.

### Token model

A token is `base64url(nonce).base64url(HMAC-SHA256(secret, nonce ‖ binding))`, signed
with `mac/hash` and verified in constant time with `mac/verify` (buddy). The `binding`
ties a token to one client so a forged cross-site request cannot produce a match:

- **Authenticated** requests bind to the session (`__Host-session-token` cookie, `session-token`
  when `:secure-cookies?` is off, or `X-Session-Token` header). Read the cookie with
  `wagoe.platform.core.http.session-cookie/token`; the router marks each request with
  `:wagoe/secure-cookies?`.
- **Unauthenticated `/web` flows** (login, register, MFA) bind to a `__Host-csrf-session`
  cookie (`csrf-session` when `:secure-cookies?` is off; `SameSite=Strict`, `HttpOnly`) minted on the page GET and validated on POST.
  On a `:public` endpoint such a token is also accepted beside a session cookie: a
  login page opened from another site renders before the `SameSite=Lax` session
  cookie is sent (BOU-1126).

### What is protected

A state-changing request (POST/PUT/DELETE/PATCH) is validated — **403** on missing or
invalid token — when CSRF is enabled, the path is not exempt, and it is either
session-authenticated or a `/web` route. This includes `/web/admin` and any
session-authenticated `/api` route. **Not** validated: safe methods (GET/HEAD/OPTIONS),
bearer-token requests with no session cookie, `/web` included (not CSRF-vulnerable), and exempt
paths (webhooks/callbacks).

### Configuration

```clojure
;; resources/conf/<env>/config.edn under :active
:wagoe/http
{:security
 {:csrf {:enabled?     true                                  ; OPT-IN: lib default is false
         :secret       #or [#env CSRF_SECRET #env JWT_SECRET] ; defaults to JWT_SECRET
         :exempt-paths ["/api/v1/payments/webhook"]}}}        ; trailing /* = prefix match
```

**Enforcement is opt-in: the library default is `:enabled? false`** so a framework upgrade
can't 403 consumers that don't yet emit tokens. An app turns it on with the block above
(after emitting tokens in its `/web` forms). The secret falls back to `JWT_SECRET`; the
system wiring **fails loud** (throws, app refuses to boot) if enabled with a blank secret,
rather than letting the interceptor fail open. In this repo, dev/prod/acc
set `:enabled? true` explicitly; the test profile ships `:enabled? false` so the broad suite
need not carry tokens (CSRF-specific tests enable it explicitly).

### Emitting tokens in views

The interceptor exposes the token on the request as `:anti-forgery-token` and binds
`csrf/*token*` around handler execution (Hiccup renders to a string synchronously
inside the handler), so views emit it with no per-handler threading:

- **HTMX** — either (a) merge `(csrf/hx-headers)` (0-arity reads `*token*`) onto an
  element's attrs, e.g. `<body>`, so all inherited `hx-*` requests carry the header; or
  (b) rely on the shared `page-layout`'s `<meta name="csrf-token">` + the global
  `htmx:configRequest` listener in `init.js`, which attaches `X-CSRF-Token` to every HTMX
  request (new HTMX actions then need nothing).
- **Plain `<form method=post>`** — splice `(csrf/hidden-field)` (0-arity reads
  `*token*`) as the first child.

Test helper: `support.handler-test-helpers/with-valid-csrf-token` signs a token bound
to a request's session/pre-session binding for CSRF-enabled handler tests.

### Ring consumers (handlers outside the interceptor stack)

`http-csrf-protection` only protects handlers that run **through** the default
interceptor stack. An app that mounts its own routes as a Ring handler **in front of**
the platform handler (matching and serving requests before they reach the interceptor
chain) bypasses CSRF entirely — `csrf/*token*` is never bound (so `hidden-field` /
`<meta>` emit nothing) and POSTs are never validated.

For that case, wrap the bypassing handler with `interceptors/wrap-csrf`, the Ring
form of the interceptor (same binding model, same opt-in/exempt/safe-method rules):

```clojure
(require '[wagoe.platform.shell.http.interceptors :as interceptors])

;; csrf-config is the map read from [:active :wagoe/http :security :csrf],
;; plus :secure-cookies? from :wagoe/settings as the interceptor gets it: it names
;; the pre-session cookie, so both layers must agree (BOU-1127).
(def app-web-handler
  (interceptors/wrap-csrf my-web-routes-handler csrf-config))
```

It returns 403 on a bad/absent token for state-changing requests and binds
`csrf/*token*` around the handler on safe/authenticated requests, so `hidden-field`,
`hx-headers`, and `page-layout`'s `<meta>` work exactly as under the interceptor.
Disabled or secretless config makes it a pass-through.

---

## Flash messages

A response's `:flash` is the next request's `:flash`, so a redirect after an
action can carry its message: `{:success "Saved"}` or
`{:type :success :message "Saved"}`, values a string or a catalogue key; any
other shape is logged and dropped. Pass `(:flash request)` to the page layout
and it renders as a toast. `:secure-cookies?` marks the cookie Secure.
`wagoe.platform.shell.http.flash` keeps it in a `wagoe-flash` cookie rather
than the Ring session, which the platform does not have (`:session` is the user
module's database session). An htmx response that swaps part of the page uses
an out-of-band toast instead (`wagoe.shared.ui.core.toast/with-toast`).

## Route Configuration

### Route Specification Format

Reitit route data — `[path data & children]` — with handlers as vars, so a typo
is a lint error rather than a boot failure (ADR-037). Paths are relative: `/api/v1`
is added when the module's `:api` contribution is mounted.

```clojure
["/users"
 {:get  {:handler    user-http/list-users-handler
         :summary    "List users"
         :tags       ["users"]
         :parameters {:query [:map [:limit {:optional true} :int]]}}
  :post {:handler  user-http/create-user-handler
         :summary  "Create user"
         :tags     ["users"]
         :coercion {:body CreateUserRequest}}}]
```

### Contributing Routes

A module does not build a router — it returns a route contribution, and
`:wagoe/http-handler` compiles every module's together. That is the only path
that attaches the security stack, interceptors, coercion and the OpenAPI docs.

```clojure
(defn my-routes [service config]
  ;; Paths are relative to the mount point: :api is versioned under /api/v1
  ;; and :web is mounted under /web, so do not write the prefix yourself.
  {:api    [["/items" {:get {:handler (list-items service)}}]]
   :web    (web-routes service config)
   :static []})
```

Health checks and the OpenAPI document (`/openapi.json`, UI at `/api-docs/`) are mounted for you.

A contribution may also carry `:nav`, the module's group in the admin sidebar:
`{:orders {:label "Orders" :icon :briefcase :entities [:orders] :items [{:href "/web/orders" :label "Orders" :access :admin}]}}`.
`:entities` claims admin entities for the group. The platform binds the merged
navigation per request (`wagoe.platform.core.http.nav`), so any page in the
shell renders it; `:wagoe/settings :nav-order` orders the groups. The same var
carries the app's `:brand`, from `:wagoe/settings :brand`, else the first
`:shell-brand`; pages read it through `wagoe.shared.ui.core.shell/app-brand`.

### Adding components and middleware to an app module

Discovery builds a scaffolded module's four keys (`:wagoe/<name>`, `-repository`,
`-service`, `-routes`). To add to them, define `ig-config` in the module's
`module_wiring.clj` and return only what you add:

```clojure
(defn ig-config [_settings _ctx]
  {:components {:wagoe/orders-ip-filter {:allow ["10.0.0.0/8"]}
                ;; merged into the scaffold's service, which keeps :repository
                :wagoe/orders-service   {:filter (ig/ref :wagoe/orders-ip-filter)}}
   :http       {:extra-middleware (ig/ref :wagoe/orders-ip-filter)}})
```

- A component the scaffold also builds is merged, your keys winning.
- Wire `:wagoe/<name>` yourself and the module owns its whole graph: no scaffold keys.
- `:extra-middleware` is a middleware fn or a seq of them. Every module may set
  one. They run outermost first: framework modules, then app modules, each group
  sorted by module key, then the handler's own `:extra-middleware`.
- Any other `:http` key is a single slot; two modules setting it fail the boot.
- `:auth {:mfa-required? … :login-redirect …}` hands sign-in hooks, often refs to
  your components, to the user module's `:wagoe/auth-hooks`. One module per hook;
  contributing one without the user module fails the boot. See `libs/user/AGENTS.md`.
- `:search {index-id definition}` hands search index definitions, or refs to
  components returning them, to `:wagoe/search`. One module per index id;
  contributing one without the search module fails the boot. See `libs/search/AGENTS.md`.

### Authentication is the default

Every route requires a signed-in user (`:user` on the request) unless its
route data says `:public true`. An anonymous caller gets a 401, or a redirect
to `/web/login` for a `/web` page, before the body is decoded (BOU-568).
`:public` may sit on the method or on the path:

```clojure
["/webhooks/stripe" {:post {:handler stripe-webhook :public true}}]  ; one method
["/status"          {:public true :get {:handler status}}]           ; the whole path
```

Mark a route public only when something else is its credential: a login form,
a signed webhook, a token in the path. Roles are still the module's to check;
`wagoe.platform.core.http.access` has `admin?` and the 403 shape.

### Permission registry

ADR-041 §1–2. At boot the platform collects one registry,
`:wagoe/permission-registry` (`wagoe.platform.ports.authorization`), from what
each module declares under `:authorization` in its `ig-config` (a scaffolded
module: a `def authorization` in its wiring namespace):

```clojure
{:permissions {:orders/refund {:label "Refund orders"}}
 :roles       {:orders/manager {:description "Everything in orders"
                                :permissions #{:orders/read :orders/write :orders/refund}}}
 :scopes      {:domain-id {:label "Domain" :entity :domains}}}
```

- Derived, never declared: `<module>/read` and `<module>/write` for every enabled
  module, and `admin.<entity>/read|write` for every admin entity. So are the code
  roles `<module>/viewer` and `<module>/editor` over them; a declared role of the
  same name stands instead.
- The `:wagoe/user :groups :permissions` enum is read in too, until 2.0.
- Two modules declaring one permission, role or differing scope key fail boot.
  So do a role or a route `:permission` naming something outside the registry,
  and a code role outside the admin module holding an `admin.*` permission.
- Every route a module contributes carries `:wagoe/module` in its route data: the module key whose
  contribution it came from.
- `bb scaffold` writes `<module>/viewer`, `/editor` and `/manager`.
- `:wagoe/authorization :mode` decides whether any of it is enforced; see
  Route authorization.

```clojure
(require '[wagoe.platform.ports.authorization :as authz])
(authz/roles (:wagoe/permission-registry (wagoe.platform.shell.system.wiring/system)))
```

### Scopes

ADR-041 §4. `wagoe.platform.core.scope` (pure) and `shell.authorization`.

**The rights contract.** The user module hands over a user's rights as
`[{:permission kw :scope nil-or-{scope-key value} …}]` (extra keys such as
`:group-id` ride along). A value is fixed or a `:user/<name>` source; nil or
`{}` is everywhere. It does not resolve sources or expand.
`(authorization/resolve-rights registry user rights)` resolves them to
`{key #{value}}` per request: source resolver, then the key's `:expand`; a key
resolving to nothing drops the right.

- Declare keys under `:authorization :scopes` (`:label`, optional `:entity`,
  `:schema`, `:sources`, `:expand`) and resolvers under `:scope-sources`
  (`{:user/department {:label … :resolve (fn [user] #{7})}}`). A key's source
  with no resolver fails boot. `:wagoe/user :groups :scope`, a `:map`, is read
  in as keys (`:source :groups-schema`, yielding to a module's) until 2.0.
- Route data `:scope`: absent → only unscoped holders; `{:domain-id :path/domain-id}`
  → the platform checks the parameter (404 outside, 403 when the holder's scope
  has a key the route does not check); `:handler` → any holder, the handler
  filters with `(scope/scope-filter (:wagoe/scopes request) {:domain-id :domain_id})`.
  Any other `:scope` fails boot.
- `scope-filter` takes a column or `(fn [values] honeysql-condition)` per key;
  an unmapped key admits nothing (`[:= 1 0]`), everywhere is `[:= 1 1]`.
- The group service builds its grant scope schema from the registry
  (`core.scope/scope-schema`) when any key is declared.

### Route authorization

ADR-041 §5. `authorization-middleware` in `shell.authorization`, mounted by
`:wagoe/http-handler` after the sign-in guard. Per endpoint, first match wins
(`core.authorization/route-rule`):

1. `:public true`: nothing checked.
2. `:authorization :signed-in`: any signed-in user (profile, MFA, logout, dashboard).
3. `:authorization :self`: the handler checks (the user-management and admin routes).
4. `:permission p`: that permission.
5. `:wagoe/module m`: `<m>/read` for GET and HEAD, `<m>/write` otherwise.
6. Otherwise refused. A platform admin passes everything.

Then the route's `:scope`, as above. Rights come once per request from
`wagoe.platform.ports.authorization/IRights`, which the user module's group
service implements (`:rights` on `:wagoe/http-handler`), and only for a rule
that asks a permission. They stay on the request, unresolved and unfiltered,
as `:wagoe/rights` (under `:report` too; a platform admin's are not read).

- A handler needing more of the caller's rights calls
  `(authorization/request-rights registry rights-source request pred)`: the
  rights whose permission `pred` admits, resolved as `rights-for` does. Taken
  from `:wagoe/rights` when the middleware read them, else read once per call
  (`:self`, `:signed-in`). A platform admin gets `[]`: check
  `access/platform-admin?` first.

- `:wagoe/authorization {:mode :off}` is the 1.x default: nothing mounts.
  `:report` lets everything through and warns once a minute per user, route,
  method and permission what `:enforce` would refuse. `:enforce` refuses: 403
  `:forbidden` (a web caller gets a page, not the login redirect), 404 outside
  the scope. Any other mode fails boot, as does an `:authorization` other than
  `:signed-in` or `:self`.
- Outside `:off`, boot warns with every route no rule covers. `clojure -M:run authz-report`
  (`wagoe.platform.shell.system.authorization-report`, also in a generated app's main) prints
  them without serving, plus each route's rule and permission, in any mode.
- `:report` logs a check that throws once a minute per route, method and exception class.

### Per-Route Interceptors

```clojure
;; Define a custom interceptor. errors = wagoe.platform.core.http.errors,
;; which builds the one JSON error body.
(def require-admin
  {:name :require-admin
   :enter (fn [ctx]
            (if (admin? (get-in ctx [:request :session :user]))
              ctx
              (assoc ctx :response (errors/response 403 :forbidden "Admin role required"))))
   :leave (fn [ctx] ctx)
   :error (fn [ctx _error]
            (assoc ctx :response (errors/response 500 :internal-error "Internal Server Error")))})

;; Apply to specific routes
[["/admin"
  {:post {:handler      handlers/create-resource
          :interceptors [require-admin
                         'audit/log-action
                         (http-rate-limit 10 60000 cache)]
          :summary      "Create admin resource"}}]]
```

---

## Database Integration

Database context and connection pooling ship in wagoe-platform-sql, which platform depends on:

```clojure
;; resources/conf/{env}/config.edn — the one database adapter key under :active
;; (:wagoe/postgresql, :wagoe/mysql, :wagoe/sqlite or :wagoe/h2) becomes :wagoe/db-context
:wagoe/postgresql
{:host     #or [#env POSTGRES_HOST "localhost"]
 :port     #long #or [#env POSTGRES_PORT 5432]
 :dbname   #or [#env POSTGRES_DB "wagoe_dev"]
 :user     #or [#env POSTGRES_USER "postgres"]
 :password #env POSTGRES_PASSWORD
 :pool     {:maximum-pool-size 10}}
```

The `db-context` map is injected into services via Integrant:

```clojure
;; In your module's shell/service.clj
(defrecord MyService [db-context user-repo])

;; db-context has :datasource key for next.jdbc
(next.jdbc/execute! (:datasource db-context) ["SELECT * FROM my_table"])
```

Writing a row by its key: `(db/upsert! ctx :table row [:key-col] {:update-columns [...]})`
updates or inserts, retrying a lost insert race and, outside a transaction, a
deadlock (MySQL 1213). A case-sensitive key on MySQL needs
`(db/ensure-binary-collation! ctx :table :col "VARCHAR(512)" not-null?)`.

---

## CLI Wiring

The platform library manages CLI entry and system wiring via Integrant keys:

```clojure
;; Start the system (use in REPL)
(require '[integrant.repl :as ig-repl])
(ig-repl/go)     ; Start
(ig-repl/reset)  ; Reload and restart
(ig-repl/halt)   ; Stop
```

---

## Error Type → HTTP Status Mapping

Exceptions thrown with `:type` in `ex-data` are automatically converted:

| `:type` | HTTP Status |
|---------|------------|
| `:validation-error` | 400 |
| `:unauthorized` | 401 |
| `:forbidden` | 403 |
| `:not-found` | 404 |
| `:conflict` | 409 |
| `:internal-error` | 500 |

```clojure
;; Always include :type in ex-info calls
(throw (ex-info "User not found"
                {:type :not-found
                 :user-id id}))
```

On a `/web` route a browser sees a page instead of the JSON body, and htmx an
error toast (`HX-Trigger` `showToast`); a caller sending `Accept: application/json`
keeps the body. The page is the `(fn [request error] html)` a module contributes
as `:error-page` under `:http` (the user module's, in the app's layout), else a
bare one. `error` is `{:status :type :message :correlation-id}`.

---

## Rate Limiting

### Default pipeline (config-driven)

`http-rate-limit-protection` runs in the default interceptor stack for every
route. It is **opt-in** — disabled unless configured, so a framework upgrade
cannot start 429-ing existing consumers. Configure per env under
`:wagoe/http`:

```clojure
:wagoe/http
{:rate-limit {:enabled?  true
              :limit     300       ; max requests per window per client
              :window-ms 60000}}   ; window length
;; env overrides: HTTP_RATE_LIMIT, HTTP_RATE_LIMIT_WINDOW_MS
```

The wiring injects the policy and the `:wagoe/cache` into the interceptor
`system` map automatically. **With an active Redis cache the limit is shared
across replicas** (fixed-window counter keyed in Redis). **With no cache it
falls back to a per-process counter — correct on a single node only; across N
replicas the effective global limit is `limit × N`.** The wiring logs a warning
at startup when rate limiting is enabled without a cache. The bundled prod/acc
configs ship rate limiting **disabled**; enable it only together with an active
Redis cache by setting `HTTP_RATE_LIMIT_ENABLED=true` (the config wires that env
var via `#boolean`), so production never silently runs the per-process fallback.

The in-process fallback is **heap-bounded by a hard cap**: the tracked-client map
can never exceed `max-tracked-clients` (10000). Before a *new* client is recorded
at the cap, stale clients (no requests in the window) are swept; if the map is
still full — i.e. every tracked client is in-window — the least-recently-active
client is evicted to make room. So even a sustained stream of fresh client ids
(many remote addresses) cannot grow the state map past the cap
on a long-running node.

The bucket is `user:<id>` for a signed-in request, else `ip:<client ip>`. No
header picks it: an unchecked `x-api-key` once did (BOU-690). A client the proxy
did not name (see below) goes in `unresolved:<proxy address>`: not exempt, and
apart from the named clients behind that proxy.

### Client IP

`wrap-client-ip`, outermost in the handler, sets `:client-ip` on every request.
Read it through `wagoe.platform.core.http.client-ip/request-ip`, never
`:remote-addr` or `X-Forwarded-For` directly. `X-Forwarded-For` is honoured only
when the peer is in `:wagoe/http :trusted-proxies` (CIDRs, default empty); the
client is then the right-most hop that is not a trusted proxy. An invalid CIDR
fails the boot.

When the hop the walk stops at is not an address (`unknown`), `request-ip` is
nil, not the proxy: the proxy's address would put an outside client inside the
proxy's network (BOU-695). Treat nil as "not allowed" wherever you authorise by
address.

Match addresses with `(client-ip/in-network? ip cidr)` and
`(client-ip/in-any? ip cidrs)` rather than a parser of your own. Strings or
parsed values; ports, brackets and zone ids are ignored, IPv4-mapped IPv6 is
IPv4, and anything unparseable (nil included) is false. Parse configured ranges
once with `parse-trusted-proxies` so a typo fails loudly instead of matching
nothing.

### Explicit / per-route form

```clojure
;; With Redis cache (distributed, recommended for production)
(http-rate-limit 100 60000 cache-service)   ; 100 req/min per IP

;; Without cache (in-process fallback, single-node only)
(http-rate-limit 100 60000)

;; Returns 429 Too Many Requests when limit exceeded.
;; Response includes Retry-After + X-RateLimit-* headers.
```

---

## Gotchas

- Ensure interceptor response structures match HTMX target contracts for fragment endpoints.
- Keep exceptions typed (`:type` in `ex-data`) so HTTP error mapping stays deterministic.
- Static resource routes bypass content negotiation — serve from `/public` directory.
- Rate limiting without Redis is per-process only and resets on restart.
- `:virtual-threads? true` on `:wagoe/http` or `:wagoe/rpc` serves requests on virtual threads. Off by default; `:max-virtual-threads` raises Jetty's cap of 200 concurrent requests. See the virtual threads section of `docs/modules/architecture/pages/scaling.adoc`.

---

## Testing

```bash
clojure -M:test:test/pg :platform
clojure -M:test:test/pg :platform --focus-meta :unit
clojure -M:test:test/pg :platform --focus-meta :integration
```

---

## Links

- [Library README](README.md)
- [Root AGENTS Guide](../../AGENTS.md)
