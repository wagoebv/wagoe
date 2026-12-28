(ns wagoe.admin.shell.http.handlers.list
  "Admin home + entity list handlers.

   Renders the dashboard, the entity list page, and the HTMX table fragment."
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [malli.core :as m]
   [wagoe.admin.ports :as ports]
   [wagoe.core.http.access :as access]
   [wagoe.admin.core.ui :as admin-ui]
   [wagoe.admin.core.ui.base :as base]
   [wagoe.admin.core.ui.filters :as filters]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.shell.permissions :as shell-permissions]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.shared.ui.core.htmx :as htmx]
   [wagoe.user.core.ui :as user-ui]
   [wagoe.user.ports :as user-ports]
   [ring.util.response :as ring-response])
  (:import [java.time Instant]))

(defn- list-options
  "The list's options from the query string, without the filters that filter
   nothing: the filter drawer sends every field, the untouched ones blank."
  [request]
  (let [options (support/parse-query-params (:query-params request))
        active  (filters/active-filters (:filters options))]
    (if (seq active)
      (assoc options :filters active)
      (dissoc options :filters))))

;; =============================================================================
;; Admin Home Handler
;; =============================================================================

(def ^:private parallel-counts
  "How many entities the dashboard counts at once: each takes a pool connection."
  4)

(defn- in-parallel
  "`(f x)` for each of `xs`, a few at a time, or one by one when a transaction
   is open on this thread on `db-ctx`'s database (a tenant request's): the
   futures would share its connection. Without `db-ctx` the database is not
   known, so always one by one."
  [db-ctx f xs]
  (if (or (nil? db-ctx) (support/in-transaction? db-ctx))
    (mapv f xs)
    (into [] (mapcat #(mapv deref (mapv (fn [x] (future (f x))) %)))
          (partition-all parallel-counts xs))))

(defn- entity-stats
  "{:count n :summary [..]} for `entity`, each part nil when its query fails."
  [admin-service db-ctx entity-configs entity]
  {:count   (support/isolated db-ctx [entity :count] #(ports/count-entities admin-service entity {}))
   :summary (when (and (seq (:summary (get entity-configs entity)))
                       (satisfies? ports/IListOverview admin-service))
              (:summary (support/isolated db-ctx [entity :summary] #(ports/list-overview admin-service entity {:overview/summary-only? true} []))))})

(defn- recent-activity
  "The last audit entries, when `groups` (the user's sidebar) has the audit
   trail: it is there only when mounted and the user may open it."
  [user-service db-ctx groups]
  (when-let [trail (and user-service
                        (some #(when (= user-ui/audit-url (:href %)) %) (mapcat :items groups)))]
    (if-let [result (support/isolated db-ctx :activity #(user-ports/list-audit-logs user-service
                                                                                    {:limit 10 :sort-by :created-at
                                                                                     :sort-direction :desc :count? false}))]
      {:href (:href trail) :entries (:audit-logs result)}
      {:href (:href trail) :error? true})))

(defn admin-home-handler
  "The dashboard: the sidebar's sections, an entity tile with its count and
   summary for each entity the user may read, and with `user-service` the
   recent audit entries for a user who may open the audit trail. For every
   signed-in user, except under :enforce, where it needs read on one entity
   in a scope that entity can check (ADR-041 §6)."
  ([admin-service schema-provider config]
   (admin-home-handler admin-service schema-provider config nil))
  ([admin-service schema-provider config user-service]
   (fn [request]
     (let [user (support/get-current-user request)
           {available :entities all-configs :configs} (support/entity-configs schema-provider)
           _ (when (= :enforce (permissions/mode user))
               (shell-permissions/assert-can-access-admin! user all-configs))
           entities (permissions/filter-visible-entities user available all-configs)
           entity-configs (select-keys all-configs entities)
           groups (admin-ui/dashboard-groups entities entity-configs user)
           ;; Counted only for a tile the dashboard shows
           shown (into [] (comp (mapcat :items) (keep :entity) (filter (set entities)) (distinct)) groups)
           db-ctx (:db-ctx config)
           stats (zipmap shown (in-parallel db-ctx (partial entity-stats admin-service db-ctx entity-configs) shown))]
       (support/html-response request
                              (admin-ui/admin-layout
                               (admin-ui/dashboard groups stats
                                                   {:activity       (recent-activity user-service (or (:user-db-ctx config) db-ctx) groups)
                                                    :entity-configs entity-configs
                                                    :extra-cards    (:dashboard-extra-cards config)
                                                    :display        (support/display-options config request)
                                                    :now            (Instant/now)})
                               {:user user
                                :nav groups
                                :current-entity nil
                                :entity-configs entity-configs}))))))

;; =============================================================================
;; Entity List Handlers
;; =============================================================================

(defn list-state
  "Everything the list page and its table fragment render from."
  [admin-service schema-provider config request user entity-name]
  (when-not (ports/validate-entity-exists schema-provider entity-name)
    (throw (ex-info "Unknown entity"
                    {:type :not-found
                     :entity-name entity-name})))
  (let [options (list-options request)
        entity-config (ports/get-entity-config schema-provider entity-name)
        _ (shell-permissions/assert-can-view-entity! user entity-name entity-config)
        ;; The bare table is the one response without the filter chips
        entity-config (if (htmx/fragment-request? (:headers request) ["entity-table-container"])
                        entity-config
                        (-> (support/with-filter-value-labels admin-service schema-provider user entity-name
                              entity-config (:filters options))
                            ;; A link filter's chip names the record, not its id
                            (as-> c (support/with-link-options admin-service schema-provider config c
                                      #(contains? (:filters options) (:key %))))))
        ;; Not after a write: that list shows what the write did
        counting (assoc options :recent-counts? (and (= :get (:request-method request))
                                                     (get-in config [:pagination :recent-counts?] true)))
        result (ports/list-entities admin-service entity-name counting)
        records (support/with-workflow-states config entity-config (:records result))]
    {:entity-config entity-config
     :options options
     :records records
     :total-count (:total-count result)
     ;; The sort, page size and page the service used
     :table-query (merge options
                         {:sort      (or (:sort result) (:sort options))
                          :dir       (or (:sort-dir result) (:sort-dir options) :asc)
                          :page-size (:page-size result)
                          :page      (:page-number result)})
     :permissions (permissions/get-entity-permissions user entity-name entity-config)
     :display (support/display-with-overview admin-service config request entity-name counting records)}))

(defn table-fragment-response
  "The table, or with the filter summary when that is the target, plus the
   toolbar count and `oobs` out of band."
  [request entity-name {:keys [entity-config options records total-count table-query
                               permissions display]} & oobs]
  (let [args [entity-name records entity-config table-query total-count permissions
              (:filters options) display]]
    (support/htmx-fragment-response
     request
     (if (= "filter-table-container" (get-in request [:headers "hx-target"]))
       (apply admin-ui/filter-table-container args)
       (apply admin-ui/entity-table args))
     (conj (vec oobs) (admin-ui/record-count-badge total-count)))))

(defn list-redirect
  "Where the admin's list of an entity sends `user` instead, with
   `query-string`: the entity's `:list-url` for an administrator; nil for
   anyone else, who may reach the admin through a permission and not the
   module's page (BOU-1003)."
  [entity-config user query-string]
  (when-let [url (and (permissions/is-admin? user) (:list-url entity-config))]
    (str url (when query-string (str "?" query-string)))))

(def ^:private ListView
  "A list's density and hidden columns, as admin-ux.js saves them."
  [:map {:closed true}
   [:density {:optional true} [:enum "compact" "comfortable"]]
   [:hidden {:optional true} [:vector {:max 200} [:string {:max 100}]]]])

(defn- view-key [entity-name] (str "admin.view." (name entity-name)))

(defn- saved-view
  "The user's saved view of the list, nil for none or no store (BOU-1177)."
  [user-service user entity-name]
  (when (satisfies? user-ports/IUserPreferences user-service)
    ;; Only a view of the shape saved: the column is the users table's, which
    ;; an app's admin may edit by hand
    (let [v (user-ports/user-preference user-service (:id user) (view-key entity-name))]
      (when (and (map? v) (m/validate ListView (update-keys v keyword))) v))))

(defn save-view-handler
  "Keeps the user's density and hidden columns of a list in their
   preferences, from `view`, JSON as admin-ux.js sends it (BOU-1177)."
  [_admin-service schema-provider _config user-service]
  (fn [request]
    (let [user        (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          raw         (or (get-in request [:form-params "view"]) (get-in request [:params :view]))
          view        (try (json/parse-string raw true) (catch Exception _ nil))]
      (if-not (ports/validate-entity-exists schema-provider entity-name)
        {:status 404 :body ""}
        (do
          ;; Throws :forbidden, as the list itself does
          (shell-permissions/assert-can-view-entity!
           user entity-name (ports/get-entity-config schema-provider entity-name))
          (cond
            (not (m/validate ListView view))                            {:status 400 :body ""}
            (not (satisfies? user-ports/IUserPreferences user-service)) {:status 204 :body ""}
            :else (do (user-ports/save-user-preference user-service (:id user) (view-key entity-name) view)
                      {:status 204 :body ""})))))))

(def ^:private ListQuery
  "A list's query string, as its address bar holds it. Sent back in a
   Location header: no whitespace or fragment."
  [:re #"^[^\s#]{0,2000}$"])

(def ^:private SavedFilter
  [:map {:closed true}
   [:name [:string {:min 1 :max 60}]]
   [:query ListQuery]])

(def ^:private max-saved-filters 20)

(defn- filters-key [entity-name] (str "admin.filters." (name entity-name)))

(defn- saved-filters
  "The user's saved filters of the list, oldest first; [] for none or no store
   (BOU-1178). Entries of another shape are skipped, as in `saved-view`."
  [user-service user entity-name]
  (if (satisfies? user-ports/IUserPreferences user-service)
    (let [v (user-ports/user-preference user-service (:id user) (filters-key entity-name))]
      (->> (when (sequential? v) v)
           (keep #(when (map? %) (update-keys % keyword)))
           (filterv #(m/validate SavedFilter %))))
    []))

(defn- without-page
  "`query` without its page: a saved filter opens on page one."
  [query]
  (->> (str/split (or query "") #"&")
       (remove #(or (str/blank? %) (str/starts-with? % "page=")))
       (str/join "&")))

(defn- back-to-list
  "Back to the list at `query`."
  [entity-name query]
  (ring-response/redirect (str (base/list-path entity-name) (when (seq query) (str "?" query))) :see-other))

(defn- change-saved-filters-handler
  "A POST changing the user's saved filters of a list to `(f filters name
   query)`, from the form's `name` and `query` (page dropped), then back to
   the list at that query. 404 for an unknown entity, :forbidden for one the
   user may not view, 400 for a malformed query or when `f` says :invalid."
  [schema-provider user-service f]
  (fn [request]
    (let [user        (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          filter-name (get-in request [:form-params "name"])
          query       (without-page (get-in request [:form-params "query"]))]
      (if-not (ports/validate-entity-exists schema-provider entity-name)
        {:status 404 :body ""}
        (do
          (shell-permissions/assert-can-view-entity!
           user entity-name (ports/get-entity-config schema-provider entity-name))
          ;; ponytail: read-modify-write outside the row lock; two saves by one
          ;; user at the same moment can drop one. A port that updates in place
          ;; if that ever matters (IUserPreferences is stable: a new protocol).
          (let [changed (when (m/validate ListQuery query)
                          (f (saved-filters user-service user entity-name) (or filter-name "") query))]
            (if (or (nil? changed) (= :invalid changed))
              {:status 400 :body ""}
              (do (when (satisfies? user-ports/IUserPreferences user-service)
                    (user-ports/save-user-preference user-service (:id user) (filters-key entity-name)
                                                     (not-empty changed)))
                  (back-to-list entity-name query)))))))))

(defn- with-filter
  "`filters` with `entry` last, replacing one of its name, the oldest dropped past the limit."
  [filters entry]
  (->> (conj (filterv #(not= (:name entry) (:name %)) filters) entry)
       (take-last max-saved-filters)
       vec))

(defn- request-tenant
  "The tenant whose shared filters `request` sees: the one it resolved, else the user's own."
  [request user]
  (or (get-in request [:tenant :id]) (:tenant-id user)))

(defn- shared-filters
  "The list's filters shared in `tenant`, oldest first, as {:id :owner-id
   :name :query}; [] for none or no store (BOU-1184). Entries of another
   shape are skipped."
  [user-service tenant entity-name]
  (if (satisfies? user-ports/ISharedPreferences user-service)
    (into [] (keep (fn [{:keys [id owner-id value]}]
                     (let [entry (when (map? value) (update-keys value keyword))]
                       (when (m/validate SavedFilter entry)
                         (assoc entry :id id :owner-id owner-id)))))
          (user-ports/shared-preferences user-service tenant (filters-key entity-name)))
    []))

(defn- manages?
  "Whether `user` may change shared filter `entry`: its owner, or an admin."
  [user entry]
  (or (access/same-id? (:id user) (:owner-id entry)) (permissions/is-admin? user)))

(defn- assert-manages!
  [user entry]
  (when-not (manages? user entry)
    (throw (ex-info "Only its owner or an admin may change a shared filter"
                    {:type :forbidden :shared-filter (:id entry)}))))

(defn- change-shared-filter
  "Runs `f` on a ctx map of the list's shared filters after the view check;
   :invalid is 400, :none 404, else back to the list (BOU-1184)."
  [schema-provider user-service request f]
  (let [user        (support/require-admin-user! request schema-provider)
        entity-name (support/get-entity-name request)
        query       (without-page (get-in request [:form-params "query"]))]
    (if-not (ports/validate-entity-exists schema-provider entity-name)
      {:status 404 :body ""}
      (let [config (ports/get-entity-config schema-provider entity-name)
            tenant (request-tenant request user)]
        (shell-permissions/assert-can-view-entity! user entity-name config)
        (if-not (and (m/validate ListQuery query) (satisfies? user-ports/ISharedPreferences user-service))
          {:status 400 :body ""}
          (case (f {:user user :entity-name entity-name :config config :tenant tenant
                    :key (filters-key entity-name) :query query :params (:form-params request)
                    :shared (shared-filters user-service tenant entity-name)})
            :invalid {:status 400 :body ""}
            :none    {:status 404 :body ""}
            (back-to-list entity-name query)))))))

(defn- shared-entry
  "The shared filter the form's `shared-id` names, :none for none."
  [{:keys [shared params]}]
  (let [id (some-> (get params "shared-id") parse-uuid)]
    (or (when id (first (filter #(= id (:id %)) shared))) :none)))

(defn- share-filter
  "Shares the list's current query under a name, replacing a shared one of
   that name its owner or an admin asks for. Needs write on the entity; past
   the limit refused, as the oldest is someone else's (BOU-1184)."
  [user-service {:keys [user entity-name config tenant key query params shared]}]
  (shell-permissions/assert-can-share-filter! user entity-name config)
  (let [entry {:name (str/trim (get params "name" "")) :query query}
        same  (first (filter #(= (:name entry) (:name %)) shared))]
    (cond
      (not (m/validate SavedFilter entry))     :invalid
      ;; Another's name is taken, not forbidden: names are no secret
      (and same (not (manages? user same)))    :invalid
      same                                     (user-ports/update-shared-preference user-service tenant key (:id same) entry)
      (>= (count shared) max-saved-filters)    :invalid
      :else                                    (user-ports/share-preference user-service tenant key (:id user) entry))))

(defn save-filter-handler
  "Saves the list's current query under a name, replacing one of that name;
   past the limit the oldest goes (BOU-1178). With `shared` in the form it is
   shared with the user's tenant instead (BOU-1184)."
  [_admin-service schema-provider _config user-service]
  (let [own (change-saved-filters-handler
             schema-provider user-service
             (fn [filters filter-name query]
               (let [entry {:name (str/trim filter-name) :query query}]
                 (if (m/validate SavedFilter entry) (with-filter filters entry) :invalid))))]
    (fn [request]
      (if (get-in request [:form-params "shared"])
        (change-shared-filter schema-provider user-service request (partial share-filter user-service))
        (own request)))))

(defn delete-filter-handler
  "Drops the saved filter of that name (BOU-1178), or with `shared-id` the
   shared one, for its owner or an admin (BOU-1184)."
  [_admin-service schema-provider _config user-service]
  (let [own (change-saved-filters-handler
             schema-provider user-service
             (fn [filters filter-name _query]
               (filterv #(not= filter-name (:name %)) filters)))]
    (fn [request]
      (if (get-in request [:form-params "shared-id"])
        (change-shared-filter
         schema-provider user-service request
         (fn [{:keys [user tenant key] :as ctx}]
           (let [entry (shared-entry ctx)]
             (if (= :none entry)
               :none
               (do (assert-manages! user entry)
                   (user-ports/update-shared-preference user-service tenant key (:id entry) nil))))))
        (own request)))))

(defn unshare-filter-handler
  "Stops sharing a shared filter: it goes back to its owner's own filters.
   For its owner or an admin; refused without a store for those, as the
   filter would be lost (BOU-1184)."
  [_admin-service schema-provider _config user-service]
  (fn [request]
    (change-shared-filter
     schema-provider user-service request
     (fn [{:keys [user entity-name tenant key] :as ctx}]
       (let [entry (shared-entry ctx)]
         (cond
           (= :none entry) :none
           (not (satisfies? user-ports/IUserPreferences user-service)) :invalid
           :else
           (do
             (assert-manages! user entry)
             (user-ports/save-user-preference
              user-service (:owner-id entry) key
              (with-filter (saved-filters user-service {:id (:owner-id entry)} entity-name)
                (select-keys entry [:name :query])))
             (user-ports/update-shared-preference user-service tenant key (:id entry) nil))))))))

(defn entity-list-handler
  "The entity list page: table, search, sorting, paging, filters. Its own
   controls request this URL and push it, so the address bar holds the list's
   state; they get the table fragment back. An entity with `:list-url` has its
   module's list instead, which this redirects an administrator to, the query
   kept (BOU-1003); one reaching the admin through a permission keeps this list,
   as the module's page may admit administrators only."
  [admin-service schema-provider config & [user-service]]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          ;; An unknown entity is list-state's 404, not a lookup's 500
          list-url (when (ports/validate-entity-exists schema-provider entity-name)
                     (list-redirect (ports/get-entity-config schema-provider entity-name) user (:query-string request)))
          state (when-not list-url (list-state admin-service schema-provider config request user entity-name))]
      ;; One URL, two bodies: a cache must not answer one with the other
      (ring-response/header
       (cond
         list-url
         (ring-response/redirect list-url :see-other)

         (htmx/fragment-request? (:headers request) ["entity-table-container" "filter-table-container"])
         (table-fragment-response request entity-name state)

         :else
         (let [{:keys [entity-config options records total-count table-query permissions display]} state
               {entity-configs :configs} (support/entity-configs schema-provider)]
           (support/html-response request
                                  (admin-ui/admin-layout
                                   (admin-ui/entity-list-page entity-name records entity-config table-query
                                                              total-count permissions
                                                              (assoc options
                                                                     :display display
                                                                     :saved-view (saved-view user-service user entity-name)
                                                                     :saved-filters (saved-filters user-service user entity-name)
                                                                     :shared-filters (mapv #(assoc % :can-manage (manages? user %))
                                                                                           (shared-filters user-service (request-tenant request user) entity-name))
                                                                     :query-string (without-page (:query-string request))
                                                                     :parent-trail (support/parent-trail
                                                                                    admin-service schema-provider
                                                                                    entity-name entity-config options)))
                                   {:user user
                                    :current-entity entity-name
                                    :entity-configs entity-configs
                                    :flash (:flash request)}))))
       "Vary" "HX-Request, HX-Target"))))

(defn entity-table-fragment-handler
  "GET /:entity/table — the table fragment, for callers that ask for it
   directly. A browser navigating here is sent to the list page."
  [admin-service schema-provider config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)]
      (when-not (get-in request [:headers "hx-request"])
        (throw (ex-info "Redirect to full page"
                        {:type :redirect
                         :location (str (base/list-path entity-name)
                                        (when-let [qs (:query-string request)] (str "?" qs)))
                         :status 303})))
      (table-fragment-response request entity-name
                               (list-state admin-service schema-provider config request user entity-name)))))

(defn filter-drawer-handler
  "GET /:entity/filters — the filter drawer for the filters in the query
   string, blank ones kept: re-rendered when an operator changes, it keeps
   the operator chosen for a field that has no value yet."
  [admin-service schema-provider config]
  (fn [request]
    (let [[user entity-name entity-config] (support/viewable-entity! schema-provider request)
          entity-config (support/with-link-options admin-service schema-provider config entity-config any?)
          filters (:filters (support/parse-query-params (:query-params request)))]
      (support/html-response request
                             (admin-ui/filter-drawer entity-name
                                                     (admin-ui/with-field-options
                                                       entity-config
                                                       (support/filter-field-options admin-service schema-provider config
                                                                                     user entity-name filters))
                                                     filters)))))
