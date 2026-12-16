(ns wagoe.admin.shell.http.handlers.api
  "The admin's JSON API: what the UI does, on the same ports and with the same
   permission checks, for a frontend of one's own (BOU-885).

   Keys are camelCase at this boundary. A field is read by its camelCase name
   or its own, and a value as the form would send it, so the API accepts
   exactly what the form accepts."
  (:require
   [clojure.string :as str]
   [clojure.tools.logging :as log]
   [wagoe.admin.core.forms :as forms]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.core.schema-introspection :as introspection]
   [wagoe.admin.core.ui.filters :as filters]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.admin.shell.permissions :as shell-permissions]
   [wagoe.core.http.access :as core-access]
   [wagoe.core.http.errors :as errors]
   [wagoe.core.utils.case-conversion :as case-conversion]))

;; =============================================================================
;; Keys and values at the boundary
;; =============================================================================

(defn- camel
  "`k`'s name in camelCase; a trailing `?` is dropped."
  [k]
  (case-conversion/kebab-case->camel-case-string (str/replace (name k) #"\?$" "")))

(defn- json-keys
  "`x` with every keyword key camelCase, nested maps too."
  [x]
  (case-conversion/deep-transform-keys camel x))

(defn- field-keys
  "{field camelCase-name} for the fields and many-to-many keys of `cfg`.
   Built from the config rather than by rule, so a name with a digit
   round-trips."
  [cfg]
  (into {} (map (juxt identity camel))
        (concat (keys (:fields cfg)) (map :key (:many-to-many cfg)))))

(defn- field-names
  "{camelCase-name field-name} for `cfg`, the inverse of `field-keys`."
  [cfg]
  (into {} (map (fn [[k c]] [c (name k)])) (field-keys cfg)))

(defn- json-value
  "`v` of field `k`; a calendar date as YYYY-MM-DD, which JSON would otherwise
   send as midnight UTC."
  [cfg k v]
  (if (and (= :date (get-in cfg [:fields k :type])) (instance? java.sql.Date v))
    (str (.toLocalDate ^java.sql.Date v))
    v))

(defn- record-json
  "`record` as the API returns it: hidden fields and the admin's own keys
   left out, keys camelCase."
  [cfg record]
  (when record
    (let [ks (field-keys cfg)]
      (into {} (keep (fn [[k v]] (when-not (= "admin" (namespace k)) [(get ks k (camel k)) (json-value cfg k v)])))
            (apply dissoc record (:hide-fields cfg))))))

(defn- errors-json
  "Field errors {field [message]} with camelCase keys and translated messages."
  [request cfg errors]
  (let [ks (field-keys cfg)]
    (support/localize request (update-keys errors #(get ks (keyword %) (camel %))))))

(defn- form-value
  "A JSON value as the form sends it: a scalar as its text, nil as nil (which
   clears the column), a list item by item (a many-to-many's ids)."
  [v]
  (cond
    (or (nil? v) (string? v) (map? v)) v
    (sequential? v)                    (mapv form-value v)
    :else                              (str v)))

(defn- form-params
  "The JSON object `body` as form params of `cfg`: field names as strings. A
   :json field's value is kept as sent (BOU-1169)."
  [cfg body]
  (let [names (field-names cfg)]
    (into {} (map (fn [[k v]]
                    (let [n (get names (name k) (name k))]
                      [n (if (= :json (get-in cfg [:fields (keyword n) :type])) v (form-value v))])))
          body)))

(defn- json-body
  "The request's JSON object; a 400 when it sent something else."
  [request]
  (let [body (:body-params request)]
    (cond
      (nil? body) {}
      (map? body) body
      :else (throw (ex-info "The body must be a JSON object" {:type :invalid-request})))))

(defn- query-options
  "List options from the query string, as the UI reads them, with field names
   and `pageSize`/`sortDir` taken in camelCase too. Blank filters are dropped."
  [cfg query-params]
  (let [names   (field-names cfg)
        field   #(get names % %)
        rename  (fn [[k v]]
                  (let [k (name k)]
                    (cond
                      (= k "pageSize") ["page-size" v]
                      (= k "sortDir")  ["sort-dir" v]
                      (= k "sort")     [k (cond-> v (string? v) field)]
                      (str/starts-with? k "filters[")
                      [(str/replace-first k #"^filters\[([^\]]+)\]" #(str "filters[" (field (second %)) "]")) v]
                      (#{"page" "page-size" "sort-dir" "dir" "search" "limit" "offset"} k) [k v]
                      :else [(field k) v])))
        options (support/parse-query-params (into {} (map rename) query-params))
        active  (filters/active-filters (:filters options))]
    (if (seq active) (assoc options :filters active) (dissoc options :filters))))

(defn- ids-param
  "The `ids` of a JSON body as record ids, at most `most`; a 400 otherwise."
  [body most]
  (let [ids (:ids body)]
    (when-not (and (sequential? ids) (every? string? ids))
      (throw (ex-info "ids must be a list of record ids" {:type :invalid-request})))
    (when (> (count ids) most)
      (throw (ex-info (str "At most " most " ids at once") {:type :invalid-request :max most})))
    (mapv support/parse-id ids)))

(defn- max-page-size [config]
  (get-in config [:pagination :max-page-size] 200))

;; =============================================================================
;; Responses
;; =============================================================================

(defn- ok [body] {:status 200 :body body})

(defn- failure
  "An error response built here, with the correlation id the platform's carry."
  [request status type message details]
  (errors/response status type message
                   {:details        details
                    :correlation-id (core-access/correlation-id request (str (random-uuid)))}))

(defn- nested-errors
  "{child-entity {:rows {index errors} :tooFew :tooMany}} from parsed child
   rows (`support/parse-nested`), for the has-many that have any."
  [request nested]
  (into {}
        (keep (fn [{:keys [rel row-errors too-few too-many]}]
                (let [m (cond-> {}
                          (seq row-errors) (assoc :rows (update-vals row-errors #(errors-json request (:entity-config rel) %)))
                          too-few          (assoc :tooFew (support/localize request too-few))
                          too-many         (assoc :tooMany (support/localize request too-many)))]
                  (when (seq m) [(name (:entity rel)) m]))))
        (:sections nested)))

(defn- invalid
  "422 with `message`, the field errors, and `children` errors beside them."
  [request cfg message errors & [children]]
  (failure request 422 :validation-error message
           (cond-> {:errors (errors-json request cfg (or errors {}))}
             (seq children) (assoc :children children))))

(defn- write-failure
  "The response for exception `e` from a write: 422 for a value refused, 409
   for a rule, with a child row's errors on that row; anything else is rethrown."
  [request cfg e & [nested]]
  (let [{:keys [type errors child]} (ex-data e)
        children (when nested (nested-errors request (support/nested-refusal nested e)))
        ;; A child's refusal is on its row, not the parent's fields
        fields   (when-not child (or errors (support/conflict-errors e)))]
    (case type
      :validation-error (invalid request cfg (if (seq errors) "Validation failed" (ex-message e)) fields children)
      :conflict         (failure request 409 :conflict (support/refusal-message request e)
                                 (cond-> {}
                                   (seq fields)   (assoc :errors (errors-json request cfg fields))
                                   (seq children) (assoc :children children)))
      (throw e))))

;; =============================================================================
;; Checks
;; =============================================================================

(defn- entity!
  "[user entity-name entity-config] for the path's entity, after `assert!`,
   the UI's permission check for the action. :not-found for an unknown one."
  [schema-provider request assert!]
  (let [user        (support/require-admin-user! request schema-provider)
        entity-name (support/get-entity-name request)]
    (when-not (ports/validate-entity-exists schema-provider entity-name)
      (throw (ex-info "Unknown entity" {:type :not-found :entity-name entity-name})))
    (let [cfg (ports/get-entity-config schema-provider entity-name)]
      (assert! user entity-name cfg)
      [user entity-name cfg])))

(defn- existing!
  "The record `id` of `entity-name`, or :not-found."
  [admin-service entity-name id]
  (or (ports/get-entity admin-service entity-name id)
      (throw (ex-info "Entity not found" {:type :not-found :entity-name entity-name :id id}))))

(defn- with-links
  "`record` with the ids each many-to-many links it to, read as the UI's form
   reads them; as it is for a service without links."
  [admin-service entity-name cfg record]
  (if (and record (seq (:many-to-many cfg)) (satisfies? ports/ILinks admin-service))
    (let [id (get record (:primary-key cfg :id))]
      ;; One unreadable relation leaves its key off, as the UI's form does
      (reduce (fn [r {k :key}]
                (try
                  (assoc r k (mapv :id (:items (get (ports/linked-records admin-service entity-name k [id] {})
                                                    (str id)))))
                  (catch Exception e
                    (log/warn e "admin API: many-to-many left off: linked records unreadable"
                              {:entity entity-name :relation k})
                    r)))
              record
              (:many-to-many cfg)))
    record))

(defn- record-out
  "The record as a response carries it: with its links, as JSON."
  [admin-service entity-name cfg record]
  (record-json cfg (with-links admin-service entity-name cfg record)))

;; =============================================================================
;; Entities and their config
;; =============================================================================

(defn entities-handler
  "GET /admin/entities: the entities the user may view."
  [_admin-service schema-provider _config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          {:keys [entities configs]} (support/entity-configs schema-provider)]
      (ok {:entities (vec (for [e    (permissions/filter-visible-entities user entities configs)
                                :let [cfg (get configs e)]]
                            (support/localize request
                                              {:name          (name e)
                                               :label         (introspection/plural-label cfg e)
                                               :singularLabel (introspection/singular-label cfg e)})))}))))

(defn- field-json
  "One field of `cfg` as a frontend renders it; `parents` {field parent} are
   the foreign keys whose values `options/:field` lists."
  [cfg parents k]
  (let [f (get-in cfg [:fields k])]
    (cond-> {:name     (camel k)
             :type     (:type f :string)
             :label    (or (:label f) (name k))
             :required (boolean (:required f))
             :readonly (boolean (or (:readonly f) (contains? (set (:readonly-fields cfg)) k)))}
      (:options f)    (assoc :options (mapv (fn [[v l]] {:value v :label l}) (:options f)))
      (get parents k) (assoc :references (name (get parents k))))))

(defn config-handler
  "GET /admin/:entity/config: what a frontend needs to render the entity, and
   what this user may do with it. Hidden fields are not in it."
  [_admin-service schema-provider _config]
  (fn [request]
    (let [[user entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          hidden  (set (:hide-fields cfg))
          names   #(mapv camel (remove hidden %))
          links   (set (map :key (:many-to-many cfg)))
          ;; Table order, then fields that are no column, such as a join's
          order   (->> (concat (filter (:fields cfg) (:table-columns cfg)) (keys (:fields cfg)) (:list-fields cfg))
                       distinct
                       (remove (into hidden links)))
          parents (introspection/declared-parents entity-name (:configs (support/entity-configs schema-provider)))]
      (ok (support/localize
           request
           {:name           (name entity-name)
            :label          (introspection/plural-label cfg entity-name)
            :singularLabel  (introspection/singular-label cfg entity-name)
            :primaryKey     (camel (:primary-key cfg :id))
            :fields         (mapv #(field-json cfg parents %) order)
            :listFields     (names (:list-fields cfg))
            :detailFields   (names (:detail-fields cfg))
            :searchFields   (names (:search-fields cfg))
            :editableFields (names (:editable-fields cfg))
            :fieldGroups    (mapv (fn [g] {:id (:id g) :label (:label g) :fields (names (:fields g))})
                                  (:field-groups cfg))
            :hasMany        (mapv (fn [r] {:entity (name (:entity r)) :label (:label r)
                                           :editable (boolean (:editable r)) :min (:min r)})
                                  (:has-many cfg))
            :manyToMany     (mapv (fn [r] {:key (camel (:key r)) :entity (name (:entity r)) :label (:label r)})
                                  (:many-to-many cfg))
            :permissions    (json-keys (permissions/get-entity-permissions user entity-name cfg))})))))

(defn field-options-handler
  "GET /admin/:entity/options/:field?q=: what a foreign key, many-to-many or
   timezone field offers for the typed text, as the UI's combobox gets it."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[user entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          sent    (get-in request [:path-params :field])
          field   (keyword (get (field-names cfg) sent sent))
          q       (not-empty (get-in request [:query-params "q"]))
          options (if (support/timezone-field? cfg field)
                    (support/search-timezones q)
                    (let [found (support/search-foreign-key-options admin-service schema-provider entity-name field q)]
                      (when-not found
                        (throw (ex-info "No such foreign key" {:type :not-found :entity-name entity-name :field field})))
                      (shell-permissions/assert-can-view-entity! user (:parent found) (:parent-cfg found))
                      (:options found)))]
      (ok {:options (support/localize request (mapv (fn [[id label]] {:id id :label label}) options))}))))

;; =============================================================================
;; Records
;; =============================================================================

(defn list-handler
  "GET /admin/:entity: a page of records, with the UI's search, sort, filters
   and paging."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          result (ports/list-entities admin-service entity-name (query-options cfg (:query-params request)))]
      (ok {:records    (mapv #(record-json cfg %) (:records result))
           :totalCount (:total-count result)
           :page       (:page-number result)
           :pageSize   (:page-size result)
           :totalPages (:total-pages result)
           :sort       (some-> (:sort result) camel)
           :sortDir    (:sort-dir result)}))))

(defn get-handler
  "GET /admin/:entity/:id: one record, with its many-to-many ids."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)]
      (ok (record-out admin-service entity-name cfg
                      (existing! admin-service entity-name (support/get-entity-id request)))))))

(defn- parse-body
  "[data errors zones] for a JSON object of `cfg`'s fields, read as the form
   reads its fields, many-to-many ids included."
  [config request cfg body]
  (let [[zones params]  (support/form-zone-options config request (form-params cfg body))
        [params links]  (forms/split-link-params cfg params)
        [data errors]   (support/parse-form-params-checked params cfg zones)]
    [(cond-> data (seq links) (assoc :admin/links links)) errors zones]))

(defn- child-params
  "[child-params unknown] for a create's `children`, {child-entity [row]}: the
   rows as the form submits them, {child [[index {field value}]]}, for each
   has-many in `rels`; and the error of each key that is none."
  [rels children]
  (let [by-name (into {} (map (juxt (comp name :entity) identity)) rels)]
    (if-not (or (nil? children) (map? children))
      [{} {"children" {:error "Not an object of has-many rows"}}]
      (reduce-kv
       (fn [[params unknown] k rows]
         (let [rel (get by-name (name k))]
           (if (and rel (sequential? rows) (every? map? rows))
             [(assoc params (:entity rel)
                     (vec (map-indexed (fn [i row] [(str i) (form-params (:entity-config rel) row)]) rows)))
              unknown]
             [params (assoc unknown (name k) {:error "Not a list of rows of a has-many created with this entity"})])))
       [{} {}]
       children))))

(defn create-handler
  "POST /admin/:entity: create a record; with `children` {child-entity
   [row]} for a has-many it must be created with, read as the UI's form reads
   its child rows. 201 with the record."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-create-entity!)]
      (if (seq (:create-config-errors cfg))
        ;; The config is at fault, not the request, as the UI says
        (failure request 500 :configuration-error "This entity's admin config cannot create a record"
                 {:errors (support/localize request (:create-config-errors cfg))})
        (let [body               (json-body request)
              [data perrs zones] (parse-body config request cfg (dissoc body :children))
              validation         (ports/validate-entity-data admin-service entity-name data)
              rels               (support/nested-relationships schema-provider cfg)
              [rows unknown]     (child-params rels (:children body))
              nested             (when (seq rels) (support/parse-nested admin-service rels rows zones))
              errors             (merge (:errors validation) perrs)
              children           (merge (some->> nested (nested-errors request)) unknown)]
          (if (or (seq errors) (seq children) (not (:valid? validation)))
            (invalid request cfg "Validation failed" errors children)
            (try
              (let [created (if nested
                              (:record (ports/create-entity-with-children admin-service entity-name data
                                                                          (:children nested)))
                              (ports/create-entity admin-service entity-name data))]
                {:status 201 :body (record-out admin-service entity-name cfg created)})
              (catch clojure.lang.ExceptionInfo e
                (write-failure request cfg e nested)))))))))

(defn update-handler
  "PATCH (or PUT) /admin/:entity/:id: change the fields sent; the others stay.
   Validated as the record it would leave behind, as the UI's save is."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-edit-entity!)
          id                 (support/get-entity-id request)
          [data perrs]       (parse-body config request cfg (json-body request))
          existing           (existing! admin-service entity-name id)
          validation         (ports/validate-entity-data admin-service entity-name (merge existing data))]
      (if (or (seq perrs) (not (:valid? validation)))
        (invalid request cfg "Validation failed" (merge (:errors validation) perrs))
        (try
          (let [updated (ports/update-entity admin-service entity-name id data)]
            (ok (record-out admin-service entity-name cfg
                            (if (map? updated) updated (ports/get-entity admin-service entity-name id)))))
          (catch clojure.lang.ExceptionInfo e
            (write-failure request cfg e)))))))

(defn delete-handler
  "DELETE /admin/:entity/:id: 204, or 409 when a rule keeps the record."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-delete-entity!)
          id (support/get-entity-id request)]
      (existing! admin-service entity-name id)
      (try
        (if (ports/delete-entity admin-service entity-name id)
          {:status 204 :body nil}
          (throw (ex-info "Delete failed" {:type :internal-error :entity entity-name :id id})))
        (catch clojure.lang.ExceptionInfo e
          (write-failure request cfg e))))))

(defn restore-handler
  "POST /admin/:entity/:id/restore: the soft-deleted record back, 200 with
   it; 404 when it is not soft-deleted or its entity cannot restore (BOU-1187)."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-restore-entity!)
          id (support/get-entity-id request)]
      (try
        (if-let [record (and (satisfies? ports/ISoftDeleted admin-service)
                             (ports/restore-entity admin-service entity-name id))]
          (ok (record-out admin-service entity-name cfg record))
          (throw (ex-info "Entity not found" {:type :not-found :entity-name entity-name :id id})))
        (catch clojure.lang.ExceptionInfo e
          (if (= :not-found (:type (ex-data e))) (throw e) (write-failure request cfg e)))))))

(defn bulk-delete-handler
  "POST /admin/:entity/bulk-delete with {ids}: how many went and how many not."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-delete-entity!)
          ids (ids-param (json-body request) (max-page-size config))]
      (try
        (let [result (when (seq ids) (ports/bulk-delete-entities admin-service entity-name ids))]
          (ok {:successCount (:success-count result 0)
               :failedCount  (:failed-count result 0)}))
        (catch clojure.lang.ExceptionInfo e
          (write-failure request cfg e))))))

(defn related-handler
  "GET /admin/:entity/:id/related/:relationship?limit=: the records of a
   has-many, named by its entity, with the fields its detail panel shows."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          id       (support/get-entity-id request)
          rel-name (get-in request [:path-params :relationship])
          rel      (some #(when (= rel-name (name (:entity %))) %) (:has-many cfg))
          _        (when-not rel
                     (throw (ex-info "No such relationship" {:type :not-found :entity-name entity-name
                                                             :relationship rel-name})))
          _        (existing! admin-service entity-name id)
          most     (max-page-size config)
          limit    (-> (some-> (get-in request [:query-params "limit"]) parse-long) (or most) (min most) (max 1))
          child    (when (ports/validate-entity-exists schema-provider (:entity rel))
                     (ports/get-entity-config schema-provider (:entity rel)))
          ;; A child that is only a table is read whole: only the panel's columns leave
          shown    (remove (set (:hide-fields child)) (distinct (cons (:primary-key child :id) (:fields rel))))
          rows     (ports/list-related-entities admin-service entity-name (str id) (assoc rel :limit limit))]
      (ok {:records (mapv #(record-json child (select-keys % shown)) rows)}))))

(defn- child-link-handler
  "POST /admin/:entity/:id/related/:relationship/{link,unlink} with {id}: a
   child without a parent linked, or one of this parent unlinked, as on the
   parent's page (BOU-1189). 200 with the child."
  [link?]
  (fn [admin-service schema-provider _config]
    (fn [request]
      (let [[user entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
            id       (support/get-entity-id request)
            rel-name (get-in request [:path-params :relationship])
            rel      (some #(when (= rel-name (name (:entity %))) %) (:has-many cfg))
            _        (when-not (and rel (ports/validate-entity-exists schema-provider (:entity rel))
                                    (satisfies? ports/IChildLinks admin-service))
                       (throw (ex-info "No such relationship" {:type :not-found :entity-name entity-name
                                                               :relationship rel-name})))
            child    (:entity rel)
            child-cfg (ports/get-entity-config schema-provider child)
            _        (shell-permissions/assert-can-edit-entity! user child child-cfg)
            _        (existing! admin-service entity-name id)
            body     (json-body request)
            child-id (some-> (get body :id (get body "id")) str parse-uuid)]
        (when-not child-id
          (throw (ex-info "id: the child's id" {:type :invalid-request})))
        (try
          (ok (record-out admin-service child child-cfg
                          (if link?
                            (ports/link-child admin-service entity-name (str id) child child-id)
                            (ports/unlink-child admin-service entity-name (str id) child child-id))))
          (catch clojure.lang.ExceptionInfo e
            (if (= :not-found (:type (ex-data e))) (throw e) (write-failure request child-cfg e))))))))

(def link-child-handler (child-link-handler true))
(def unlink-child-handler (child-link-handler false))

;; =============================================================================
;; Custom actions
;; =============================================================================

(defn- action-failure
  "Rethrow an action's exception with the platform's type for the port's."
  [e]
  (case (:type (ex-data e))
    :action-not-found   (throw (ex-info (ex-message e) (assoc (ex-data e) :type :not-found)))
    :action-not-allowed (throw (ex-info (ex-message e) (assoc (ex-data e) :type :forbidden)))
    (throw e)))

(defn actions-handler
  "GET /admin/:entity/actions: the custom actions of the entity; none when the
   service runs none."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name _] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          actions (when (satisfies? ports/IActionExecutor admin-service)
                    (ports/list-available-actions admin-service entity-name))]
      (ok {:actions (support/localize request
                                      (json-keys (mapv #(select-keys % [:name :label :description :bulk?
                                                                        :requires-confirmation? :parameters])
                                                       actions)))}))))

(defn execute-action-handler
  "POST /admin/:entity/actions/:action with {ids, data}: run a custom action.
   It may change the records, so it takes write on the entity."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name _] (entity! schema-provider request shell-permissions/assert-can-edit-entity!)
          action (keyword (get-in request [:path-params :action]))
          body   (json-body request)
          ids    (ids-param body (max-page-size config))
          data   (:data body {})]
      (when-not (map? data)
        (throw (ex-info "data must be a JSON object" {:type :invalid-request})))
      ;; An action acts on the records it names; none would leave them unchecked
      (when (empty? ids)
        (throw (ex-info "ids must name at least one record" {:type :invalid-request})))
      (when-not (satisfies? ports/IActionExecutor admin-service)
        (throw (ex-info "Unknown action" {:type :not-found :action action})))
      (try
        (ok (json-keys (ports/execute-action admin-service action entity-name ids data)))
        (catch clojure.lang.ExceptionInfo e
          (action-failure e))))))
