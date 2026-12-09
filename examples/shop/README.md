# shop — a generated Wagoe application

This directory is not written by hand. It is the output of:

```bash
wagoe new shop
wagoe add workflow
wagoe add events
bb scaffold generate --module-name product --entity Product \
  --field name:string:required --field sku:string:required --field price:decimal
bb scaffold integrate product
bb scaffold generate --module-name order --entity Order \
  --field number:string:required --field customer-email:email:required \
  --field total:decimal --workflow 'status:placed>paid>shipped>delivered'
bb scaffold integrate order
bb scaffold entity --module-name order --entity OrderItem --belongs-to order --min 1 \
  --field product:relation:references=product:required \
  --field quantity:integer:required:default=1 --field unit-price:decimal
```

with one edit: the `com.wagoe/*` dependencies point at `../../libs/*` instead of
published versions, so the example runs against this checkout rather than the
last release. Two files are written by hand, and `bb example:regen` keeps them:
this README and `dev/seeds/demo.edn`.

`bb example:regen` reproduces it and CI runs `bb example:regen --check`, so the
example cannot quietly drift from what the generators produce. If a change to
the scaffolder shows up as a diff here, that is the point — this directory is
what every new project gets.

## The admin with demo data

Three commands from this directory give an admin where every screen shows
something: products, orders in each workflow state with their items, users,
groups and the workflows.

```bash
bb migrate up
bb db:seed dev/seeds/demo.edn
JWT_SECRET=$(openssl rand -hex 32) bb repl     # then (go) at the prompt
```

Open the admin URL `(go)` prints and sign in as `admin@demo.test` with
`Demo-pass-1234`; every seeded user has that password. Sam (Sales) edits
products, Wendy (Warehouse) edits orders, and Vic (Auditors) only reads both.

Then the loop: change Hiccup, run `(reset)`, refresh the browser. The admin's
own screens are in `../../libs/admin/src/wagoe/admin/core/ui/`, on the
classpath through `:local/root`, so `(reset)` reloads them too. The scaffolded
pages are in `src/shop/*/core/ui.clj`.

Seeding twice fails on the users' unique emails. To start over, stop the
system with `(halt)`, delete the database and its WAL files, and run the first
two commands again:

```bash
rm -f shop-dev.db shop-dev.db-wal shop-dev.db-shm
```

## Run it

```bash
WAG_ENV=test JWT_SECRET=$(openssl rand -hex 32) clojure -M:run
```

The test profile uses H2 in memory, so there is nothing to install and nothing
to clean up afterwards. Then:

```bash
curl localhost:3000/api/v1/products     # => []   the scaffolded module
curl localhost:3000/health              # => the platform's health endpoint
curl -i localhost:3000/api/products     # => 307 to /api/v1/products
```

`scripts/example-smoke.sh` asserts exactly those, in CI, on every commit.
The API needs a signed-in user, and the app runs `:wagoe/authorization
:enforce`: only an admin made with `bb create-admin`, or a user whose group
holds a product role, reaches `/api/v1/products`. The smoke shows both.

For a database that survives a restart, `WAG_ENV=dev` uses SQLite — copy
`.env.example` to `.env` first, and run `clojure -M:migrate up`.

## What to read

| Path | What it shows |
|---|---|
| `src/shop/product/core/product.clj` | pure functions — no clock, no database |
| `src/shop/product/shell/service.clj` | where the clock and the ID generator live |
| `src/shop/product/shell/http.clj` | Reitit route data, at paths relative to `/api/v1` |
| `src/shop/product/shell/module_wiring.clj` | the four Integrant components a module has |
| `src/shop/system_config.clj` | how the app assembles the framework and its own keys |
| `resources/conf/test/config.edn` | the module key `bb scaffold integrate` wrote |

The generated handlers call the service: a `POST /api/v1/products` writes a row
that `GET` reads back. The domain logic is yours to add — see
[Your First Module](../../docs/modules/getting-started/pages/your-first-module.adoc).

## Two things worth knowing

**Code is namespaced by the project, config keys by the framework.** The module
is `shop.product`, and the key that switches it on is `:wagoe/product` — beside
`:wagoe/http` and `:wagoe/h2`. The key names the module to the framework; the
namespace says whose code it is.

**The test profile has no `:wagoe/http` block,** so `HTTP_PORT` is not read
under `WAG_ENV=test` and the port is the platform default. The smoke script
reads the port from the app's own startup log rather than assuming one.
