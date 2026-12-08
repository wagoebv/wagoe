(ns wagoe.admin.shell.http.handlers.api
  "The admin's JSON API: what the UI does, on the same ports and with the same
   permission checks, for a frontend of one's own (BOU-885).

   Keys are camelCase at this boundary. A field is read by its camelCase name
   or its own, and a value as the form would send it, so the API accepts
   exactly what the form accepts."
  (:require
   [clojure.string :as str]
   [wagoe.admin.core.forms :as forms]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.core.schema-introspection :as introspection]
   [wagoe.admin.core.ui.filters :as filters]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.admin.shell.permissions :as shell-permissions]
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

(defn- record-json
  "`record` as the API returns it: hidden fields left out, keys camelCase."
  [cfg record]
  (when record
    (let [ks (field-keys cfg)]
      (into {} (map (fn [[k v]] [(get ks k (camel k)) v]))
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
  "The JSON object `body` as form params of `cfg`: field names as strings."
  [cfg body]
  (let [names (field-names cfg)]
    (into {} (map (fn [[k v]] (let [n (name k)] [(get names n n) (form-value v)]))) body)))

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
  "The `ids` of a JSON body as record ids; a 400 when they are not a list."
  [body]
  (let [ids (:ids body)]
    (when-not (and (sequential? ids) (every? string? ids))
      (throw (ex-info "ids must be a list of record ids" {:type :invalid-request})))
    (mapv support/parse-id ids)))

;; =============================================================================
;; Responses
;; =============================================================================

(defn- ok [body] {:status 200 :body body})

(defn- invalid
  "422: the field errors, and `more` (a has-many's rows) beside them."
  [request cfg errors & [more]]
  (errors/response 422 :validation-error "Validation failed"
                   {:details (merge {:errors (errors-json request cfg (or errors {}))}
                                    (support/localize request (json-keys more)))}))

(defn- conflict
  "409 for a write a rule refused, saying why as the UI does."
  [request cfg e]
  (errors/response 409 :conflict (support/refusal-message request e)
                   {:details (when-let [fe (support/conflict-errors e)]
                               {:errors (errors-json request cfg fe)})}))

(defn- write-failure
  "The response for exception `e` from a write: 422 for a value refused, 409
   for a rule; anything else is rethrown."
  [request cfg e]
  (let [{:keys [type errors] :as data} (ex-data e)]
    (case type
      :validation-error (invalid request cfg errors
                                 (cond-> {}
                                   (:too-few data)  (assoc :too-few (update-keys (:too-few data) name))
                                   (:too-many data) (assoc :too-many (update-keys (:too-many data) name))
                                   (:child data)    (assoc :child (update (:child data) :entity name))))
      :conflict         (conflict request cfg e)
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
  "One field of `cfg` as a frontend renders it."
  [cfg k]
  (let [f (get-in cfg [:fields k])]
    (cond-> {:name     (camel k)
             :type     (:type f :string)
             :label    (or (:label f) (name k))
             :required (boolean (:required f))
             :readonly (boolean (or (:readonly f) (contains? (set (:readonly-fields cfg)) k)))
             :hidden   (boolean (or (:hidden f) (contains? (set (:hide-fields cfg)) k)))}
      (:options f) (assoc :options (mapv (fn [[v l]] {:value v :label l}) (:options f))))))

(defn config-handler
  "GET /admin/:entity/config: what a frontend needs to render the entity, and
   what this user may do with it."
  [_admin-service schema-provider _config]
  (fn [request]
    (let [[user entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          names #(mapv camel %)
          order (or (seq (filter (:fields cfg) (:table-columns cfg))) (keys (:fields cfg)))]
      (ok (support/localize
           request
           {:name           (name entity-name)
            :label          (introspection/plural-label cfg entity-name)
            :singularLabel  (introspection/singular-label cfg entity-name)
            :primaryKey     (camel (:primary-key cfg :id))
            :fields         (mapv #(field-json cfg %) order)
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
  "GET /admin/:entity/options/:field?q=: what a foreign key or timezone field
   offers for the typed text, as the UI's combobox gets it."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[user entity-name cfg] (support/viewable-entity! schema-provider request)
          field   (keyword (get (field-names cfg) (get-in request [:path-params :field])
                                (get-in request [:path-params :field])))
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
  "GET /admin/:entity/:id: one record."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)]
      (ok (record-json cfg (existing! admin-service entity-name (support/get-entity-id request)))))))

(defn- parse-body
  "[data errors] for a JSON object of `cfg`'s fields, read as the form reads
   its fields, many-to-many ids included."
  [config request cfg body]
  (let [[zones params]  (support/form-zone-options config request (form-params cfg body))
        [params links]  (forms/split-link-params cfg params)
        [data errors]   (support/parse-form-params-checked params cfg zones)]
    [(cond-> data (seq links) (assoc :admin/links links)) errors zones]))

(defn- parse-children
  "[{child [data]} errors] for the `children` of a create, {child-entity
   [row]}: each row read and validated as the form's child rows are. Only a
   has-many the entity is created with (`rels`) takes rows."
  [admin-service rels children zones]
  (let [by-name (into {} (map (juxt (comp name :entity) identity)) rels)]
    (reduce-kv
     (fn [[acc errs] k rows]
       (let [rel (get by-name (name k))]
         (if-not (and rel (sequential? rows) (every? map? rows))
           [acc (assoc-in errs [(name k) :rows] ["Not a list of rows of a has-many created with this entity"])]
           (let [cfg    (:entity-config rel)
                 parsed (mapv (fn [row]
                                (let [[data perrs] (support/parse-form-params-checked
                                                    (dissoc (form-params cfg row) (name (:fk rel))) cfg zones)
                                      result (ports/validate-entity-data admin-service (:entity rel)
                                                                         (assoc data (:fk rel) (random-uuid)))]
                                  [data (merge (:errors result) perrs)]))
                              rows)
                 bad    (into {} (keep-indexed (fn [i [_ e]] (when (seq e) [i (update-keys e camel)]))) parsed)]
             [(assoc acc (:entity rel) (mapv first parsed))
              (cond-> errs (seq bad) (assoc (name k) bad))]))))
     [{} {}]
     ;; Not an object: refused under its own name
     (cond (nil? children) {} (map? children) children :else {"children" nil}))))

(defn create-handler
  "POST /admin/:entity: create a record; with `children` {child-entity
   [row]} for a has-many it must be created with. 201 with the record."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-create-entity!)]
      (if (seq (:create-config-errors cfg))
        ;; The config is at fault, not the request, as the UI says
        (errors/response 500 :configuration-error "This entity's admin config cannot create a record"
                         {:details {:errors (support/localize request (:create-config-errors cfg))}})
        (let [body          (json-body request)
              [data perrs zones] (parse-body config request cfg (dissoc body :children))
              validation    (ports/validate-entity-data admin-service entity-name data)
              rels          (support/nested-relationships schema-provider cfg)
              [children child-errors] (parse-children admin-service rels (:children body) zones)
              errors        (merge (:errors validation) perrs)]
          (if (or (seq errors) (seq child-errors) (not (:valid? validation)))
            (invalid request cfg errors (when (seq child-errors) {:children child-errors}))
            (try
              (let [created (if (seq rels)
                              (:record (ports/create-entity-with-children admin-service entity-name data children))
                              (ports/create-entity admin-service entity-name data))]
                {:status 201 :body (record-json cfg created)})
              (catch clojure.lang.ExceptionInfo e
                (write-failure request cfg e)))))))))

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
        (invalid request cfg (merge (:errors validation) perrs))
        (try
          (let [updated (ports/update-entity admin-service entity-name id data)]
            (ok (record-json cfg (if (map? updated) updated (ports/get-entity admin-service entity-name id)))))
          (catch clojure.lang.ExceptionInfo e
            (write-failure request cfg e)))))))

(defn delete-handler
  "DELETE /admin/:entity/:id: 204, or 409 when a rule keeps the record."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-delete-entity!)
          id (support/get-entity-id request)]
      (existing! admin-service entity-name id)
      (let [[deleted? refusal] (support/attempt #(ports/delete-entity admin-service entity-name id))]
        (cond
          refusal  (conflict request cfg refusal)
          deleted? {:status 204 :body nil}
          :else    (throw (ex-info "Delete failed" {:type :internal-error :entity entity-name :id id})))))))

(defn bulk-delete-handler
  "POST /admin/:entity/bulk-delete with {ids}: how many went and how many not."
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-delete-entity!)
          ids (ids-param (json-body request))
          [result refusal] (support/attempt #(when (seq ids) (ports/bulk-delete-entities admin-service entity-name ids)))]
      (if refusal
        (conflict request cfg refusal)
        (ok {:successCount (:success-count result 0)
             :failedCount  (:failed-count result 0)})))))

(defn related-handler
  "GET /admin/:entity/:id/related/:relationship?limit=: the records of a
   has-many, named by its entity, as the detail page lists them."
  [admin-service schema-provider config]
  (fn [request]
    (let [[_ entity-name cfg] (entity! schema-provider request shell-permissions/assert-can-view-entity!)
          id      (support/get-entity-id request)
          rel-name (get-in request [:path-params :relationship])
          rel     (some #(when (= rel-name (name (:entity %))) %) (:has-many cfg))
          _       (when-not rel
                    (throw (ex-info "No such relationship" {:type :not-found :entity-name entity-name
                                                            :relationship rel-name})))
          _       (existing! admin-service entity-name id)
          most    (get-in config [:pagination :max-page-size] 200)
          limit   (-> (some-> (get-in request [:query-params "limit"]) parse-long) (or most) (min most) (max 1))
          child   (when (ports/validate-entity-exists schema-provider (:entity rel))
                    (ports/get-entity-config schema-provider (:entity rel)))
          rows    (ports/list-related-entities admin-service entity-name (str id) (assoc rel :limit limit))]
      (ok {:records (mapv #(record-json child %) rows)}))))

;; =============================================================================
;; Custom actions
;; =============================================================================

(defn- action-failure
  "The response for an action's exception: the port's types as the platform's."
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
  [admin-service schema-provider _config]
  (fn [request]
    (let [[_ entity-name _] (entity! schema-provider request shell-permissions/assert-can-edit-entity!)
          action (keyword (get-in request [:path-params :action]))
          body   (json-body request)
          ids    (ids-param body)
          data   (:data body {})]
      (when-not (satisfies? ports/IActionExecutor admin-service)
        (throw (ex-info "Unknown action" {:type :not-found :action action})))
      (when-not (map? data)
        (throw (ex-info "data must be a JSON object" {:type :invalid-request})))
      (try
        (ok (json-keys (ports/execute-action admin-service action entity-name ids data)))
        (catch clojure.lang.ExceptionInfo e
          (action-failure e))))))
