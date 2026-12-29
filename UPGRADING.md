# Upgrading Wagoe

Migration notes for projects built on the Wagoe framework (generated with
`wagoe new` or hand-wired against the published `com.wagoe/*`
artifacts). Steps are ordered by impact; each names the change, the failure
mode you'd see without it, and the fix.

> **Quick check:** after bumping versions, run `wagoe doctor`. Its
> `upgrade-wiring` check names any namespace that moved between releases and
> says where it went. Before deploying, `bb doctor --env prod` also catches
> rate limiting with no active cache (BOU-456).

## 1.4.2 → 1.5.0

### 1. A packaged app starts faster with one word in `build.clj` (BOU-1255)

The jar held only your main namespace compiled, and compiled the modules again
at every start. `wagoe new` now compiles them all; in the shop example a start
went from 3.6 to 1.9 seconds. An existing app has its own `build.clj`: add the
second namespace to `:ns-compile`.

```clojure
(b/compile-clj {:basis      (basis)
                :ns-compile '[myapp.main wagoe.platform.shell.compile-all]
                :class-dir  class-dir})
```

The build loads every namespace under your `:paths`, and those of libraries you
take from a directory or git. So code at the top level of a file runs during the
build: put a script's work in a function. The build names a namespace that does
not load; that one still loads from source when the app needs it. Without the
change your app works as before. The jar grows by about 15%.

### 2. The production image gives the heap 40% of the container's limit (BOU-1258)

That fits in 512 MB. What to do depends on your `Dockerfile`:

- **You build this repository's own `Dockerfile`:** it gave 75%, so a container of
  4 GB goes from a 3 GB heap to 1.6 GB. Set `JAVA_OPTS`, for example
  `-XX:MaxRAMPercentage=75 -XX:+ExitOnOutOfMemoryError` from 2 GB. Java now chooses
  the garbage collector; add `-XX:+UseG1GC` to keep G1 on a small container.
- **`wagoe new` wrote it:** nothing changes, and it ignores `JAVA_OPTS`. To set the
  heap, copy the `ENV JAVA_OPTS` and `ENTRYPOINT` lines from
  `examples/shop/Dockerfile`.

The deployment page has the share for each container size, under "Memory".

## 1.4.1 → 1.4.2

### 1. `bb check:admin` fails where it warned (BOU-1217)

Your admin config keeps booting; the check is stricter. In `admin/users.edn`,
as `wagoe new` or `bb setup` wrote it, set
`:owner wagoe.user.shell.admin-entity/users` and drop what the user module now
says: `:query-overrides`, `:split-table-update`, `:writer`, `:table-name`,
`:soft-delete`, `:hide-fields`, `:readonly-fields`, `:create-redirect-url` and
`:detail-tabs`. Or copy
[the shipped one](libs/tools/resources/wagoe/tools/admin/users.edn). In every
entity, drop each `:type` and `:options` the check names, which the Malli
schema says, and the grouped fields from `:field-order`: the drawer now follows
`:field-groups`. A `[:t key]` label must exist in every locale your app has a
catalogue for, and string labels beside translated ones become keys. Not now? Skip a rule for one entity with a reason, as
`bb guide admin` shows.

### 2. A failed tenant request keeps nothing it wrote (BOU-1248)

A request in a tenant's schema is one transaction. The HTTP interceptors
answered an exception inside it, so it committed: a user who tried again after
an error could store things twice. Now an exception from the handler or its
interceptors, answered with a 4xx or 5xx, rolls back all the request wrote, in
`public` too, and drops its `after-commit!` hooks. The answer stays the same.

Look for code that writes and then throws on purpose, such as a counted
attempt or an audit entry of a refusal. Say so where you write, and the
request commits all its writes:

```clojure
(count-attempt! ctx code)
(wagoe.platform.database/keep-writes!)
(throw (ex-info "Wrong code" {:type :unauthorized}))
```

The user library does this itself when it refuses a sign-in, so its lockout and
audit log stay whole when your handler throws on the refusal.

A handler that returns a response, a 4xx or 5xx included, commits as before. To
undo a part of the request, wrap that part in `wagoe.platform.database/in-savepoint`.

## 1.3.x → 1.4.0

### 1. Dev and CI run PostgreSQL 19 (BOU-1053)

The compose files, the deploy examples and the embedded test binaries move to
PostgreSQL 19; 15 or newer is supported. A database does not move across a
major version by itself. The root compose file now mounts `wagoe_pgdata` at
`/var/lib/postgresql`, where the image keeps its data since 18. The old mount
missed that directory, so the data sat in an unnamed volume. Dump it before
you pull and restore it into `wagoe_pgdata` (use your own `POSTGRES_USER` and
`POSTGRES_DB` if you set them):

```bash
# before the pull: the dump, and the volume that holds the data
docker compose exec -T db pg_dump -U postgres -Fc wagoe_dev > wagoe_dev.dump
old=$(docker inspect wagoe-db -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql"}}{{.Name}}{{end}}{{end}}')
docker compose down && git pull && docker compose up -d --wait db  # no -v: it drops the caches and the old data
docker compose exec -T db pg_restore -U postgres -d wagoe_dev < wagoe_dev.dump
docker volume rm "$old"  # once the restored data checks out
```

`resources/conf/dev/docker-compose.yml` moves from 18. On the old cluster
PostgreSQL 19 refuses to start, so the database moves to a new volume,
`pgdata19`:

```bash
f=resources/conf/dev/docker-compose.yml
# before the pull: the dump, and the volume that holds the data
docker compose -f $f exec -T db pg_dump -U postgres -Fc wagoe_dev > dev.dump
old=$(docker inspect my-app-db -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql"}}{{.Name}}{{end}}{{end}}')
docker compose -f $f down && git pull && docker compose -f $f up -d --wait db
docker compose -f $f exec -T db pg_restore -U postgres -d wagoe_dev < dev.dump
docker volume rm "$old"  # once the restored data checks out
```

`deploy/compose/multi-instance.yml` and `deploy/compose/per-service.yml`
move from 17. Run their steps with the variables each file requires exported
(`POSTGRES_PASSWORD`, `REDIS_PASSWORD`, `JWT_SECRET`, `RPC_SERVICE_KEY`), or
compose refuses to read it. Multi-instance kept its data in `pgdata`, on
which PostgreSQL 19 refuses to start, so it moves to a new volume,
`pgdata19`:

```bash
f=deploy/compose/multi-instance.yml
# before the pull: the dump, and the volume that holds the data
docker compose -f $f exec -T postgres pg_dump -U wagoe -Fc wagoe > multi-instance.dump
old=$(docker inspect $(docker compose -f $f ps -q postgres) -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}')
docker compose -f $f down && git pull && docker compose -f $f up -d --wait postgres
docker compose -f $f exec -T postgres pg_restore -U wagoe -d wagoe < multi-instance.dump
docker volume rm "$old"  # once the restored data checks out
```

Per-service had no volume for its database, so its data sat in an unnamed
one; it now has `pgdata`. The steps are the same, with its own dump file:

```bash
f=deploy/compose/per-service.yml
# before the pull: the dump, and the volume that holds the data
docker compose -f $f exec -T postgres pg_dump -U wagoe -Fc wagoe > per-service.dump
old=$(docker inspect $(docker compose -f $f ps -q postgres) -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}')
docker compose -f $f down && git pull && docker compose -f $f up -d --wait postgres
docker compose -f $f exec -T postgres pg_restore -U wagoe -d wagoe < per-service.dump
docker volume rm "$old"  # once the restored data checks out
```

### 2. Remove jobs deleted before this release (BOU-1112)

Under `:provider :db`, each job deleted before this release left a pending `job_store` row no queue holds and no
retention removes. Delete them once, with the workers stopped so no retry is half-written:

```sql
DELETE FROM job_store
 WHERE status NOT IN ('running', 'completed', 'failed', 'cancelled') AND dead_letter = FALSE
   AND NOT EXISTS (SELECT 1 FROM job_queue q WHERE q.id = job_store.id);
```

### 3. Name the tenant in every call on a tenant-scoped search index (BOU-1114)

An index whose `:filters` include `:tenant-id`, and that is not `:global? true`, now throws a `:validation-error`
for a call without a tenant. Give `search` and `suggest` `:filters {:tenant-id t}` (one tenant or a set), or
`:all-tenants? true` where a platform admin reads every tenant. Give `index-document!` `:filter-values
{:tenant-id t}`, and `reindex!` triples `[entity-id field-values {:filter-values {:tenant-id t}}]`. A custom
search store needs `ISearchStoreTenantDeletion` for `remove-tenant-document!`.

## 1.2.x → 1.3.0

### 1. `/metrics` moved off the app port (BOU-1094)

The `:prometheus` metrics provider served `/metrics` on the app's own port,
where anyone could read it. It now serves `:path` (`/metrics`) on its own
`:port`, bound to `:host` (`127.0.0.1`), and without `:port` nothing serves it:
your scraper gets a 404 on the app port. Set a port, and a `:host` if the
scraper is on another machine:

```clojure
:wagoe/metrics {:provider :prometheus :port 9090 :path "/metrics"}
```

### 2. An unknown observability `:provider` refuses to boot (BOU-1094, BOU-1095)

`:wagoe/logging`, `:wagoe/metrics`, `:wagoe/tracing` and
`:wagoe/error-reporting` booted as `:no-op` on a provider they did not know.
Outside dev, test and local that refuses to boot now; there it still warns and
falls back. Name a real provider
on each, or leave the key out. The reference app's prod and acc configs named
none for logging and ran the no-op logger: if yours started from them, set
`:provider :slf4j` on `:wagoe/logging`.

### 3. Short and example secrets refuse to boot (BOU-1014, BOU-1021, BOU-1049)

`CSRF_SECRET`, the webhook encryption key, the OIDC `:state-secret`, the
storage `:signing-secret` and the push `:callback-secret` took any value. Each
is refused at boot when set and under 32 characters, and outside dev, test and
local when it is a published example, as `JWT_SECRET` and the RPC service key
are. The example files ship them empty now. Make each one with
`openssl rand -base64 32`.

### 4. One account per tenant (BOU-995)

An email is unique within a tenant, not across them; the migration copies each
profile's tenant onto `auth_users` and replaces the email key on PostgreSQL.
Creating a user whose email another tenant has now creates a second account.
Sign-in on a tenant's URL opens that tenant's account. Elsewhere, if email and
password open accounts in several tenants, the form lists them and the API
answers 409 with `tenants`: send the one chosen as `tenantId`. An account of no
tenant, a platform admin's, signs in where the URL names no tenant. Code that
calls `find-user-by-email` gets any one account of the email, and
`get-user-by-email` none when there are several; use
`find-user-by-tenant-and-email` (`ITenantAccounts`) or
`get-user-by-tenant-and-email` (`ITenantAccountLookup`). An OIDC sign-in makes
its new account in no tenant and refuses an email of several accounts unless
the URL names the tenant.

### 5. Roles and groups per tenant (BOU-996)

Groups and managed roles belong to a tenant now, and a tenant's admins manage
them at `/web/admin/groups`; a platform admin manages those of the tenant the
request names, else those of no tenant. At boot the migration copies each group
with members in a tenant into that tenant, with its roles, and moves those
members: nobody loses access. Each tenant gets its own Everyone, starting from
the one of no tenant, the first time an admin opens its groups. Code calling
the group service outside a request (an import in your migration, a job) works
on the groups of no tenant; wrap it in
`(wagoe.user.shell.group-service/with-tenant tenant-id f)` to work in one. A
group repository of your own keeps the pages a platform admin's until it
implements `ITenantGroups` and honours the tenant.

### 6. The admin service refuses keys that are not fields (BOU-998)

`create-entity`, `create-entity-with-children` and `update-entity` turned every
key into a column. They now answer a `:validation-error` with `:errors {key
["Unknown field"]}` for a key the entity's `:fields` do not name, `:tenant_id`
for `:tenant-id` included, also for an entity with a `:writer`, before the
writer sees the data. A form only posts its fields, so it needs no change; code
that calls the service with snake_case or extra keys must pass the kebab-case
field names only.

### 7. A scaffolded workflow takes the roles held in the tenant (BOU-1005)

A workflow transition took the caller's own role in every tenant, so an admin
of one tenant made another tenant's admin-only transitions where they were
only a member. The workflow API is fixed. A module scaffolded with
`--workflow` before this release needs two one-line changes:

- In its transition route, pass the roles held where the request runs:
  `(assoc (:user request) :roles (access/roles-here request))`, with
  `[wagoe.core.http.access :as access]` in the ns.
- In `shell/<entity>_workflow.clj`, `transition-<entity>-workflow!` takes
  `roles (vec (:roles actor))` instead of the actor's `:role`.

### 8. A JWT ends with its session (BOU-1006)

A `jwtToken` carries the id of the session it was issued with, and is refused
once that session ends. Tokens issued before the upgrade carry none: API
clients sign in again. A user service of your own must implement
`IJwtSessions`: the user module refuses to boot without it (WGE-107), and the
JWT middleware built on one without it refuses every JWT.

### 9. A session slides by its own hours, at most a week (BOU-1007)

A session slid to 24 hours whenever under 2 remained, and never ended. It
slides by the hours its sign-in got now, up to `:max-session-days` (7) after
sign-in, and a signed-in page asks before it ends. A session opened before the
upgrade slides 24 hours as it did, but one opened more than
`:max-session-days` ago ends at the upgrade: those users sign in again. A page
of your own layout gets the dialog only through `page-layout`.

### 10. An account made at `/web/register` is not linked by OIDC email (BOU-1009)

Such accounts are marked now. Ones made before the upgrade are not, and stay
linkable by email when a provider has `:link-by-email? true`; boot warns, with
their count, while registration is open. Nothing records which accounts were
self-registered: if registration was ever open, set the ones you know were to
TRUE and the rest to FALSE, and the warning stops:
`UPDATE auth_users SET self_registered = TRUE WHERE id IN (…)`, then
`UPDATE auth_users SET self_registered = FALSE WHERE self_registered IS NULL`.

### 11. A TOTP code is accepted once (BOU-1016)

`auth_users.mfa_last_step` records the 30 s window of the last code accepted,
and a code from that window or an earlier one is refused. The migration adds
the column. A user repository of your own must implement `ITotpSteps`: the MFA
service refuses to boot without it (WGE-107).

### 12. Platform-only tenant fields (BOU-1011)

A tenant's admin could change their own tenant's status, features and limits
in the admin, or delete it. Two keys in your `tenants.edn` keep those for a
platform admin; without them the gap stays open:

```clojure
:platform-fields #{:status :settings}
:permissions     {:delete :platform-admin}
```

### 13. One user list (BOU-1003)

`/web/admin/users` redirects to `/web/users` through the admin option
`:list-url`. Add `:list-url "/web/users"` to your `admin/users.edn`; without it
`/web/admin/users` stays as it was.

### 14. Storage limits come from config (BOU-1076, BOU-1075)

The upload route read its size and type limits from the query string. They come
from `:upload-limits` on `:wagoe/storage` now, and a request can only narrow
them; without it any type up to 10 MB is accepted. A file's type is its
extension now (BOU-1078), so an upload whose name lacks the extension of an
allowed type is refused. Every member of a file's tenant may download, delete
or sign it, as before; a narrower rule goes in `:may-access?`, a
`(fn [request file-key])`.

### 15. The session token leaves the URL (BOU-1015)

`GET`/`DELETE /api/v1/sessions/{token}` put a live token in URLs and access
logs. Use `GET`/`DELETE /api/v1/session` with an `X-Session-Token` header. The
path form still works and is deprecated; Wagoe's logs mask its token.

### 16. `require-role` reads the role held in the tenant (BOU-1020)

`require-role` and `require-role-middleware` matched the user's own role in
every tenant. They match the role held where the request runs now, so a
membership's role counts in its tenant and nowhere else. A route guarded with a
role of your own: check that role is granted in the tenant.

### 17. The compose files bind to 127.0.0.1 (BOU-1019)

The dev and test compose files published Postgres, MySQL and Redis with
default credentials on every interface. They bind to `127.0.0.1` now. A
`docker-compose.override.yml` copied from its example still publishes them:
copy it again, or prefix each port with `127.0.0.1:`. Then
`docker compose up -d` and `bb test:services up`.

## 1.1.x → 1.2.0

Mostly security. Steps 1 to 4 change what an existing app does at runtime;
read them before you deploy.

### 1. Inline scripts stop running (BOU-898)

The CSP's `script-src` is `'self'` now. An inline `<script>`, an `onclick` or an
`hx-on` attribute in your own pages no longer runs, and the browser console
reports a CSP violation. Move the code to a `.js` file, or set your own CSP.

### 2. Multi-tenant apps (`:wagoe/tenant`)

Tenants were not kept apart in several places; 1.2.0 closes them. Most of it
needs no change, but these do:

- A request that names another tenant in a header or host answers 403. Tenant
  routes take a platform admin, and membership routes an admin of that tenant
  (BOU-982, BOU-983).
- Add `:scope {:tenant-id :tenant-id}` to your `admin/users.edn` (BOU-954).
- Mark a search index that holds no tenant's data `:global? true`, or a tenant's
  caller gets 403. Search writes and audiences take a platform admin (BOU-948,
  BOU-954).
- The roles, groups, permissions and user-rights pages take a platform admin.
  Roles and groups carry no tenant yet (BOU-984).
- Bind an invite with `:accepted-by-email`, and check `:tenant-id` after
  `get-external-invite` and `revoke-external-invite` (BOU-992).
- Call `in-tenant` outside your transaction. Switching schema inside an open
  transaction, or to a schema that does not exist, is refused (BOU-988).
- A recurring job is refused inside a tenant, and
  `wrap-handler-with-tenant-context` no longer reads the tenant from the job's
  args (BOU-987).
- An event handler runs in its event's tenant. A push of no tenant needs
  `:all-tenants? true` to reach every tenant's devices (BOU-985).
- A realtime topic message keeps to the sender's tenant. A WebSocket gets it only
  if your `IJWTVerifier` returns `:tenant-id` (BOU-986).
- Push devices registered before 1.2.0 have no tenant; re-register them
  (BOU-946). A token already in two tenants answers 409 when it registers again;
  find those as `libs/push/AGENTS.md` shows and delete one row (BOU-994). A
  custom device store implements `wagoe.push.ports/IDeviceRemoval`, or a DELETE
  that would reach another tenant answers 409 (BOU-990).
- `sync-tenant-schemas!` used to copy a fixed list of tables (`contractors`,
  `invoices`, …) from `public` into each tenant schema. It now runs
  `migrations-tenant/`, as provisioning and boot do. If your tenant tables came
  from that list, move their DDL into `resources/migrations-tenant/`. The result
  has `:errors` instead of `:tables` (BOU-941).

### 3. Turn on CSRF in an existing app (BOU-940, BOU-951)

`wagoe new` and `bb setup` now write CSRF protection and rate limiting on. An
existing app keeps its config, and the boot warns while CSRF is off. Set:

```clojure
:wagoe/http {:security {:csrf {:enabled? true}}}
```

In prod, rate limiting needs Redis. A `/web` write with a bearer token and no
session cookie skips the check, so API-style clients of `/web` no longer need a
page's token (BOU-952).

### 4. Storage with `:expose-http? true` (BOU-945, BOU-950, BOU-991)

- Download, delete and URL check the upload index: its tenant, its uploader, or
  a platform admin.
- An upload to a named `path` that already holds another user's file is refused.
- A signed local URL lives 7 days at most and dies with its file. URLs issued
  before 1.2.0 are refused; issue new ones.
- A tenant's named path is stored under `.tenants/<tenant-id>/`. Files stored
  before keep their keys.

### 5. Dependencies you got through search or jobs (BOU-869, BOU-931, BOU-932)

Without these, the app fails at boot with `Could not locate …` for a namespace
you used to get for free.

- `wagoe-search` no longer brings `wagoe-admin`, `wagoe-shared-ui` or
  `wagoe-platform`. Declare `wagoe-email` (always on) and whichever of
  `wagoe-admin`, `wagoe-user`, `wagoe-shared-ui` and `wagoe-platform` you used.
  Search's admin pages mount only when `wagoe-shared-ui` is on the classpath.
- `wagoe-jobs` no longer brings `wagoe-tenant`. Declare it if you use it.
  Tenant's `:wagoe/in-tenant` runs a tenant's job now;
  `wagoe.jobs.shell.tenant-context/tenant-runner` and
  `:wagoe/job-tenant-runner` are deprecated.
- `wagoe-platform` depends on the new `com.wagoe/wagoe-platform-sql`, and the
  namespaces kept their names, so nothing to do there. Depend on
  `wagoe-platform-sql` instead of platform when you want Wagoe's database layer
  without Jetty, Reitit and Muuntaja (BOU-871).

### 6. Plaintext secrets fail `bb doctor` (BOU-942)

Outside the test profile, a plaintext secret in `config.edn` fails `bb doctor`.
Move each one it names to `#secret` or `#env`. A key holds a secret when its last
word says so (`:db-password`, `:stripe-api-key`), the same rule log redaction
and the devtools use (BOU-973).

### 7. `bb check:fcis` is stricter

It fails on:

- `honey.sql` in `core/` or `ports`. Build the query in the shell, or list the
  file under `:allow-sql` in `.wagoe/check-fcis.edn` (BOU-874).
- A core namespace requiring a shell namespace named `…shell.core`, `.schema`
  or `.ports`. Move that call to the shell (BOU-964).

It warns, and fails from 2.0, on `println`, `pprint`, `tap>` and the other
printers, and on clock or random reads (`(java.util.Date.)`, `System/nanoTime`,
`rand`, `random-uuid`, …) in `core/` (BOU-957, BOU-963, BOU-968). Return the
string or read the value in the shell and pass it in. To exempt a namespace,
mark it `^:wagoe/allow-print` or `^:wagoe/allow-clock`, or add an entry with an
`:ns` and a `:why` under `:allow-print` or `:allow-clock` in
`.wagoe/check-fcis.edn` (BOU-961).

### 8. Code changes

- A custom group repository needs `wagoe.user.ports/IExpiredAccess`, so each
  group expires in its own transaction (BOU-965).
- A custom `IUserDataSource` should implement
  `wagoe.audience.ports/IUserQuery`; `query-users-sql` is deprecated and goes
  in 2.0 (BOU-875).
- The 1-arity `wagoe.core.interceptor-context/record-start-time` and
  `record-end-time` are deprecated. Pass `(System/nanoTime)` as the second
  argument (BOU-963).
- The 0-arity `wagoe.platform.database/current-transaction` is deprecated.
  Pass the context or datasource you write through (BOU-971).
- Scaffolded repositories now return the schema's types. In a module generated
  before 1.2.0, copy `->entity` and what it calls from a fresh `bb scaffold`
  (BOU-877).

## 1.0.x → 1.1.0

### 1. API docs moved from Swagger 2.0 to OpenAPI 3.1 (BOU-462)

The document is at `/openapi.json`, and `/api-docs/` reads it. `/swagger.json`
serves the same 3.1 document until 2.0, so a client that
expects 2.0 there gets 3.1. Point it at `/openapi.json`.

Routes with raw parameter docs move from `:swagger` to `:openapi`, with the
type under `:schema`:

```clojure
;; Before
:swagger {:parameters [{:name "id" :in "path" :required true :type "string"}]
          :responses  {200 {:description "The product" :schema shown}}}
;; After
:openapi {:parameters [{:name "id" :in "path" :required true :schema {:type "string"}}]
          :responses  {200 {:description "The product"
                            :content {"application/json" {:schema shown}}}}}
```

Until you do, or until 2.0, the router translates `:swagger` parameters and
responses and warns at boot, so the
docs keep their inputs. A generated module's `shown` uses `malli.swagger`;
`malli.json-schema/transform` is the 3.1 equivalent. Routes with Malli
`:parameters` need nothing. The `:swagger-enabled` and `:swagger-data` router
config keys keep their names, but `:swagger-data` is now the 3.1 document's top
level: 2.0 keys there, such as `:securityDefinitions` and `:basePath`, move to
`:components {:securitySchemes ..}` and `:servers`.

`wagoe-platform` no longer brings in `metosin/reitit-swagger`. Add it to your
own deps if you require `reitit.swagger`.

### 2. The admin checks permissions under `:enforce` (BOU-774)

Nothing changes under `:wagoe/authorization {:mode :off}`, the default. Under
`:enforce` the admin admits a platform admin and holders of
`admin.<entity>/read|write`, not role `:admin`: a tenant `:admin` needs a group
with an `admin.<entity>/viewer` or `/editor` role. Run `:report` first; it logs
each refusal `:enforce` would make. Map scope keys on an entity with `:scope`
(see the admin docs). `:require-role` is deprecated and goes in 2.0; drop it.

### 3. Moving an existing app to `:enforce`

`bb upgrade authorization check|prepare|report|enforce` (or `wagoe upgrade
authorization`) moves an app from `:off` to `:enforce` and names each user who
would lose access. See
[Upgrading an existing app to permissions](docs/modules/guides/pages/upgrade-authorization.adoc).
An older app copies the `upgrade` task from
[`examples/shop/bb.edn`](examples/shop/bb.edn) and the `authz-report` command
from [`main.clj`](examples/shop/src/shop/main.clj) (BOU-794, BOU-786).

Before you switch, give whoever reads push stats `push/read` (BOU-786). A test
that signs in under `:enforce` uses `wagoe.test/sign-in-as!`; a user without a
role gets 403 (BOU-788).

### 4. The `:base` CSS bundle is gone; pages use `:pilot` (BOU-457, BOU-458)

Pages on the default layout render with daisyUI, not pico: restyle pages that
relied on pico with daisy classes. `base-css` and `base-js` no longer compile;
use `pilot-css` and `pilot-js`. `(ui-style/bundle :base)` still renders, but it
serves `:pilot` and warns once.

### 5. `:role` is `:admin` or nothing (BOU-771)

Rights come from groups. A user map's `:role` is `:admin` or `nil`; a stored
`user` or `viewer` reads as `nil`. At first boot the Everyone group, which
every signed-in user is in, gets every module's `editor` role when there are
users other than admins; users with role `:viewer` join a Readers group holding
every module's `viewer` role; group grants become roles. Former viewers are in
Everyone too, so under `:enforce` they can edit: trim Everyone's roles if they
should not. `wagoe upgrade authorization check` prints the plan. Only a
platform admin sets or clears `:admin`.

Code that checks `(= :user (:role u))` or `:viewer` never matches now: check
`(nil? (:role u))`, or better, a permission. A `:login-redirect` role map's
`:viewer` key is never used. Call `add-group-role`/`remove-group-role` where you
called `add-group-grant`/`remove-group-grant`, and import `:roles [{:role :scope}]`
rather than `:grants`.

### 6. Config keys that went (BOU-765, BOU-771, BOU-773, BOU-774, BOU-781, BOU-847)

All are still read until 2.0 unless noted; boot warns for most.

| Key | Now |
|---|---|
| `:wagoe/admin :require-role` | nothing reads it; delete it (step 2) |
| OIDC provider `:default-role` | put those users in a group |
| `:wagoe/user :groups :scope` | a module's `:authorization :scopes` |
| `:wagoe/geo-service :db` | `:cache? true` |
| `:db` on `:wagoe.push/device-store` and `:analytics-store` | `:db-ctx` |
| `:dashboard-extra-cards` | a `:description` on the module's nav item |
| dev dashboard `:ig-config-fn` | not needed; Apply uses your `set-prep!` fn |

`:export-requests-per-hour 0` means no limit now, and anything but a whole
number fails boot (BOU-759).

### 7. Run `wagoe upgrade` for the deprecations

Every `### Deprecated` entry has a `wagoe upgrade` note. `wagoe upgrade` prints
the rewrites it can make as a diff (`--apply` writes them) and lists the rest
with what to do by hand.

### 8. `environ`, `dotenv` and `javax.mail` are gone (BOU-457)

`wagoe-platform` no longer brings in `environ` or `com.lambdaisland/dotenv`.
Declare them in your own `deps.edn` if you require them.

`wagoe-external` moved to Jakarta Mail 2 (Angus Mail). Code using `javax.mail`
classes itself moves to `jakarta.mail`. SMTP and IMAP now check that the
server's certificate names `:host`; for a self-signed or misnamed one, set
`:ssl-trust` or `:check-server-identity? false` (BOU-741).

### 9. Turning off MFA needs the password or a code (BOU-782)

`POST /api/v1/auth/mfa/disable` without a body now fails. Send the user's
password or a current TOTP or backup code; wrong ones count towards the
lockout.

```json
{"password": "…"}
{"code": "123456"}
```

`wagoe.user.shell.mfa/disable-mfa` takes the same proof and the request
context: `(disable-mfa svc user-id {:password p} {:ip-address ip :user-agent ua})`.

### 10. `/web/users` pages moved into the admin (BOU-766, BOU-804)

`GET /web/users/:id` redirects to `/web/admin/users/:id`, which has the
Details, Sessions and Rights tabs. `PUT` and `DELETE /web/users/:id` are gone:
edit and soft-delete through the admin, delete permanently with
`POST /web/users/:id/hard-delete`. `POST /web/users/bulk` takes `ids[]`, not
`user-ids`. Update links, scripts and E2E tests that used them.

### 11. Group and role changes preview first (BOU-852)

A POST to the group, role or grant pages under `/web/admin/groups`,
`/web/admin/roles` and `/web/users/:id/grant/role|group` that changes rights
answers 200 with a preview and changes nothing. A script posting to them sends
`confirm=true`:

```bash
curl -X POST …/web/admin/groups/$ID/members -d user-id=$USER -d confirm=true …
```

### 12. Your own port implementations need the new protocols (BOU-829)

Methods 1.1 adds to a stable port are new protocols beside the old one. If your
app implements a port itself, add the protocol beside it; boot stops with
`WGE-107` naming any one missing (`bb guide error WGE-107`).

| Your own | Adds |
|---|---|
| `IUserRepository` | `ILoginAttempts`, `IBackupCodes`, `IAdminLock` |
| `IUserSessionRepository` | `IUserSessionInvalidation` |
| `IUserService` | `IUserDeletion`, `IUserSessionRevocation` |
| `ITenantMembershipRepository` | `ITenantMembershipDeletion` |
| `ISearchEngine` | `ISearchDefinitions` |
| `IUserAuditRepository` | `IUserAuditRetention` |
| `IRealtimeService`, for `sse/sse-handler` | `IIdentifiedConnections` |

Not checked as `WGE-107`: a job store without `IDeadLetterRetention` fails boot
only if `:jobs/dead-letter` retention is configured (BOU-738). In incubating
libraries, methods were added, and a custom implementation fails on first
call: an `IAudienceRepository` adds `create-audience` and `update-audience`
(BOU-746), a workflow engine the `tx` arity of `start-workflow!` and
`transition!` (BOU-575).

### 13. Run the migrations, and fix what blocks them

Set `WAG_ENV` first (step 18), then run `bb migrate up` (BOU-551). Then:

- An app migration whose id a library's uses stops boot and `migrate up`:
  rename yours (BOU-717).
- Tenant membership keys are added only once no orphaned membership rows remain;
  boot names them, delete them (BOU-611).
- On MySQL, delete a `schema_migrations` row with id -1 a failed run left
  (BOU-544).
- Search on PostgreSQL gets `pg_trgm`; the default suggest `:threshold` is 0.3
  (BOU-661).

### 14. Upgrade every replica at once (BOU-696, BOU-689)

Session tokens are stored as their SHA-256, hashed in place at boot; a rollback
signs everyone out. Jobs on the `:db` and `:redis` queues are stored as
transit, which older workers cannot read.

### 15. Behind a proxy, set `:trusted-proxies` (BOU-671, BOU-695)

`X-Forwarded-For` is read only from listed proxies; without them every client
shares one rate-limit bucket and audit IP. Read the address from the request's
`:client-ip`, and refuse a nil one where you authorise by address.

```clojure
:wagoe/http {:trusted-proxies ["10.0.0.0/8"]}
```

The rate limiter ignores `X-Api-Key`: buckets are the signed-in user, else
the client IP (BOU-690).

### 16. Security fixes that need config or code

- The search API serves an index only with `:api? true` or an
  `:api {:authorize …}` hook on its definition. Add one to each index
  `/api/v1/search/:index-id` should serve (BOU-706).
- PDF reports escape data. Wrap strings holding HTML or entities such as
  `&nbsp;` in `hiccup2.core/raw`; images load only from `data:` URIs
  (BOU-675, BOU-687).
- Audience filters take only allowlisted fields; list your own columns in
  `:wagoe/audience {:filter-fields #{...}}` (BOU-745).
- Workflow reads and starts need `:admin` or `workflow/read`. Give readers a
  role holding it; in a tenant, scoped `{:tenant-id <id>}` (BOU-748, BOU-751).
- In an app where only admins add users, set `:wagoe/user {:registration false}`
  (BOU-739).

### 17. Bring `admin/users.edn` up to date

Compare yours with
[the shipped one](libs/tools/resources/wagoe/tools/admin/users.edn). Updates and deletes go through the user
service only with `:writer :user` and `:tenant-id :login-count :last-login` in
`:readonly-fields` (BOU-665). Also new: `:detail-tabs
wagoe.user.core.rights-ui/detail-tabs` for the Sessions and Rights tabs
(BOU-775, BOU-787), `:icon :users` (BOU-809), `{:options-source :timezones}` on
`:timezone` (BOU-804), `:role` options without `:viewer` (step 5), and
`:list-url "/web/users"`, which sends the admin's user list to the one with
access filters (BOU-1003). The field now reads *Administrator*, its options
"Yes" and "No": the `:common/role-*` labels say that, so an app using them for
its own roles needs its own keys (BOU-917, BOU-1003).

### 18. Config and environment

- Only `WAG_ENV` picks the profile; `-Denv`, `ENV` and `ENVIRONMENT` are
  ignored, and a blank one means dev (`bb db:reset` wants it named). Set it
  where you relied on them, `clojure -M:prod:migrate` included (BOU-686,
  BOU-530).
- `:wagoe/email` takes flat keys with `:provider :smtp`; without them it logs
  mail instead of sending it. From the email README: lift the `:smtp` map's
  keys up (BOU-824). From `wagoe add email` or `bb setup --email smtp`: move
  the `:wagoe.external/smtp` settings there (BOU-822, BOU-818). Storage is `{:provider :local :root …}` (BOU-646).
- A module enabled only in code: put its key in `:active`, or tenant schemas
  and migrations skip it. Without `:wagoe/user` there, run `wagoe add user`
  (BOU-757, BOU-667). Re-run `wagoe add <module>` to fill keys it missed
  (BOU-742, BOU-584).
- If your config reads `WAG_WEB_UI_ENABLED`, copy `:features {:user-web-ui
  {:enabled? #boolean #or [#env WAG_WEB_UI_ENABLED "true"]}}` from the shipped
  one (BOU-711).
- Request bodies over 32 MB, and multipart files over 10 MB or 100 parts, get
  a 413. Raise them with `:wagoe/http {:max-request-body …}` and
  `:wagoe/router {:multipart {:max-file-size … :max-file-count …}}`
  (BOU-644, BOU-641).
- A parent route's `:interceptors` and `:skip-interceptors?` now apply to its
  children; a skip drops CSRF and rate limiting from them. Check yours
  (BOU-642).
- MySQL `:connection-params` and `:sql-mode` take effect now; check them
  (BOU-647).
- OpenStreetMap geocoding wants `:user-agent` with a contact (BOU-709).
- Optional, silences SQLite warnings: `--enable-native-access=ALL-UNNAMED` in
  your aliases' `:jvm-opts`, and `:manifest {"Enable-Native-Access"
  "ALL-UNNAMED"}` on `b/uber` (BOU-593).
- Typed 4xx errors log at INFO, or WARN for 401/403. Re-check alerts on
  "HTTP request failed" (BOU-704).
- Push: point clients at `/api/v1/push` (BOU-838), and pass `?app-id=` to
  `GET /api/v1/push/devices/:token`; a token under two app-ids answers 409
  without it (BOU-847). Set `:callback-secret` in `:wagoe/push`, or callbacks
  record nothing (BOU-844). Set `:refuse-legacy-callback-tokens? true` once no
  app version holds 1.0 tokens (BOU-850).

### 19. API clients and CLI scripts

- `POST /api/v1/auth/login` and `/api/v1/sessions` answer 401 to wrong
  credentials and 429 to a locked account, not 200: check the status, not
  `authenticated` (BOU-691). `/api/v1/sessions` refuses a `{userId}` body;
  send email and password (BOU-690). Read the camelCase keys in `user` and
  `session` (`session.sessionToken`); the kebab-case ones go in 2.0 (BOU-737,
  BOU-582).
- The audience API takes camelCase keys and preview needs `audienceId`; create
  on a taken id is 409, update of an unknown one 404 (BOU-746). An audience
  with both `:filters` and `:compose` is refused: give it `:filters []`
  (BOU-744).
- `wagoe session list`, `invalidate` and `create` are gone (BOU-691, BOU-692).

### 20. Code changes

- `layout/modal` is gone; use `wagoe.shared.ui.core.modal/modal` (BOU-753).
- Reports: `service/generate-async` is gone; call the `ReportServiceProtocol`
  that `:wagoe/reports` is (BOU-674).
- Calendar: `:wagoe/calendar` is a `CalendarAdapterProtocol`; serve its export
  with `core.feed/ical-response` (BOU-703). `event/all-day?` reads only
  `:all-day?`; set it where you relied on UTC midnight (BOU-707). A custom
  catalogue adds `:calendar/month-*` and `:calendar/all-day` (BOU-702).
- `migrate-tenant!` and `migrate-all-tenants!` take the boot
  `:wagoe/db-context` first; `get-active-db-config` is gone (BOU-694).
- A `build-where` value is literal; for a pattern call
  `(like adapter :email :starts-with q)` (BOU-684).
- Push `get-devices-by-platform` pages with `:after-id`, not `:offset`
  (BOU-683).
- Pass an `Instant`, not an ISO string, to a timestamp column (BOU-655).
- Storage `file-exists?` throws when it cannot check; catch it if you call it
  (BOU-749).
- A hand-built interceptor `:system` map names `:metrics-emitter`, not
  `:metrics` (BOU-727). An event bus or realtime service built by hand takes
  `:error-reporter` (BOU-848).
- Your own `data-table` with a checkbox or actions column adds
  `checkbox-header`/`checkbox-cell` or `actions-header`/`actions-cell` (BOU-595).
- A `bb scaffold field` enum added before 1.1 goes into its persistence
  namespace's `enum-fields` (BOU-656).
- Lower and upper case with `wagoe.core.utils.text`; clj-kondo flags
  `clojure.string`'s (BOU-732).
- Add `com.wagoe/wagoe-test` to the `:test` alias (BOU-677).
- Copy `explain-entity` and its `call` helper from
  [`examples/shop/dev/user.clj`](examples/shop/dev/user.clj) (BOU-805).
- E2E tests clicking `th.sortable-header` click its button (BOU-803).
- Admin lists start newest first; set `:default-sort` to keep another order
  (BOU-802).

### 21. Workarounds that can go

Refs added to `[:wagoe/job-registry :handler-maps]` for an app module's jobs
(BOU-636), multipart decoding added by hand (BOU-638), per-handler job outcome
wrappers (BOU-832), your own job staleness check (`:expect-success`) and status
check before enqueueing (`:unique-key`) (BOU-834).

### 22. Data to check once

- Users deactivated before 1.1 stay hidden; restore one by clearing
  `deleted_at` in `auth_users` (BOU-681).
- Re-run tenant jobs whose writes landed in `public` (BOU-605).
- SQLite: look for orphaned rows written while foreign keys were off (BOU-606).
- Delete old `.spool-*.tmp` files in the local storage root (BOU-759).
- Re-import iCal feeds in US zones (BOU-723).
- Ran on a Turkish-locale JVM? Re-lower stored emails (BOU-732).

### 23. Smaller changes

- An IMAP fetch without `:limit` takes 100 messages; pass a larger `:limit`.
  `core.imap/filter-unread` and `filter-by-date` are gone. Pass the fetched
  message to `mark-read!` and `delete-message!`:
  `(mark-read! mb (:uid msg) msg)` (BOU-731).
- `search/create-search-store` takes the adapter, not a db-type:
  `(create-search-store ds (:adapter db-ctx))` (BOU-450).
- Tenant `:not-supported` and `:unsupported-database` errors carry `:engine`
  (`:h2`), not `:dialect` or `:database-type` (BOU-450).
- A tenant update refuses `status: deleted`; use `DELETE /tenants/:id`. A
  revoked membership is deleted and answers 404 (BOU-611).
- Admin cells show a relation's title and an enum's `:options` label, not the
  UUID or raw value; update E2E selectors that matched either (ADR-040).
- The admin's CSS is one file, `/css/wagoe-admin.css`. A layout that lists the
  old files loads `(ui-style/bundle :admin-pilot)` instead (BOU-808).

## beta-5 → beta-6 (error shapes)

### 1. `wagoe.user.shell.auth/authenticate-user` and the MFA shell return `:error` as a map (BOU-323)

ADR-036 settled one shape for a failure that is an answer rather than an
exception: `{:success? false :error {:type <keyword> :message <string>}}`. Two
namespaces in `wagoe-user` moved to it.

**Before:**

```clojure
;; auth/authenticate-user
{:success? false :error :authentication-failed :message "Invalid credentials"}
;; mfa/enable-mfa
{:success? false :error "Invalid verification code"}
```

**After:**

```clojure
{:success? false :error {:type :authentication-failed :message "Invalid credentials"}}
{:success? false :error {:type :invalid-code :message "Invalid verification code"}}
```

`:retry-after` moved with it, from the top level into the `:error` map — it is
part of why the attempt failed.

**You are affected only if you call those shell functions directly.** The
service and HTTP layers were updated in the same change, so:

* `IUserService/authenticate-user` still answers
  `{:authenticated false :reason <keyword> :message <string> :retry-after …}`;
* `POST /api/auth/mfa/{setup,enable,disable}` still answer
  `{"error": "<message string>"}`.

Both are covered by tests that fail if the flattening breaks.

**Fix:** read `(get-in result [:error :type])` and
`(get-in result [:error :message])` where you read `(:error result)` and
`(:message result)` before.

### 2. Adapter `:error :type` values are keywords (BOU-323)

`wagoe-external`'s SMTP, IMAP and Twilio adapters, `wagoe-email`'s job
integration, `wagoe-jobs`' worker and `wagoe-reports`' job integration returned
a *string* in the `:type` of their `:error` map:

```clojure
;; before
{:success? false :error {:message "…" :type "SmtpError"}}
;; after
{:success? false :error {:message "…" :type :smtp-error}}
```

The full set: `:smtp-error`, `:smtp-connection-error`, `:imap-error`,
`:twilio-error`, `:network-error`, `:unexpected-error`, `:no-handler`,
`:email-job-error`, `:report-job-error`.

`wagoe-push`'s adapters moved too: their `:error` was a bare string where
`ports.clj` had always documented a map.

**Fix:** compare against the keyword. A caller that escalates can now rethrow
the `:error` map as a typed `ex-info` without translating a string first, which
is the point.

**Two things to know if you store these results:**

* `wagoe.jobs.schema/Job` and `wagoe.external.schema/EmailSendResult` declare
  `[:type keyword?]` now. Validating a *stored* job whose `:error :type` is
  still a string will fail — the schema describes what this version produces.
* Job rows written before the upgrade keep the old spelling. The Redis store
  restores `:error :type` as a keyword on read, so `"NoHandlerError"` comes back
  as `:NoHandlerError`, not `:no-handler`. A consumer that has to handle both
  should match on the old name explicitly for as long as those rows live.

The jobs worker also stopped putting a thrown exception's class name in
`:error :type`. That field is a keyword naming the kind of failure
(`:handler-error`); the class is `:error :exception-class`.

### 3. The duplicated validation API is gone (BOU-323)

Three namespaces defined the same functions. `wagoe.core.validation` and
`wagoe.core.utils.validation` each had their own `validate-with-transform`,
`validate-cli-args`, `validate-request` and result accessors, and
`wagoe.core.validation` also re-exported `success-result`, `failure-result` and
`error-map` from `wagoe.core.validation.result`.

Worse, `wagoe.core.validation/validate-with-transform` chose its **return
shape** at runtime from the `WAG_DEVEX_VALIDATION` flag: `{:valid? true :data …}`
with it off, a structured result with it on.

What each namespace is now:

* `wagoe.core.validation` — cached compiled `validator` / `explainer` /
  `decoder`, plus `valid?` and `explain`. That is the reason it exists:
  compiling a Malli validator costs about ten times running one.
* `wagoe.core.validation.result` — the result shape and its accessors.
* `wagoe.core.utils.validation` — `valid-uuid?` and `valid-output-format?`.

**Fix:** decode with `(validation/decoder schema transformer)`, validate with
`validation/valid?`, and build results with `wagoe.core.validation.result`. If
you relied on the flag-on behaviour, the structured constructors are what you
were getting; if you relied on the flag-off behaviour, `{:valid? …}` is a map
literal you can write yourself.

`devex-validation-enabled?` is gone from `wagoe.core.validation.result`. The
flag is still registered in `wagoe.core.config.feature-flags`, and no production
namespace reads it — one test helper still reads the environment variable
directly.

Note on the result shape: `failure-result` puts `:errors` in a **vector**.
ADR-036 §2 asks for a map of field to messages and lists the vector form as
migration work that has not happened yet, so expect that key to change shape in
a later release.

### 4. `wagoe.core.validation.result/normalize-result` and `legacy-result?` are gone (BOU-323)

They coerced between two result shapes at runtime, in the namespace that
defines the one shape. Nothing in the framework called them. If you did: a
result without `:warnings` is a valid result, and `get-warnings` already
answers `[]` for it.

### 5. `wagoe.user.shell.auth/change-user-password` is gone (BOU-323)

It had no callers, and it could not have had working ones: it called
`update-user` with three arguments where the repository protocol takes two, so
any call ended in an arity error. Password changes go through
`IUserService/change-password`, which throws typed errors
(`:user-not-found`, `:invalid-current-password`, `:password-policy-violation`).

## alpha-30 → alpha-42+ (Phase 2 refactors)

### 1. Tenant HTTP middleware is now wired by the app — **silent if missed** (BOU-200)

The platform `:wagoe/http-handler` no longer builds tenant/membership
middleware from a `:membership-service` key — it ignores that key entirely.
The tenant lib now provides a `:wagoe/tenant-http-middleware` component,
and the app injects it via the handler's generic `:extra-middleware` seam.

**Failure mode:** the system boots normally, but tenant resolution and
membership checks silently stop running. Multi-tenant isolation is gone with
no error. This is the highest-priority step.

```clojure
;; BEFORE (ignored since alpha-42)
:wagoe/http-handler
{:tenant-service     (ig/ref :wagoe/tenant-service)
 :membership-service (ig/ref :wagoe/membership-service)   ; <- dead key
 ...}

;; AFTER
:wagoe/tenant-http-middleware
{:tenant-service     (ig/ref :wagoe/tenant-service)
 :membership-service (ig/ref :wagoe/membership-service)
 :db-context         (ig/ref :wagoe/db-context)}

:wagoe/http-handler
{:tenant-service   (ig/ref :wagoe/tenant-service)          ; still used (readiness/test-reset)
 :extra-middleware (ig/ref :wagoe/tenant-http-middleware)
 ...}
```

### 2. The app must load feature module wiring (BOU-171/192/198)

Platform's `wagoe.platform.shell.system.wiring` no longer requires the
feature modules' `module-wiring` namespaces (user, admin, tenant, workflow,
search). The application that assembles the system owns those loads.

**Failure mode:** loud — Integrant init fails with a missing `init-key`
defmethod (e.g. `:wagoe/user-repository`).

```clojure
;; In your app's config/main namespace, alongside the platform wiring require:
(:require [wagoe.platform.shell.system.wiring]
          [wagoe.user.shell.module-wiring]        ; always (user is core)
          ;; per enabled module:
          [wagoe.tenant.shell.module-wiring]
          [wagoe.admin.shell.module-wiring]
          [wagoe.workflow.shell.module-wiring]
          [wagoe.search.shell.module-wiring])
```

Projects generated by `wagoe new` on alpha-42+ get this automatically
(conditional requires driven by the active config).

### 3. Tenant middleware namespaces moved out of platform (BOU-198)

**Failure mode:** loud — compile error on the old require.

| Old (platform) | New (tenant lib) |
|---|---|
| `wagoe.platform.shell.interfaces.http.tenant-middleware` | `wagoe.tenant.shell.tenant-middleware` |
| `wagoe.platform.shell.interfaces.http.membership-middleware` | `wagoe.tenant.shell.membership-middleware` |

Function names and signatures are unchanged (`wrap-multi-tenant`,
`wrap-tenant-resolution`, `wrap-tenant-schema`, `wrap-tenant-membership`).

### 4. Shared UI moved to its own artifact (BOU-193/194, BOU-202)

`wagoe.shared.ui.*` namespaces moved from the admin lib into a new
`com.wagoe/wagoe-shared-ui` artifact. The namespaces themselves are
unchanged, and since alpha-42 the published POMs declare their inter-Wagoe
dependencies, so `wagoe-user`/`wagoe-admin`/etc. pull `shared-ui` in
transitively.

**Action:** usually none. If your deps.edn hand-enumerates the Wagoe
closure (pre-alpha-42 template style), you can either add
`com.wagoe/wagoe-shared-ui` or — better — trim the list to the
modules you directly use and let the POMs resolve the rest.

### 5. User-route authorization hardening (BOU-190/191/197)

Behavior changes, no wiring required:

- `GET /api/v1/users` (list) and `PUT`/`DELETE /api/v1/users/:id` are
  admin-only; `GET /api/v1/users/:id` is self-or-admin. Non-admin cross-user
  requests now return **403**.
- Web user-management pages (`/web/users/...`) are mounted and admin-only;
  session views (`/users/:id/sessions*`) are self-or-admin.
- Password changes and profile-email changes now revoke the user's other
  sessions (session rotation).

If API clients relied on non-admin directory listing or cross-user reads,
they must authenticate as admin now.

## Verifying an upgrade

```bash
wagoe doctor         # environment, config, commands, project setup — one next action
clojure -M:test      # your project's test suite
```

Boot the system and confirm the log line `Adding multi-tenant middleware to
HTTP pipeline` appears if you use the tenant module — its absence after this
upgrade means step 1 was missed.
