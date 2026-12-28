(ns wagoe.workflow.shell.admin-adapter
  "`IEntityWorkflows` over this module's store (BOU-563), for the admin. The
   port is in core, so neither library depends on the other (BOU-880)."
  (:require [clojure.tools.logging :as log]
            [wagoe.platform.ports.admin :as admin-ports]
            [wagoe.workflow.ports :as ports]
            [wagoe.workflow.shell.persistence :as persistence])
  (:import [wagoe.workflow.shell.persistence WorkflowStore]))

(defn- in-transaction?
  "Whether the store lives on the datasource the admin's transaction was
   opened on, so it can delete through that transaction's connection."
  [store tx]
  (and (instance? WorkflowStore store)
       (some? (:transaction-of tx))
       (identical? (:datasource store) (:transaction-of tx))))

(defrecord EntityWorkflows [store]
  admin-ports/IEntityWorkflows

  (entity-workflows [_ entity-type entity-ids]
    (update-vals (if (instance? WorkflowStore store)
                   (persistence/latest-instances (:datasource store) entity-type entity-ids)
                   ;; An app's own store: the port has no batch read
                   (into {}
                         (keep (fn [id]
                                 (when-let [instance (ports/find-instance-by-entity store entity-type id)]
                                   [id instance])))
                         entity-ids))
                 (fn [{:keys [id workflow-id current-state]}]
                   {:instance-id id :workflow-id workflow-id :state current-state})))

  (remove-entity-workflows! [_ tx entity-type entity-id]
    (if (in-transaction? store tx)
      (persistence/delete-entity-instances! (:datasource tx) entity-type entity-id)
      ;; Another datasource (or no transaction): not atomic with the entity
      ;; delete. A failure here still fails the admin's transaction, but an
      ;; instance deleted before it is not restored.
      (do (when tx
            (log/debug "workflow store is on another datasource; removing outside the admin transaction"
                       {:entity-type entity-type :entity-id entity-id}))
          (loop [removed 0]
            (if-let [instance (ports/find-instance-by-entity store entity-type entity-id)]
              (if (ports/delete-instance! store (:id instance))
                (recur (inc removed))
                removed)
              removed))))))

(defn create-entity-workflows
  [store]
  (->EntityWorkflows store))
