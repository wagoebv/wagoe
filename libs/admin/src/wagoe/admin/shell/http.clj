(ns wagoe.admin.shell.http
  "HTTP routes for the admin interface.

   This namespace wires the admin panel's web routes to their handlers.
   Handlers live in `wagoe.admin.shell.http.handlers.*` and their
   shared plumbing (middleware, error mappings, query/form parsing, handler
   helpers) lives in `wagoe.admin.shell.http.support`.

   The admin UI provides:
   - Entity list pages with search, sort, and pagination
   - Entity detail/edit pages with forms
   - Create and update handlers with validation
   - Delete and bulk delete operations
   - HTMX fragment handlers for dynamic updates
   - The same actions as JSON under /api/v1/admin (`api-routes`)

   All routes require authentication. Who may do what is
   `wagoe.admin.core.permissions`."
  (:require
   [wagoe.admin.shell.http.handlers.api :as api]
   [wagoe.admin.shell.http.handlers.crud :as crud]
   [wagoe.admin.shell.http.handlers.delete :as delete]
   [wagoe.admin.shell.http.handlers.children :as children]
   [wagoe.admin.shell.http.handlers.detail :as detail]
   [wagoe.admin.shell.http.handlers.inline :as inline]
   [wagoe.admin.shell.http.handlers.list :as list-handlers]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.core.ui.filters :as filters]
   [wagoe.admin.core.ui.layout :as layout]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.admin.shell.scoped-service :as scoped-service]
   [wagoe.core.http.access :as core-access]
   [wagoe.platform.core.http.nav :as nav]
   [wagoe.user.shell.middleware :as user-middleware]
   [clojure.string :as str]))

;; Facade re-export: consumers (e.g. http_test) resolve
;; `wagoe.admin.shell.http/create-entity-handler`.
(def create-entity-handler crud/create-entity-handler)

;; =============================================================================
;; Route Definitions
;; =============================================================================

(defn- with-access
  "`user` with their rights, read through `(:access config)` unless the admin's
   middleware already put them on."
  [config user]
  (if (or (nil? user) (permissions/has-access? user))
    user
    (permissions/with-access user ((:access config) user))))

(defn- as-admin-sees
  "`request` with its user as the admin decides by: an admin where the request
   runs, not in their home tenant (BOU-1020), and under :report and :enforce
   with their rights."
  [config request]
  (cond-> (update request :user permissions/here (core-access/tenant-admin? request))
    (:access config) (update :user (partial with-access config))))

(defn- request-scoped
  "{:auth middleware :h ctor->handler}, shared by the web routes and the API so
   both decide who may do what alike. `h` builds a handler on the service
   scoped to the request, or answers 403."
  [admin-service schema-provider config user-service]
  ;; A request gets the service scoped to its user under :enforce (ADR-041
  ;; §6) and to the tenant they are bound to (BOU-954); else the handlers
  ;; built once.
  (let [auth-middleware (user-middleware/flexible-authentication-middleware user-service)]
    {:auth (fn [handler]
             (auth-middleware
              (fn [request] (handler (as-admin-sees config request)))))
     :h    (fn [ctor]
             (let [plain (ctor admin-service schema-provider config)]
               (fn [request]
                 (let [svc (scoped-service/for-request admin-service schema-provider request)]
                   (if (nil? svc)
                     (core-access/forbidden-response
                      "Tenant membership required" request
                      (core-access/correlation-id request (str (random-uuid))))
                     (if (identical? svc admin-service)
                       (plain request)
                       ((ctor svc (scoped-service/schema-for-request schema-provider request) config)
                        request)))))))}))

(defn web-routes
  "The admin interface's web routes, as Reitit data.

   Paths are relative to :web-prefix below, not to /web.
   All routes but /theme.css, the app's colours, require authentication; the
   handlers check permissions.
   Routes use flexible-authentication-middleware for session or token auth."
  [admin-service schema-provider config user-service]
  (let [{auth-middleware :auth h :h} (request-scoped admin-service schema-provider config user-service)]
    [;; The app's :theme as a stylesheet: a file, so the CSP needs no inline
     ;; style. Before /:entity, which would take it. Private, as the platform
     ;; caches versioned assets: a CDN that ignores ?v= would pin one.
     ["/theme.css"
      {:get {:handler (constantly (if-let [css (layout/theme-css (:theme config))]
                                    {:status  200
                                   :headers {"Content-Type"  "text/css; charset=utf-8"
                                               "Cache-Control" "private, max-age=31536000, immutable"}
                                     :body    css}
                                    {:status 404 :headers {} :body ""}))
             :summary "The app's theme tokens"}}]
     ["/"
      {:middleware [auth-middleware]
       :get {:handler (h #(list-handlers/admin-home-handler %1 %2 %3 user-service))
             :summary "Admin home page"}}]

      ;; More specific routes first (to avoid matching /:id patterns)
     ["/:entity/new"
      {:middleware [auth-middleware]
       :get {:handler (h detail/new-entity-handler)
             :summary "Create form page"}}]

     ["/:entity/new/rows/:child"
      {:middleware [auth-middleware]
       :get {:handler (h detail/new-child-row-handler)
             :summary "HTMX child row for a create form"}}]

     ["/:entity/record-row/:field"
      {:middleware [auth-middleware]
       :get {:handler (h detail/record-row-handler)
             :summary "HTMX blank row of a JSON records field"}}]

     ["/:entity/view"
      {:middleware [auth-middleware]
       :put {:handler (h #(list-handlers/save-view-handler %1 %2 %3 user-service))
             :summary "Save the user's density and columns of a list"}}]

     ["/:entity/saved-filters"
      {:middleware [auth-middleware]
       :post {:handler (h #(list-handlers/save-filter-handler %1 %2 %3 user-service))
              :summary "Save the list's current query as a named filter"}}]

     ["/:entity/saved-filters/delete"
      {:middleware [auth-middleware]
       :post {:handler (h #(list-handlers/delete-filter-handler %1 %2 %3 user-service))
              :summary "Delete a saved filter of the list"}}]

     ["/:entity/saved-filters/unshare"
      {:middleware [auth-middleware]
       :post {:handler (h #(list-handlers/unshare-filter-handler %1 %2 %3 user-service))
              :summary "Stop sharing a shared filter of the list"}}]

     ["/:entity/table"
      {:middleware [auth-middleware]
       :get {:handler (h list-handlers/entity-table-fragment-handler)
             :summary "HTMX table fragment"}}]

     ["/:entity/validate-field"
      {:middleware [auth-middleware]
       :post {:handler (h crud/validate-field-handler)
              :summary "One field's errors, on leaving it"}}]

     ["/:entity/options/:field"
      {:middleware [auth-middleware]
       :get {:handler (h crud/field-options-handler)
             :summary "HTMX options of a foreign key's combobox"}}]

     ["/:entity/lookup"
      {:middleware [auth-middleware]
       :get {:handler (h crud/lookup-handler)
             :summary "HTMX options of a combobox choosing one of the entity's rows"}}]

     ["/:entity/filters"
      {:middleware [auth-middleware]
       :get {:handler (h list-handlers/filter-drawer-handler)
             :summary "HTMX filter drawer"}}]

     ["/:entity/bulk-delete"
      {:middleware [auth-middleware]
       :post {:handler (h delete/bulk-delete-handler)
              :summary "Bulk delete entities"}}]

     ;; Before the inline routes: the literal wins over :field
     ["/:entity/:id/restore"
      {:middleware [auth-middleware]
       :post {:handler (h delete/restore-entity-handler)
              :summary "Restore a soft-deleted record"}}]

     ;; A parent's children changed on its page (BOU-1189); the literal
     ;; `children` wins over the inline routes' :field
     ["/:entity/:id/children/:child"
      {:middleware [auth-middleware]
       :post {:handler (h children/add-child-handler)
              :summary "Add a child from the parent's page"}}]
     ["/:entity/:id/children/:child/options"
      {:middleware [auth-middleware]
       :get {:handler (h children/link-options-handler)
             :summary "Children without a parent, to link one"}}]
     ["/:entity/:id/children/:child/link"
      {:middleware [auth-middleware]
       :post {:handler (h children/link-child-handler)
              :summary "Link a child without a parent"}}]
     ["/:entity/:id/children/:child/:child-id"
      {:middleware [auth-middleware]
       :post {:handler (h children/save-child-handler)
              :summary "Save a child from the parent's page"}}]
     ["/:entity/:id/children/:child/:child-id/delete"
      {:middleware [auth-middleware]
       :post {:handler (h children/delete-child-handler)
              :summary "Remove a child from the parent's page"}}]
     ["/:entity/:id/children/:child/:child-id/unlink"
      {:middleware [auth-middleware]
       :post {:handler (h children/unlink-child-handler)
              :summary "Unlink a child, keeping it"}}]

      ;; Inline editing routes (Week 2)
     ["/:entity/:id/:field/edit"
      {:middleware [auth-middleware]
       :get {:handler (h inline/inline-edit-widget-handler)
             :summary "Get inline edit form for field"}}]

     ["/:entity/:id/:field/cancel"
      {:middleware [auth-middleware]
       :get {:handler (h inline/cancel-inline-edit-handler)
             :summary "Cancel inline edit"}}]

     ["/:entity/:id/:field"
      {:middleware [auth-middleware]
       :patch {:handler (h inline/update-field-handler)
               :summary "Update single field (inline edit)"}}]

      ;; General routes with path params last
     ["/:entity"
      {:middleware [auth-middleware]
       :get {:handler (h #(list-handlers/entity-list-handler %1 %2 %3 user-service))
             :summary "Entity list page"}
       :post {:handler (h crud/create-entity-handler)
              :summary "Create entity"}}]

     ["/:entity/:id"
      {:middleware [auth-middleware]
       :get {:handler (h detail/entity-detail-handler)
             :summary "Entity detail/edit page"}
       :put {:handler (h crud/update-entity-handler)
             :summary "Update entity"}
       :delete {:handler (h delete/delete-entity-handler)
                :summary "Delete entity"}}]]))

(defn- path-params
  "OpenAPI declarations of the path parameters `names`."
  [& names]
  {:openapi {:parameters (mapv (fn [n] {:name n :in "path" :required true :schema {:type "string"}}) names)}})

(defn- query-params
  "OpenAPI declarations of optional query parameters, [name type description]."
  [& params]
  {:openapi {:parameters (mapv (fn [[n t d]] {:name n :in "query" :required false :schema {:type t} :description d})
                               params)}})

(def ^:private json-object
  "An OpenAPI request body of one JSON object."
  {:openapi {:requestBody {:required true :content {"application/json" {:schema {:type "object"}}}}}})

(defn- api-doc
  "Route data for one API method: handler, summary, tags and responses, and
   `more` such as parameters or a request body."
  [handler summary responses & more]
  (apply merge-with merge {:handler handler :summary summary :tags ["admin"] :responses responses} more))

(def ^:private refusals
  {401 {:description "Not signed in"}
   403 {:description "Not allowed, by the same permissions as the admin UI"}
   404 {:description "Unknown entity or record"}})

(def ^:private write-refusals
  (merge refusals
         {400 {:description "The body is not a JSON object, or ids not a list"}
          409 {:description "A rule refused the write; error.message says why"}
          422 {:description "Field errors under error.details.errors, child rows under error.details.children"}}))

(defn api-routes
  "The admin's JSON API, as Reitit data, mounted under /api/v1: each UI action
   on the same ports, scoping and permission checks as `web-routes`."
  [admin-service schema-provider config user-service]
  (let [{auth :auth h :h} (request-scoped admin-service schema-provider config user-service)
        entity            (path-params "entity")
        record            (path-params "entity" "id")
        ok                #(merge refusals {200 {:description %}})]
    [["/admin/entities"
      {:middleware [auth]
       :get (api-doc (h api/entities-handler) "Admin entities the user may view"
                     (ok "{entities: [{name, label, singularLabel}]}"))}]

     ["/admin/:entity/config"
      (merge entity
             {:middleware [auth]
              :get (api-doc (h api/config-handler) "How to render an admin entity, and what the user may do with it"
                            (ok "Fields, field lists, groups, relations and permissions"))})]

     ["/admin/:entity/options/:field"
      (merge (path-params "entity" "field")
             {:middleware [auth]
              :get (api-doc (h api/field-options-handler) "Values a foreign key, many-to-many or timezone field offers"
                            (ok "{options: [{id, label}]}")
                            (query-params ["q" "string" "Text the label contains"]))})]

     ["/admin/:entity/bulk-delete"
      (merge entity
             {:middleware [auth]
              :post (api-doc (h api/bulk-delete-handler) "Delete admin records by id; body {ids: [...]}, at most the max page size"
                             (merge write-refusals {200 {:description "{successCount, failedCount}"}})
                             json-object)})]

     ["/admin/:entity/:id/restore"
      (merge record
             {:middleware [auth]
              :post (api-doc (h api/restore-handler) "Restore a soft-deleted admin record"
                             (merge write-refusals {200 {:description "The record"}}))})]

     ["/admin/:entity/actions"
      (merge entity
             {:middleware [auth]
              :get (api-doc (h api/actions-handler) "Custom actions of an admin entity"
                            (ok "{actions: [...]}"))})]

     ["/admin/:entity/actions/:action"
      (merge (path-params "entity" "action")
             {:middleware [auth]
              :post (api-doc (h api/execute-action-handler) "Run a custom action; body {ids: [...], data: {...}}"
                             (merge write-refusals {200 {:description "The action's result"}})
                             json-object)})]

     ["/admin/:entity/:id/related/:relationship/link"
      (merge (path-params "entity" "id" "relationship")
             {:middleware [auth]
              :post (api-doc (h api/link-child-handler) "Link a child without a parent; body {id} (BOU-1189)"
                             (merge write-refusals {200 {:description "The child"}})
                             json-object)})]

     ["/admin/:entity/:id/related/:relationship/unlink"
      (merge (path-params "entity" "id" "relationship")
             {:middleware [auth]
              :post (api-doc (h api/unlink-child-handler) "Unlink a child, keeping it; body {id} (BOU-1189)"
                             (merge write-refusals {200 {:description "The child"}})
                             json-object)})]

     ["/admin/:entity/:id/related/:relationship"
      (merge (path-params "entity" "id" "relationship")
             {:middleware [auth]
              :get (api-doc (h api/related-handler) "Records of a has-many, named by its entity"
                            (ok "{records: [...]}")
                            (query-params ["limit" "integer" "At most this many, up to the max page size"]))})]

     ["/admin/:entity"
      (merge entity
             {:middleware [auth]
              :get  (api-doc (h api/list-handler)
                             (str "List admin records. Filter as the UI does: filters[<field>][op]=<op> with"
                                  " filters[<field>][value]=..., or <field>=<value> for equality")
                             (ok "{records, totalCount, page, pageSize, totalPages, sort, sortDir}")
                             (query-params ["page" "integer" "Page number, from 1"]
                                           ["pageSize" "integer" "Records per page"]
                                           ["limit" "integer" "Records to read, instead of a page"]
                                           ["offset" "integer" "Records to skip, with limit"]
                                           ["sort" "string" "Field to sort by"]
                                           ["sortDir" "string" "asc or desc"]
                                           ["search" "string" "Text searched in the search fields"]))
              :post (api-doc (h api/create-handler)
                             "Create an admin record; children: {childEntity: [rows]} for a has-many with a :min"
                             (merge write-refusals {201 {:description "The record"}
                                                    500 {:description "The entity's admin config cannot create a record"}})
                             json-object)})]

     ["/admin/:entity/:id"
      (let [update-doc (api-doc (h api/update-handler) "Change the fields sent; the others stay"
                                (merge write-refusals {200 {:description "The record"}})
                                json-object)]
        (merge record
               {:middleware [auth]
                :get    (api-doc (h api/get-handler) "One admin record" (ok "The record"))
                :patch  update-doc
                :put    update-doc
                :delete (api-doc (h api/delete-handler) "Delete an admin record"
                                 (merge refusals {204 {:description "Deleted"}
                                                  409 {:description "A rule keeps the record"}}))}))]]))

(defn- nav-badge
  "`item` with a badge function when its entity has a `:nav-badge`: the rows
   `service`, a delay of the page's scoped service, counts, on any page in the shell
   (BOU-1200). None outside a request, nor when `:where` names a field the
   list does not filter on, which the count would drop and so count every
   row."
  [service config entity-config {:keys [entity] :as item}]
  (let [{:keys [where id label] :as badge} (:nav-badge entity-config)]
    (if-not (and badge (every? #(filters/queryable-field? entity-config :filterable %) (keys where)))
      item
      (assoc item :badge (fn [_user]
                           (when-let [svc @service]
                             (when-let [n (support/isolated (:db-ctx config) [entity :nav-badge]
                                                            #(ports/count-entities svc entity
                                                                                   (update-vals where (fn [v] (if (keyword? v) (name v) v)))))]
                               {:count n :id id :label label})))))))

(defn- nav-contribution
  "The admin's sidebar items, from each entity's resolved config, or its own
   config when that cannot be resolved (its table is missing). Only :allowlist
   discovery lists; the other modes throw, and must fail the admin's pages,
   not every page's sidebar. Under :enforce an item shows to a user who may
   read its entity, their rights read once per page."
  [admin-service schema-provider config]
  (let [entities (try (ports/list-available-entities schema-provider)
                      (catch clojure.lang.ExceptionInfo _ []))
        configs  (into {} (map (fn [e] [e (try (ports/get-entity-config schema-provider e)
                                               (catch Exception _ (get-in config [:entities e])))]))
                       entities)
        ;; Scoped as the admin's own handlers scope it: the request after
        ;; authentication and tenant resolution, its user prepared alike.
        ;; Once per page, not per badge.
        ;; No signed-in user, no count: without one the reach is every tenant's.
        service  (delay (some->> (:request nav/*nav*)
                                 (#(when (:user %) %))
                                 (as-admin-sees config)
                                 (scoped-service/for-request admin-service schema-provider)))
        nav      (update-in (layout/nav entities configs) [:admin :items]
                            (partial mapv #(nav-badge service config (get configs (:entity %)) %)))]
    (if (= :enforce (:authorization-mode config))
      (let [access (memoize (partial with-access config))]
        (update-in nav [:admin :items]
                   (partial mapv (fn [{:keys [entity] :as item}]
                                   (assoc item :access #(permissions/can-view-entity?
                                                         (access %) entity (get configs entity)))))))
      nav)))

(defn- handler-checks
  "`routes` marked `:authorization :self`: the admin checks per entity, so the
   platform's authorization leaves them to it (ADR-041 §5). Not one parent
   route: the platform orders flat routes by specificity, and a parent would
   put `/:entity/:id` ahead of other modules' `/web/admin/...` pages."
  [routes]
  (mapv (fn [[path data]] [path (assoc data :authorization :self)]) routes))

(defn- shell-assets
  "The app's stylesheets and scripts for every shell page; the theme's
   stylesheet first, so the app's own can override it."
  [config]
  (let [css  (layout/theme-css (:theme config))
        ;; Changes with what it holds, so it caches for good
        href (str "/web/admin/theme.css?v=" (Integer/toHexString (hash css)))]
    (cond-> (select-keys config [:css :js])
      css (update :css #(into [href] %)))))

(defn- shell-brand
  "The app's name and logo for the shell and the sign-in pages, unless the app
   sets `:wagoe/settings :brand` (BOU-886, BOU-1212); a blank one is none."
  [config]
  (not-empty (into {} (remove (comp str/blank? val))
                   (merge (select-keys config [:logo-url])
                          (select-keys (:theme config) [:name :logo-url])))))

(defn admin-routes
  "Admin's contribution to the application's route table: the server-rendered
   UI under /web/admin and its JSON API under /api/v1/admin."
  [admin-service schema-provider config user-service]
  {:api (handler-checks (api-routes admin-service schema-provider config user-service))
   :web (handler-checks (web-routes admin-service schema-provider config user-service))
   :static []  ; Week 2+: Admin-specific static assets

   ;; Its entities, for the sidebar, asked per page: whether one is a join
   ;; table, and so hidden, needs its table, which may come after boot.
   :nav #(nav-contribution admin-service schema-provider config)

   ;; The app's own stylesheets and scripts, and its brand, on every page in
   ;; the shell
   :shell-assets (not-empty (shell-assets config))
   :shell-brand  (shell-brand config)

   ;; Where these mount. Platform held this for six modules and a seventh could
   ;; not contribute routes without editing it (BOU-330).
   :web-prefix "/web/admin"

   ;; Already-pathed, so it is not prefixed again. This module's root route is
   ;; "/", which becomes "/web/admin/" — and the un-slashed "/web/admin" that
   ;; people actually type matched nothing and 404'd on a feature that works
   ;; (BOU-229). 302 rather than 301: browsers cache permanent redirects hard,
   ;; and this mount point is configurable via :base-path.
   :extra-web [["/web/admin"
                {:no-doc  true
                 :authorization :signed-in
                 :get {:handler (fn [_]
                                  {:status  302
                                   :headers {"Location" "/web/admin/"}
                                   :body    ""})}}]]})
