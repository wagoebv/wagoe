(ns shop.order.shell.order-workflow
  "Order status as a workflow: placed -> paid -> shipped -> delivered, forward only.
   The status column mirrors the workflow's state, and a transition is the
   only thing that moves it."
  (:require [shop.order.ports :as ports]
            [wagoe.events.ports :as events]
            [wagoe.platform.database :as db]
            [wagoe.workflow.core.transitions :as transitions]
            [wagoe.workflow.ports :as workflow]))

(def definition
  {:id            :order-workflow
   :description   "Order status, forward only"
   :initial-state :placed
   :states        #{:placed :paid :shipped :delivered}
   :state-config  {:placed {:label "Placed"}
                   :paid {:label "Paid"}
                   :shipped {:label "Shipped"}
                   :delivered {:label "Delivered"}}
   :transitions   [{:from :placed :to :paid :label "Paid"}
                   {:from :paid :to :shipped :label "Shipped"}
                   {:from :shipped :to :delivered :label "Delivered"}]})

(def ^:private entity-type :order)

(defn- ->uuid [id] (cond-> id (string? id) parse-uuid))

(defn- instance-of [store id]
  (workflow/find-instance-by-entity store entity-type (->uuid id)))

(defn- state-of
  "The state the row's status holds: the first for a new row, any for a
   seeded one (bb db:seed)."
  [repository id]
  (let [state (or (:status (ports/find-by-id repository (->uuid id))) (:initial-state definition))]
    (when-not (contains? (:states definition) state)
      (throw (ex-info (str "Order " id " has status " (name state) ", which is not a state of its workflow")
                      {:type :validation-error :id id :status state})))
    state))

(defn- joined
  "[tx store]: the caller's transaction, when there is one and `store` can
   join it, and `store` on it. The create's, so its row and the instance
   commit or roll back together; a tenant request's, so what it writes it
   also reads. Only one on the store's database."
  [store]
  (let [tx (when (satisfies? workflow/ITransactionalWorkflowStore store)
             (if-let [ds (:datasource store)]
               (db/current-transaction ds)
               (db/current-transaction)))]
    [tx (cond-> store tx (workflow/store-in-tx tx))]))

(defrecord OrderWorkflow [engine store repository bus subscription]
  ports/IOrderWorkflow
  (start-order-workflow! [_ id]
    (let [[tx store] (joined store)]
      ;; Once: an admin event may be delivered twice. In the state the row
      ;; holds, so a row seeded as paid is not reset to the first.
      (or (instance-of store id)
          (let [state    (state-of repository id)
                instance (workflow/start-workflow! engine tx {:workflow-id (:id definition)
                                                              :entity-type entity-type
                                                              :entity-id   (->uuid id)})]
            (if (= state (:current-state instance))
              instance
              (do (workflow/update-instance-state! store (:id instance) state)
                  (assoc instance :current-state state)))))))
  (remove-order-workflow! [_ id]
    (let [[_ store] (joined store)]
      (when-let [instance (instance-of store id)]
        (workflow/delete-instance! store (:id instance)))))
  (order-workflow-state [this id]
    (:current-state (ports/start-order-workflow! this id)))
  (order-workflow-instance [_ id]
    (instance-of (second (joined store)) id))
  (transition-order-workflow! [this id transition actor]
    ;; Started here too: a row the admin wrote while the event bus was down
    ;; has none yet.
    (let [[tx]     (joined store)
          instance (ports/start-order-workflow! this id)
          ;; Held where the request runs, from the routes; none without them
          roles    (vec (:roles actor))
          result   (workflow/transition! engine tx {:instance-id (:id instance)
                                                    :transition  transition
                                                    :actor-id    (:id actor)
                                                    :actor-roles roles})]
      ;; What GET /api/v1/workflow/instances/:id answers the same actor.
      (cond-> result
        (:success? result)
        (assoc :available-transitions
               (mapv transitions/transition-view
                     (workflow/available-transitions engine tx (:id instance) roles nil))))))

  java.lang.AutoCloseable
  (close [_]
    (when subscription (events/unsubscribe! bus subscription))))

(defn- mirror-status
  "The hook that writes each new state to the status column when a
   transition comes from outside the service: the workflow API or the admin.
   The service writes it itself, and repairs what a failed hook left."
  [repository]
  (fn [instance _audit-entry _context]
    (ports/update-entity repository {:id (:entity-id instance) :status (:current-state instance)})))

(defn install!
  "Register the workflow through the workflow module's registry port, with
   the hook that mirrors its state, and return what the service drives it
   through. With `bus`, every order the admin creates gets one too: the
   admin writes rows without the service. `component` is :wagoe/workflow."
  [{:keys [registry engine store] :as component} repository bus]
  (when-not component
    (throw (ex-info "Order has a workflow and the workflow module is off: run `wagoe add workflow`"
                    {:type :configuration-error})))
  (workflow/register-workflow! registry (assoc definition :hooks {:on-any-transition [(mirror-status repository)]}))
  (let [adapter (->OrderWorkflow engine store repository bus nil)
        ;; What bb db:seed calls with the rows it inserted, by table. It
        ;; prints the line this returns.
        adapter (assoc adapter :seed (fn [inserted]
                                       (let [ids (vec (remove #(instance-of store %)
                                                              (map :id (get inserted "orders"))))
                                             n   (count ids)]
                                         (doseq [id ids] (ports/start-order-workflow! adapter id))
                                         (when (pos? n)
                                           (str "Started " n " workflow instance" (when (> n 1) "s")
                                                " (" (name (:id definition)) ")")))))]
    (cond-> adapter
      bus (assoc :subscription
                 (events/subscribe! bus :admin
                                    (fn [{:keys [type payload]}]
                                      (when (and (= :admin/entity-created type)
                                                 (= :orders (:entity payload)))
                                        (ports/start-order-workflow! adapter (:id payload)))))))))
