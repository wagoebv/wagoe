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
   [wagoe.admin.shell.http.handlers.detail :as detail]
   [wagoe.admin.shell.http.handlers.inline :as inline]
   [wagoe.admin.shell.http.handlers.list :as list-handlers]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.core.ui.layout :as layout]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.shell.scoped-service :as scoped-service]
   [wagoe.core.http.access :as core-access]
   [wagoe.user.shell.middleware :as user-middleware]))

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

(defn- request-scoped
  "{:auth middleware :h ctor->handler}, shared by the web routes and the API so
   both decide who may do what alike. `h` builds a handler on the service
   scoped to the request, or answers 403."
  [admin-service schema-provider config user-service]
  (let [;; Reuse existing auth middleware from user module
        auth-middleware (user-middleware/flexible-authentication-middleware user-service)
        ;; Under :report and :enforce the user carries their rights. A request
        ;; gets the service scoped to them under :enforce (ADR-041 §6) and to
        ;; the tenant they are bound to (BOU-954); else the handlers built once.
        access          (:access config)]
    ;; The admin role a request is decided by is the one held where it
    ;; runs, not the caller's home tenant's (BOU-1020)
    {:auth (fn [handler]
             (auth-middleware
              (fn [request]
                (let [here (update request :user permissions/here (core-access/tenant-admin? request))]
                  (handler (cond-> here
                             access (update :user (partial with-access config))))))))
     :h    (fn [ctor]
             (let [plain (ctor admin-service schema-provider config)]
               (fn [request]
                 (let [svc (scoped-service/for-request admin-service schema-provider request)]
                   (cond
                     (nil? svc)                     (core-access/forbidden-response
                                                     "Tenant membership required" request
                                                     (core-access/correlation-id request (str (random-uuid))))
                     (identical? svc admin-service) (plain request)
                     :else                          ((ctor svc (scoped-service/schema-for-request schema-provider request) config)
                                                     request))))))}))

(defn web-routes
  "The admin interface's web routes, as Reitit data.

   Paths are relative to :web-prefix below, not to /web.
   All routes require authentication; the handlers check permissions.
   Routes use flexible-authentication-middleware for session or token auth."
  [admin-service schema-provider config user-service]
  (let [{auth-middleware :auth h :h} (request-scoped admin-service schema-provider config user-service)]
    [["/"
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
       :get {:handler (h list-handlers/entity-list-handler)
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

(def ^:private list-query
  "OpenAPI declarations of the list's query parameters."
  (mapv (fn [[n t d]] {:name n :in "query" :required false :schema {:type t} :description d})
        [["page" "integer" "Page number, from 1"]
         ["pageSize" "integer" "Records per page"]
         ["sort" "string" "Field to sort by"]
         ["sortDir" "string" "asc or desc"]
         ["search" "string" "Text searched in the search fields"]
         ["filters[field][op]" "string" "A filter, as the UI's filter drawer sends it; field=value filters on equality"]]))

(defn- api-doc
  "Route data for one API method: handler, summary, tags and responses."
  [handler summary responses]
  {:handler handler :summary summary :tags ["admin"] :responses responses})

(def ^:private refusals
  {401 {:description "Not signed in"}
   403 {:description "Not allowed, by the same permissions as the admin UI"}
   404 {:description "Unknown entity or record"}})

(defn api-routes
  "The admin's JSON API, as Reitit data, mounted under /api/v1: each UI action
   on the same ports, scoping and permission checks as `web-routes`."
  [admin-service schema-provider config user-service]
  (let [{auth :auth h :h} (request-scoped admin-service schema-provider config user-service)
        entity            (path-params "entity")
        record            (path-params "entity" "id")]
    [["/admin/entities"
      {:middleware [auth]
       :get (api-doc (h api/entities-handler) "Admin entities the user may view"
                     (merge refusals {200 {:description "{entities: [{name, label, singularLabel}]}"}}))}]

     ["/admin/:entity/config"
      (merge entity
             {:middleware [auth]
              :get (api-doc (h api/config-handler) "How to render an admin entity, and what the user may do with it"
                            (merge refusals {200 {:description "Fields, field lists, groups, relations and permissions"}}))})]

     ["/admin/:entity/options/:field"
      (merge (path-params "entity" "field")
             {:middleware [auth]
              :get (merge (api-doc (h api/field-options-handler) "Values a foreign key or timezone field offers"
                                   (merge refusals {200 {:description "{options: [{id, label}]}"}}))
                          {:openapi {:parameters [{:name "q" :in "query" :required false :schema {:type "string"}}]}})})]

     ["/admin/:entity/bulk-delete"
      (merge entity
             {:middleware [auth]
              :post (api-doc (h api/bulk-delete-handler) "Delete admin records by id; body {ids: [...]}"
                             (merge refusals {200 {:description "{successCount, failedCount}"}
                                              409 {:description "A rule keeps a record"}}))})]

     ["/admin/:entity/actions"
      (merge entity
             {:middleware [auth]
              :get (api-doc (h api/actions-handler) "Custom actions of an admin entity"
                            (merge refusals {200 {:description "{actions: [...]}"}}))})]

     ["/admin/:entity/actions/:action"
      (merge (path-params "entity" "action")
             {:middleware [auth]
              :post (api-doc (h api/execute-action-handler) "Run a custom action; body {ids: [...], data: {...}}"
                             (merge refusals {200 {:description "The action's result"}}))})]

     ["/admin/:entity/:id/related/:relationship"
      (merge (path-params "entity" "id" "relationship")
             {:middleware [auth]
              :get (merge (api-doc (h api/related-handler) "Records of a has-many, named by its entity"
                                   (merge refusals {200 {:description "{records: [...]}"}}))
                          {:openapi {:parameters [{:name "limit" :in "query" :required false :schema {:type "integer"}}]}})})]

     ["/admin/:entity"
      (merge entity
             {:middleware [auth]
              :get  (merge (api-doc (h api/list-handler) "List admin records"
                                    (merge refusals {200 {:description "{records, totalCount, page, pageSize, totalPages, sort, sortDir}"}}))
                           {:openapi {:parameters list-query}})
              :post (api-doc (h api/create-handler) "Create an admin record; children: {childEntity: [rows]} for a has-many with a :min"
                             (merge refusals {201 {:description "The record"}
                                              409 {:description "A rule refused the write"}
                                              422 {:description "Field errors, under error.details.errors"}}))})]

     ["/admin/:entity/:id"
      (let [update-doc (api-doc (h api/update-handler) "Change the fields sent; the others stay"
                                (merge refusals {200 {:description "The record"}
                                                 409 {:description "A rule refused the write"}
                                                 422 {:description "Field errors, under error.details.errors"}}))]
        (merge record
               {:middleware [auth]
                :get    (api-doc (h api/get-handler) "One admin record"
                                 (merge refusals {200 {:description "The record"}}))
                :patch  update-doc
                :put    update-doc
                :delete (api-doc (h api/delete-handler) "Delete an admin record"
                                 (merge refusals {204 {:description "Deleted"}
                                                  409 {:description "A rule keeps the record"}}))}))]]))

(defn- nav-contribution
  "The admin's sidebar items, from each entity's resolved config, or its own
   config when that cannot be resolved (its table is missing). Only :allowlist
   discovery lists; the other modes throw, and must fail the admin's pages,
   not every page's sidebar. Under :enforce an item shows to a user who may
   read its entity, their rights read once per page."
  [schema-provider config]
  (let [entities (try (ports/list-available-entities schema-provider)
                      (catch clojure.lang.ExceptionInfo _ []))
        configs  (into {} (map (fn [e] [e (try (ports/get-entity-config schema-provider e)
                                               (catch Exception _ (get-in config [:entities e])))]))
                       entities)
        nav      (layout/nav entities configs)]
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

(defn admin-routes
  "Admin's contribution to the application's route table: the server-rendered
   UI under /web/admin and its JSON API under /api/v1/admin."
  [admin-service schema-provider config user-service]
  {:api (handler-checks (api-routes admin-service schema-provider config user-service))
   :web (handler-checks (web-routes admin-service schema-provider config user-service))
   :static []  ; Week 2+: Admin-specific static assets

   ;; Its entities, for the sidebar, asked per page: whether one is a join
   ;; table, and so hidden, needs its table, which may come after boot.
   :nav #(nav-contribution schema-provider config)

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
