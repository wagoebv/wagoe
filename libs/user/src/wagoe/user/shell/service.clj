(ns wagoe.user.shell.service
  "FC/IS Shell Layer - User module service coordination.
   
   This is the SHELL layer in Functional Core / Imperative Shell architecture.
   The shell coordinates between:
   - Pure functional CORE (wagoe.user.core.*)
   - I/O SHELL persistence (wagoe.user.shell.persistence)
   
   Shell responsibilities:
   1. Coordinate calls between core and persistence layers
   2. Manage external dependencies (time, UUIDs, logging)
   3. Handle all side effects and I/O operations
   4. Orchestrate transaction boundaries
   5. Transform between external and internal representations
   
   The shell does NOT contain business logic - that lives in core.*
   The shell does NOT handle database operations - that lives in persistence.*"
  (:require [wagoe.user.core.session :as session-core]
            [wagoe.user.core.user :as user-core]
            [wagoe.user.core.authentication :as auth-core]
            [wagoe.user.core.audit :as audit-core]
            [wagoe.user.core.mfa :as mfa-core]
            [wagoe.user.core.view-as :as view-as]
            [wagoe.user.shell.auth :as auth-shell]
            [wagoe.user.shell.lockout :as lockout]
            [wagoe.user.shell.memberships :as memberships]
            [wagoe.user.ports :as ports]
            [wagoe.tenant.ports :as tenant-ports]
            [wagoe.platform.core.database.constraint :as constraint]
            [wagoe.platform.core.http.access :as access]
            [wagoe.platform.core.http.client-ip :as client-ip]
            [wagoe.platform.shell.service-interceptors :as service-interceptors]
            [wagoe.observability.core.sql-redaction :as redaction]
            [wagoe.core.utils.pii-redaction :as pii]
            [clojure.string :as str]
            [clojure.tools.logging :as log])
  (:import (java.security SecureRandom)
           (java.time Instant)
           (java.util UUID)))

;; =============================================================================
;; Helper Functions for External Dependencies
;; =============================================================================

(defn generate-secure-token
  "Generate cryptographically secure random token for sessions.
       This is a shell layer responsibility as it involves external randomness."
  []
  (let [secure-random (SecureRandom.)
        token-bytes (byte-array 32)]
    (.nextBytes secure-random token-bytes)
    (-> (java.util.Base64/getEncoder)
        (.encodeToString token-bytes)
        (str/replace "+" "-")
        (str/replace "/" "_")
        (str/replace "=" ""))))

(defn generate-user-id
  "Generate UUID for new users. Shell layer responsibility."
  []
  (UUID/randomUUID))

(defn- current-timestamp
  "Get current timestamp. Shell layer responsibility for time dependency.

   Private: a one-line clock read is not this library's API, and being public
   made it so (BOU-302). Tests still pin it with `with-redefs`, which
   var-quotes and so reaches a private var."
  []
  (Instant/now))

(def ^:dynamic *audit-context*
  "Per-request audit context bound by HTTP/CLI interceptors.
   Expected keys: :actor-id, :actor-email, :ip-address, :user-agent."
  nil)

(defn with-audit-context
  "Execute `f` with audit context bound for downstream service calls."
  [audit-context f]
  (binding [*audit-context* (merge *audit-context* audit-context)]
    (f)))

(defn request-audit-context
  "The audit context of a Ring request: its signed-in user is the actor, the
   administrator when they view the app as another user (BOU-868)."
  [request]
  (let [actor (or (get-in request [:viewing-as :admin]) (:user request) (get-in request [:session :user]))]
    {:actor-id    (:id actor)
     :actor-email (:email actor)
     :ip-address  (client-ip/request-ip request)
     :user-agent  (get-in request [:headers "user-agent"])}))

(defn effective-audit-context
  "Build final audit context by combining defaults with bound request context."
  [{:keys [default-actor-id default-actor-email]}]
  (let [ctx (or *audit-context* {})]
    {:actor-id (or (:actor-id ctx) default-actor-id)
     :actor-email (or (:actor-email ctx) default-actor-email "system")
     :ip-address (:ip-address ctx)
     :user-agent (:user-agent ctx)}))

(defn- tx-bind-repository
  [repository tx-context]
  (when repository
    (assoc repository :ctx tx-context)))

(defn- tx-bind-user-service
  [user-service tx-context]
  (let [user-repository (tx-bind-repository (:user-repository user-service) tx-context)
        session-repository (tx-bind-repository (:session-repository user-service) tx-context)
        audit-repository (tx-bind-repository (:audit-repository user-service) tx-context)
        auth-service (some-> (:auth-service user-service)
                             (assoc :user-repository user-repository
                                    :session-repository session-repository))]
    (assoc user-service
           :user-repository user-repository
           :session-repository session-repository
           :audit-repository audit-repository
           :auth-service auth-service)))

(defn- foreign-key-refusal?
  "Whether `e`, or anything that caused it, is a refused foreign key: the
   platform's :constraint (BOU-590), or a driver error read by the platform's
   constraint reader, on every database."
  [e]
  (boolean
   (some (fn [x]
           (or (= :foreign-key (:constraint (ex-data x)))
               (and (instance? java.sql.SQLException x)
                    (= :foreign-key (:kind (constraint/violation
                                            {:sql-state  (.getSQLState ^java.sql.SQLException x)
                                             :error-code (.getErrorCode ^java.sql.SQLException x)
                                             :message    (ex-message x)}))))))
         (take-while some? (iterate ex-cause e)))))

(defn- admin-refusal
  "The :conflict refusing a write that takes admin rights from the `removed`
   users: one of them is the actor, or no other active admin would remain.
   Nil when it is allowed."
  [user-repository removed]
  (let [actor-id (:actor-id *audit-context*)
        ids      (set (map :id removed))
        others   (->> (:users (.find-users user-repository {:filter-role   :admin
                                                            :filter-active true
                                                            :limit         (inc (count ids))}))
                      (remove (comp ids :id))
                      count)]
    (some (fn [target]
            (when-let [{:keys [error]} (user-core/admin-removal-refusal actor-id target others)]
              (ex-info (:message error) (assoc error :user-id (:id target)))))
          ;; Your own rights first: that is the refusal to name.
          (sort-by #(not= actor-id (:id %)) removed))))

(defn- locked-write!
  "In one transaction holding the active admins' rows, call `plan` for
   [removed write!] and run `write!`, refused first when it takes admin rights
   from the `removed` users. The count and the write cannot interleave with
   another's, so two admins demoting each other at once cannot leave none
   (BOU-673)."
  [user-repository plan]
  ;; The refusal is thrown outside the transaction, which would log it as a
  ;; failed one.
  (let [{:keys [refusal result]}
        (.with-admins-locked user-repository
                             (fn []
                               (let [[removed write!] (plan)]
                                 (if-let [refusal (when (seq removed) (admin-refusal user-repository removed))]
                                   {:refusal refusal}
                                   {:result (write!)}))))]
    (if refusal (throw refusal) result)))

(defn- ends-sessions?
  "Whether `after` changes `before`'s access: gaining or losing :admin
   (BOU-191) or a deactivation (BOU-665). A role `after` leaves out is kept."
  [before after]
  (or (user-core/admin-changes? before after)
      (user-core/deactivates? before after)))

(defn- check-email-change!
  "Refuse an email change by someone other than the user or a platform admin
   when the user is a member of another tenant: an admin of their own tenant
   would otherwise point it at an address they hold, then sign in by it
   through OIDC with that membership (BOU-1008)."
  [user-repository memberships old-user]
  (when-let [actor-id (:actor-id *audit-context*)]
    (when (and (not (access/same-id? actor-id (:id old-user)))
               (memberships/elsewhere? memberships old-user)
               (not (access/platform-admin? (.find-user-by-id user-repository actor-id))))
      (throw (ex-info "This user's email is theirs or a platform admin's to change: they are a member of another tenant"
                      {:type :forbidden :reason :member-of-another-tenant})))))

(defn- unlink-identities!
  "Drop the user's OIDC links when someone else changed their email: one made
   while the address was that someone's must not outlive it (BOU-1008). They
   link again by signing in."
  [{:keys [identities]} user-id]
  (when identities
    (doseq [{:keys [issuer subject]} (.find-identities-by-user identities user-id)]
      (.unlink-identity identities issuer subject))))

(defn- check-admin-change!
  "Throw :forbidden when the bound actor, not a platform admin, sets or clears
   :admin. Without an actor (the CLI, a migration) it is allowed."
  [user-repository before after]
  (when-let [actor-id (and (user-core/admin-changes? before after) (:actor-id *audit-context*))]
    (when-let [{:keys [error]} (user-core/admin-change-refusal
                                (access/platform-admin? (.find-user-by-id user-repository actor-id))
                                before after)]
      (throw (ex-info (:message error) error)))))

(defn- touches-access?
  "Whether `after` sets a key the admin guard and session ending judge."
  [after]
  (some #(contains? after %) [:role :active]))

(defn- audit-account!
  "Write the account entries for `before` changed by `after`."
  [audit-repository ctx before after]
  (doseq [entry (audit-core/account-audit-entries ctx before after)]
    (.create-audit-log audit-repository entry)))

(defn- change-access!
  "Run `write!`, the change `after` to user `user-id`: refused by the admin
   guard, and ending the user's sessions when it changes their access. A
   change to role or active reads the user under the admin lock, so the guard
   sees a concurrent promotion (BOU-685), and audits what changed in that
   transaction: the rights timeline reads those entries, so a failed one
   throws and rolls the change back (BOU-960); `ctx` is their audit context.
   The sessions end when the audit write fails too: a store that did not roll
   back must not leave the user signed in. Returns {:result <what write!
   returned>}, with :before, the user read under the lock, when it locked."
  [{:keys [user-repository session-repository audit-repository]} ctx user-id after write!]
  (if-not (touches-access? after)
    {:result (write!)}
    (let [written       (volatile! nil)
          end-sessions! (fn [{:keys [before result]}]
                          (when (and result before (ends-sessions? before after))
                            (.invalidate-all-user-sessions session-repository user-id)))
          out           (try
                          (locked-write! user-repository
                                         #(let [before (.find-user-by-id user-repository user-id)]
                                            [(when (and before (user-core/removes-admin? before after)) [before])
                                             (fn []
                                               (let [out {:before before :result (write!)}]
                                                 (vreset! written out)
                                                 (when (and (:result out) before)
                                                   (audit-account! audit-repository ctx before after))
                                                 out))]))
                          (catch Exception e
                            (some-> @written end-sessions!)
                            (throw e)))]
      (end-sessions! out)
      out)))

(defn- warn-audit-failed
  "With the stack, which the message alone left out; redacted, since a driver's
   message can quote the values sent."
  [e]
  (log/warn (redaction/redacted-exception e) "Failed to create audit log"))

(defn- audit-quietly!
  "Record `entry-fn`'s audit entry for `user-id`; a failed write warns and does
   not undo the change. Deliberate: only the audit trail reads these entries
   back, not the rights timeline, whose entries roll their change back
   (BOU-958, BOU-960)."
  [audit-repository entry-fn user-id email]
  (try
    (let [{:keys [actor-id actor-email ip-address user-agent]} (effective-audit-context {})]
      (.create-audit-log audit-repository
                         (entry-fn actor-id actor-email user-id email ip-address user-agent)))
    (catch Exception e
      (warn-audit-failed e))))

(defn- existing-user [user-repository user-id]
  (or (.find-user-by-id user-repository user-id)
      (throw (ex-info "User not found" {:type :user-not-found :user-id user-id}))))

(defn- delete-users!
  "Delete `user-ids`, soft unless `permanent?`, in one transaction: all of
   them or, when the admin guard refuses the set or a reference blocks one,
   none. Returns the users deleted."
  [{:keys [user-repository session-repository audit-repository]} user-ids permanent?]
  (let [user-ids (vec (distinct user-ids))
        ;; Read under the lock, so the guard judges the roles as they stand.
        ;; find-user-by-id skips a soft-deleted user, whom erasure still
        ;; removes, unaudited as before; no longer an admin, it needs no guard.
        read-users #(into [] (keep (fn [id] (or (.find-user-by-id user-repository id) (when permanent? {:id id}))))
                          user-ids)
        delete! (fn [{:keys [id]}]
                  (if permanent?
                    (.hard-delete-user user-repository id)
                    (when (.soft-delete-user user-repository id)
                      (.invalidate-all-user-sessions session-repository id)
                      true)))
        deleted (when (seq user-ids)
                  (try
                    (locked-write! user-repository
                                   #(let [users (read-users)]
                                      [(filter (fn [u] (user-core/removes-admin? u nil)) users)
                                       (fn [] (filterv delete! users))]))
                    (catch Exception e
                      (if (foreign-key-refusal? e)
                        (throw (ex-info "Cannot permanently delete a user other records still reference"
                                        {:type     :hard-deletion-not-allowed
                                         :user-ids user-ids}
                                        e))
                        (throw e)))))]
    (doseq [{:keys [id email]} deleted :when email]
      (audit-quietly! audit-repository
                      (if permanent?
                        audit-core/permanently-delete-user-audit-entry
                        audit-core/delete-user-audit-entry)
                      id email))
    (vec deleted)))

;; =============================================================================
;; Database-Agnostic User Service (I/O Shell Layer)
;; =============================================================================

(defn- audit-logout!
  "Audit the end of `session`, under the IP and user agent it was opened from."
  [user-repository audit-repository session]
  (let [user-id (or (:user-id session) (:user_id session))]
    (when-let [user (when user-id (.find-user-by-id user-repository user-id))]
      (.create-audit-log audit-repository
                         (audit-core/logout-audit-entry
                          (:id user)
                          (:email user)
                          (or (:ip-address session) (:ip_address session))
                          (or (:user-agent session) (:user_agent session)))))))

;; Wiring assocs these onto the service; the interceptors read them. Keyword
;; lookups, not select-keys: a handler may get any IUserService, a reify too.
(defn- observability [user-service]
  {:logger          (:logger user-service)
   :metrics-emitter (:metrics-emitter user-service)
   :error-reporter  (:error-reporter user-service)})

(defn- tenant-of
  "Tenant `id` as {:id :name :slug}, for the choice at sign-in; nil `id` is no
   tenant. Name and slug are read when the tenant service is there."
  [tenants id]
  (let [t (when (and tenants id)
            ;; A deleted tenant's account is still an account: shown by its id
            (try (tenant-ports/get-tenant tenants (parse-uuid (str id)))
                 (catch clojure.lang.ExceptionInfo _ nil)))]
    {:id (some-> id str) :name (:name t) :slug (:slug t)}))

(defrecord UserService [user-repository session-repository audit-repository validation-config auth-service]

  ports/IUserService

  ;; User Management - Shell layer orchestrates I/O and calls pure core functions
  (register-user [this user-data]
    (let [result (service-interceptors/execute-service-operation
                  :register-user
                  {:user-data user-data
                   :email (:email user-data)}
                  (fn [{:keys [params]}]
                    ;; Not a request field: the registration page marks its accounts (BOU-1009)
                    (let [self-registered? (:self-registered (:user-data params))
                          user-data (-> (user-core/normalize-role (dissoc (:user-data params) :self-registered))
                                        ;; Before validation, so pasted spaces pass (BOU-1064)
                                        (cond-> (string? (:email (:user-data params)))
                                          (update :email user-core/normalize-email)))
                          _ (check-admin-change! user-repository nil user-data)
                          ;; Each rule with its own :code, which step 1 reports as one
                          ;; English sentence; a form shows them one by one. This runs
                          ;; before the schema check, so a non-string email is left out
                          ;; rather than thrown on as a 500.
                          password-validation (when (:password user-data)
                                                (auth-core/meets-password-policy? (:password user-data)
                                                                                  (:password-policy validation-config)
                                                                                  {:email (when (string? (:email user-data))
                                                                                            (:email user-data))}))]
                      ;; 1. Validate request using pure core function with validation config
                      (let [validation-result (user-core/validate-user-creation-request user-data validation-config)]
                        (when-not (:valid? validation-result)
                          (throw (ex-info "Invalid user data"
                                          {:type :validation-error
                                           :errors (mapv #(cond-> %
                                                            (= :password-policy-violation (:code %))
                                                            (assoc :violations (:violations password-validation)))
                                                         (:errors validation-result))
                                           ;; An ex-info prints its data: keep the keys, mask the
                                           ;; secrets (BOU-1158)
                                           :original-data (pii/redact-for-log user-data)
                                           :interface-type :cli}))))

                      ;; 2. Validate password policy using pure authentication core
                      (when (false? (:valid? password-validation))
                        ;; A :validation-error, as step 1 throws for the same rules, so
                        ;; the HTTP boundary answers 400 and forms render it. Its own
                        ;; type mapped to nothing and answered 500 (BOU-552).
                        (throw (ex-info "Password does not meet requirements"
                                        {:type :validation-error
                                         :errors (mapv #(assoc % :field :password)
                                                       (:violations password-validation))
                                         :violations (:violations password-validation)})))

                      ;; 3. Check business rules using pure core function
                      (let [existing-user (auth-shell/account-in-tenant user-repository (:tenant-id user-data) (:email user-data))
                            uniqueness-result (user-core/check-duplicate-user-decision user-data existing-user)]
                        (when (= :reject (:decision uniqueness-result))
                          (throw (ex-info "User already exists"
                                          {:type :user-exists
                                           :reason (:reason uniqueness-result)}))))

                      ;; 4. Hash password using auth service (shell layer I/O)
                      (let [password-hash (when (:password user-data)
                                            (auth-shell/hash-password (:password user-data)))
                            user-data-with-hash (if password-hash
                                                  (-> user-data
                                                      (assoc :password-hash password-hash)
                                                      (dissoc :password))
                                                  user-data)
                            ;; 5. Persist using impure shell persistence layer
                            prepared-user (cond-> (user-core/prepare-user-for-creation user-data-with-hash (current-timestamp) (generate-user-id))
                                            self-registered? (assoc :self-registered true))
                            created-user (.create-user user-repository prepared-user)]

                        ;; 6. Create audit log entry for user creation
                        (try
                          (.create-audit-log audit-repository
                                             (audit-core/create-user-audit-entry
                                              nil  ; actor-id (nil for self-registration, or actor from context)
                                              "system"  ; actor-email (system or actual actor)
                                              created-user
                                              nil  ; ip-address (extract from request context if available)
                                              nil)) ; user-agent (extract from request context if available)
                          (catch Exception e
                            ;; Log audit failure but don't fail the operation
                            (warn-audit-failed e)))

                        (user-core/without-credentials created-user))))
                  (observability this))]
      result))

  (register-or-authenticate-user [this user-data login-context]
    (let [{:keys [user created? authenticated? auth-result]}
          (.claim-user-identity ^wagoe.user.ports.IUserService this
                                {:user-data user-data
                                 :login-context login-context})]
      {:user user
       :created? created?
       :authenticated? (if created? false authenticated?)
       :auth-result (if created? nil auth-result)}))

  (claim-user-identity [this {:keys [user-data login-context tx-context]}]
    (service-interceptors/execute-service-operation
     :claim-user-identity
     {:email (:email user-data)}
     (fn [_]
       (let [service (if tx-context
                       (tx-bind-user-service this tx-context)
                       this)]
         (if-let [existing-user (auth-shell/account-in-tenant (:user-repository service) (:tenant-id user-data) (:email user-data))]
           (let [auth-result (.authenticate-user ^wagoe.user.ports.IUserService service
                                                 (merge {:email (:email user-data)
                                                         :password (:password user-data)
                                                         :remember false
                                                         ;; That account, of the tenant it was found in
                                                         :tenant-given? true
                                                         :tenant-id (:tenant-id user-data)}
                                                        login-context))]
             (if (:authenticated auth-result)
               {:mode :authenticated
                :user (:user auth-result)
                :created? false
                :authenticated? true
                :auth-result auth-result}
               (throw (ex-info "Existing account could not be verified"
                               ;; The counted attempt outlives the refusal
                               {:type :unauthorized
                                :keep-writes? true
                                :email (:email existing-user)}))))
           (let [_ (.register-user ^wagoe.user.ports.IUserService service user-data)
                 auth-result (.authenticate-user ^wagoe.user.ports.IUserService service
                                                 (merge {:email (:email user-data)
                                                         :password (:password user-data)
                                                         :remember false
                                                         :tenant-given? true
                                                         :tenant-id (:tenant-id user-data)}
                                                        login-context))]
             (when (= :mfa-enrolment-required (:reason auth-result))
               (throw (ex-info (:message auth-result)
                               ;; The account stays, to enrol with
                               {:type :forbidden :reason :mfa-enrolment-required
                                :keep-writes? true
                                :email (:email user-data)})))
             (when-not (:authenticated auth-result)
               (throw (ex-info "Authentication failed after creating account"
                               {:type :internal-error
                                :email (:email user-data)})))
             {:mode :registered
              :user (:user auth-result)
              :created? true
              :authenticated? true
              :auth-result auth-result}))))
     (observability this)))

  (authenticate-user [this user-credentials]
    (service-interceptors/execute-service-operation
     :authenticate-user
     {:user-credentials user-credentials
      :email (:email user-credentials)}
     (fn [{:keys [params]}]
       (let [user-credentials (:user-credentials params)
             {:keys [email password ip-address user-agent mfa-code registration?]} user-credentials
             login-context (cond-> {:ip-address ip-address
                                    :user-agent user-agent
                                    :mfa-code mfa-code}
                             registration? (assoc :registration? true)
                             ;; One tenant's account, named by the URL or chosen (BOU-995)
                             (:tenant-given? user-credentials)
                             (assoc :tenant-given? true
                                    :tenant-id (some-> (:tenant-id user-credentials) str parse-uuid)))

             ;; Service-level lockout gate: look up user and check lockout BEFORE
             ;; delegating to auth-shell, providing belt-and-suspenders enforcement.
             ;; Only for one account: with several, auth-shell judges each.
             accounts      (when (string? email) (auth-shell/login-accounts user-repository email login-context))
             existing-user (when (= 1 (count accounts)) (first accounts))
             current-time (current-timestamp)
             lockout-check (when existing-user
                             (auth-core/should-allow-login-attempt?
                              existing-user nil current-time))]

         (if (and existing-user
                  (not (:allowed? lockout-check))
                  ;; Only short-circuit for actual lockout (has :retry-after).
                  ;; Other rejection reasons (deactivated, deleted) must fall
                  ;; through to the normal auth flow so they keep their own
                  ;; error semantics — see should-allow-login-attempt? in
                  ;; authentication.clj for the full set of reasons.
                  (:retry-after lockout-check))
           ;; Account is locked out — return immediately without attempting auth
           (let [audit-entry (audit-core/login-audit-entry
                              (:id existing-user)
                              (:email existing-user)
                              ip-address
                              user-agent
                              false
                              (or (:reason lockout-check) "Account locked"))]
             (.create-audit-log audit-repository audit-entry)
             (log/warn "Login attempt on a locked account" {:user-id (:id existing-user)})
             {:authenticated false
              :reason :account-locked
              :message (or (:reason lockout-check)
                           "Too many failed attempts, please try again later")
              :retry-after (:retry-after lockout-check)})

           ;; Not locked out — delegate to auth-service for full authentication
           (let [auth-result (auth-shell/authenticate-user
                              auth-service
                              email
                              password
                              (assoc login-context :accounts accounts))]

             ;; Transform auth-service result to match expected format
             (cond
               ;; Successful authentication
               (:success? auth-result)
               (let [audit-entry (audit-core/login-audit-entry
                                  (get-in auth-result [:user :id])
                                  (get-in auth-result [:user :email])
                                  ip-address
                                  user-agent
                                  true
                                  nil)]
                 (.create-audit-log audit-repository audit-entry)
                 {:authenticated true
                  :user (:user auth-result)
                  :session (:session auth-result)
                  :session-token (get-in auth-result [:session :session-token])
                  :jwt-token (get-in auth-result [:session :jwt-token])})

               ;; MFA required (intermediate state)
               (:requires-mfa? auth-result)
               {:authenticated false
                :requires-mfa? true
                :user (:user auth-result)
                :message (get-in auth-result [:error :message])}

               ;; Authentication failed
               :else
               (let [;; Each account of the email the sign-in could have opened (BOU-995)
                     audited accounts]
                 (doseq [u audited]
                   (.create-audit-log audit-repository
                                      (audit-core/login-audit-entry
                                       (:id u) (:email u) ip-address user-agent false
                                       (or (get-in auth-result [:error :message]) "Authentication failed"))))
                 ;; The public shape is unchanged. auth-shell moved to the
                 ;; ADR-036 §3 return — {:error {:type … :message …}} — and this
                 ;; is the layer that flattens it, so `login` keeps answering
                 ;; {:authenticated false :reason … :message … :retry-after …}
                 ;; to every existing caller (BOU-323).
                 (cond-> {:authenticated false
                          :reason (get-in auth-result [:error :type])
                          :message (get-in auth-result [:error :message])
                          :retry-after (get-in auth-result [:error :retry-after])}
                   ;; Only a right password gets a choice: the tenants it opens (BOU-995)
                   (:tenant-ids auth-result)
                   (assoc :tenants (mapv #(tenant-of (:tenants this) %) (:tenant-ids auth-result)))
                   ;; Only a right password gets here with a user: one to enrol.
                   (:user auth-result) (assoc :user (:user auth-result)
                                              :password-fingerprint (:password-fingerprint auth-result)))))))))
     (observability this)))

  (validate-session [this session-token]
    (service-interceptors/execute-service-operation
     :validate-session
     {:session-token session-token}
     (fn [{:keys [params]}]
       (let [session-token (:session-token params)]
         ;; Read from the store on every call, never a cache: revocation happens
         ;; in many places and on other replicas, and must count on the next
         ;; request (BOU-663).
         (when-let [session (.find-session-by-token session-repository session-token)]
           (let [current-time (current-timestamp)
                 max-days (session-core/max-days (:auth-config auth-service))
                 {:keys [valid? reason]} (session-core/is-session-valid? session current-time max-days)
                 user    (when valid? (.find-user-by-id user-repository (:user-id session)))
                 refusal (if valid? (session-core/account-refusal user) reason)]
             (when refusal
               ;; Session invalid — throw so middleware returns 401
               (throw (ex-info "Session invalid"
                               {:type :session-invalid
                                :reason refusal})))
             ;; The user rides along, so the middleware need not read it again.
             ;; :ends-at tells the page when to ask for the password (BOU-1007)
             (let [to-write (session-core/session-access-write session current-time max-days)]
               (assoc (or (some->> to-write (.update-session session-repository))
                          to-write
                          session)
                      :user (user-core/without-credentials user)
                      :ends-at (session-core/ends-at session max-days)))))))
     ;; Runs on every authenticated request: metrics, but no three log lines.
     (dissoc (observability this) :logger)))

  (logout-user [this session-token]
    (service-interceptors/execute-service-operation
     :logout-user
     {:session-token session-token}
     (fn [{:keys [params]}]
       (let [session-token (:session-token params)]
         ;; 1. Find and invalidate session using impure shell persistence layer
         (if-let [session (.find-session-by-token session-repository session-token)]
           (do
             (.invalidate-session session-repository session-token)
             (audit-logout! user-repository audit-repository session)
             {:invalidated true :session-id (:id session)})

           ;; Session not found
           {:invalidated false})))
     (observability this)))

  ;; Additional IUserService methods
  (get-user-by-id [this user-id]
    (service-interceptors/execute-service-operation
     :get-user-by-id
     {:user-id user-id}
     (fn [{:keys [params]}]
       (some-> (.find-user-by-id user-repository (:user-id params))
               user-core/without-credentials))
     ;; The JWT middleware's read on every request, like validate-session.
     (dissoc (observability this) :logger)))

  (get-user-by-email [this email]
    (service-interceptors/execute-service-operation
     :get-user-by-email
     {:email email}
     (fn [{:keys [params]}]
       (let [{:keys [email]} params
             ;; Deprecated: nil when the email has accounts in several tenants (BOU-995)
             user (user-core/sole (auth-shell/accounts-of user-repository email))]
         (some-> user user-core/without-credentials)))
     (observability this)))

  (list-users [this options]
    (service-interceptors/execute-service-operation
     :list-users
     ;; An access filter's ids are logged as a count (BOU-1002)
     {:options (cond-> options (:filter-ids options) (update :filter-ids count))}
     (fn [_]
       (let [result (.find-users user-repository options)
             users (:users result)
             total-count (:total-count result)
             cleaned-users (map user-core/without-credentials users)]
         ;; No :total-count under :skip-total? (BOU-1099).
         (cond-> {:users cleaned-users}
           (some? total-count) (assoc :total-count total-count))))
     (observability this)))

  (update-user-profile [this user-entity]
    (service-interceptors/execute-service-operation
     :update-user-profile
     {:user-entity user-entity
      :user-id (:id user-entity)}
     (fn [{:keys [params]}]
       (let [input (cond-> (user-core/normalize-role (:user-entity params))
                     ;; As stored, so a change of case only is no email change (BOU-1064)
                     (string? (:email (:user-entity params))) (update :email user-core/normalize-email))
             ;; Get old user data for audit trail (before update)
             old-user (.find-user-by-id user-repository (:id input))
             ;; Without a bound actor, "system": not the user, or a
             ;; promotion would read as their own.
             audit-ctx (effective-audit-context {})
             _ (check-admin-change! user-repository old-user input)
             email-changed? (and old-user (contains? input :email) (not= (:email input) (:email old-user)))
             _ (when email-changed? (check-email-change! user-repository (:memberships this) old-user))
             ;; A partial update is validated with the stored values of the
             ;; required keys, but writes only its own: a stale role written
             ;; back would undo a concurrent promotion unguarded (BOU-685).
             merged (cond->> input
                      old-user (merge (user-core/normalize-role
                                       (select-keys old-user [:email :name :role :active :created-at]))))]
         ;; 1. Validate update using pure core function
         (let [validation-result (user-core/validate-user-update-request merged)]
           (when-not (:valid? validation-result)
             (throw (ex-info "Invalid user data"
                             {:type :validation-error
                              :errors (:errors validation-result)
                              :original-data (pii/redact-for-log merged) ; BOU-1158
                              :interface-type :cli}))))

         ;; The database's refusal names no column on MySQL, so the email is
         ;; checked first, in the shape the platform gives a named one; a form
         ;; shows it on its field (BOU-673). The constraint stays the backstop.
         (when-let [other (when email-changed?
                            (auth-shell/account-in-tenant user-repository (:tenant-id old-user) (:email merged)))]
           (when (not= (:id other) (:id input))
             (throw (ex-info "Another record already has this email"
                             {:type :conflict :constraint :unique :field :email}))))

         ;; 2. Stamp updated-at
         (let [current-time (current-timestamp)
               prepared-user (user-core/prepare-user-for-update input current-time)
               ;; 3. Persist using impure shell persistence layer
               {:keys [before result]}
               (change-access! this audit-ctx (:id input) input
                               #(.update-user user-repository prepared-user))
               ;; The row the guard judged, when it locked.
               old-user (or before old-user)
               ;; A partial update returns the whole user, as the port promises.
               after (some->> result (merge old-user))
               _     (when (and after email-changed?
                                (not (access/same-id? (:actor-id *audit-context*) (:id old-user))))
                       (unlink-identities! this (:id old-user)))]

           ;; 4. Audit the other fields. Only the audit trail reads them, so a
           ;;    failed write warns; role and active were audited with the write.
           (when (and after old-user)
             (try
               (some->> (audit-core/profile-audit-entry audit-ctx old-user after)
                        (.create-audit-log audit-repository))
               (catch Exception e
                 (warn-audit-failed e))))

           (some-> after user-core/without-credentials))))
     (observability this)))

  (deactivate-user [this user-id]
    (service-interceptors/execute-service-operation
     :deactivate-user
     {:user-id user-id}
     (fn [{:keys [params]}]
       (let [user-id (:user-id params)
             ;; :active only, never :deleted-at: a deactivated user stays
             ;; listed and can be reactivated (BOU-681). Only that column is
             ;; written, so a concurrent password or MFA change is not undone.
             after  {:id user-id :active false}
             result (when (.find-user-by-id user-repository user-id)
                      (:result (change-access! this (effective-audit-context {}) user-id after
                                               #(.update-user user-repository
                                                              (user-core/prepare-user-for-update after (current-timestamp))))))]
         (boolean result)))
     (observability this)))

  (permanently-delete-user [this user-id]
    (service-interceptors/execute-service-operation
     :permanently-delete-user
     {:user-id user-id}
     (fn [{:keys [params]}]
       (boolean (seq (delete-users! this [(:user-id params)] true))))
     (observability this)))

  (logout-user-everywhere [this user-id]
    (.revoke-sessions-except this user-id nil))

  (get-user-sessions [this user-id]
    (service-interceptors/execute-service-operation
     :get-user-sessions
     {:user-id user-id}
     (fn [{:keys [params]}]
       (let [user-id (:user-id params)
             sessions (.find-sessions-by-user session-repository user-id)]
         ;; Return sessions (no sensitive data to filter)
         sessions))
     (observability this)))

  ;; ---------------------------------------------------------------------------
  ;; Audit Log Query Operations
  ;; ---------------------------------------------------------------------------

  (list-audit-logs [this options]
    (service-interceptors/execute-service-operation
     :list-audit-logs
     {:options options}
     (fn [{:keys [params]}]
       (let [options (:options params)
             ;; Query audit repository with provided options
             result (.find-audit-logs audit-repository options)]
         ;; Return result map with :audit-logs and :total-count
         result))
     (observability this)))

  (get-audit-logs-for-user [this user-id options]
    (service-interceptors/execute-service-operation
     :get-audit-logs-for-user
     {:user-id user-id :options options}
     (fn [{:keys [params]}]
       (let [user-id (:user-id params)
             options (:options params)
             ;; Query audit logs for specific user
             logs (.find-audit-logs-by-user audit-repository user-id options)]
         ;; Return vector of audit log entities
         logs))
     (observability this)))

  ;; ---------------------------------------------------------------------------
  ;; Password Management Operations
  ;; ---------------------------------------------------------------------------

  (change-password [this user-id current-password new-password]
    (service-interceptors/execute-service-operation
     :change-password
     {:user-id user-id}
     (fn [{:keys [params]}]
       (let [user-id (:user-id params)
             ;; 1. Get user by ID
             user (.find-user-by-id user-repository user-id)]
         (when-not user
           (throw (ex-info "User not found"
                           {:type :user-not-found
                            :user-id user-id})))

         ;; 2. Validate new password against policy; a missing one fails it.
         (let [password-validation (auth-core/meets-password-policy? (str new-password)
                                                                     (:password-policy validation-config)
                                                                     user)]
           (when-not (:valid? password-validation)
             (throw (ex-info "New password does not meet requirements"
                             {:type :password-policy-violation
                              :violations (:violations password-validation)}))))

         ;; 3. Verify current password. A wrong one counts towards the lockout,
         ;;    as at sign-in, so a session cannot be used to guess it (BOU-785).
         (let [claim (lockout/claim-attempts! user-repository (:auth-config auth-service)
                                              user-id 1 (current-timestamp))]
           (when-not (:claimed? claim)
             (let [error (lockout/locked-error (:retry-after claim))]
               (throw (ex-info (:message error) (assoc error :user-id user-id)))))
           (when-not (auth-shell/verify-password current-password (:password-hash user))
             (throw (ex-info "Current password is incorrect"
                             {:type :invalid-current-password
                              :keep-writes? true
                              :user-id user-id}))))

         ;; 4. Hash new password
         (let [new-password-hash (auth-shell/hash-password new-password)
               current-time (current-timestamp)
               ;; 5. Update user with new password hash
               updated-user (.update-user user-repository
                                          {:id                 user-id
                                           :password-hash      new-password-hash
                                           :failed-login-count 0
                                           :lockout-until      nil
                                           :updated-at         current-time})]
         ;; 5b. Invalidate every session for this user (BOU-191): a credential
         ;;     change must not leave older sessions authenticated. The caller
         ;;     re-authenticates with the new password.
           (.invalidate-all-user-sessions session-repository user-id)

         ;; 6. Create audit log entry
           (try
             (let [{:keys [actor-id actor-email ip-address user-agent]}
                   (effective-audit-context {:default-actor-id user-id
                                             :default-actor-email (:email user)})
                   audit-entry (audit-core/update-user-audit-entry
                                actor-id
                                actor-email
                                user-id           ; target-user-id
                                (:email user)     ; target-user-email
                                (select-keys user [:password-hash])
                                (select-keys updated-user [:password-hash])
                                ip-address
                                user-agent)]
               (.create-audit-log audit-repository audit-entry))
             (catch Exception e
               (warn-audit-failed e)))

           ;; Return success
           true)))
     (observability this)))

  ports/IUserAccountRecovery

  (unlock-user [_ user-id]
    (let [user    (existing-user user-repository user-id)
          cleared {:failed-login-count 0 :lockout-until nil}]
      (if (or (auth-core/locked? user (current-timestamp)) (pos? (or (:failed-login-count user) 0)))
        (do (.update-user user-repository (assoc cleared :id user-id))
            (audit-quietly! audit-repository
                            (fn [actor-id actor-email target-id target-email ip ua]
                              (audit-core/update-user-audit-entry actor-id actor-email target-id target-email
                                                                  (select-keys user (keys cleared)) cleared ip ua))
                            user-id (:email user))
            true)
        false)))

  (reset-user-mfa [_ user-id]
    (let [user (existing-user user-repository user-id)]
      (if (:mfa-enabled user)
        (do (.update-user user-repository (assoc (mfa-core/prepare-mfa-disablement user)
                                                 :id user-id :mfa-reset-at (current-timestamp)))
            (audit-quietly! audit-repository audit-core/mfa-reset-audit-entry user-id (:email user))
            true)
        false)))

  ports/ITenantAccountLookup
  (get-users-by-email [_ email]
    (mapv user-core/without-credentials (auth-shell/accounts-of user-repository email)))

  (get-user-by-tenant-and-email [_ tenant-id email]
    (some-> (auth-shell/account-in-tenant user-repository tenant-id email) user-core/without-credentials))

  ports/IUserDeletion
  (delete-user [this user-id]
    (service-interceptors/execute-service-operation
     :delete-user
     {:user-id user-id}
     (fn [{:keys [params]}]
       (boolean (seq (delete-users! this [(:user-id params)] false))))
     (observability this)))

  (delete-users [this user-ids {:keys [permanent?]}]
    (service-interceptors/execute-service-operation
     :delete-users
     {:user-ids user-ids}
     (fn [{:keys [params]}]
       (mapv :id (delete-users! this (:user-ids params) permanent?)))
     (observability this)))

  ports/IViewAs
  (start-view-as [_ admin session target-id]
    (let [now    (current-timestamp)
          target (some->> target-id (.find-user-by-id user-repository) user-core/without-credentials)]
      ;; A session store of an app's own may not keep views: refused, not a 500
      (when-not (satisfies? ports/ISessionViewAs session-repository)
        (throw (ex-info "This session store cannot view as a user" {:type :forbidden :reason :unsupported})))
      (when-let [{:keys [error]} (view-as/refusal admin target session now)]
        (throw (ex-info (:message error) error)))
      (let [until (.plusSeconds ^java.time.Instant now (* 60 view-as/duration-minutes))]
        (when-not (ports/set-view-as session-repository (:id session) (:id target) until)
          (throw (ex-info "The session has ended" {:type :forbidden :reason :session})))
        ;; No view without its audit entry
        (try (.create-audit-log audit-repository (audit-core/view-as-start-audit-entry admin target until (effective-audit-context {})))
             (catch Exception e
               (ports/set-view-as session-repository (:id session) nil nil)
               (throw e)))
        {:target target :until until})))

  (stop-view-as [_ admin session]
    (when-let [target-id (:view-as-user-id session)]
      (ports/set-view-as session-repository (:id session) nil nil)
      ;; A user deleted meanwhile ends the view all the same
      (when-let [target (.find-user-by-id user-repository target-id)]
        (.create-audit-log audit-repository (audit-core/view-as-stop-audit-entry admin target (effective-audit-context {})))
        (user-core/without-credentials target))))

  ports/IUserPreferences
  ;; A repository without the store keeps nothing and reads nothing: an admin
  ;; list then falls back to the browser's choice (BOU-1177)
  (user-preference [_ user-id k]
    (when (satisfies? ports/IUserPreferences user-repository)
      (ports/user-preference user-repository user-id k)))

  (save-user-preference [_ user-id k v]
    (when (satisfies? ports/IUserPreferences user-repository)
      (ports/save-user-preference user-repository user-id k v)))

  ports/ISharedPreferences
  (shared-preferences [_ tenant-id k]
    (if (satisfies? ports/ISharedPreferences user-repository)
      (ports/shared-preferences user-repository tenant-id k)
      []))

  (share-preference [_ tenant-id k owner-id v]
    (when (satisfies? ports/ISharedPreferences user-repository)
      (ports/share-preference user-repository tenant-id k owner-id v)))

  (update-shared-preference [_ tenant-id k id v]
    (and (satisfies? ports/ISharedPreferences user-repository)
         (ports/update-shared-preference user-repository tenant-id k id v)))

  ports/IJwtSessions
  (jwt-session-live? [_ user-id session-id]
    ;; ponytail: reads the user's active sessions per bearer request; a lookup by id if that shows
    (let [sid (str session-id)]
      (boolean (some #(= sid (str (:id %))) (.find-sessions-by-user session-repository user-id)))))

  ports/IUserSessionRevocation
  (revoke-sessions-except [this user-id keep-session-id]
    (service-interceptors/execute-service-operation
     :logout-user-everywhere
     {:user-id user-id :keep-session-id keep-session-id}
     (fn [{:keys [params]}]
       (let [{:keys [user-id keep-session-id]} params
             ;; An admin's own session is not the target's to keep.
             ids  (when keep-session-id (map :id (.find-sessions-by-user session-repository user-id)))
             kept (some #{keep-session-id} ids)
             n    (if kept
                    (count (filterv #(.invalidate-user-session session-repository user-id %)
                                    (remove #{kept} ids)))
                    (.invalidate-all-user-sessions session-repository user-id))]
         ;; One entry for them all, with the actor (BOU-708).
         (when-let [user (and (pos? n) (.find-user-by-id user-repository user-id))]
           (audit-quietly! audit-repository
                           (partial audit-core/sessions-revoked-audit-entry n kept)
                           user-id (:email user)))
         n))
     (observability this)))

  (revoke-user-session [this user-id session-id]
    (service-interceptors/execute-service-operation
     :revoke-user-session
     {:user-id user-id :session-id session-id}
     (fn [{:keys [params]}]
       (let [{:keys [user-id session-id]} params]
         (if (.invalidate-user-session session-repository user-id session-id)
           ;; The actor and their IP, not the revoked device's (BOU-698).
           (do (when-let [user (.find-user-by-id user-repository user-id)]
                 (audit-quietly! audit-repository
                                 (partial audit-core/session-revoked-audit-entry session-id)
                                 user-id (:email user)))
               {:invalidated true})
           {:invalidated false})))
     (observability this))))

;; =============================================================================
;; Factory Functions
;; =============================================================================

(defn create-user-service
  "Create a user service instance with injected repositories, validation config, and auth service.

   Args:
     user-repository: Implementation of IUserRepository
     session-repository: Implementation of IUserSessionRepository
     audit-repository: Implementation of IUserAuditRepository
     validation-config: Map containing validation policies and settings
     auth-service: Implementation of IAuthenticationService
     observability: Optional {:logger :metrics-emitter :error-reporter}; each
                    operation logs, counts and reports through what it holds.
                    Also :tenants, :memberships and :identities, the tenant
                    module's services and the OIDC links, when they are on

   Returns:
     UserService instance

   Example:
     (def service (create-user-service user-repo session-repo audit-repo validation-cfg auth-svc))"
  ([user-repository session-repository audit-repository validation-config auth-service]
   (->UserService user-repository session-repository audit-repository validation-config auth-service))
  ([user-repository session-repository audit-repository validation-config auth-service observability]
   (merge (->UserService user-repository session-repository audit-repository validation-config auth-service)
          observability)))

(defn interceptor-system
  "The interceptor :system for a user HTTP or CLI handler."
  [user-service]
  (assoc (observability user-service) :user-service user-service))
