(ns wagoe.realtime.shell.service
  "Realtime service implementation (Shell layer).

  Orchestrates WebSocket messaging between core logic and adapters.
  Implements the imperative shell in the FC/IS architecture pattern.

  Responsibilities (Shell/I/O):
  - WebSocket connection lifecycle (open, close)
  - JWT authentication (delegates to the injected IJWTVerifier)
  - Message routing (publishes envelopes onto the message bus)
  - Connection registry management
  - Pub/sub topic management
  - Logging and error handling

  Does NOT contain:
  - Business logic (lives in core.*)
  - Database operations (no persistence needed for WebSockets)
  - Message validation logic (lives in core.message)"
  (:require [wagoe.realtime.ports :as ports]
            [wagoe.realtime.core.bus :as bus]
            [wagoe.realtime.core.connection :as conn]
            [wagoe.realtime.core.auth :as auth]
            [wagoe.realtime.shell.bus.in-memory :as in-memory-bus]
            [wagoe.realtime.shell.delivery :as delivery]
            [clojure.tools.logging :as log])
  (:import (java.time Instant)
           (java.util.concurrent ConcurrentHashMap)
           (java.util.concurrent.atomic AtomicInteger)
           (java.util.function BiFunction)))

;; =============================================================================
;; Helper Functions (External Dependencies)
;; =============================================================================

(defn- current-timestamp
  "Get current timestamp. Shell layer responsibility for time dependency."
  []
  (Instant/now))

(defn- stamp
  "Add :timestamp if absent (shell owns the clock)."
  [message]
  (if (:timestamp message)
    message
    (assoc message :timestamp (current-timestamp))))

(defn- bound-tenant
  "The platform's per-request tenant, when platform-sql is loaded; realtime does
   not depend on it. Resolved per call: a cached miss would outlive a later load."
  []
  (some-> (resolve 'wagoe.platform.database/*tenant-id*) deref))

(defn- to-sender-tenant
  "`envelope` kept to the sender's tenant: the tenant bound on this thread, else
   the message's `:tenant-id`, so a message a tenant's request forwards cannot name
   another. Without either it reaches every tenant (BOU-947)."
  [envelope]
  (if-let [t (or (bound-tenant) (get-in envelope [:message :tenant-id]))]
    (assoc envelope :tenant-id (str t))
    envelope))

(defn- register-connection!
  "Register `ws-connection` for an already authenticated user; returns its id."
  [connection-registry connection-id {:keys [user-id roles email tenant-id]} ws-connection]
  (let [now (current-timestamp)]
    (ports/register connection-registry connection-id
                    (conn/create-connection user-id roles (cond-> {:email email :connected-at now}
                                                            tenant-id (assoc :tenant-id (str tenant-id)))
                                            connection-id now)
                    ws-connection)
    (log/info "Realtime connection established"
              {:connection-id connection-id :user-id user-id :email email :roles roles})
    connection-id))

(def ^:private clean-context
  ;; Resolved on first use: realtime does not depend on observability, and an
  ;; error reporter exists only when it is loaded.
  (delay (requiring-resolve 'wagoe.observability.errors.ports/with-clean-context)))

(defn with-clean-error-context
  "Run `f` with the error context of `svc`'s `:error-reporter` empty, then put
   back what was there (BOU-848)."
  [svc f]
  (if-let [reporter (:error-reporter svc)]
    (@clean-context reporter f)
    (f)))

;; =============================================================================
;; Realtime Service (Shell Layer)
;; =============================================================================

(defrecord RealtimeService [connection-registry jwt-verifier pubsub-manager logger error-reporter bus stream-slots]
  ports/IRealtimeService

  (connect [_this ws-connection query-params]
    ;; Shell: I/O and side effects for connection establishment
    (try
      ;; 1. Extract token from query params (pure core function)
      (let [token (auth/extract-token-from-query query-params)]
        (when-not token
          (throw (ex-info "Unauthorized: Missing JWT token in query params"
                          {:type :unauthorized
                           :message "WebSocket connection requires 'token' query parameter"})))

        ;; 2. Verify JWT token via the injected verifier, then register
        ;; Its socket's own id, so delivery can find the connection behind a socket (BOU-947)
        (register-connection! connection-registry (or (ports/connection-id ws-connection) (java.util.UUID/randomUUID))
                              (ports/verify-jwt jwt-verifier token) ws-connection))
      (catch clojure.lang.ExceptionInfo e
        ;; Re-throw with proper logging
        (log/warn "WebSocket connection failed"
                  {:error-type (:type (ex-data e))
                   :message (.getMessage e)})
        (throw e))
      (catch Exception e
        ;; Unexpected error - log and wrap
        (log/error e "Unexpected error during WebSocket connection")
        (throw (ex-info "Internal error during WebSocket connection"
                        {:type :internal-error
                         :message (.getMessage e)})))))

  (disconnect [_this connection-id]
    ;; Shell: Clean up connection
    (try
      ;; 1. Get connection for logging
      (let [connection (ports/find-connection connection-registry connection-id)]

        ;; 2. Clean up pub/sub subscriptions (if pubsub-manager exists)
        (when pubsub-manager
          (ports/unsubscribe-from-all-topics pubsub-manager connection-id))

        ;; 3. Remove from registry
        (ports/unregister connection-registry connection-id)

        ;; 4. Log disconnection
        (when connection
          (log/info "WebSocket connection closed"
                    {:connection-id connection-id
                     :user-id (:user-id connection)
                     :duration-seconds (conn/connection-age connection (current-timestamp))}))

        nil)
      (catch Exception e
        ;; Log error but don't throw - disconnection is best-effort
        (log/warn e "Error during WebSocket disconnection"
                  {:connection-id connection-id}))))

  (send-to-user [_this user-id message]
    (ports/publish bus (bus/user-envelope user-id (stamp message))))

  (send-to-role [_this role message]
    (ports/publish bus (to-sender-tenant (bus/role-envelope role (stamp message)))))

  (broadcast [_this message]
    (ports/publish bus (to-sender-tenant (bus/broadcast-envelope (stamp message)))))

  (send-to-connection [_this connection-id message]
    (let [n (ports/publish bus (bus/connection-envelope connection-id (stamp message)))]
      (when (some? n) (pos? n))))

  (publish-to-topic [_this topic message]
    ;; Ids are per tenant schema, so order:123 names a different order in each
    ;; tenant: kept to the sender's like role and broadcast (BOU-986)
    (ports/publish bus (to-sender-tenant (bus/topic-envelope topic (stamp message)))))

  ports/IIdentifiedConnections
  (connect-identified [this connection identity topics]
    (when (and (seq topics) (nil? pubsub-manager))
      (throw (ex-info "Topic subscriptions need a pub/sub manager"
                      {:type :internal-error :topics topics})))
    (let [connection-id (register-connection! connection-registry (ports/connection-id connection)
                                              identity connection)]
      (try
        (doseq [topic topics]
          (ports/subscribe-to-topic pubsub-manager connection-id topic))
        (catch Exception e
          ;; A half-subscribed connection would linger in the registry.
          (ports/disconnect this connection-id)
          (throw e)))
      connection-id)))

;; =============================================================================
;; Factory Functions
;; =============================================================================

(def default-max-streams
  "SSE streams per node when `:max-streams` is not set."
  32)

(defn- slot-pool
  "A node's slots of one kind: `limit` of them, and a count per user."
  [limit]
  {:open (AtomicInteger.) :limit limit :per-user (ConcurrentHashMap.)})

(defn create-realtime-service
  "Create realtime service for WebSocket messaging.

   Options:
     :pubsub-manager  IPubSubManager (optional, for topic support)
     :logger          logger instance (optional)
     :error-reporter  error reporter (optional)
     :bus             IMessageBus (optional; defaults to a fresh
                      InMemoryMessageBus for single-node use)
     :max-streams     concurrent SSE streams on this node, default 32. Each
                      holds an HTTP listener thread: 50 on platform threads,
                      `:max-virtual-threads` (default 200) on virtual ones
     :max-websockets  concurrent WebSocket connections on this node, default
                      10000 — a ceiling against running out of memory or file
                      descriptors, not a tight limit (BOU-1102)

   On construction the service registers a node-local delivery-fn with the bus
   (start-subscriber!). Pass a shared bus to two services to relay between them."
  [connection-registry jwt-verifier
   & {:keys [pubsub-manager logger error-reporter bus max-streams max-websockets]}]
  (let [bus (or bus (in-memory-bus/create-in-memory-bus))
        svc (-> (->RealtimeService connection-registry jwt-verifier
                                   pubsub-manager logger error-reporter bus
                                   (slot-pool (or max-streams default-max-streams)))
                (assoc :ws-slots (slot-pool (or max-websockets 10000))))]
    ;; Service handlers run on a bus thread, or inside the publisher's request.
    (ports/start-subscriber! bus (delivery/make-delivery-fn connection-registry pubsub-manager
                                                            #(with-clean-error-context svc %)))
    svc))

(defn- adjust-user!
  "Add `delta` to `owner`'s open slots, atomically; an owner at 0 is removed,
   so the map holds only users with something open. Returns the new count."
  [^ConcurrentHashMap per-user owner delta]
  (let [n (.compute per-user owner
                    (reify BiFunction
                      (apply [_ _ v]
                        (let [n (+ (or v 0) delta)] (when (pos? n) n)))))]
    (or n 0)))

(defn- take-slot!
  "One of `pool`'s slots, and with an `owner` and a `cap` one of theirs; false
   when either is full, taking neither. No pool is uncapped."
  [pool owner cap]
  (if-let [{:keys [^AtomicInteger open limit per-user]} pool]
    (cond
      (> (.incrementAndGet open) limit)
      (do (.decrementAndGet open) false)

      (and owner cap (> (adjust-user! per-user owner 1) cap))
      (do (adjust-user! per-user owner -1) (.decrementAndGet open) false)

      :else true)
    true))

(defn- give-slot!
  "Give back what `take-slot!` took."
  [pool owner cap]
  (when-let [{:keys [^AtomicInteger open per-user]} pool]
    (when (and owner cap)
      (adjust-user! per-user owner -1))
    (.decrementAndGet open)))

(defn- full?
  "Whether `pool` would refuse one more, for the node or for `owner` under `cap`."
  [pool owner cap]
  (when-let [{:keys [^AtomicInteger open limit ^ConcurrentHashMap per-user]} pool]
    (or (>= (.get open) limit)
        (boolean (and owner cap (>= (or (.get per-user owner) 0) cap))))))

(defn user-streams
  "How many SSE streams `owner` has open on this node."
  [svc owner]
  (or (some-> ^ConcurrentHashMap (get-in svc [:stream-slots :per-user]) (.get owner)) 0))

(defn acquire-stream!
  "Take one of the node's SSE stream slots, and with an `owner` and a `cap`
   one of theirs; false when either is full, taking neither. A service
   without slots (another IRealtimeService) is uncapped."
  ([svc] (acquire-stream! svc nil nil))
  ([svc owner cap] (take-slot! (:stream-slots svc) owner cap)))

(defn release-stream!
  "Give back what `acquire-stream!` took: the node's slot, and `owner`'s when
   it counted one under a `cap`."
  ([svc] (release-stream! svc nil nil))
  ([svc owner cap] (give-slot! (:stream-slots svc) owner cap)))

(defn websockets-full?
  "Whether one more WebSocket for `owner` under `cap` would be refused, so the
   upgrade can be refused before it happens (BOU-1102)."
  [svc owner cap]
  (full? (:ws-slots svc) owner cap))

(defn acquire-websocket!
  "As `acquire-stream!`, for WebSocket connections: their own pool, as one
   holds no server thread (BOU-1102)."
  [svc owner cap]
  (take-slot! (:ws-slots svc) owner cap))

(defn release-websocket!
  "Give back what `acquire-websocket!` took."
  [svc owner cap]
  (give-slot! (:ws-slots svc) owner cap))
