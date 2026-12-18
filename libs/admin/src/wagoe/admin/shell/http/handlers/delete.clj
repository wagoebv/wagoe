(ns wagoe.admin.shell.http.handlers.delete
  "Delete + bulk-delete entity handlers."
  (:require
   [wagoe.admin.ports :as ports]
   [wagoe.admin.core.schema-introspection :as introspection]
   [wagoe.admin.shell.permissions :as shell-permissions]
   [wagoe.admin.shell.http.handlers.list :as list-handlers]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.shared.ui.core.toast :as toast]
   [ring.util.response :as ring-response]))

(defn- refused
  "A refused delete: 409 and an error toast."
  [request e]
  (-> (ring-response/response "")
      (ring-response/status 409)
      (ring-response/header "HX-Reswap" "none")
      (toast/with-error-toast (support/refusal-message request e))))

(defn delete-entity-handler
  "Handler for deleting entity.

   Soft or hard delete based on entity schema configuration.
   Returns HTMX fragment triggering table refresh."
  [admin-service schema-provider _config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          id (support/get-entity-id request)

          ; Verify entity is accessible
          _ (when-not (ports/validate-entity-exists schema-provider entity-name)
              (throw (ex-info "Unknown entity"
                              {:type :not-found
                               :entity-name entity-name})))

          entity-config (ports/get-entity-config schema-provider entity-name)

          ; Check permissions
          _ (shell-permissions/assert-can-delete-entity! user entity-name entity-config)

          ; Delete entity (soft or hard, as configured), with its children
          [deleted? refusal] (support/attempt #(ports/delete-entity admin-service entity-name id))
          safe-return-to (support/safe-return-to request)]

      (cond
        refusal
        (refused request refusal)

        deleted?
        ; Success - redirect back to return_to (parent context) or entity list
        (toast/redirect-with-toast
         (or safe-return-to (str "/web/admin/" (name entity-name)))
         :success
         (support/translate request :admin/toast-deleted
                            {:label (introspection/singular-label entity-config entity-name)}))

        ;; Missing, or soft-deleted already (BOU-1192)
        :else
        (throw (ex-info "Entity not found" {:type :not-found :entity-name entity-name :id id}))))))

(defn- bulk-delete-response
  "The list the delete was made in, its search, filters, sort and page kept,
   back to its last page when the delete emptied this one, with a toast
   counting it."
  [request admin-service schema-provider entity-name entity-config config user result]
  (let [success-count (or (:success-count result) 0)
        failed-count (or (:failed-count result) 0)
        list-request (assoc request :query-params (support/list-query-params request entity-name))
        state (list-handlers/list-state admin-service schema-provider config list-request user entity-name)
        {:keys [page page-size]} (:table-query state)
        last-page (max 1 (long (Math/ceil (/ (or (:total-count state) 0) (double page-size)))))
        state (if (> (or page 1) last-page)
                (list-handlers/list-state admin-service schema-provider config
                                          (assoc-in list-request [:query-params "page"] (str last-page))
                                          user entity-name)
                state)

        ; One record is named in the singular (BOU-589)
        label (if (= 1 success-count)
                (introspection/singular-label entity-config entity-name)
                (introspection/plural-label entity-config entity-name))
        all? (zero? failed-count)]
    (list-handlers/table-fragment-response request entity-name state
                                           (toast/oob-toast
                                            {:type    (if all? :success :warning)
                                             :message (if all?
                                                        [:t :admin/flash-bulk-deleted {:count success-count :label label}]
                                                        [:t :admin/flash-bulk-deleted-partial {:count success-count :failed failed-count}])}))))

(defn bulk-delete-handler
  "Handler for bulk deleting multiple entities.

   Expects form with 'ids[]' parameter containing entity IDs.
   Returns HTMX fragment triggering table refresh."
  [admin-service schema-provider config]
  (fn [request]
    (let [user (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)

          ; Verify entity is accessible
          _ (when-not (ports/validate-entity-exists schema-provider entity-name)
              (throw (ex-info "Unknown entity"
                              {:type :not-found
                               :entity-name entity-name})))

          entity-config (ports/get-entity-config schema-provider entity-name)

          ; Check permissions
          _ (shell-permissions/assert-can-delete-entity! user entity-name entity-config)

          ; Extract IDs from form params
          id-strings (get-in request [:form-params "ids[]"])
          ids (when id-strings
                (mapv support/parse-id (if (string? id-strings) [id-strings] id-strings)))

          ; Bulk delete
          [result refusal] (support/attempt #(when (seq ids)
                                               (ports/bulk-delete-entities admin-service entity-name ids)))]
      (if refusal
        (refused request refusal)
        (bulk-delete-response request admin-service schema-provider entity-name entity-config config user result)))))

(defn restore-entity-handler
  "Restores a soft-deleted record and opens it again (BOU-1187). Needs the
   delete and edit rights; a record that is not soft-deleted, or outside the user's
   write scopes, is not found."
  [admin-service schema-provider _config]
  (fn [request]
    (let [user        (support/require-admin-user! request schema-provider)
          entity-name (support/get-entity-name request)
          id          (support/get-entity-id request)]
      (when-not (ports/validate-entity-exists schema-provider entity-name)
        (throw (ex-info "Unknown entity" {:type :not-found :entity-name entity-name})))
      (let [entity-config (ports/get-entity-config schema-provider entity-name)]
        (shell-permissions/assert-can-restore-entity! user entity-name entity-config)
        (let [[restored refusal] (support/attempt #(and (satisfies? ports/ISoftDeleted admin-service)
                                                        (ports/restore-entity admin-service entity-name id)))]
          (cond
            ;; A unique key a live record took since the delete, say
            refusal (refused request refusal)
            (not restored) (throw (ex-info "Entity not found" {:type :not-found :entity-name entity-name :id id}))
            :else (toast/redirect-with-toast
                   (str "/web/admin/" (name entity-name) "/" id)
                   :success
                   (support/translate request :admin/toast-restored
                                      {:label (introspection/singular-label entity-config entity-name)}))))))))
