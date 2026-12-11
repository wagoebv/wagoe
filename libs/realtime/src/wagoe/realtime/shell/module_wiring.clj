(ns wagoe.realtime.shell.module-wiring
  "Integrant wiring for the realtime module.

   Config key: :wagoe/realtime
     {:provider :memory | :redis        ; :in-memory is the pre-1.0 spelling
      :max-streams 32                   ; SSE streams on this node, under the HTTP threads (WGE-109)
      :max-websockets 10000             ; concurrent WebSocket connections on this node
      ;; redis only:
      :host \"localhost\" :port 6379
      :password \"...\" :database 0        ; auth + db selection (production)
      :timeout 2000                        ; socket timeout ms
      :max-total 8 :max-idle 8 :min-idle 0 ; publish-pool sizing
      :channel \"wagoe:realtime:bus\"
      :key-prefix \"realtime\"
      :subscribe-timeout-ms 5000           ; await window for subscription to go live
      :jwt-verifier :my-app/jwt-verifier} ; your IJWTVerifier's component key

   The local connection registry is in-memory under BOTH providers (sockets are
   node-local). Only the pub/sub manager and the bus differ. Under :redis the
   component opens two Jedis pools — one for topic subscriptions (pub/sub
   manager) and one inside the bus for publish — both closed on halt.

   IMPORTANT: the web/WS server component MUST depend on :wagoe/realtime so
   that start-subscriber! has completed (subscription live) before any WebSocket
   connection is accepted."
  (:require [wagoe.realtime.ports :as ports]
            [wagoe.realtime.shell.service :as service]
            [wagoe.realtime.shell.connection-registry :as registry]
            [wagoe.realtime.shell.pubsub-manager :as atom-pubsub]
            [wagoe.realtime.shell.adapters.redis-pubsub :as redis-pubsub]
            [wagoe.realtime.shell.bus.in-memory :as in-memory-bus]
            [wagoe.realtime.shell.bus.redis :as redis-bus]
            [clojure.tools.logging :as log]
            [integrant.core :as ig]))

(defn normalize-provider
  "The provider keyword in the vocabulary cache, realtime, events and jobs
   share. This module implements `:memory` | `:redis`; `:db` exists only where a
   module has a database adapter.

   `:in-memory` is accepted as `:memory` and warns. Removal no earlier than 2.0
   (BOU-436). nil keeps the documented default, which is in-process."
  [provider]
  (case provider
    nil :memory
    :in-memory (do (log/warn "Realtime :provider :in-memory is now spelled :memory")
                   :memory)
    provider))

(defmethod ig/init-key :wagoe/realtime
  [_ {:keys [provider jwt-verifier error-reporter] :as config}]
  (log/info "Initializing realtime component" {:provider provider})
  (let [provider (normalize-provider provider)
        conn-registry (registry/create-in-memory-registry)
        [pubsub-manager bus pool]
        (case provider
          :redis
          ;; Shared pool builder (redis-bus/create-pool) honours auth, db,
          ;; timeout, and sizing from config, so the pub/sub manager pool is
          ;; configured identically to the bus's publish pool.
          (let [pool (redis-bus/create-pool config)]
            [(redis-pubsub/create-redis-pubsub-manager pool {:prefix (or (:key-prefix config) "realtime")})
             (redis-bus/create-redis-bus config)
             pool])

          :memory
          [(atom-pubsub/create-pubsub-manager)
           (in-memory-bus/create-in-memory-bus)
           nil]

          ;; Not a fallback: an unrecognised provider used to land here, so a
          ;; node meant to share a bus with its replicas ran a node-local one.
          (throw (ex-info (str "Unknown realtime provider: " (pr-str provider))
                          {:type     :unknown-provider
                           :provider provider
                           :known    [:memory :redis]})))
        svc (service/create-realtime-service conn-registry jwt-verifier
                                             :pubsub-manager pubsub-manager
                                             :bus bus
                                             :error-reporter error-reporter
                                             :max-streams (:max-streams config)
                                             :max-websockets (:max-websockets config))]
    (log/info "Realtime component initialized" {:provider provider})
    {:service svc :registry conn-registry :pubsub-manager pubsub-manager
     :bus bus :pool pool}))

(defmethod ig/halt-key! :wagoe/realtime
  [_ {:keys [bus pool registry]}]
  (log/info "Halting realtime component")
  ;; An open SSE stream holds a request thread until it is closed; left open,
  ;; it outlives the halt.
  (when registry
    (doseq [c (ports/all-connections registry)]
      (try (ports/close c) (catch Exception e (log/warn e "closing a realtime connection failed")))))
  ;; Closeable buses (RedisMessageBus) own an internal pool that .close releases
  ;; after stopping the subscriber; the in-memory bus is not Closeable, so just
  ;; stop its subscriber. Closing the bus this way avoids leaking its pool.
  (when bus
    (try
      (if (instance? java.io.Closeable bus)
        (.close ^java.io.Closeable bus)
        (ports/stop-subscriber! bus))
      (catch Exception e (log/warn e "realtime bus shutdown failed"))))
  (when pool (try (.close pool) (catch Exception e (log/warn e "pool close failed")))))

(def ^:private min-request-threads
  "Threads `:max-streams` must leave for ordinary requests (BOU-1069)."
  16)

(defn- assert-room-for-requests!
  "Refuse a `:max-streams` that leaves the listener too few threads: at the cap
   every other request hangs, with no 503 (BOU-1069). A cap that is not a
   positive integer is left to WGE-108, when the listener starts."
  [settings {:keys [virtual-threads? max-virtual-threads]}]
  (let [streams (or (:max-streams settings) service/default-max-streams)
        ;; As wagoe.platform.shell.system.wiring/virtual-thread-pool builds it:
        ;; Jetty's VirtualThreadPool defaults to 200, ring-jetty's platform pool to 50.
        threads (if virtual-threads? (or max-virtual-threads 200) 50)]
    (when (and (pos-int? threads) (int? streams) (> streams (- threads min-request-threads)))
      (throw (ex-info (str "WGE-109: :max-streams " streams " on :wagoe/realtime leaves fewer than "
                           min-request-threads " of the HTTP listener's " threads
                           " threads for other requests")
                      {:type :configuration-error :wagoe/error-code "WGE-109"
                       :max-streams streams :http-threads threads})))))

(defn ig-config
  "`:wagoe/realtime` with the app's error reporter, so handlers run with a
   clean error context (BOU-848). Refuses a `:max-streams` the HTTP listener's
   threads cannot hold beside other requests (BOU-1069). A `:jwt-verifier`
   keyword names a component: config.edn cannot hold a ref (BOU-1173)."
  [settings ctx]
  (assert-room-for-requests! settings (get-in ctx [:config :active :wagoe/http]))
  {:components {:wagoe/realtime (cond-> (assoc settings :error-reporter (ig/ref :wagoe/error-reporting))
                                  (keyword? (:jwt-verifier settings)) (update :jwt-verifier ig/ref))}})
