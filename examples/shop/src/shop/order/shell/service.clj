(ns shop.order.shell.service
  "Service layer for order module."
  (:require [shop.order.ports :as ports]
            [shop.order.core.order :as core])
  (:import [java.time Instant]
           [java.util UUID]))

(defn- current-time []
  (Instant/now))

(defn- generate-order-id []
  (UUID/randomUUID))

(defn- start-workflows!
  "Start the workflows of the children created with `created`, then its own
   (`start`, when it has one). In the create's transaction, which each
   workflow joins: no row without its workflow."
  [children created start]
  (doseq [[k {start-child :start}] children
          :when start-child
          {:keys [id]} (get created k)]
    (start-child id))
  (when start (start (:id created))))

(defn- create-with-children
  "Create `prepared` and each child `data` carries under a key of `children`,
   with their workflows, in one transaction: all of them or none. The
   order comes back with its children."
  [repository children prepared data start]
  (ports/transact repository
                  (fn []
                    (let [created (reduce-kv (fn [created k {:keys [foreign-key create]}]
                                               (cond-> created
                                                 (contains? data k)
                                                 (assoc k (mapv #(create (assoc % foreign-key (:id created))) (get data k)))))
                                             (ports/create repository prepared)
                                             children)]
                      (start-workflows! children created start)
                      created))))

(defn- with-children
  "`rows` with their children under each key of `ks` that `children` can read,
   one query per child entity for all the rows."
  [children ks rows]
  (reduce (fn [rows k]
            (let [{:keys [foreign-key find]} (get children k)]
              (if (and find (seq rows))
                (let [by-parent (group-by (comp str foreign-key) (find (mapv :id rows)))]
                  (mapv #(assoc % k (get by-parent (str (:id %)) [])) rows))
                rows)))
          (vec rows)
          ks))

(defn- workflow-of
  "The order's workflow as its GET shows it: the instance, which the
   workflow API takes, and its state. nil when it has none: a read starts
   nothing, and a transition starts it."
  [workflow id]
  (when-let [instance (ports/order-workflow-instance workflow id)]
    {:instance-id (:id instance) :state (:current-state instance)}))

(defn- mirror-status!
  "Write the workflow's `state` to the status column, and fail unless it
   reads back: a transition whose column did not follow is an error, not
   something to find later."
  [repository id state]
  (let [row (ports/update-entity repository {:id id :status state})]
    (when (not= state (:status row))
      (throw (ex-info "The status column does not match the workflow"
                      {:type :internal-error :id id :workflow state :column (:status row)})))
    row))

(defrecord OrderService [repository workflow children]
  ports/IOrderService
  (create-order [_this data]
    (let [prepared (core/prepare-new-order (apply dissoc data (keys children)) (generate-order-id) (current-time))]
      (create-with-children repository children prepared data #(ports/start-order-workflow! workflow %))))
  (get-order [_this id]
    (when-let [row (ports/find-by-id repository id)]
      (assoc (first (with-children children (keys children) [row]))
             :workflow (workflow-of workflow id))))
  (list-orders [_this opts]
    ;; The children only when asked for: :include, a set of their keys.
    (with-children children (:include opts) (ports/find-all repository opts)))
  (update-order [_this id data]
    ;; Only a transition moves status.
    (ports/update-entity repository (assoc (dissoc data :status) :id id)))
  (delete-order [_this id]
    ;; The row first: a delete the database refuses keeps its workflow.
    (let [deleted (ports/delete repository id)]
      (ports/remove-order-workflow! workflow id)
      deleted))
  (transition-order [_this id transition actor]
    (when-let [row (ports/find-by-id repository id)]
      ;; The workflow and the column are written apart, so a column an
      ;; earlier write left behind is brought level before moving on.
      (let [state (ports/order-workflow-state workflow id)]
        (when (not= state (:status row))
          (mirror-status! repository id state)))
      (let [result (ports/transition-order-workflow! workflow id transition actor)]
        (if (:success? result)
          (let [{:keys [instance available-transitions]} result]
            (assoc result :order (assoc (mirror-status! repository id (:current-state instance))
                                      :workflow {:instance-id           (:id instance)
                                                 :state                 (:current-state instance)
                                                 :available-transitions available-transitions})))
          result)))))

(defn create-service
  "`children` is what a create may carry: {key {:foreign-key k :create f}},
   one per entity that belongs to this one. The module wiring builds it."
  ([repository workflow] (create-service repository workflow {}))
  ([repository workflow children]
   (->OrderService repository workflow children)))
