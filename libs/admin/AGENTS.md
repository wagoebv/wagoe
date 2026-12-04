# Admin Library - Development Guide

> For general conventions, testing commands, and architecture patterns, see the [root AGENTS.md](../../AGENTS.md).

## Purpose

Admin UI and CRUD management tooling for Wagoe entities, including HTMX-driven views, forms, and module-owned entity configuration.

## Key Namespaces

| Namespace | Purpose |
|-----------|---------|
| `wagoe.admin.core.ui` | Facade over `wagoe.admin.core.ui.*` (list, detail, filters, drawer, layout, inline editing) |
| `wagoe.shared.ui.core.icons` | Shared Lucide icon rendering used by admin and other modules |
| `wagoe.admin.shell.http` | Admin routes; handlers in `wagoe.admin.shell.http.handlers.*` |

## Admin Entity Configuration

Admin entity configurations are modular — each module owns its entity config in `resources/conf/{env}/admin/{module}.edn`.

**For the full configuration reference** (all keys, field types, filter operators, JOIN queries, has-many relations), see **[`README.md`](README.md)**.

```
resources/conf/dev/
├── config.edn              ← Main config, uses #include
└── admin/
    ├── users.edn
    ├── products.edn
    └── orders.edn
```

**Main config uses Aero's `#include`**:
```clojure
:wagoe/admin
{:enabled?         true
 :base-path        "/web/admin"
 :entity-discovery {:mode :allowlist :allowlist #{:users :products}}
 :entities         #merge [#include "admin/users.edn"
                           #include "admin/products.edn"]
 :pagination       {:default-page-size 20 :max-page-size 200}}
```

**Adding a new entity**: create `admin/{module}.edn` and add it to `:entities #merge [...]`.
Also add the entity keyword to `:entity-discovery :allowlist`.

**Access** (`wagoe.admin.core.permissions`): role `:admin` under `:wagoe/authorization :mode :off` or `:report`;
`admin.<entity>/read|write` in the user's scopes under `:enforce`, the scoped service
(`shell.scoped-service`) filtering lists and refusing records outside them. An entity maps scope keys with
`:scope {:domain-id :domain-id}` (a field) or a symbol naming `(fn [ids] honeysql-condition)`, its bare columns
the entity's own table's (it runs as `pk IN (SELECT pk FROM table WHERE …)`). Every page, the home too, needs read
on one entity in a scope that entity maps.
An entity that maps `:tenant-id` under `:scope` is also kept to the caller's tenant in every mode: a tenant's admin
sees only their tenant's records, and another tenant's is not found (BOU-954; `users.edn` maps it).
Read opens the detail page; without write it renders read-only. Many-to-many titles are scoped by the linked
entity's read, and a save keeps the links the user could not see.
A belongs-to value must name a record the user may read, else the save fails on that field; an unchanged one
and one into an entity the admin does not expose are not checked (BOU-997).
`:require-role` is deprecated and enforces nothing (outside `:off` it logs a warning); `wagoe add admin` and `bb setup` no longer write it.
Moving an app to `:enforce`: `docs/modules/guides/pages/authorization.adoc`.
Granting entity access as an administrator: `docs/modules/guides/pages/managing-access.adoc`.

**Tabs on the edit page**: `:detail-tabs [{:key :rights :label … :href "/web/users/{id}/rights"}]` links a record's
other pages as tabs beside the form; `{id}` is the record's key, and the optional `:key` is what that page marks active. A symbol names a var holding the list:
`admin/users.edn` says `wagoe.user.core.rights-ui/detail-tabs`, which the user module's pages render too.

**Timezones**: `{:timezone {:options-source :timezones}}` makes a string field a combobox over the IANA zones, served by
`/:entity/options/:field` like a foreign key's.

---

## Column Widths in List View

List-view column widths are resolved in three layers:

**Layer 1 — display role, then type/name heuristic** (`list-column-weight` in `core/ui/base.clj`): a column's display role (ADR-040) sets its weight — `:title` 5, `:relation`/`:email` 4, `:date`/`:datetime`/`:money`/`:url` 3, `:boolean` 1, `:enum`/`:number`/`:count`/`:percent`/`:identifier` 2. Any other role (`:text` among them) falls back to `:type` and field name:

| Type / name pattern | Weight |
|---|---|
| `:boolean` | 1 |
| `:enum`, `:int`, `:decimal`, `:uuid`, `:json`, `:binary` | 2 |
| `:date`, `:instant` | 3 |
| `:string` + name matches description/bio/body/address/notes/comment/… | 6 |
| `:string` + name matches name/email/title/slug/url/label/… | 4 |
| `:string` (other) | 3 |
| `:text` | 6 |

**Layer 2 — manual `:width` override**: add `{:width N}` (positive int, min 1) to a field config to override the heuristic for that field. Use when the heuristic default is wrong for a specific domain field.

**Layer 3 — AI suggestion via `bb ai admin-entity`**: when generating an entity config, the AI reads the same defaults and only emits `:width` for fields whose semantics differ from layer 1 (e.g. `:sku` → `{:width 1}`, narrow code field). Prefer letting `bb ai admin-entity` set initial `:width` values; adjust manually if the rendered table needs further tuning.

```clojure
;; Layer 2 example — manually narrow a ref code column
{:ref {:type :string :label "Ref" :width 1}}

;; No :width needed — heuristic already gives :description weight 6
{:description {:type :string :label "Description"}}
```

---

## Linting the configs (BOU-905)

`bb check:admin` (in `bb check`) lints every entity config against the columns
of an in-memory H2 that every migration on the classpath has run on: secret
columns not hidden, admin files nothing includes, fields that are no column,
and more (`bb guide admin` lists the `ADM-` rules). The rules are data in
`wagoe.admin.core.lint`; `wagoe.admin.shell.check` gathers the facts. An entity
skips a rule with `^{:wagoe/lint-ignore {:ADM-005 "reason"}}` on its config.
ADM-009 to ADM-012 only warn until BOU-904 gives them a fix; ADM-009 compares
with the schemas `.wagoe/check-admin.edn` names under `:schemas`.

## Common Configuration Gotchas

### 1. Entity Not Visible in Sidebar

**Cause**: Entity keyword not in `:entity-discovery :allowlist`.

```clojure
;; ❌ WRONG — products.edn exists but entity is not in allowlist
:entity-discovery {:mode :allowlist :allowlist #{:users}}

;; ✅ CORRECT
:entity-discovery {:mode :allowlist :allowlist #{:users :products}}
```

### 2. Filters Not Appearing for a Field

**Cause**: The filter offers the entity's `:list-fields` (every field when there are none) that are table columns, plus its many-to-many relations. A field outside `:list-fields`, or one marked `:filterable false`, gets no filter.

```clojure
;; ❌ WRONG — :status is not a list column, so no filter in dropdown
:list-fields [:name :email]

;; ✅ CORRECT
:list-fields [:name :email :status]
```

Note: `:filterable false` explicitly disables a field from the filter dropdown (use this for fields covered by free-text `:search-fields`).

### 3. query-overrides — WHERE Clause Hits Wrong Table

**Cause**: `:field-aliases` missing for a field used in search/filter/sort.

When you define `:query-overrides`, all fields used in `WHERE` or `ORDER BY` clauses must be listed in `:field-aliases` pointing to their qualified `table.column` reference. Without this, the query uses the bare keyword (e.g. `:email`) which is ambiguous when two tables have the same column name.

```clojure
;; ❌ WRONG — :email used in search but not aliased → ambiguous column error
:query-overrides
{:from   [[:auth_users :a]]
 :join   [[:users :u] [:= :a.id :u.id]]
 :select [:a.id :a.email :u.name]}
;; :search-fields [:email] → generates WHERE email ILIKE ... → ambiguous!

;; ✅ CORRECT — alias every field used in search/filter/sort
:query-overrides
{:from          [[:auth_users :a]]
 :join          [[:users :u] [:= :a.id :u.id]]
 :select        [:a.id :a.email :u.name]
 :field-aliases {:id    :a.id
                 :email :a.email
                 :name  :u.name}}
```

### 4. soft-delete with query-overrides — Wrong Table Updated

**Cause**: `:soft-delete-table` not specified when using `:query-overrides`.

The service soft-deletes by running `UPDATE <table> SET deleted_at = ? WHERE id = ?`. It updates the entity's `:table-name` unless told otherwise, so if `deleted_at` lives on a different table (e.g. `auth_users` not `users`), you must specify it explicitly.

```clojure
:query-overrides
{:from              [[:auth_users :a]]
 :join              [[:users :u] [:= :a.id :u.id]]
 ...
 :soft-delete-table :auth_users}   ; ← required when deleted_at is not in first :from table
```

### 5. has-many — Child Not Shown

**Checklist**:
- `:entity` key must match the entity keyword in `:entity-discovery :allowlist`
- `:table` must be the actual DB table name (snake_case keyword)
- `:foreign-key` is the FK column on the **child** table (kebab-case)

```clojure
:has-many
[{:entity      :order-items    ; must be in allowlist
  :table       :order_items    ; DB table (snake_case)
  :foreign-key :order-id       ; FK on order_items table (kebab-case)
  :label       "Order Items"
  :fields      [:product-name :quantity]}]
```

---

## Lifecycle Events (BOU-492)

With `:wagoe/events` configured, admin writes publish on topic `:admin`, after
the write commits:

| Type | Payload |
|---|---|
| `:admin/entity-created` | `{:entity :invoices :id <uuid> :attrs {...}}` |
| `:admin/entity-updated` | same, plus `:prior {...}`; also for inline edits |
| `:admin/entity-deleted` | same; `:attrs` is the record as it was; one per record on bulk delete |

- Wiring: `ig-config` refs `:wagoe/events` only when it is in `:enabled`, and
  `create-admin-service` wraps the service in `PublishingAdminService` only
  when given a publisher. Without a bus the old code runs unchanged.
- A failed publish is logged at warn; the request still succeeds. Publishing
  is synchronous, so a bulk delete stops at the first failure and logs how many
  it skipped, rather than waiting out the broker timeout once per row.
- `:prior`, and `:attrs` on delete, are best-effort: they are read before the
  write, outside its transaction, so a concurrent write can make them stale.
- Bulk delete reads the records in one query and publishes only when the
  delete count equals the number read; otherwise it logs and publishes none,
  since it cannot tell which rows another request deleted first.
- `:hide-fields` are stripped from `:attrs` and `:prior`.
- Nothing is published for a write that changed nothing (unknown id).
- On `:redis`, a `PGobject` (jsonb) column arrives as its JSON string; the
  in-memory bus hands over the object itself.

Example subscriber that starts a workflow: see "Lifecycle Events" in
[README.md](README.md).

---

## Deletes, children, workflows (BOU-563)

- **Hard delete is the default.** A `deleted_at` column no longer switches soft
  delete on; set `:soft-delete true`. `parse-table-metadata` always answers
  `:soft-delete false`.
- **Every has-many restricts** unless its entry says `:on-delete :cascade`:
  while it has live rows the delete is refused with `:conflict`, 409, naming
  the child and the count. That covers detected has-many (users of a tenant,
  who may belong to several) and display-only configs written before BOU-563,
  which must not start deleting children on upgrade.
- **`:on-delete :cascade` children follow the parent** (`delete-tree!` in
  `shell/service.clj`), recursively, in one transaction; a restrict anywhere
  in the tree rolls it all back. Hard: children are deleted first, so no
  `ON DELETE CASCADE` is needed. Soft: children with a `deleted_at` column get
  one; children without are left.
- **Every removed row publishes `:admin/entity-deleted`**, cascaded children
  included. The row is read in the transaction just before it is deleted, and
  published after the commit. `PublishingAdminService` gets the removed rows
  through the private `IRemovingDelete`; an inner service without it keeps the
  old read-before, count-after path.
- **`:min` on a has-many** refuses a delete or bulk delete that would leave a
  parent with fewer children: `:type :conflict`, and the delete handlers answer
  409 with an error toast. It is checked before the delete, outside its
  transaction. A scaffolded API refuses the same delete with the same 409
  `conflict` (BOU-589).
- **Create with children (BOU-570).** An `:editable` has-many with `:min` puts
  `:min` child rows in the parent's create form (`forms/nested-relationships`
  picks them; a child with its own create flow is left out). Rows are named
  `__child.<entity>.<index>.<field>`; `GET /:entity/new/rows/:child` returns
  one more, and "Remove" drops one in the browser. The handler parses and
  validates each filled row, and `create-entity-with-children` inserts parent
  and rows in one transaction, refusing fewer than `:min` (`:too-few`) and
  naming a refused row (`:child {:entity :index}`). Blank rows are skipped.
  An index is at most nine digits; a `__child.` parameter with another is
  dropped. Added rows get a random index, so replicas do not collide, and
  two rows under one index (a field sent twice) are refused on that row.
  More than `forms/max-child-rows` (500) rows is refused before any is
  parsed, in the handler and in the service (`:too-many`).
- **Unknown entity-config keys fail at startup.** `schema/EntityOverrides` is a
  closed schema, checked by `create-schema-repository`; the error names the
  path. Add a key there when the admin starts reading one.
- **Workflow state.** `:workflow {:entity-type :invoice}` on an entity shows a
  Workflow column on the list and a state line on the detail page, linking to
  `/web/admin/workflows/:id`. A hard delete removes the entity's instances and
  audit log inside its own transaction (`remove-entity-workflows!` gets the
  tx; a failure rolls the delete back). A soft delete keeps them, so a restore
  keeps its history. A store on another datasource than the admin's cannot
  join the transaction and removes them on its own, non-atomically. The
  admin reaches workflow only through `wagoe.platform.ports.admin/IEntityWorkflows`
  in core, so neither depends on the other (BOU-880); `shell.entity-workflows`
  also takes the deprecated `ports/IEntityWorkflows`. Workflow builds
  `:wagoe/workflow-admin` when both modules are on, and `ig-config` refs it only
  when `:wagoe/workflow` is enabled, as with events. No library but the admin may
  declare `wagoe/admin` (`bb check:deps`).
- **Foreign keys are pickers.** A field some has-many names as its
  `:foreign-key` renders as a select over the parent's rows, labelled by the
  parent's first search or list field, unless its config picks a widget other
  than a text input. Only while every parent fits in `:max-page-size`; past it
  the field stays a text input rather than offer a subset.
- **Epoch millis** in a timestamp column render like ISO text.

## Many-to-many through a join table (BOU-778)

- **Detection.** `introspection/join-keys`: two belongs-to, unique together
  (`:unique-keys`, from the new `unique-keys` method of the platform's
  `DBAdapter`), no column but those, the primary key and timestamps.
  `:join-table` true/false overrides. Both parents must be allowlisted
  (`join-parents`), else it stays a child.
- **Config.** `with-many-to-many` adds `:many-to-many [{:key :entity :through
  :table :foreign-key :other-key :label}]` to each side and `:join-keys` +
  `:sidebar-hidden` to the join entity. `inverse-has-many` skips join tables.
- **Writes.** `:admin/links {key [id]}` in the data of `create-entity` /
  `update-entity`; `sync-links!` diffs the join rows in the write's
  transaction; a writer is called inside it, its own transactions joined.
  Unknown keys or records are a `:validation-error` on the key. Hard deletes
  remove join rows, a writer's too. A link to a soft-deleted record survives an update.
- **Reads.** `ports/ILinks` `linked-records`; the list overview's `:links`
  uses ROW_NUMBER for the first three per row. Filters `{key {:op :has|:has-not
  :value id}}` become EXISTS in `list-where`.
- **Form.** `forms/split-link-params` reads the key params, named in
  `__links` so an empty selection still clears. `support/link-fields` picks
  checkboxes (≤ 10 records) or the multiple combobox.

## Required fields and form errors (BOU-570)

- `introspection/for-create` drops `:required` from a field with a column
  default (`:default-value`, from `get-table-info` `:default` on every
  engine) or in `:hide-fields`. The create form renders with it, and
  `validate-entity-data` applies it to data without a primary key: the port
  has no create flag, and an update validates the merged row, which has one.
  An empty field with a default is left out of the insert, so it gets it.
- `validate-entity-data` returns `{field [message]}`; the handlers use it
  as is. They used to pass it through `explain->field-errors`, which reads
  Malli explain data and returned nothing: 422 with no field marked.
- `forms/off-form-errors` are errors on fields the form does not show. The
  error summary names them "(not on this form)", and `log-rejected!` logs them
  at warn. Other rejections log at info.

---

## UI/Frontend Development

### Technology Stack

| Technology | Purpose | Location |
|------------|---------|----------|
| **Hiccup** | HTML generation | `libs/{library}/src/wagoe/{library}/core/ui.clj` |
| **HTMX** | Dynamic interactions | Inline attributes in Hiccup |
| **daisyUI / Tailwind** | CSS system | `libs/ui-style/resources/tailwind/admin.css` |
| **Lucide Icons** | Icon system | `libs/shared-ui/src/wagoe/shared/ui/core/icons.clj` |

### UI Architecture Principles

1. **Server-side rendering**: All HTML generated via Hiccup (no build step)
2. **Progressive enhancement**: HTMX for dynamic behavior
3. **Design tokens**: Stable contract in `libs/ui-style/resources/public/css/wagoe-tokens.css`
4. **Icon library**: Use Lucide icons, never emoji in UI (CLI emoji is OK)
5. **Bundle contract**: Use `wagoe.ui-style` bundles (via shared layout fns), never ad-hoc `:css [...]` lists in feature namespaces

### Common UI Patterns

#### REPL Reload for UI Changes

```bash
# After modifying any ui.clj file
clj-nrepl-eval -p <port> "(require '[integrant.repl :as ig-repl]) (ig-repl/reset)"
```

**Important**: UI changes require REPL reload to take effect.

#### JavaScript in Hiccup Attributes

```clojure
;; ❌ WRONG - Inconsistent or broken logic
[:input {:type "checkbox"
         :onchange "if (this.checked) { /* count all */ } else { /* show 0 */ }"}]

;; ❌ ALSO WRONG - Queries before DOM updates complete
[:input {:type "checkbox"
         :onchange "elements.forEach(el => el.checked = this.checked);
                    const checked = document.querySelectorAll('input:checked').length;
                    document.getElementById('count').textContent = checked + ' selected';"}]

;; ✅ CORRECT - Use setTimeout to query AFTER DOM updates
[:input {:type "checkbox"
         :onchange "elements.forEach(el => el.checked = this.checked);
                    setTimeout(() => {
                      const checked = document.querySelectorAll('input:checked').length;
                      document.getElementById('count').textContent = checked + ' selected';
                    }, 0);"}]
```

**Key Lesson**: When toggling multiple elements, always query the actual DOM state AFTER the update completes. Use `setTimeout(..., 0)` to defer the query to the next event loop tick, ensuring all `.checked` properties are updated first.

#### Icon Usage

```clojure
;; ❌ WRONG - Using emoji
[:button "🗑️ Delete"]

;; ✅ CORRECT - Using Lucide icons
[:button
 (icons/icon :trash {:size 18})
 " Delete"]

;; Available in: libs/shared-ui/src/wagoe/shared/ui/core/icons.clj
```

#### HTMX Loading States

```clojure
;; Add loading indicators to forms
[:form {:hx-post "/api/endpoint"
        :hx-indicator "#spinner"}
 [:button "Submit"]
 [:span#spinner.htmx-indicator "Loading..."]]
```

#### CSRF Tokens in Forms

State-changing requests are CSRF-protected (see platform AGENTS.md → CSRF Protection).

- **HTMX forms** (`hx-post`/`hx-put`/`hx-delete`) — nothing to do; the global
  `htmx:configRequest` listener attaches `X-CSRF-Token` from the page `<meta>` tag.
- **Plain `[:form {:method "post"}]`** — splice `(csrf/hidden-field)` as the first
  child (`require [wagoe.platform.core.csrf :as csrf]`). It reads the token bound
  for the current request, so no threading is needed:

```clojure
[:form {:method "post" :action "/web/logout"}
 (csrf/hidden-field)
 [:button "Logout"]]
```

### UI Component Hierarchy

```
libs/shared-ui/src/wagoe/shared/ui/core/
├── layout.clj            # Page layouts, navigation
├── icons.clj             # Icon definitions (Lucide)
└── components.clj        # Reusable components

libs/admin/src/wagoe/admin/core/
├── ui.clj                # Facade over ui/*
└── ui/                   # list, detail, filters, drawer, layout, cells, inline editing

libs/{module}/src/wagoe/{module}/core/
└── ui.clj                # Module-specific UI components
```

### CSS Architecture

**Location**: `libs/ui-style/resources/public/css/`

```
public/css/
├── wagoe-tokens.css     # stable token contract (Wagoe defaults)
├── app.css              # component styles (uses tokens only)
├── daisy-admin.css      # compiled: the :pilot bundle's daisyUI/Tailwind
└── wagoe-admin.css      # compiled: the whole :admin-pilot bundle, one file
tailwind/
├── pilot.css            # entry for daisy-admin.css
├── pilot-rules.css      # daisy styling of the shared class contract
├── admin.css            # entry for wagoe-admin.css: imports the rest in cascade order
└── admin/
    └── wagoe-admin.css  # the admin's base styles, wagoe.org tokens and display roles (ADR-040)
```

Edit the sources, then `npm run build:css`; the compiled files are committed.

daisyUI/Tailwind on `wagoe-tokens.css` is the one CSS system. Use central
bundle keys from `wagoe.ui-style`:
- `:pilot` — the default for `page-layout`; user/profile/audit pages
- `:admin-pilot` — admin CRUD pages

**CSS Organisation Rules**:
1. Component CSS (`app.css`, `tailwind/admin/*.css`) must only reference token variables — never hardcode values
2. All token variables are defined in `wagoe-tokens.css`; a theme file overrides them
3. Dark mode is handled via `[data-theme="dark"]` and `@media (prefers-color-scheme: dark)` in the token file — no duplicate declarations in component CSS

**Example — writing component CSS**:
```css
/* ✅ Use design tokens */
.button {
  padding: var(--space-2) var(--space-4);
  background: var(--color-primary);
  border-radius: var(--radius-md);
  transition: all var(--transition-normal);
}

/* ❌ Don't hardcode values */
.button {
  padding: 8px 16px;
  background: #3b82f6;
  border-radius: 6px;
}
```

### Theming System

`wagoe-tokens.css` is the **token contract** — every variable component CSS can
reference, with neutral Wagoe navy/green defaults. Self-contained (no imports,
works offline and in JAR deployments). daisyUI's theme colours
(`--color-base-*`, `--color-primary`) come from daisyUI; the admin's are set in `tailwind/admin/wagoe-admin.css`.

**Reference** — tokens available for use in component CSS:

```
Colors       --color-primary, --color-accent, --color-secondary
             --color-success / -hover / -bg / -border
             --color-warning / -hover / -bg / -border
             --color-error   / -hover / -bg / -border
             --color-info    / -hover / -bg / -border
             --color-neutral-50 … --color-neutral-800

Surfaces     --surface-0 (base) … --surface-4 (elevated)
Text         --text-primary, --text-muted, --text-faint, --text-inverse
Borders      --border-default, --border-strong, --border-focus, --border-accent

Effects      --shadow-sm, --shadow-md, --shadow-lg, --shadow-xl, --shadow-2xl
             --shadow-focus
             --glow-primary, --glow-primary-strong (none by default)
             --glow-accent, --glow-error, --glow-warning, --glow-info
             --gradient-hero, --gradient-accent, --gradient-subtle, --gradient-card

Typography   --font-sans, --font-display, --font-mono
             --text-xs … --text-4xl
             --font-normal, --font-medium, --font-semibold, --font-bold
             --leading-tight, --leading-normal, --leading-relaxed

Spacing      --space-0 … --space-20
Layout       --nav-width, --topbar-height, --content-max-width, --table-row-height
Radii        --radius-sm, --radius-md, --radius-lg, --radius-xl, --radius-full
Transitions  --transition-fast, --transition-normal, --transition-slow, --transition-bounce
Z-index      --z-dropdown … --z-toast
```

### Rolling Your Own Theme

Add a theme file that overrides the variables you want; the rest cascade from
`wagoe-tokens.css`:

1. Create `resources/public/css/my-brand.css`:
```css
:root {
  --color-primary:       #0d9488;
  --color-primary-hover: #0f766e;
  --color-accent:        #f59e0b;
}

[data-theme="dark"] {
  --color-primary: #2dd4bf;
  --color-accent:  #fbbf24;
}
```

2. Pass it to `page-layout` via the `:css` opt (replaces the default list).
   A page that picks its own `:css` loses `body.wagoe-default`; add it back for
   the default element styling:
```clojure
(layout/page-layout
  "My Page" content
  {:css        (conj (ui-style/bundle :pilot) "/css/my-brand.css")
   :body-attrs {:class "wagoe-default"}})
```

**Tips for custom themes**:
- You only need to override variables that differ from your defaults; unoverridden variables cascade from `wagoe-tokens.css`
- Always provide both `:root` and `[data-theme="dark"]` blocks for dark mode support
- The `--font-sans` / `--font-display` tokens control typefaces — pair with a CDN or self-hosted font `@font-face`

---

## Gotchas

### 1. Checkbox value mismatch — `"true"` not `"on"`

**Problem**: Handler checks `(= "on" (get form-data "field"))` but checkbox sends `"true"`.

**Root Cause**: `ui/checkbox` renders `value="true"` (not `"on"`). With the hidden+checkbox pattern, a checked box sends both `"false"` and `"true"` — Ring parses as vector `["false" "true"]`.

**Solution**: Always handle all cases:
```clojure
(let [v (get form-data "send-welcome")]
  (or (= "on" v) (= "true" v)
      (and (sequential? v) (some #{"on" "true"} v))))
```

### 2. Form Parsing - Array Values from Checkboxes

**Problem**: Checkboxes using hidden field + checkbox pattern submit as arrays `["false", "true"]`.

**Symptom**: `ClassCastException: PersistentVector cannot be cast to CharSequence`

**Root Cause**: HTML forms with this pattern:
```html
<input type="hidden" name="active" value="false">
<input type="checkbox" name="active" value="true" checked>
```
Both values are submitted when checkbox is checked, resulting in an array.

**Solution**: Normalize array values in form parsing:
```clojure
(defn parse-form-params [params entity-config]
  (reduce-kv
    (fn [acc field-name value]
      (let [; Handle array values - take the last value
            normalized-value (if (vector? value)
                              (last value)
                              value)]
        ; ... rest of parsing logic using normalized-value
        ))
    {}
    params))
```

**Prevention**: Always assume form values might be arrays (Ring can submit multiple values for same field name).

### 2. Flash Messages - Map vs Sequence Confusion

**Problem**: Iterating over flash message map produces invalid Hiccup.

**Symptom**: `IllegalArgumentException: No implementation of method: :write-body-to-stream`

**Root Cause**: Code expecting sequence of messages, but receiving single map:
```clojure
;; ❌ WRONG - Iterating over map structure
(for [[type message] flash]  ; flash is {:type :error :message "..."}
  [:div {:class (str "alert-" type)} message])
;; Produces: [:div {:class "alert-type"} :error] [:div {:class "alert-message"} "..."]
```

**Solution**: Access map keys directly:
```clojure
;; ✅ CORRECT - Direct map access
(when flash
  [:div {:class (str "alert alert-" (name (:type flash)))}
   (:message flash)])
```

**Prevention**: Be explicit about data structure contracts. If flash is a map, document it and access it as a map. Don't iterate over maps unless you truly want key-value pairs.

### 3. HTMX Target Mismatch - Fragment Nesting

**Problem**: HTMX replaces target with response that contains duplicate parent elements.

**Symptom**: Clicking table header to sort adds extra filter box to page.

**Root Cause**:
- HTMX targets `#entity-table-container`
- Server returns `#filter-table-container` (which contains filter builder + table)
- HTMX replaces table with entire filter-table container
- Result: Nested duplicate filter builders

**Solution**: Ensure HTMX response matches the target selector:
```clojure
;; ❌ WRONG - Returning parent container when targeting child
(defn table-fragment-handler [request]
  (htmx-fragment-response
    [:div#filter-table-container     ; Parent
     (render-filter-builder ...)     ; Filter
     [:div#entity-table-container    ; Child (the actual target)
      (render-table ...)]]))

;; ✅ CORRECT - Return exactly what's targeted
(defn table-fragment-handler [request]
  (htmx-fragment-response
    [:div#entity-table-container     ; Match the hx-target
     (render-table ...)]))
```

**Prevention**:
- HTMX target selector should match the root element of the response
- Use `hx-target="#foo"` → response should have `[:div#foo ...]` as root
- Keep filter UI outside HTMX-updated regions if it shouldn't change
- To update another part of the page as well (a badge, a toast), pass it as
  the third argument rather than widening the root:
  `(support/htmx-fragment-response request table [[:span#badge n]])` swaps
  each extra element out of band, by id (`wagoe.shared.ui.core.htmx/oob`)

### 4. Split-Table Entities Missing `:create-redirect-url`

**Problem**: Clicking "New" on a split-table entity in admin crashes with `StreamableResponseBody` / `PersistentArrayMap` error.

**Symptom**: `java.lang.IllegalArgumentException: No implementation of method: :write-body-to-stream of protocol: #'ring.core.protocols/StreamableResponseBody found for class: clojure.lang.PersistentArrayMap`

**Root Cause**: When an entity has `:split-table-update` but no `:create-redirect-url`, the admin renders its own generic create form. On submit, `create-entity` throws `:cannot-create-split-table-entity` because the generic flow only writes to one table. The exception bubbles to Reitit's `exception/exception-middleware`. (The crash itself is fixed as of BOU-321: error responses no longer set their own `Content-Type`, so Muuntaja encodes them — including on an `Accept: text/html` request, which falls back to the default format. The pairing below is still required, or the create form 500s instead of working.)

**Solution**: Always pair `:split-table-update` with `:create-redirect-url`:
```clojure
;; ❌ WRONG — split-table without create redirect
{:users
 {:split-table-update {:secondary-table  :auth_users
                       :secondary-fields #{:email :active}}}}

;; ✅ CORRECT — redirect to module's dedicated create flow
{:users
 {:create-redirect-url "/web/users/new"
  :split-table-update  {:secondary-table  :auth_users
                        :secondary-fields #{:email :active}}}}
```

**Prevention**: Introspection reports the missing pairing as a config error, and the create page shows it with status 500 instead of a form (as in #5).

### 5. A NOT NULL Column Off the Create Form

The create insert writes only the form's fields (plus `:hide-fields`, which a request may still supply), so a `NOT NULL` column with no default that is read-only or not in `:editable-fields` fails every create. Exempt: `:id`, `:created-at` and `:updated-at`, which the admin fills, and identity and computed columns, which the database fills. Introspection logs this as a config error and the create page shows it, naming the entity and column, with status 500 (BOU-494). Fix: give the column a default, or make the field editable.

When the column is derived by another module (tenants' `schema_name`, set at
provisioning), neither fix applies: point `:create-redirect-url` at that
module's create page, or, if it has none, set `:permissions {:create false}`.
That hides "New" and answers create with a 403 admin page; `:create-hint
"POST /api/v1/tenants"` tells the user where to go instead (BOU-534).

`:platform-fields #{:status :settings}` makes fields read-only to anyone but a
platform admin: a tenant's admin edits their tenant's name, not its status or
limits. `:permissions {:delete :platform-admin}` lets only a platform admin
delete (BOU-1011).

### 6. Direct Navigation to HTMX Fragment Endpoints

**Problem**: Refreshing page on HTMX fragment URL shows unstyled HTML.

**Symptom**: URL changes to `/web/admin/users/table?sort=...`, page loses CSS.

**Root Cause**: HTMX `hx-push-url` updates browser history with fragment endpoint URLs. When user refreshes, browser requests fragment (HTML without layout) as a full page.

**Solution**: Detect non-HTMX requests and redirect to full page:
```clojure
(defn entity-table-fragment-handler [request]
  (let [is-htmx? (get-in request [:headers "hx-request"])]
    ; Redirect non-HTMX requests back to full page
    (when-not is-htmx?
      (let [query-string (:query-string request)
            redirect-url (str "/web/admin/users"
                             (when query-string (str "?" query-string)))]
        (throw (ex-info "Redirect to full page"
                        {:type :redirect
                         :location redirect-url
                         :status 303}))))
    ; ... normal fragment response
    ))
```

**Prevention**:
- Always check `hx-request` header in fragment-only endpoints
- Redirect non-HTMX requests to corresponding full page routes
- Preserve query parameters in redirect for proper state restoration
- Ensure error interceptor handles `:redirect` type with proper HTTP redirects

---

## Additional UI Notes

- Keep inline JavaScript short. Move multi-step logic to `libs/ui-style/resources/public/js/`.
- Keep related event handlers consistent (`select-all` and item checkboxes should compute counts the same way).
- Use Lucide icons in UI; avoid emoji in interface components.

---

## Testing

```bash
clojure -M:test:test/pg :admin
```

### UI Testing Checklist

When making UI changes, always test:

- [ ] **Desktop view** (1920x1080)
- [ ] **Mobile view** (375x667)
- [ ] **Dark mode** (toggle and verify all elements)
- [ ] **Keyboard navigation** (Tab, Enter, Escape)
- [ ] **Loading states** (HTMX indicators work)
- [ ] **Form validation** (error messages display)
- [ ] **JavaScript interactions** (event handlers work correctly)

## UI Development Workflow

1. **Modify Hiccup** in `src/{module}/core/ui.clj`
2. **Reload REPL** via `clj-nrepl-eval -p <port> "(ig-repl/reset)"`
3. **Refresh browser** (Cmd+R / Ctrl+R)
4. **Test in both light and dark mode**
5. **Test responsive behavior** (resize window)
6. **Commit changes** (after explicit user permission)

## Links

- [Library README](README.md) — full entity configuration reference (all keys, field types, filters, JOINs, has-many)
- [Root AGENTS Guide](../../AGENTS.md)

## Dates and times

Two field types, two rules (BOU-519):

- **`:date`** is a calendar date: `YYYY-MM-DD`, no time part, no zone. A submitted value in any other shape is a field error (BOU-521).
- **`:instant`** is an absolute moment. The form shows and reads it in one zone: the browser's (the `wagoe_tz` cookie that `init.js` sets), else `:time-zone` from `:wagoe/settings`, else Europe/Amsterdam. That is presentation only: storage is zone-aware and the JVM runs in UTC (BOU-431), so the display zone never changes what is stored. The zone is shown next to the input, and the form carries it back in a hidden `__zone` field, so a value is always parsed in the zone it was rendered in (BOU-523).

```clojure
;; resources/conf/<env>/config.edn
:wagoe/settings {:time-zone "Europe/Amsterdam"}   ; an IANA name; an unknown one fails at boot
```

Store instants in `TIMESTAMP WITH TIME ZONE` columns — the scaffolder does (BOU-522). On PostgreSQL a plain `TIMESTAMP` drops the zone of a value written into it, so its meaning depends on the server's zone.
