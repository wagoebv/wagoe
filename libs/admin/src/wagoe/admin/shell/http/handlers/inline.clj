(ns wagoe.admin.shell.http.handlers.inline
  "Inline editing handlers (Week 2): per-field edit widget, update, cancel."
  (:require
   [wagoe.admin.core.display :as display]
   [wagoe.admin.core.schema-introspection :as introspection]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.core.ui :as admin-ui]
   [wagoe.admin.core.permissions :as permissions]
   [wagoe.admin.shell.permissions :as shell-permissions]
   [wagoe.admin.shell.http.support :as support]
   [ring.util.response :as ring-response]))

(defn- list-return-to
  "The list the edited row is on, from the page htmx names, so a title cell
   links back to it as the list drew it. Nil unless that page is this entity's
   list."
  [request entity-name]
  (when-let [uri (support/current-list-uri request entity-name)]
    (cond-> (.getPath uri)
      (.getRawQuery uri) (str "?" (.getRawQuery uri)))))

(defn- list-cell
  "`field`'s cell after a save or cancel, rendered as the list renders it:
   role, label, and the record's relation titles (ADR-040)."
  [admin-service config request user entity-name entity-config record field]
  (admin-ui/field-cell entity-name record entity-config field
                       (permissions/get-entity-permissions user entity-name entity-config)
                       (support/display-with-overview admin-service config request entity-name
                                                      {:overview/fields [field]} [record])
                       (list-return-to request entity-name)))

(defn- in-the-cell
  "An error form, swapped into the cell: replacing the td, as the form's
   outerHTML asks, would leave its retry and cancel no `closest td`."
  [response]
  (ring-response/header response "HX-Reswap" "innerHTML"))

(defn inline-edit-widget-handler
  "Handler for GET /:entity/:id/:field/edit - returns inline edit form.

   Returns HTMX fragment with form widget for editing a single field."
  [admin-service schema-provider config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          id (support/get-entity-id request)
          field (keyword (get-in request [:path-params :field]))

          ; Verify entity is accessible
          _ (when-not (ports/validate-entity-exists schema-provider entity-name)
              (throw (ex-info "Unknown entity"
                              {:type :not-found
                               :entity-name entity-name})))

          entity-config (ports/get-entity-config schema-provider entity-name)
          field-config (get-in entity-config [:fields field])

          ; Check permissions
          _ (shell-permissions/assert-can-edit-entity! user entity-name entity-config)

          ; Verify field exists and is not readonly
          _ (when (or (not field-config) (contains? (display/unshown-fields entity-config) field))
              (throw (ex-info "Field not found"
                              {:type :not-found
                               :field field})))

          readonly-fields (set (:readonly-fields entity-config))
          _ (when (contains? readonly-fields field)
              (throw (ex-info "Cannot edit readonly field"
                              {:type :forbidden
                               :field field})))

          ; Get current record
          record (ports/get-entity admin-service entity-name id)
          _ (when-not record
              (throw (ex-info "Entity not found"
                              {:type :not-found :entity-name entity-name :id id})))
          current-value (get record field)]

      ; Return inline edit form fragment
      (support/html-response request
                             (admin-ui/render-inline-edit-form entity-name id field current-value field-config
                                                            (support/display-options config request))))))

(defn- untouched-null?
  "Whether the form sent nothing for a checkbox it showed for a NULL, so the
   value stays (BOU-1222). A field the user may not see or change goes on to
   the service, which refuses it."
  [entity-config field params]
  (let [cfg (get-in entity-config [:fields field])]
    (and (= :checkbox (:widget cfg))
         (not (contains? params (name field)))
         (introspection/keeps-null? cfg nil)
         (not (:readonly cfg))
         (not-any? #{field} (concat (:readonly-fields entity-config) (display/unshown-fields entity-config))))))

(defn update-field-handler
  "Handler for PATCH /:entity/:id/:field - updates single field.

   Validates and updates single field, returns updated cell HTML."
  [admin-service schema-provider config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          id (support/get-entity-id request)
          field (keyword (get-in request [:path-params :field]))

          ; Verify entity is accessible
          _ (when-not (ports/validate-entity-exists schema-provider entity-name)
              (throw (ex-info "Unknown entity"
                              {:type :not-found
                               :entity-name entity-name})))

          entity-config (ports/get-entity-config schema-provider entity-name)
          field-config (get-in entity-config [:fields field])

          ; Check permissions
          _ (shell-permissions/assert-can-edit-entity! user entity-name entity-config)

          ; Get new value from form
          raw-params (or (:form-params request)
                         (:body-params request)
                         (:params request)
                         {})

          ;; The same parsing as the full form, in the zone the inline form
          ;; was rendered in. This had its own copy of the conversions, and
          ;; with it every bug the full form had: "forty" stored as NULL, a
          ;; :date taking a time part, a datetime parsed in the wrong zone
          ;; (BOU-521, BOU-523).
          [zones params] (support/form-zone-options config request raw-params)
          field-value    (get params (name field))
          [data parse-errors] (support/parse-form-params-checked
                               {(name field) field-value} entity-config zones)
          parsed-value   (get data field)]

      (if (seq parse-errors)
        (-> (support/html-response request
                                   (admin-ui/render-inline-edit-form-with-error
                                    entity-name id field field-value field-config
                                    (get parse-errors field)
                                    {:zone-id        (:input-zone zones)
                                     :server-zone-id (:server-zone zones)
                                     :offsets        (:offsets zones)}))
            (assoc :status 422)
            (in-the-cell))
      (try
        ; Update single field
        (let [updated (if (untouched-null? entity-config field params)
                        (or (ports/get-entity admin-service entity-name id)
                            (throw (ex-info "Entity not found"
                                            {:type :not-found :entity-name entity-name :id id})))
                        (ports/update-entity-field admin-service entity-name id field parsed-value))
              record  (if (map? updated) updated (ports/get-entity admin-service entity-name id))]
          (-> (support/html-response request
                                     (list-cell admin-service config request user entity-name entity-config record field))
              (ring-response/header "HX-Trigger" "entityUpdated")))

        (catch Exception e
          (let [error-data (ex-data e)
                form-with  #(in-the-cell
                             (support/html-response request
                                                    (admin-ui/render-inline-edit-form-with-error
                                                     entity-name id field field-value field-config %
                                                     {:zone-id        (:input-zone zones)
                                                      :server-zone-id (:server-zone zones)
                                                      :offsets        (:offsets zones)})))]
            (cond
              (support/refusal? e)
              (form-with [(support/refusal-message request e)])

              (= (:type error-data) :validation-error)
              (assoc (form-with (get-in error-data [:errors field] ["Validation failed"])) :status 422)

              :else (throw e)))))))))

(defn cancel-inline-edit-handler
  "Handler for GET /:entity/:id/:field/cancel - cancels inline edit.

   Returns the original cell HTML without changes."
  [admin-service schema-provider config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          id (support/get-entity-id request)
          field (keyword (get-in request [:path-params :field]))

          ; Verify entity is accessible
          _ (when-not (ports/validate-entity-exists schema-provider entity-name)
              (throw (ex-info "Unknown entity"
                              {:type :not-found
                               :entity-name entity-name})))

          entity-config (ports/get-entity-config schema-provider entity-name)
          _ (shell-permissions/assert-can-view-entity! user entity-name entity-config)
          ;; Only a field the list could show: the record holds hidden columns too
          _ (when (or (not (get-in entity-config [:fields field]))
                      (contains? (display/unshown-fields entity-config) field))
              (throw (ex-info "Field not found" {:type :not-found :field field})))
          record (ports/get-entity admin-service entity-name id)
          _ (when-not record
              (throw (ex-info "Entity not found"
                              {:type :not-found :entity-name entity-name :id id})))]
      (support/html-response request
                             (list-cell admin-service config request user entity-name entity-config record field)))))
