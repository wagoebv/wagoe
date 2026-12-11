(ns wagoe.admin.core.ui
  "Admin UI components using Hiccup for server-side HTML generation.

   This namespace is a thin FACADE: the implementation lives in focused
   sibling namespaces under `wagoe.admin.core.ui.*`. Every public function
   consumers rely on is re-exported here so `admin-ui/entity-list-page`,
   `ui/format-field-label`, etc. keep resolving unchanged.

   Implementation namespaces:
   - `wagoe.admin.core.ui.base`           — shared URL/field/column primitives
   - `wagoe.admin.core.ui.layout`         — sidebar nav, home, error pages
   - `wagoe.admin.core.ui.list`           — entity list page, table, rows, search
   - `wagoe.admin.core.ui.filters`        — advanced filter builder
   - `wagoe.admin.core.ui.inline-editing` — inline (double-click) cell editing
   - `wagoe.admin.core.ui.detail`         — detail/edit page, form, field grouping
   - `wagoe.admin.core.ui.drawer`         — the record drawer beside the list

   See each impl namespace for the original docstrings on these functions."
  (:require [wagoe.admin.core.ui.base :as base]
            [wagoe.admin.core.ui.layout :as layout]
            [wagoe.admin.core.ui.list :as list]
            [wagoe.admin.core.ui.filters :as filters]
            [wagoe.admin.core.ui.inline-editing :as inline-editing]
            [wagoe.admin.core.ui.detail :as detail]
            [wagoe.admin.core.ui.drawer :as drawer]))

;; =============================================================================
;; Re-exports (facade). Each `def` points at its focused implementation so
;; existing consumers (shell.http via `admin-ui/`, tests via `ui/`) keep
;; resolving these vars unchanged.
;; =============================================================================

;; --- base: URL helpers, field-value rendering, column sizing, utilities ---
(def entity-create-url base/entity-create-url)
(def ^{:deprecated "1.1.0-rc-1"} render-field-value base/render-field-value)
(def list-column-weight base/list-column-weight)
(def list-column-styles base/list-column-styles)
(def format-field-label base/format-field-label)
;; Coerce a stored value to the shape a date/datetime input accepts (BOU-504).
(def format-for-date-input base/format-for-date-input)
(def format-for-datetime-input base/format-for-datetime-input)
(def datetime-input-step base/datetime-input-step)
(def parse-datetime-input base/parse-datetime-input)
(def datetime-input-offset base/datetime-input-offset)
(def get-field-errors base/get-field-errors)

;; --- layout: shell, nav, home, error pages, url util ---
(def nav layout/nav)
(def admin-shell layout/admin-shell)
(def admin-layout layout/admin-layout)
(def admin-home layout/admin-home)
(def dashboard-groups layout/dashboard-groups)
(def dashboard layout/dashboard)
(def admin-forbidden-page layout/admin-forbidden-page)
(def admin-not-found-page layout/admin-not-found-page)
(def create-config-error layout/create-config-error)
(def build-table-url layout/build-table-url)

;; --- list: search form, table row, table, list page ---
(def entity-search-form list/entity-search-form)
(def entity-table-row list/entity-table-row)
(def field-cell list/field-cell)
(def entity-table list/entity-table)
(def entity-list-page list/entity-list-page)
(def filter-table-container list/filter-table-container)
(def record-count-badge list/record-count-badge)

;; --- filters: advanced filter builder ---
(def get-operators-for-field-type filters/get-operators-for-field-type)
(def render-filter-value-inputs filters/render-filter-value-inputs)
(def render-filter-row filters/render-filter-row)
(def render-filter-builder filters/render-filter-builder)
(def filter-summary filters/filter-summary)
(def filter-drawer filters/filter-drawer)

;; --- inline-editing: double-click cell editing ---
(def ^{:deprecated "1.1.0-rc-1"} render-inline-edit-cell inline-editing/render-inline-edit-cell)
(def render-inline-edit-form inline-editing/render-inline-edit-form)
(def render-inline-edit-form-with-error inline-editing/render-inline-edit-form-with-error)

;; --- detail: form widget, entity form, detail/new pages, related tables ---
(def render-field-widget detail/render-field-widget)
(def with-field-options detail/with-field-options)
(def with-live-validation detail/with-live-validation)
(def entity-form detail/entity-form)
(def child-row detail/child-row)
(def json-record-row detail/json-record-row)
(def parent-context-banner detail/parent-context-banner)
(def related-records-table detail/related-records-table)
(def entity-detail-page detail/entity-detail-page)
(def entity-new-page detail/entity-new-page)

;; --- drawer: one record beside its list ---
(def record-drawer drawer/record-drawer)
