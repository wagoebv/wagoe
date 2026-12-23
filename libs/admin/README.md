# wagoe/admin

[![Status](https://img.shields.io/badge/status-stable-brightgreen)]()
[![Clojure](https://img.shields.io/badge/clojure-1.12+-blue)]()
[![License](https://img.shields.io/badge/license-EPL--2.0-green)]()
[![Clojars Project](https://img.shields.io/clojars/v/com.wagoe/wagoe-admin.svg)](https://clojars.org/com.wagoe/wagoe-admin)

Auto-generated CRUD admin interface with database schema introspection, filtering, sorting, and role-based access control.

---

## Installation

**deps.edn** (recommended):
```clojure
{:deps {com.wagoe/wagoe-admin {:mvn/version "1.4.1"}}}
```

---

## Features

| Feature | Description |
|---------|-------------|
| **Auto-CRUD** | Automatic CRUD interface from database schema |
| **Schema Introspection** | Discover database structure at runtime |
| **Filtering** | Dynamic filter builder with multiple operators |
| **Sorting** | Click-to-sort column headers |
| **Pagination** | Built-in pagination for large datasets |
| **Access Control** | The `:admin` role, or per-entity read/write rights under `:enforce` |
| **Field Ordering** | Configure preferred field order in forms |
| **Field Grouping** | Group related fields with section headings |
| **Soft Delete** | Mark records as deleted without removing from DB |
| **Has-Many Relations** | Show related records inline on detail page |
| **JOIN Queries** | Override queries for multi-table views |
| **HTMX Integration** | Dynamic updates without full page reloads |

---

## Requirements

- Clojure 1.12+
- wagoe/platform
- wagoe/user

---

## Quick Start

### 1. Module Registration

```clojure
(ns myapp.main
  (:require [wagoe.admin.shell.module-wiring]  ; Auto-registers module
            [wagoe.user.shell.module-wiring]   ; Required for auth
            [wagoe.platform.shell.system.wiring :as wiring]
            [wagoe.config :as config]
            [myapp.system-config :as sys-config]))   ; your Integrant config

(defn -main [& args]
  (wiring/start! (sys-config/ig-config (config/load-config))))
```

### 2. Top-level Configuration

Add to `resources/conf/dev/config.edn`:

```clojure
:wagoe/admin
{:enabled?         true
 :base-path        "/web/admin"       ; URL prefix for all admin pages

 ;; Which entities to expose in the admin UI
 :entity-discovery {:mode      :allowlist
                    :allowlist #{:users :products :orders}}

 ;; Per-entity configuration (use Aero #include for separate files)
 :entities         #merge [#include "admin/users.edn"
                           #include "admin/products.edn"
                           #include "admin/orders.edn"]

 ;; Pagination defaults
 :pagination       {:default-page-size 20
                    :max-page-size     200}

 ;; Optional: global UI overrides
 :ui               {:field-grouping {:other-label "Other"}}}
```

**Entity discovery modes:**
- `:allowlist` — only the entities in `:allowlist` are accessible (recommended)
- `:denylist` — all tables except those listed (not yet implemented)
- `:all` — every table in the database (not yet implemented)

### 3. Entity Config Files

Each entity gets its own file in `resources/conf/{env}/admin/<entity>.edn`.
Use Aero's `#merge` + `#include` to load them:

```clojure
;; config.edn
:entities #merge [#include "admin/users.edn"
                  #include "admin/products.edn"]
```

---

## Entity Configuration Reference

The complete list of keys is the [config reference](../../docs/modules/libraries/pages/admin-config-reference.adoc), generated from the schema by `bb admin:reference`. The example below shows the common ones.

This is the full schema for a single entity config file. All keys are optional unless noted. A key not listed here, or one in the wrong map, stops the application at startup with its path, e.g. `unknown key at [:entities :invoices :fields :has-many]`.

```clojure
{:my-entity
 {;; ─────────────────────────────────────────────────────────────────────
  ;; DISPLAY
  ;; ─────────────────────────────────────────────────────────────────────

  :label           "My Entities"      ; Plural display name in UI (default: humanized table name)
  :label-singular  "My Entity"        ; One record, in toasts (default: :label made singular by
                                      ; English suffix rules; set it for People, Facturen, ...)
  :sidebar-hidden  false              ; true = hide from sidebar nav (still accessible via URL)

  ;; ─────────────────────────────────────────────────────────────────────
  ;; LIST VIEW
  ;; ─────────────────────────────────────────────────────────────────────

  :list-fields     [:name :status :created-at]  ; Columns shown in the list table
  :search-fields   [:name :description]         ; Fields searched by the free-text search box
  :default-sort    :created-at                  ; Default sort field (default: :id)
  :default-sort-dir :desc                       ; :asc or :desc (default: :asc)
  :list-url        "/web/users"                 ; A module's own list: this list redirects an
                                                ; administrator there, its query passed as is
                                                ; (the module reads its own parameters). Detail
                                                ; pages stay the admin's.

  ;; ─────────────────────────────────────────────────────────────────────
  ;; FORM / DETAIL VIEW
  ;; ─────────────────────────────────────────────────────────────────────

  :hide-fields     #{:internal-token :deleted-at}  ; Never shown, never written: a hidden
                                                   ; NOT NULL column needs a default
  :readonly-fields #{:id :created-at :updated-at}  ; Show but never allow editing

  ;; Order of the fields no group below names; the rest follow in DB order.
  :field-order     [:external-ref :notes]

  ;; Group form fields under collapsible section headings. The drawer
  ;; follows the groups too, unless :detail-fields is set.
  ;; Empty groups are automatically excluded.
  :field-groups
  [{:id :identity :label "Identity" :fields [:name :email]}
   {:id :status   :label "Status"   :fields [:status :active]}
   {:id :meta     :label "Metadata" :fields [:created-at :updated-at]}]

  ;; ─────────────────────────────────────────────────────────────────────
  ;; DATABASE / PERSISTENCE
  ;; ─────────────────────────────────────────────────────────────────────

  :soft-delete     true               ; true = set deleted_at on delete; default false = hard delete
  :primary-key     :id                ; Primary key field (default: :id)
  :owner           my.module.shell.admin/entity ; a var in the module that owns the
                                      ; entity, holding its config; see Entity Owners
  :writer          :user              ; update and delete through a module's
                                      ; IEntityWriter, not SQL (see Entity Writers)
  :permissions     {:create false}    ; No "New" button, create refused: another
                                      ; module creates these (e.g. tenants)
  :workflow        {:entity-type :invoice}  ; show the wagoe.workflow state of each
                                            ; record; see "Workflow State"

  ;; ─────────────────────────────────────────────────────────────────────
  ;; PER-FIELD CONFIGURATION
  ;; ─────────────────────────────────────────────────────────────────────

  :fields
  {;; :type and :options come from the entity's Malli schema when it has one
   ;; (see Malli Schema Integration); written here, they win.

   ;; Simple type override + label
   :name        {:type :string  :label "Full name" :required true}

   ;; Enum field: renders as a <select> dropdown
   :status      {:type :enum    :label "Status" :filterable true
                 :options [[:draft     "Draft"]
                           [:published "Published"]
                           [:archived  "Archived"]]}

   ;; Boolean: renders as a checkbox
   :active      {:type :boolean :label "Active" :filterable true}

   ;; Integer
   :sort-order  {:type :int     :label "Sort order"}

   ;; Decimal (price, weight, etc.)
   :price       {:type :decimal :label "Price"}

   ;; Timestamp: renders as formatted date/time, not editable in text form
   :created-at  {:type :instant :label "Created" :filterable true}

   ;; Disable filter dropdown for this field (use free-text search instead)
   :email       {:filterable false}}

  ;; ─────────────────────────────────────────────────────────────────────
  ;; HAS-MANY RELATIONSHIPS
  ;; ─────────────────────────────────────────────────────────────────────

  ;; Show related records inline on the detail page.
  :has-many
  [{:entity      :order-items          ; Entity keyword (must be in entity-discovery allowlist)
    :table       :order_items          ; Actual DB table name (snake_case keyword)
    :foreign-key :order-id             ; FK column in the related table (kebab-case keyword)
    :label       "Order Items"         ; Section heading
    :fields      [:product-name :quantity :total-cents]  ; Columns to show
    :editable    true                  ; false = read-only inline table; true = each child a row
                                       ; saved, added and removed on the parent's page, and
                                       ; linked/unlinked when its foreign key may be empty
    :min         1                     ; create with, and never delete below, 1 child
    :on-delete   :cascade}]            ; delete children with the parent; default :restrict

  ;; For has-many child entities: show parent info at top of child detail page.
  ;; (Set this on the CHILD entity, not the parent.)
  :parent-context
  {:label  "Order"
   :fields [:order-number :status :customer-name]}

  ;; ─────────────────────────────────────────────────────────────────────
  ;; QUERY OVERRIDES — multi-table JOINs
  ;; ─────────────────────────────────────────────────────────────────────

  ;; Override the default SELECT * FROM <table> query.
  ;; Use when your entity spans multiple tables (e.g. auth_users + users profile table).
  :query-overrides
  {:from   [[:primary_table :p]]           ; HoneySQL :from clause (required)
   :join   [[:other_table :o] [:= :p.id :o.primary_id]]  ; Optional JOIN
   :select [:p.id :p.email :p.active       ; Explicit column list
            :o.name :o.role]

   ;; Map from kebab-case field names to qualified column references.
   ;; Needed for WHERE clauses (search, filters, sort) to use the right table.
   :field-aliases {:id         :p.id
                   :email      :p.email
                   :active     :p.active
                   :deleted-at :p.deleted_at
                   :name       :o.name
                   :role       :o.role}

   ;; For soft-delete with query-overrides: which table to UPDATE.
   :soft-delete-table :primary_table}

  ;; ─────────────────────────────────────────────────────────────────────
  ;; UI OVERRIDES (per-entity, overrides global :ui in :wagoe/admin)
  ;; ─────────────────────────────────────────────────────────────────────

  :ui {:field-grouping {:other-label "Advanced"}}}}
```

---

## Required Fields

A `NOT NULL` column is required, except on create when the database fills it (a column default). A hidden field is never written, by the form or the API; a hidden `NOT NULL` column without a default makes the entity impossible to create, which the create page says. Left empty, a column with a default gets it. A rejected form marks each field it names; an error on a field the form does not show is listed at the top, saying so, and logged at warn.

---

## Field Types

The admin UI auto-detects field types from the database schema. You can override with `:type` in `:fields`.

| Type | Auto-detected from | Widget rendered |
|------|--------------------|-----------------|
| `:uuid` | `UUID`, `CHAR(36)` | Text input (readonly by default) |
| `:string` | `VARCHAR`, `CHARACTER VARYING` | Text input |
| `:text` | `TEXT`, `LONGTEXT` | Textarea |
| `:int` | `INTEGER`, `BIGINT`, `SMALLINT` | Number input |
| `:decimal` | `DECIMAL`, `NUMERIC`, `FLOAT` | Number input (decimal) |
| `:boolean` | `BOOLEAN`, `BOOL` | Checkbox |
| `:instant` | `TIMESTAMP`, `DATETIME`, `TEXT` fields ending in `-at` | Formatted date display; a stored value in epoch millis (SQLite, from a seed) renders the same as ISO text |
| `:date` | `DATE` | Date input |
| `:time` | `TIME` | Time input |
| `:json` | `JSON`, `JSONB` | Textarea |
| `:binary` | `BLOB`, `BYTEA`, `VARBINARY` | File input; the upload is stored in the column. Left empty on an edit, the stored file is kept; an optional one has a "Remove the stored file" box. After a rejected form, choose the file again. A record holds the file's size, never its content. Only a `:binary` field may have `:widget :file-input`; a field where the two disagree is left off the form, with a config error logged and shown there |
| `:enum` | Manual only — must provide `:options` | Select dropdown |

**Name heuristics for `TEXT` columns** — the system also infers type from field name:
- Ends in `-at`, `-until`, contains `login` or `timestamp` → `:instant`
- Named `email` → treated as email input
- Named `password` / `token` / `secret` / `hash` → hidden input

---

## Filter Operators

The filter offers each of the entity's `:list-fields` (every field when there are none) that is a table column, and its many-to-many relations. The following operators are supported:

| Operator | Meaning |
|----------|---------|
| `:eq` | equals |
| `:ne` | not equals |
| `:gt` | greater than |
| `:gte` | greater than or equal |
| `:lt` | less than |
| `:lte` | less than or equal |
| `:contains` | case-insensitive substring match (`ILIKE %value%`) |
| `:starts-with` | starts with (`ILIKE value%`) |
| `:ends-with` | ends with (`ILIKE %value`) |
| `:in` | value is in a set |
| `:not-in` | value is not in a set |
| `:is-null` | field is NULL |
| `:is-not-null` | field is not NULL |
| `:between` | value is between min and max |

For `:enum` and `:boolean` fields, the UI builds the filter UI automatically from `:options`. For `:instant` fields, a date-range filter is used.

Fields with `:filterable false`, or not in `:list-fields`, are excluded from the filter dropdown. Use this for fields already covered by free-text search (`:search-fields`).

---

## List Overview

A list cell renders by its field's **display role** ([ADR-040](../../dev-docs/adr/ADR-040-admin-overview-contract.adoc)), derived from type, name and relations. No config is needed; every key below only overrides.

| Role | Derived when | Cell |
|---|---|---|
| `:title` | the entity's `:title-field` | value, links to the record |
| `:relation` | a belongs-to field (`client-id`) | the target's title, links to it |
| `:count` | a has-many's child entity named in `:list-fields` (`<entity>-by-<foreign-key>` when two share a child) | count, links to the filtered child list |
| `:enum` | `:type :enum` | `:options` label in its tone |
| `:money` | `:decimal` named amount, price, total, cost, fee, bedrag, prijs, totaal | `€ 1.234,50` |
| `:number` / `:percent` | `:int`, `:decimal` / name ends in `-pct`, `-percent`, `-rate` | locale-formatted |
| `:date` / `:datetime` | `:date` / `:instant` | relative, absolute on hover |
| `:email` / `:url` / `:identifier` | name ends in mail or mail-address / ends in url, website / a code, number, sku, UUID | link / host / monospace |
| `:boolean` | `:boolean` | check mark |
| `:file` | `:binary` | the file's size |
| `:text` | anything else | one line, ellipsis |

```clojure
{:invoices
 {:title-field :number                 ; what a record is called (derived: name, title, label, email, slug, number)
  :facet       :status                 ; status tabs with counts (derived: an enum called status or state)
  :list-fields [:number :client-id :status :amount :due-on :invoice-lines]  ; a has-many column by its child entity
  :summary     [{:label "Outstanding" :agg :sum :field :amount
                 :where {:status {:op :in :values [:sent :overdue]}}}]       ; header, over the filtered list
  :fields
  {:status {:type :enum
            :options [[:sent "Sent"] [:overdue "Overdue"] [:paid "Paid"]]
            :tones   {:sent :info :overdue :danger :paid :success}}       ; :neutral :info :success :warning :danger
   :amount {:currency "EUR" :total true}                                   ; :total adds a page total
   :due-on {:urgency {:warn-days 7 :until {:status [:paid]}}}             ; past → danger, within 7 days → warning; not once paid
   :hourly-rate {:display :money}}}}                                       ; a name rule that misfired
```

The admin's `[:ui :currency]` is the default for money fields. In the REPL, `(explain-entity :invoices)` prints each field's role and why it got it.

---

## Malli Schema Integration

Register an entity's Malli schema with the admin schema provider, and each field's type, options, bounds and pattern come from it: the `.edn` file needs no `:type` or `:options`.

```clojure
;; Merged into the generated :wagoe/admin-schema-provider entry
;; (which already carries :db-ctx and :config):
:wagoe/admin-schema-provider
{:malli-schemas {:users wagoe.user.schema/User
                 :products myapp.product.schema/Product}}
```

- The table still says which fields there are. A schema key without a column adds none, and a hidden or secret field stays hidden.
- The schema decides where the column is vague: a boolean in an `INTEGER` on SQLite and MySQL, which store booleans as numbers, a UUID, timestamp or short string (`:max` up to 255, or a regex) in a `TEXT`, an enum in any column. Elsewhere the column's own type stays, as a write must fit it. H2 reports `TEXT` as a short string, so there a timestamp or date in one needs a `:type`. A `:string` without `:max` in a `TEXT` stays a long text.
- Enum labels are the values humanised, in English. Write `:options` for your own or translated labels.
- The config wins over the schema. `bb check:admin` fails on a `:type` or `:options` that only repeats it (ADM-009).

---

## Entity Owners

`:owner` names a var in the module that owns the entity, holding an entity config: its tables, writer, hidden and read-only fields. The app's file then says only what the screen looks like. The app's keys win, map by map, but a set such as `:hide-fields` only grows.

```clojure
{:users {:owner       wagoe.user.shell.admin-entity/users
         :label       [:t :admin.users/title]
         :list-fields [:email :name :role]}}
```

---

## Soft Delete

When `:soft-delete true` is set on an entity:
- Deleting a record sets `deleted_at` to the current timestamp (and `active` to `false` if the column exists)
- The list view automatically excludes soft-deleted records (`WHERE deleted_at IS NULL`)
- Bulk delete also soft-deletes

When `:soft-delete false` (the default), delete is permanent (`DELETE FROM …`). A `deleted_at` column does not change that; the config does.

A has-many restricts by default, configured or detected: while it has rows, deleting the parent is refused with a 409 that names the child and how many there are. A has-many written only to show children must not start deleting them, and detected children may not belong to the parent alone (a user of several tenants).

With `:on-delete :cascade` on the entry, children follow their parent instead, in one transaction: a restrict anywhere below rolls back the whole delete. A hard delete removes them first, so the foreign key needs no `ON DELETE CASCADE`. A soft delete sets `deleted_at` on the children that have the column and leaves the others. Each removed row, children included, publishes its own `:admin/entity-deleted`.

For entities using `:query-overrides`, set `:soft-delete-table` to tell the service which table to `UPDATE` on delete (defaults to the entity's `:table-name`).

---

## Entity Writers

`:writer :user` sends an entity's updates and deletes through `ports/IEntityWriter` instead of SQL; the shipped users config uses it, so the user service audits them, ends sessions and refuses removing your own or the last admin's rights (409). A bulk delete deletes every record or none. Has-many restricts and cascades do not run for such an entity.

---

## Has-Many Relationships

Show child records inline on a parent's detail page:

```clojure
;; orders.edn
{:orders
 {:has-many [{:entity      :order-items
              :table       :order_items
              :foreign-key :order-id
              :label       "Order Items"
              :fields      [:product-name :quantity :total-cents]
              :editable    true}]}}
```

With `:editable true` the panel links each row to its edit form and offers "New <child>", which opens the child's create form with the foreign key filled in and returns to the parent after saving. The link is left out when the foreign key is not an editable field of the child, or when the child has a `:create-redirect-url`: a delegated create flow does not read the foreign key.

A panel shows one page (`:pagination :default-page-size`) and links to the child's list, filtered to this parent, when there are more.

Without config, a has-many is detected from any allowlisted entity whose `<parent>_id` column names this one; it is read-only. An explicit entry for the same child entity replaces the detected one.

The foreign key on the child's form is a select over the parent's rows, labelled by the parent's first `:search-fields` (else `:list-fields`) entry, while all of them fit in `:pagination :max-page-size`; past that it stays a text input. A field whose config sets another `:widget` keeps it.

`:min` refuses a delete, or a bulk delete, that would leave a parent with fewer children: the admin answers 409 and shows why.

With `:min` on an `:editable true` has-many, the parent's create form also holds its first children: `:min` rows of the child's editable fields (without the foreign key), which "Add" and "Remove" change in place. Parent and children are written in one transaction; fewer than `:min` filled rows, more than 500, or a row the child refuses, rejects the whole form with the error on the page. A child with a `:create-redirect-url`, a split table or `:permissions {:create false}` is left out, and its parent is created alone. `ports/create-entity-with-children` does the same outside the UI.

On the child entity, use `:parent-context` to show parent info at the top of the child's detail page:

```clojure
;; order-items.edn
{:order-items
 {:sidebar-hidden true          ; Hide from nav; accessed only from parent
  :parent-context {:label  "Order"
                   :fields [:order-number :status :customer-name]}}}
```

## Many-to-Many Relationships

A join table such as `product_tags (product_id, tag_id)` links two entities.
List it, and both entities, in `:entity-discovery :allowlist`; the admin takes
it for a join table when it has exactly two foreign keys, unique together (a
composite primary key or a unique index), and no other column than its own
primary key and `created_at` / `updated_at`. Then:

- each side gets a relation keyed by the other entity (`:tags` on products), or
  `<join>-by-<other-key>` when that is ambiguous;
- the form edits it with checkboxes over up to ten records, else a multiple
  combobox (`/:entity/options/:key`); saving replaces the links in the record's
  transaction;
- the detail page and the list show the linked records as chips, the list the
  first three and "+N"; name the key in `:list-fields` to place the column;
- the list filters on "has" / "has no" a record;
- a hard delete removes the record's join rows;
- the join table is hidden from the sidebar (`:sidebar-hidden false` shows it).

A join table with another column, such as a role on a membership, stays an
ordinary has-many. `:join-table true` on the join entity's config declares one
the checks miss; `:join-table false` keeps it a has-many.

Through the port: `create-entity` and `update-entity` take
`:admin/links {:tags [id ...]}`; `ports/linked-records` reads them.

---

## Multi-table JOIN Queries

When entity data lives across multiple tables (e.g. `auth_users` + `users`), use `:query-overrides` to define the full SELECT:

```clojure
{:users
 {:query-overrides
  {:from             [[:auth_users :a]]
   :join             [[:users :u] [:= :a.id :u.id]]
   :select           [:a.id :a.email :a.active :a.created_at :a.deleted_at
                      :u.name :u.role]
   :field-aliases    {:id         :a.id
                      :email      :a.email
                      :active     :a.active
                      :deleted-at :a.deleted_at
                      :created-at :a.created_at
                      :name       :u.name
                      :role       :u.role}
   :soft-delete-table :auth_users}}}
```

**Rules:**
- `:from` — primary table, same syntax as HoneySQL `:from`
- `:join` — optional, pairs of `[table condition]` (HoneySQL inner join)
- `:select` — explicit column list; use qualified names (`table.column`) to avoid ambiguity
- `:field-aliases` — map from kebab-case field name → qualified column reference; used for `WHERE`, `ORDER BY`, and soft-delete
- `:soft-delete-table` — which table the `UPDATE … SET deleted_at = …` runs on (defaults to the entity's `:table-name`)
- Updates and creates always target the actual entity table (`:table-name`), not the joined tables

---

## Complete Example

```clojure
;; resources/conf/dev/admin/orders.edn
{:orders
 {:label            "Orders"
  :list-fields      [:order-number :customer-email :status :total-cents :created-at]
  :search-fields    [:order-number :customer-email :customer-name]
  :hide-fields      #{:payment-intent-id :shipping-address}
  :readonly-fields  #{:id :order-number :created-at :total-cents :currency}
  :default-sort     :created-at
  :default-sort-dir :desc
  :soft-delete      false

  :fields
  {:status {:type :enum :label "Status" :filterable true
            :options [[:pending   "Pending"]
                      [:paid      "Paid"]
                      [:shipped   "Shipped"]
                      [:delivered "Delivered"]
                      [:cancelled "Cancelled"]]}}

  :field-groups
  [{:id :customer :label "Customer"   :fields [:customer-name :customer-email]}
   {:id :order    :label "Order info" :fields [:order-number :status :currency]}
   {:id :amounts  :label "Amounts"    :fields [:total-cents :shipping-cents :tax-cents]}]

  :has-many
  [{:entity      :order-items
    :table       :order_items
    :foreign-key :order-id
    :label       "Order Items"
    :fields      [:product-name :quantity :product-price-cents :total-cents]
    :editable    true}]}}
```

---

## Workflow State

With the workflow module on and `:workflow {:entity-type :invoice}` on an entity, its list gets a Workflow column and its detail page a Workflow line: the state of the entity's latest instance, linking to `/web/admin/workflows/<instance-id>`. `:entity-type` is what you pass to `start-workflow!`. A hard delete of the record, or of a parent it cascades from, deletes its instances and their audit log in the same transaction. A soft delete keeps them. A workflow store on a different database than the admin's is cleaned up outside the transaction, so not atomically. Without the workflow module the key does nothing.

---

## Lifecycle Events

When the application configures `:wagoe/events`, every admin write publishes an
event on the `:admin` topic after it commits (BOU-492). Without an event bus,
nothing is published and nothing extra runs.

| Event type | When | Payload |
|---|---|---|
| `:admin/entity-created` | create | `{:entity :invoices :id #uuid "…" :attrs {…}}` |
| `:admin/entity-updated` | edit form, inline edit | the same, plus `:prior {…}`: the record before the write |
| `:admin/entity-deleted` | delete, bulk delete (one event per record) | the same; `:attrs` is the record as it was |

`:attrs` leaves out the entity's `:hide-fields`. If publishing fails, the error
is logged and the request still succeeds, because the row is already written.

Starting a workflow when an invoice is created in the admin:

```clojure
(ns myapp.shell.invoice-workflow
  (:require [integrant.core :as ig]
            [wagoe.events.ports :as events]
            [wagoe.workflow.ports :as workflow]))

(defn- on-admin-event [{:keys [engine store]} {:keys [type payload]}]
  (when (and (= :admin/entity-created type) (= :invoices (:entity payload))
             ;; Delivery is at-least-once: start the workflow only once.
             (nil? (workflow/find-instance-by-entity store :invoice (:id payload))))
    (workflow/start-workflow! engine {:workflow-id :invoice-workflow
                                      :entity-type :invoice
                                      :entity-id   (:id payload)})))

;; In your module's ig-config:
;; {:components {:myapp/invoice-workflow {:bus      (ig/ref :wagoe/events)
;;                                        :workflow (ig/ref :wagoe/workflow)}}}
(defmethod ig/init-key :myapp/invoice-workflow [_ {:keys [bus workflow]}]
  {:bus bus :sub (events/subscribe! bus :admin (partial on-admin-event workflow))})

(defmethod ig/halt-key! :myapp/invoice-workflow [_ {:keys [bus sub]}]
  (events/unsubscribe! bus sub))
```

---

## Web Routes

| Path | Method | Description |
|------|--------|-------------|
| `/web/admin/` | GET | Admin home (`/web/admin` redirects here) |
| `/web/admin/:entity` | GET | List entities |
| `/web/admin/:entity` | POST | Create entity |
| `/web/admin/:entity/new` | GET | Create form |
| `/web/admin/:entity/new/rows/:child` | GET | One child row for the create form (HTMX) |
| `/web/admin/:entity/:id` | GET | Detail/edit page |
| `/web/admin/:entity/:id` | PUT | Update entity |
| `/web/admin/:entity/:id` | DELETE | Delete entity |
| `/web/admin/:entity/bulk-delete` | POST | Bulk delete |
| `/web/admin/:entity/:id/restore` | POST | Restore a soft-deleted record |
| `/web/admin/:entity/:id/children/:child` | POST | Add a child from the parent's page (HTMX, answers the panel) |
| `/web/admin/:entity/:id/children/:child/:child-id` | POST | Save a child's row; `/delete` removes it, `/unlink` clears its parent |
| `/web/admin/:entity/:id/children/:child/link` | POST | Link a child without a parent (`child-id`); `/options` searches them |
| `/web/admin/:entity/saved-filters` | POST | Save the list's query under a name; with `shared`, for the whole tenant |
| `/web/admin/:entity/saved-filters/delete` | POST | Delete a saved filter, or with `shared-id` a shared one (its owner or an admin) |
| `/web/admin/:entity/saved-filters/unshare` | POST | Stop sharing a filter: it goes back to its owner's own (its owner or an admin) |
| `/web/admin/:entity/:id/:field` | PATCH | Inline edit of one field |

---

## JSON API

The same actions as JSON, for a frontend of your own. They run on the admin's
ports with the UI's permission checks and tenant scoping, and sign in by
session or bearer token. JSON keys are camelCase; a field is also read by its
own name, and a value is read as the form reads it. Errors use the platform's
error body: 422 carries field errors under `error.details.errors`, 409 says why
a rule refused the write. Each route is in `/openapi.json` under the `admin` tag.

A record carries its many-to-many ids under the relation's key; hidden fields
are never answered, and a has-many's related records carry only the columns
its detail panel shows. Send a decimal as a string (`"12.50"`): a JSON number
may lose precision on the way. Not covered: file uploads, and the form's live
validation of one field (a write answers 422 with every field's errors).

| Path | Method | Description |
|------|--------|-------------|
| `/api/v1/admin/entities` | GET | Entities the user may view |
| `/api/v1/admin/:entity/config` | GET | Fields, field lists, groups, relations and the user's permissions |
| `/api/v1/admin/:entity` | GET | List; `page`, `pageSize`, `limit`, `offset`, `sort`, `sortDir`, `search`, `filters[field][op]` |
| `/api/v1/admin/:entity` | POST | Create (201); `children: {childEntity: [rows]}` for a has-many with a `:min` |
| `/api/v1/admin/:entity/:id` | GET | One record |
| `/api/v1/admin/:entity/:id` | PATCH, PUT | Change the fields sent; the others stay |
| `/api/v1/admin/:entity/:id` | DELETE | Delete (204) |
| `/api/v1/admin/:entity/:id/restore` | POST | Restore a soft-deleted record (200 with it); 404 when it is not one |
| `/api/v1/admin/:entity/bulk-delete` | POST | `{ids}`, at most the max page size; answers `{successCount, failedCount}` |
| `/api/v1/admin/:entity/:id/related/:relationship` | GET | A has-many's records, named by its entity; `limit` |
| `/api/v1/admin/:entity/:id/related/:relationship/link` | POST | `{id}`: link a child without a parent, where its foreign key may be empty (200 with it) |
| `/api/v1/admin/:entity/:id/related/:relationship/unlink` | POST | `{id}`: unlink a child of this record, kept without a parent; 409 below the has-many's `:min` |
| `/api/v1/admin/:entity/options/:field` | GET | What a foreign key or timezone field offers for `q` |
| `/api/v1/admin/:entity/actions` | GET | Custom actions, when the service implements `IActionExecutor` |
| `/api/v1/admin/:entity/actions/:action` | POST | Run one; `{ids, data}`; takes write on the entity |

---

## Module Structure

```
libs/admin/src/wagoe/admin/
├── core/
│   ├── ui.clj                   # Facade over ui/* (list, detail, filters, drawer, layout, cells)
│   ├── display.clj              # Pure: display roles of the list overview (ADR-040)
│   ├── forms.clj                # Pure: form parsing (child rows, links)
│   ├── schema_introspection.clj # Pure: DB type → field type mapping, config merging
│   └── permissions.clj          # Pure: role/access checks
├── ports.clj                    # ISchemaProvider, IAdminService, IEntityWriter, ILinks, ...
├── schema.clj                   # Malli schemas for entity configs
└── shell/
    ├── service.clj              # CRUD operations (list, get, create, update, delete)
    ├── scoped_service.clj       # IAdminService limited to the user's scopes (:enforce)
    ├── http.clj                 # Routes; handlers under http/handlers/
    ├── schema_repository.clj    # ISchemaProvider: DB metadata + config merging
    └── module_wiring.clj        # Integrant lifecycle
```

Shared UI primitives (layout, icons, components) live in `libs/shared-ui`.

---

## Relationship to Other Libraries

```
┌─────────────────────────────────────────┐
│              wagoe/admin             │
│      (auto-CRUD, schema introspection)  │
└───────────┬─────────────┬───────────────┘
            │             │
            ▼             ▼
┌───────────────┐ ┌───────────────────────┐
│ wagoe/user │ │   wagoe/platform   │
└───────┬───────┘ └───────────┬───────────┘
        │                     │
        └──────────┬──────────┘
                   ▼
┌─────────────────────────────────────────┐
│  wagoe/observability + wagoe/core │
└─────────────────────────────────────────┘
```

---

## Development

```bash
# Run tests
clojure -M:test:test/pg :admin

# Lint
clojure -M:clj-kondo --lint libs/admin/src libs/admin/test
```

See [`AGENTS.md`](AGENTS.md) for UI development workflow, CSS architecture, and common pitfalls.

---

## License

Copyright © 2024–2026 Thijs Creemers

Distributed under the Eclipse Public License version 2.0.
