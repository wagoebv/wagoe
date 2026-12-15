(ns wagoe.admin.shell.http.handlers.children
  "A parent's children changed on its page (BOU-1189): add, save, remove,
   link and unlink one child of a has-many, each answered with the panel
   again. The child's own permissions and checks decide, as on its pages:
   a remove keeps the has-many's :min, through delete-entity."
  (:require
   [clojure.string :as str]
   [ring.util.response :as ring-response]
   [wagoe.admin.core.ui :as admin-ui]
   [wagoe.admin.ports :as ports]
   [wagoe.admin.shell.http.support :as support]
   [wagoe.admin.shell.permissions :as shell-permissions]
   [wagoe.shared.ui.core.combobox :as combobox]
   [wagoe.shared.ui.core.toast :as toast]))

(defn- not-found [message data]
  (throw (ex-info message (assoc data :type :not-found))))

(defn- context
  "What every request here needs, once the user may view the parent and it
   exists: the has-many named by `:child`, with what the user may do there
   (`support/related-panel`), and `panel`, rendering it anew."
  [admin-service schema-provider config request]
  (let [user        (support/require-admin-user! request schema-provider)
        entity-name (support/get-entity-name request)
        _           (when-not (ports/validate-entity-exists schema-provider entity-name)
                      (not-found "Unknown entity" {:entity-name entity-name}))
        cfg         (ports/get-entity-config schema-provider entity-name)
        _           (shell-permissions/assert-can-view-entity! user entity-name cfg)
        parent-id   (str (support/get-entity-id request))
        _           (when-not (ports/get-entity admin-service entity-name parent-id)
                      (not-found "Entity not found" {:entity-name entity-name :id parent-id}))
        child       (keyword (get-in request [:path-params :child]))
        rel         (or (some #(when (= child (:entity %)) %) (:has-many cfg))
                        (not-found "No such relationship" {:entity-name entity-name :child child}))
        configs     (:configs (support/entity-configs schema-provider))
        panel       #(support/related-panel admin-service config configs entity-name parent-id rel user)
        [managed]   (panel)]
    (when-not (:manage managed)
      (not-found "Its children are not changed here" {:entity-name entity-name :child child}))
    {:user user :entity-name entity-name :parent-id parent-id :child child :rel managed :panel panel
     :child-cfg (:entity-config managed)}))

(defn- respond
  "The panel, with `rejected` {:id :values :errors} shown on its row."
  [config request {:keys [panel]} & [status rejected]]
  (let [[rel page] (panel)]
    (cond-> (support/html-response request
                                   (admin-ui/related-records-table (assoc-in rel [:manage :rejected] rejected)
                                                                   page (support/display-options config request)))
      status (ring-response/status status))))

(defn- refused
  "A refused change: 409 and an error toast, the panel left as it is."
  [request e]
  (-> (ring-response/response "")
      (ring-response/status 409)
      (ring-response/header "HX-Reswap" "none")
      (toast/with-error-toast (support/refusal-message request e))))

(defn- change
  "Runs `f` with the context, then answers the panel; a refusal of the
   service is a toast, a row it refused its form again with the errors."
  [admin-service schema-provider config f]
  (fn [request]
    (let [ctx (context admin-service schema-provider config request)]
      (try
        (f ctx request)
        (respond config request ctx)
        (catch clojure.lang.ExceptionInfo e
          (let [{:keys [type errors]} (ex-data e)]
            (cond
              (::rejected (ex-data e))                            (respond config request ctx 422 (::rejected (ex-data e)))
              (and (= :validation-error type) (map? errors))      (respond config request ctx 422
                                                                           {:id     (get-in request [:path-params :child-id])
                                                                            :values (::values (ex-data e))
                                                                            :errors errors})
              (#{:conflict :not-found :validation-error} type)    (refused request e)
              :else                                               (throw e))))))))

(defn- row!
  "The submitted row's data, or an ex-info naming the row and its errors."
  [admin-service config {:keys [rel]} request]
  (let [[data errors] (support/parse-managed-row admin-service config rel request)]
    (when (seq errors)
      (throw (ex-info "Invalid child row"
                      {:type :validation-error
                       ::rejected {:id (get-in request [:path-params :child-id]) :values data :errors errors}})))
    data))

(defn- written!
  "Runs the write `f` of `data`; a refusal on its fields keeps the values."
  [data f]
  (try (f)
       (catch clojure.lang.ExceptionInfo e
         (throw (ex-info (ex-message e) (assoc (ex-data e) ::values data) e)))))

(defn- child-id [request]
  (get-in request [:path-params :child-id]))

(defn add-child-handler
  "POST /:entity/:id/children/:child — a new child of the parent from the
   blank row."
  [admin-service schema-provider config]
  (change admin-service schema-provider config
          (fn [{:keys [user child child-cfg parent-id rel] :as ctx} request]
            (shell-permissions/assert-can-create-entity! user child child-cfg)
            (when-not (get-in rel [:manage :create?])
              (throw (ex-info "Children are not added here" {:type :forbidden})))
            (let [data (row! admin-service config ctx request)
                  fk   (some #(when (= (name (:foreign-key rel)) (name %)) %) (:editable-fields child-cfg))]
              (written! data #(ports/create-entity admin-service child (assoc data (or fk (:foreign-key rel)) parent-id)))))))

(defn- own-child!
  "Throw :not-found unless `id` is a child of this parent, so a row of
   another parent is not changed through this one's page."
  [admin-service {:keys [child parent-id rel]} id]
  (let [record (ports/get-entity admin-service child id)
        fk     (some-> (:foreign-key rel) name (str/replace "_" "-") keyword)]
    (when-not (and record (= parent-id (str (get record fk))))
      (not-found "Not a child of this record" {:entity-name child :id id}))
    record))

(defn save-child-handler
  "POST /:entity/:id/children/:child/:child-id — the child's row saved."
  [admin-service schema-provider config]
  (change admin-service schema-provider config
          (fn [{:keys [user child child-cfg] :as ctx} request]
            (shell-permissions/assert-can-edit-entity! user child child-cfg)
            (own-child! admin-service ctx (child-id request))
            (let [data (row! admin-service config ctx request)]
              (written! data #(ports/update-entity admin-service child (child-id request) data))))))

(defn delete-child-handler
  "POST /:entity/:id/children/:child/:child-id/delete — the child removed,
   as its own delete would: refused below the has-many's :min."
  [admin-service schema-provider config]
  (change admin-service schema-provider config
          (fn [{:keys [user child child-cfg] :as ctx} request]
            (shell-permissions/assert-can-delete-entity! user child child-cfg)
            (own-child! admin-service ctx (child-id request))
            (ports/delete-entity admin-service child (child-id request)))))

(defn- linking!
  "Throw unless the user may link this has-many's children."
  [{:keys [user child child-cfg rel]}]
  (shell-permissions/assert-can-edit-entity! user child child-cfg)
  (when-not (get-in rel [:manage :link?])
    (throw (ex-info "Its children are not linked here" {:type :validation-error}))))

(defn link-child-handler
  "POST /:entity/:id/children/:child/link — a child without a parent,
   `child-id` in the form, linked to this one."
  [admin-service schema-provider config]
  (change admin-service schema-provider config
          (fn [{:keys [entity-name parent-id child] :as ctx} request]
            (linking! ctx)
            (let [id (not-empty (get-in request [:form-params "child-id"]))]
              (when-not id
                (throw (ex-info "Choose one to link" {:type :validation-error})))
              (ports/link-child admin-service entity-name parent-id child id)))))

(defn unlink-child-handler
  "POST /:entity/:id/children/:child/:child-id/unlink — the child kept, its
   parent cleared; refused below the has-many's :min."
  [admin-service schema-provider config]
  (change admin-service schema-provider config
          (fn [{:keys [entity-name parent-id child] :as ctx} request]
            (linking! ctx)
            (ports/unlink-child admin-service entity-name parent-id child (child-id request)))))

(defn link-options-handler
  "GET /:entity/:id/children/:child/options?q= — the children without a
   parent whose label holds the typed text, for the link combobox."
  [admin-service schema-provider config]
  (fn [request]
    (let [{:keys [child child-cfg rel] :as ctx} (context admin-service schema-provider config request)]
      (linking! ctx)
      (support/html-response request
                             (combobox/options (str "link-" (name child))
                                               (or (support/unlinked-child-options admin-service child-cfg rel
                                                                                   (combobox/query request))
                                                   [])
                                               [:t :admin/combobox-no-matches])))))
