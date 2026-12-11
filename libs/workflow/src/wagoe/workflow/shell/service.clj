(ns wagoe.workflow.shell.service
  "Workflow engine service.

   Orchestrates the full transition lifecycle:
     1. Load workflow definition from registry
     2. Load workflow instance from store
     3. Validate transition (existence, permissions, guards)
     4. Persist new state + audit entry
     5. Enqueue side-effect jobs (if job-queue provided)

   Implements IWorkflowEngine."
  (:require [wagoe.workflow.ports :as ports]
            [wagoe.workflow.core.machine :as machine]
            [wagoe.workflow.core.transitions :as transitions]
            [wagoe.workflow.core.audit :as audit]
            [wagoe.workflow.schema :as schema]
            [wagoe.platform.database :as db]
            [clojure.tools.logging :as log])
  (:import [java.util UUID]
           [java.time Instant]))

;; =============================================================================
;; Rejection messages
;; =============================================================================

(defn- describe
  "A printable name for a value that may be nil.

   The rejection message is built from what the caller asked for, and a caller
   can ask for nothing: `(name nil)` threw out of the rejection branch, so a
   request that should have been refused with a 422 was a 500 instead
   (BOU-478)."
  [x]
  (cond
    (nil? x)     "(none)"
    (keyword? x) (name x)
    :else        (str x)))

;; =============================================================================
;; Guard input (BOU-571)
;; =============================================================================

(defn- guards-for
  "The service's guards, with the workflow's own over them."
  [guard-registry definition]
  (merge guard-registry (:guards definition)))

(defn- load-entity
  "Call the workflow's loader, so that its failure reaches the HTTP boundary as
   a typed error rather than an untyped 500."
  [loader instance]
  (let [{:keys [workflow-id entity-type entity-id]} instance]
    (try
      (loader entity-type entity-id)
      (catch Exception e
        (throw (ex-info "Workflow entity loader failed"
                        {:type        :internal-error
                         :workflow-id workflow-id
                         :entity-type entity-type
                         :entity-id   entity-id
                         :message     "Could not load the entity for a workflow guard"}
                        e))))))

(defn- guard-input
  "The caller's context plus `:workflow/instance` and, when the workflow has an
   `:entity-loader`, `:workflow/entity` as a delay. A caller's `:workflow/*`
   keys are dropped first: the context arrives as request JSON, and a guard
   must not trust a forged instance or entity."
  [definition instance context]
  (let [loader (:entity-loader definition)
        own    (into {} (remove (fn [[k _]] (and (keyword? k) (= "workflow" (namespace k)))))
                     context)]
    (cond-> (assoc own :workflow/instance instance)
      loader (assoc :workflow/entity (delay (load-entity loader instance))))))

(defn- failing-closed
  "Guards that answer false, and log, instead of throwing. For listing
   transitions: one failing guard should disable its transition, not fail the
   whole read."
  [guards instance-id]
  (update-vals guards
               (fn [guard]
                 (fn [input]
                   (try
                     (guard input)
                     (catch Exception e
                       (log/warn e "Workflow guard failed; transition shown as unavailable"
                                 {:instance-id instance-id})
                       false))))))

;; =============================================================================
;; Lifecycle hook execution
;; =============================================================================

(defn- fire-hooks!
  "Invoke lifecycle hooks declared in the workflow definition.

   Fires three stages in order:
     1. :on-exit-<from-state>   — leaving the previous state
     2. :on-enter-<to-state>    — entering the new state
     3. :on-any-transition      — fires on every successful transition

   Each hook fn receives [updated-instance audit-entry context].
   Exceptions are caught and logged; they do not abort the transition. On the
   caller's transaction `conn`, each runs in a savepoint, so one that fails
   does not leave the transaction refusing the rest."
  [definition conn from-state to-state instance audit-entry context]
  (let [hooks     (get definition :hooks {})
        exit-key  (keyword (str "on-exit-" (name from-state)))
        enter-key (keyword (str "on-enter-" (name to-state)))
        any-key   :on-any-transition
        run!      (fn [stage-key]
                    (doseq [f (get hooks stage-key [])]
                      (try
                        (db/in-savepoint conn #(f instance audit-entry context))
                        (catch Exception e
                          (log/warn e "Lifecycle hook failed"
                                    {:stage       stage-key
                                     :instance-id (:id instance)})))))]
    (run! exit-key)
    (run! enter-key)
    (run! any-key)))

;; =============================================================================
;; Side-effect dispatch
;; =============================================================================

(defn- dispatch-side-effects!
  "Enqueue jobs for each declared side-effect key after a successful transition.
   On the caller's transaction `conn` when the queue can join it, else once the
   platform transaction open on this thread commits (`db/after-commit!`); a
   caller's own next.jdbc transaction is not seen, and its jobs go at once. In a
   tenant's work, each job carries the tenant.

   Args:
     job-queue      - IJobQueue or nil
     conn           - Connection of the caller's transaction, or nil
     side-effect-keys - Vector of keywords
     instance       - Updated WorkflowInstance
     audit-entry    - AuditEntry
     context        - Context map

   Returns:
     nil"
  [job-queue conn side-effect-keys instance audit-entry context]
  (when (and job-queue (seq side-effect-keys))
    (try
      ;; We import the jobs port lazily to avoid a hard compile-time dependency.
      ;; The jobs library is an optional runtime companion.
      (let [jobs-ports (the-ns 'wagoe.jobs.ports)
            create-fn  (ns-resolve (the-ns 'wagoe.jobs.core.job) 'create-job)
            logged     (fn [job enqueue]
                         (try (enqueue)
                              (catch Exception e
                                (log/warn e "Failed to enqueue side-effect job"
                                          {:effect (:job-type job) :instance-id (:id instance)}))))
            enqueue!   (if (and conn ((ns-resolve jobs-ports 'transactional-queue?) job-queue))
                         (let [f (ns-resolve jobs-ports 'enqueue-in-tx!)]
                           ;; A savepoint, as for hooks: the failure is swallowed.
                           (fn [job] (logged job #(db/in-savepoint conn (fn [] (f job-queue conn :default job))))))
                         (let [f (ns-resolve jobs-ports 'enqueue-job!)]
                           ;; A queue outside the transaction gets the job once it
                           ;; commits, so a worker never runs it against a write
                           ;; that may yet roll back.
                           (fn [job] (db/after-commit! #(logged job (fn [] (f job-queue :default job)))))))]
        (doseq [effect-key side-effect-keys]
          (enqueue! (create-fn (cond-> {:job-type effect-key
                                        :args     {:instance-id  (str (:id instance))
                                                   :workflow-id  (name (:workflow-id instance))
                                                   :from-state   (name (:from-state audit-entry))
                                                   :to-state     (name (:to-state audit-entry))
                                                   :context      (or context {})}}
                                 ;; So the worker runs it in the tenant's schema,
                                 ;; where the instance is.
                                 db/*tenant-id* (assoc :metadata {:tenant-id (str db/*tenant-id*)}))
                               (UUID/randomUUID)
                               (Instant/now)))))
      (catch Exception e
        (log/warn e "Failed to enqueue side-effect jobs"
                  {:effects side-effect-keys :instance-id (:id instance)})))))

(defn- refuse-long-entity-keys!
  "Throw when entity-type or entity-id will not fit its VARCHAR(255) column,
   rather than failing in the database (BOU-544)."
  [{:keys [entity-type entity-id]}]
  (doseq [[field v] [[:entity-type entity-type] [:entity-id entity-id]]
          :let [stored (if (keyword? v) (subs (str v) 1) (str v))]
          :when (< schema/max-identifier-length (count stored))]
    (throw (ex-info (str (name field) " must be at most " schema/max-identifier-length " characters")
                    {:type    :validation-error
                     :field   field
                     :message (str (name field) " must be at most " schema/max-identifier-length
                                   " characters; it is " (count stored))}))))

;; =============================================================================
;; WorkflowService record
;; =============================================================================

(defn- start-on
  "Start a workflow instance, written through `store`."
  [{:keys [registry]} store input]
  (let [workflow-id  (:workflow-id input)
        definition   (ports/get-workflow registry workflow-id)]
    (when (nil? definition)
      (throw (ex-info "Workflow definition not found"
                      {:type        :not-found
                       :workflow-id workflow-id
                       :message     (str "No workflow registered with id: " (name workflow-id))})))
    (refuse-long-entity-keys! input)
    (let [now      (Instant/now)
          ;; The definition's own id: a bare one finds `:ns/id` too (BOU-1156)
          workflow-id (:id definition)
          existing #(first (ports/list-instances store {:workflow-id workflow-id
                                                        :entity-type (:entity-type input)
                                                        :entity-id   (:entity-id input)
                                                        :limit       1}))
          instance {:id            (UUID/randomUUID)
                    :workflow-id   workflow-id
                    :entity-type   (:entity-type input)
                    :entity-id     (:entity-id input)
                    :current-state (machine/initial-state definition)
                    :created-at    now
                    :updated-at    now
                    :metadata      (or (:metadata input) {})}]
      (log/info "Starting workflow instance"
                {:workflow-id workflow-id
                 :entity-type (:entity-type input)
                 :entity-id   (:entity-id input)})
      ;; Looked for first: a row stored before BOU-1156 holds the bare name,
      ;; which the unique index does not see as the same.
      (or (existing)
          (try
            (ports/save-instance! store instance)
            (catch clojure.lang.ExceptionInfo e
              ;; Another start won the race: the entity has its one instance of
              ;; this workflow (BOU-581).
              (or (when (= :conflict (:type (ex-data e))) (existing))
                  (throw e))))))))

(defn- transition-on
  "Execute a transition, written through `store`; `conn` is the caller's
   transaction, or nil."
  [{:keys [registry job-queue guard-registry]} store conn request]
  (let [instance-id (:instance-id request)
        transition  (:transition request)
        actor-id    (:actor-id request)
        actor-roles (:actor-roles request)
        context     (:context request)
        instance    (ports/find-instance store instance-id)]
    (when (nil? instance)
      (throw (ex-info "Workflow instance not found"
                      {:type        :not-found
                       :instance-id instance-id
                       :message     "Workflow instance does not exist"})))

    (let [workflow-id (:workflow-id instance)
          definition  (ports/get-workflow registry workflow-id)]
      (when (nil? definition)
        (throw (ex-info "Workflow definition not found for instance"
                        {:type        :not-found
                         :workflow-id workflow-id
                         :instance-id instance-id
                         :message     (str "Definition missing: " (name workflow-id))})))

      (let [check (transitions/can-transition?
                   definition
                   (:current-state instance)
                   transition
                   actor-roles
                   (guards-for guard-registry definition)
                   (guard-input definition instance context))]

        (if-not (:allowed? check)
          (do
            (log/info "Workflow transition rejected"
                      {:instance-id instance-id
                       :transition  transition
                       :reason      (:reason check)})
            {:success? false
             :error    {:type    (or (:reason check) :forbidden)
                        :message (case (:reason check)
                                   :transition-not-found
                                   (str "Transition '" (describe transition)
                                        "' is not allowed from state '"
                                        (describe (:current-state instance)) "'")
                                   :insufficient-permissions
                                   (str "Actor does not have required permissions: "
                                        (mapv describe (:required check)))
                                   :guard-rejected
                                   (str "Guard '" (describe (:guard check)) "' rejected the transition")
                                   :guard-not-registered
                                   (str "Guard '" (describe (:guard check)) "' is not registered")
                                   "Transition not allowed")}})

          (let [t-def        (:transition-def check)
                to-state     (transitions/destination-state t-def)
                side-fx-keys (transitions/side-effects t-def)
                now          (Instant/now)
                entry-id     (UUID/randomUUID)
                audit-entry  (audit/create-audit-entry
                              entry-id instance t-def
                              actor-id actor-roles context now)
                updated-instance (ports/update-instance-state! store instance-id to-state)]

            (ports/save-audit-entry! store audit-entry)
            (fire-hooks! definition conn (:current-state instance) to-state
                         updated-instance audit-entry context)
            (dispatch-side-effects! job-queue conn side-fx-keys updated-instance audit-entry context)

            (log/info "Workflow transition completed"
                      {:instance-id instance-id
                       :transition  transition
                       :from        (:current-state instance)
                       :to          to-state})

            {:success?    true
             :instance    updated-instance
             :audit-entry audit-entry}))))))

(defn- store-for
  "`store`, or with `tx` the same store on the caller's transaction."
  [store tx]
  (cond
    (nil? tx) store
    (satisfies? ports/ITransactionalWorkflowStore store) (ports/store-in-tx store tx)
    :else (throw (ex-info "This workflow store cannot join a transaction"
                          {:type    :validation-error
                           :message "The workflow store does not implement ITransactionalWorkflowStore"}))))

(defn- store-transaction
  "The transaction open on `store`'s database. A store that names no
   :datasource (a custom or wrapping one) gets the innermost, as before BOU-971."
  [store]
  (if-let [ds (:datasource store)]
    (db/current-transaction ds)
    (db/current-transaction)))

(defn- auto-transitions!
  "Fire `definition`'s auto transitions on up to 100 instances in each source
   state, through `engine`, in the schema this thread's work runs in. Each in a
   savepoint, so one that fails does not abort the rest of a tenant's
   transaction: the one open on the store's database, not another's."
  [engine workflow-id definition]
  (let [result (atom {:processed 0 :attempted 0 :failed 0})
        tx     (store-transaction (:store engine))]
    (doseq [t-def     (filter :auto? (:transitions definition))
            instance  (ports/list-instances (:store engine)
                                            {:workflow-id   workflow-id
                                             :current-state (:from t-def)
                                             :limit         100})]
      (swap! result update :attempted inc)
      (try
        (let [tr (db/in-savepoint
                  tx
                  #(ports/transition! engine
                                      {:instance-id (:id instance)
                                       :transition  (or (:name t-def) (:to t-def))
                                       :actor-roles [:system]
                                       :context     (merge (or (:metadata instance) {})
                                                           {:auto-transition? true})}))]
          (swap! result update (if (:success? tr) :processed :failed) inc))
        (catch Exception e
          (log/warn e "Auto-transition failed"
                    {:instance-id (:id instance) :workflow-id workflow-id})
          (swap! result update :failed inc))))
    @result))

(defrecord WorkflowService [store registry job-queue guard-registry each-tenant]
  ports/IWorkflowEngine

  (start-workflow! [this input]
    (ports/start-workflow! this nil input))

  (start-workflow! [this tx input]
    (start-on this (store-for store tx) input))

  (transition! [this request]
    (ports/transition! this nil request))

  (transition! [this tx request]
    ;; Without a tx, the transaction the store joins on this thread, a tenant
    ;; request's: hooks and jobs ride on the one the store writes on.
    (transition-on this (store-for store tx)
                   (or (db/tx-connection tx)
                       (db/current-transaction (:datasource store)))
                   request))

  (current-state [_ instance-id]
    (:current-state (ports/find-instance store instance-id)))

  (audit-log [_ instance-id]
    (ports/find-audit-log store instance-id))

  (available-transitions [this instance-id actor-roles context]
    (ports/available-transitions this nil instance-id actor-roles context))

  (available-transitions [_ tx instance-id actor-roles context]
    (let [instance   (ports/find-instance (store-for store tx) instance-id)
          definition (when instance
                       (ports/get-workflow registry (:workflow-id instance)))]
      (if (nil? instance)
        []
        (transitions/available-transitions-with-status
         definition (:current-state instance)
         actor-roles
         (failing-closed (guards-for guard-registry definition) instance-id)
         (guard-input definition instance context)))))

  (process-auto-transitions! [this workflow-id]
    (let [definition (ports/get-workflow registry workflow-id)
          run        #(auto-transitions! this workflow-id definition)]
      (cond
        (nil? definition) {:processed 0 :attempted 0 :failed 0}
        (nil? each-tenant) (run)
        :else
        ;; Public's instances, then each tenant's, in its schema.
        (let [public                   (run)
              {:keys [results failed]} (each-tenant (fn [_tenant] (run)))]
          (assoc (apply merge-with + public results) :failed-tenants failed))))))

(defn create-workflow-service
  "Create a WorkflowService.

   Args:
     store          - IWorkflowStore implementation
     registry       - IWorkflowRegistry implementation
     job-queue      - IJobQueue or nil (optional; required for side-effects)
     guard-registry - Map of guard-key -> (fn [ctx] bool?) or nil
     each-tenant    - With tenancy, (fn [f]) that calls (f tenant) in each
                      tenant's schema and returns {:results [...] :failed n}
                      (`wagoe.tenant.shell.tenant-iteration/for-each-tenant`),
                      so auto-transitions reach tenant instances too

   Returns:
     WorkflowService implementing IWorkflowEngine"
  ([store registry]
   (create-workflow-service store registry nil nil))
  ([store registry job-queue]
   (create-workflow-service store registry job-queue nil))
  ([store registry job-queue guard-registry]
   (create-workflow-service store registry job-queue guard-registry nil))
  ([store registry job-queue guard-registry each-tenant]
   (->WorkflowService store registry job-queue (or guard-registry {}) each-tenant)))
