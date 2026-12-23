# Admin Library - Development Guide

> General conventions, test commands and FC/IS rules are in the [root AGENTS.md](../../AGENTS.md).
> Read this file before you build or change an admin screen.

The admin turns tables into list, detail and form screens, driven by an EDN
config per entity, rendered as Hiccup with HTMX. It is a stable 1.x library
(`wagoe list modules`).

## Where things live

| What | Where |
|---|---|
| Every entity-config key | [admin-config-reference.adoc](../../docs/modules/libraries/pages/admin-config-reference.adoc), generated from `wagoe.admin.schema/EntityOverrides` by `bb admin:reference`; never edit it by hand |
| Writing an entity config, plain and hard case | [admin-screens.adoc](../../docs/modules/guides/pages/admin-screens.adoc) |
| JSON API, ports, what a frontend of its own keeps | [replacing-admin-ui.adoc](../../docs/modules/guides/pages/replacing-admin-ui.adoc); endpoint table in [README.md](README.md#json-api) |
| The reference screens and design rules a change is compared against | [admin-design.adoc](../../docs/modules/guides/pages/admin-design.adoc); `bb admin:screens` renders them to `target/admin-screens` |
| Module contributions, access, library overview | [admin.adoc](../../docs/modules/libraries/pages/admin.adoc) |
| List overview contract (display roles, facets, summary) | [ADR-040](../../dev-docs/adr/ADR-040-admin-overview-contract.adoc) |
| One entity's effective config, and where each field's type, label and options come from | `bb admin:explain <entity> [profile]` |
| Lint every entity config against the migrated columns (`ADM-` rules, in `bb check`) | `bb check:admin [profile]`; `bb guide admin` lists the rules |

The entity's Malli schema gives each field its type, options and bounds, and
`:owner` names a var with the config of the module that owns the entity
(`wagoe.user.shell.admin-entity/users`); an app's file repeats neither.

An entity config lives in `resources/conf/<profile>/admin/<entity>.edn`, is
included in `config.edn` under `:wagoe/admin :entities #merge [...]`, and its
keyword goes in `:entity-discovery :allowlist`. Missing from the allowlist, it
is missing from the sidebar. An unknown key fails at startup, naming its path;
add it to `schema/EntityOverrides` when the admin starts reading it.

## Layers: who may do what

```
shell/http.clj               routes → handlers
shell/http/handlers/*        parse the request, call the ports, render core/ui
  ↓ only through
ports.clj                    ISchemaProvider, IAdminService, IListOverview, ILinks, IActionExecutor, IEntityWriter, IEntityCreator
  ↓ implemented by
shell/service.clj            SQL via the platform adapter; wrapped by
shell/scoped_service.clj     rights and tenant scoping, and by
                             PublishingAdminService (events, in service.clj)
core/                        pure: ui/*, display, forms, permissions, schema_introspection, lint
```

- **Handlers** (`shell/http/handlers/*`) may require ports, core, schema,
  the admin's own `shell.http.*` glue (`support`), the permission guards in
  `shell.permissions` (allowlisted in `.wagoe/check-ports.edn`
  `:allow-handler-require`), and any library that is neither SQL nor another
  `shell` namespace: `wagoe.shared.ui.core.*`, `wagoe.user.ports`,
  `wagoe.user.core.ui` and `wagoe.core.http.errors` are in use. `bb check:ports`
  rule 4 refuses SQL and other `shell` namespaces, `wagoe.platform.database`
  and `schema_repository` included. Transaction plumbing goes in `support`.
- **Core** (`core/**`) is pure: no I/O, clock, logging, atoms or throws.
  `core/ui/*` takes data and returns Hiccup. `bb check:fcis` enforces it.
- **A new capability is a new protocol** (`IListOverview` and `ILinks` were
  added that way). Never add a method or arity to an existing one: the library
  is stable and `bb check:ports-diff` fails on it. Implement the protocol on
  `AdminService` (`shell/service.clj`) and delegate it in both wrappers, each
  guarded by `(satisfies? ports/INew inner)`, as `IListOverview` and `ILinks`
  are: `PublishingAdminService` (`service.clj`) and `ScopedAdminService`
  (`shell/scoped_service.clj`), which adds the user's scopes or tenant and
  holds the current `user` that per-user state needs. Handlers get the scoped
  service, so a protocol it does not delegate silently disappears. A caller
  checks `(satisfies? ports/INew service)` and renders without the feature
  when it is missing, as `support/overview` does.
- **Permissions**: `core/permissions` decides, `shell/permissions` guards
  (`assert-can-view-entity!` and friends throw the 403). Every handler checks
  before it reads.

| Namespace | Holds |
|---|---|
| `core.ui.list` | The entity list page: toolbar, view menu, bulk bar, table, overview strip, totals row |
| `core.ui.cells` | One list cell per display role (ADR-040), aggregates |
| `core.display` | Display roles (ADR-040): `display-role`, `facet-field`, `default-list-fields`, `default-sort` |
| `core.ui.filters` | Filter chips, the filter drawer, operators per type |
| `core.ui.inline-editing` | The double-click cell editor |
| `core.ui.detail`, `core.ui.drawer` | Detail/edit page; the read-only record drawer beside the list |
| `core.ui.layout`, `core.ui.base` | Admin chrome, dashboard, error pages; URLs, date formats, column widths |
| `core.ui` | Facade over the above (public API) |
| `shell.http.handlers.list` | Home, list page and table fragment (`list-state` gathers what both render) |
| `shell.http.handlers.detail` | The edit page, the new-record form and the record drawer |
| `shell.http.handlers.crud`, `.delete` | Create and update, field validation, lookups; delete and bulk delete |
| `shell.http.handlers.inline` | Inline edit: widget, PATCH, cancel |
| `shell.http.handlers.api` | The JSON API under `/api/v1/admin` |
| `shell.http.support` | Param parsing, responses, display options, overview |

## Never do this

1. **Make a module depend on the admin, or the admin on a new module.** A
   module contributes through a port in `wagoe.platform.ports.admin`
   (wagoe-core), wired as a component the admin refs only when the module is
   enabled, or by mounting its own routes and a nav item. `bb check:deps`
   fails when a library other than the admin declares `wagoe/admin`; a test
   alias may. The admin's module dependencies are `user` (sign-in, user
   pages, audit) and `events` (lifecycle events); add no other. (BOU-880)
2. **Build something only the UI can do.** What a screen does, the ports and
   the JSON API do too, with the same permission checks and tenant scoping. Put
   the logic behind a port, add the route to `handlers/api.clj`, the README
   endpoint table and `test/.../shell/http/api_test.clj`. The e2e
   `admin_ui_api_parity_test` runs one scenario both ways. Known gap: the list
   overview (facets, summary) is not in the API yet. (BOU-885)
3. **Write a colour, font or radius as a literal** in a component rule or a
   Hiccup attribute. Read a variable: the contract in `wagoe-tokens.css`
   (`var(--space-2)`, `var(--text-muted)`) or the daisyUI and tone variables
   set in section 1 of `tailwind/admin/wagoe-admin.css` (`var(--color-primary)`,
   `var(--tone-danger-fg)`, `var(--radius-field)`). Literal values live only in
   those token blocks (below). The aim is an admin that wears the app's brand with the wagoe.org
   look as default. Open, not decided or built yet: how an app overrides the
   tokens, a lint for literals, a contrast
   check in CI. Don't invent a mechanism for these. (BOU-886)
4. **Add a method or arity to an existing protocol** (see Layers).
5. **Write user-facing text as a string.** Use `[:t :admin/key]`, add the key
   to both `en.edn` and `nl.edn` in `libs/i18n/resources/wagoe/i18n/translations/`,
   run `bb i18n:scan` and `bb i18n:missing`.
6. **Hand-edit a compiled CSS file** (`public/css/wagoe-admin.css`,
   `daisy-admin.css`).
7. **List CSS or JS files in a feature namespace.** Pages take the
   `:admin-pilot` bundle from `wagoe.ui-style` through the shared layout.
8. **Use emoji in the UI.** Use Lucide icons: `(icons/icon :trash {:size 16})`
   from `wagoe.shared.ui.core.icons`.

## The one list pattern

Every list in the admin looks and behaves the same (BOU-807): the entity
lists, groups, roles, permissions, a user's rights, the audit trail and
workflow instances. They share `wagoe.shared.ui.core.table`
([table.clj](../shared-ui/src/wagoe/shared/ui/core/table.clj)):

| Helper | Does |
|---|---|
| `data-table` | Sortable headers, optional filter row, `field-<name>` classes |
| `list-body` | A `data-table` in a container `id`, a narrow-screen `sort-select`, and the empty and no-match states |
| `list-row`, `column-cells` | A clickable row with `data-label`s (narrow screens show rows as cards) and a chevron |
| `grouped-rows` | Heading rows per group (roles by module) |
| `query-rows` | Search and sort of a list held in memory |
| `toolbar-search`, `filter-input` | Inputs that re-query as you type and push the URL |
| `count-badge` | The count, sent out of band so it follows a search |
| `pagination`, `infinite-rows` | Pages, or load-on-scroll |
| `parse-table-params`, `list-url` | Table state from and to the query string |
| `bulk-bar` | What to do with the selected rows |

How it works: the list's state (`search`, `sort`, `dir`, `page`,
`filters[field][op|value]`) is in the URL. Each control `hx-get`s the list's
own URL, targets the container and pushes the URL. The handler answers that
request (`htmx/fragment-request?` on the container id) with the container
alone plus the count via `htmx/oob`, and any other request with the full
page. A reload therefore restores the list.

Two shapes use it:

- **The entity list**: `core.ui.list/entity-list-page` over `data-table`,
  handlers in `handlers/list.clj`, rows paged by the service in SQL.
- **A list held in memory**: `wagoe.user.core.rights-ui/list-view` takes a
  spec (`:id :url :columns :search-text :sort-keys :default-sort :group-of
  :row :placeholder :empty-text :count-label :signals`; the groups spec in
  `wagoe.user.core.group-ui` is an example) and the items; `group_handlers/list-response`
  answers fragment or page. The groups page's `:signals` ("no members", "one
  member", "given to everyone") render as tabs with counts above the table
  (`signal-filters`); copy that for named filter tabs. Workflow instances use
  `list-body` and `list-row` directly (`wagoe.workflow.core.ui`).

A new list uses these helpers; it does not build its own table, search or
count.

## The entity list, piece by piece

What exists, for work on the list screen:

- **Toolbar**: count, search, view menu, refresh, New (`entity-list-page`).
- **Overview strip** (`overview-strip`): `summary-line` renders the entity's
  `:summary` aggregates and `facet-tabs` its `:facet` counts, both over the
  filtered set. The data comes from `IListOverview/list-overview`
  (`:summary`, `:facets`), fetched by `support/display-with-overview`.
- **Totals row**: page totals of `:total` money or number columns.
- **View menu** (`view-menu`, key `v`): density and visible columns, per
  entity. `admin-ux.js` saves a change with `PUT /:entity/view` into the
  user's preferences (`IUserPreferences`, key `admin.view.<entity>`) and
  localStorage; the page renders the saved one as `data-view-saved`, which
  wins over the browser's.
- **Saved filters** (`saved-filter-tabs`, keys `1`–`9`): tabs above the
  table, each the list's query string under a name, per user
  (`IUserPreferences`, key `admin.filters.<entity>`, at most 20). The forms
  post to `/:entity/saved-filters` and `/:entity/saved-filters/delete` with the address
  bar's query (`admin-ux.js` `initSavedFilters`) and land back on the list.
  A user who may write the entity can tick Share: the filter then goes to
  the tenant's shared ones (`ISharedPreferences`, user module), shown after
  the user's own to all who read the list. Only its owner or an admin may
  replace, unshare (`/:entity/saved-filters/unshare`, back to the owner's
  own) or delete it; the forms name it by `shared-id`.
- **Inline cell edit**: double-click a cell (`entity-cell`), or `i` on the
  j/k row for its first editable cell; Tab saves and edits the next once the
  table refresh settles (`admin-ux.js` `initInlineKeys`) →
  `GET /:entity/:id/:field/edit`, `PATCH /:entity/:id/:field`,
  `GET …/cancel`; `handlers/inline.clj` and `core.ui.inline-editing`.
- **Filters**: chips (`filter-summary`) and a drawer
  (`GET /:entity/filters`); params parsed by `support/parse-query-params`.
- **Keyboard**: `public/js/keyboard.js`; the hint row under the table is
  `keyboard-hints`. A new key goes in both.
- **Record drawer**: a row click opens the record beside the list
  (`core.ui.drawer`).

State kept per user or tenant (column choice, saved filters) lives in the
user module (`IUserPreferences`, `ISharedPreferences`). The admin has no
migrations yet: framework migrations live in `libs/<lib>/resources/wagoe/<lib>/migrations`
and new ids end in an odd second (development reference). An unfinished
protocol goes in a `^:no-doc` namespace until its ticket is done
(CONTRIBUTING "Unfinished work on main").

## Design tokens and CSS

All in `libs/ui-style`; read [its AGENTS.md](../ui-style/AGENTS.md).

| File | Role |
|---|---|
| `resources/public/css/wagoe-tokens.css` | The token contract: spacing, text, surfaces, borders, type, radii, with neutral defaults |
| `resources/tailwind/admin/wagoe-admin.css` | The admin's styles. Section "1. Tokens" sets the wagoe.org palette as daisyUI variables (`--color-*`, `--radius-field`, `--radius-box`), the tones (`--tone-*-fg`, `--tone-*-bg`), type and density, for light and dark (`light-dark()`); admin rules read these and the contract. Section 3 styles display roles (`c-<role>`), never fields |
| `resources/tailwind/admin.css` | Entry: imports Tailwind, daisyUI and the files above in cascade order |
| `resources/public/css/wagoe-admin.css` | Compiled `:admin-pilot` bundle, committed |

To change a style: edit the source, run `npm run build:css` (after `npm ci`
once), which builds both `daisy-admin.css` and `wagoe-admin.css`, and commit
the source and the compiled files together. `bb check:css` rebuilds and fails
when anything under `libs/ui-style/resources/public` differs; `bb check` runs it. Style a role or a
shared class, not one entity's field, so a new entity looks right unstyled.

## The dev loop

```bash
WAG_ENV=test JWT_SECRET=<32+ chars> clojure -M:repl-clj   # nREPL on 7888; test profile needs no database
```

```clojure
(go)       ; start; read the logged HTTP port, open /web/admin
(reset)    ; after a Hiccup or handler change, then refresh the browser
```

From a shell: `clj-nrepl-eval -p 7888 "(reset)"`. A CSS change needs
`npm run build:css` and a refresh, no reset. Check light and dark mode and a
narrow window. More in the [development reference](../../dev-docs/agents/development.md).

For seeded data on every screen, run the
[shop demo](../../examples/shop/README.md#the-admin-with-demo-data); stop the
REPL above first, as its REPL takes port 7888 too.

On the test profile `curl -X POST localhost:<port>/test/reset` wipes the
database, seeds an admin and returns its credentials, as the e2e suite does;
on a profile with a database, `bb create-admin` makes one.

## Tests

```bash
clojure -M:test:test/pg:test/pg-mac :admin   # macOS; drop :test/pg-mac on Linux
bb e2e                                       # browser suite; needs Chromium
```

- **Unit**: `test/wagoe/admin/core/ui_test.clj` (list-page Hiccup from
  data), `test/wagoe/admin/core/ui/cells_test.clj`,
  `test/wagoe/admin/shell/list_overview_test.clj` (`IListOverview`), and
  `test/wagoe/admin/shell/http/*_test.clj` (handlers: `list_handler_test`,
  `inline_handler_test`, `api_test`).
- **e2e**: `libs/e2e/test/wagoe/e2e/html/admin_*_test.clj`. Start from
  [admin_access_lists_test.clj](../e2e/test/wagoe/e2e/html/admin_access_lists_test.clj):
  `(use-fixtures :each fx/with-fresh-seed)`, tests tagged `^:integration ^:e2e`,
  `spel/with-testing-page`, `admin/login-as-admin!`, and
  `admin/after-swap!` around each action that makes htmx swap. Helpers in
  [helpers/admin.clj](../e2e/test/wagoe/e2e/helpers/admin.clj): `search!`,
  `sort-by-column!`, `table-headers`, `table-row-count`,
  `submit-entity-form!`, `await-htmx-ready!`. Narrow-screen geometry:
  `admin_list_cards_test`. One namespace: `bb run-e2e-server`, then
  `clojure -M:test:e2e --config-file tests.e2e.edn :e2e --focus <ns>`.

## Behaviour reference

### Access

- `:wagoe/authorization :mode :off` or `:report`: role `:admin`. `:enforce`:
  `admin.<entity>/read|write` in the user's scopes; the scoped service filters
  lists and refuses records outside them. Every page, home included, needs
  read on one entity in a scope that entity maps.
- `:scope {:domain-id :domain-id}` maps a scope key to a field, or a symbol
  names `(fn [ids] honeysql-condition)` on the entity's own table. Mapping
  `:tenant-id` keeps a tenant's admin to their tenant in every mode.
- Read without write renders the detail read-only. A belongs-to value must
  name a record the user may read.
- `:platform-fields` are read-only except to a platform admin;
  `:permissions {:delete :platform-admin}` and `{:create false}` restrict.
- `:require-role` is deprecated and enforces nothing; don't write it.
- Guides: `docs/modules/guides/pages/authorization.adoc`, `managing-access.adoc`.

### Writes and deletes

- Hard delete is the default; `:soft-delete true` turns soft delete on.
- Every has-many restricts a delete (409, naming child and count) unless it
  says `:on-delete :cascade`; cascades run in one transaction. `:min` refuses
  a delete that leaves too few children.
- An `:editable` has-many with `:min` puts child rows in the create form
  (`__child.<entity>.<index>.<field>`, at most `forms/max-child-rows`).
- On the parent's page an `:editable` has-many whose child the user may edit
  is a row of fields per child, saved, added and removed in place through the
  child's own create/update/delete (`handlers/children.clj`). Link and unlink
  go through `IChildLinks`, only where the child's foreign key may be empty
  (`forms/linkable?`); unlink keeps `:min` in its transaction, racing as `check-minimums!` does.
- The create insert writes only the form's fields: a `NOT NULL` column without
  a default that is read-only or hidden fails every create, and the create
  page says so (500). Give it a default, make it editable, or point
  `:create-redirect-url` at the module's own create page.
- `:split-table-update` needs `:create-redirect-url`.
- Many-to-many (two belongs-to, unique together): links are written as
  `:admin/links {key [id]}` with the record, read through `ILinks`.
- With `:wagoe/events`, writes publish `:admin/entity-created|updated|deleted`
  on topic `:admin` after commit; `:hide-fields` are stripped. README
  "Lifecycle Events" has the payloads.
- `:workflow {:entity-type …}` shows workflow state through
  `IEntityWorkflows`; a hard delete removes the instances in its transaction.

### Forms and dates

- `:required` is dropped for a field with a column default or in
  `:hide-fields`. Errors are `{field [message]}`; errors on fields the form
  does not show are summarised as "(not on this form)".
- `:date` is `YYYY-MM-DD`. `:instant` shows in the browser's zone (cookie
  `wagoe_tz`), else `:wagoe/settings :time-zone`, else Europe/Amsterdam, and is
  parsed in the zone it was rendered in (`__zone`). Store instants in
  `TIMESTAMP WITH TIME ZONE`.
- A checkbox posts `"true"`, and with its hidden twin `["false" "true"]`:
  treat every form value as possibly a vector.
- On an edit, the box of a NULL that is not required has no hidden twin: left
  alone it sends nothing, and the NULL stays (`introspection/keeps-null?`).

### Column widths

`base/list-column-weight` weighs a column by display role, then by type and
field name; `{:width N}` on a field overrides it. `bb ai admin-entity` emits
`:width` only where the default is wrong.

## HTMX and forms

- An HTMX response's root must match `hx-target`; other parts go out of band:
  `(support/htmx-fragment-response request table [[:span#badge n]])`.
- A fragment URL opened directly redirects to its full page (see
  `entity-table-fragment-handler`); a cache must not mix the two (`Vary`).
- HTMX requests carry the CSRF token automatically; a plain
  `[:form {:method "post"}]` starts with `(csrf/hidden-field)`
  (`wagoe.platform.core.csrf`).
- A flash is one map; pass `(:flash request)` to the layout, which shows it as
  a toast.
- Keep inline JavaScript short; logic goes in `libs/ui-style/resources/public/js/`.
